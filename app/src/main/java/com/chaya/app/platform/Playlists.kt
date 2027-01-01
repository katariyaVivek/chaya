package com.chaya.app.platform

import com.chaya.app.detection.MediaNamer
import com.chaya.app.download.DeferredLookupException
import com.chaya.app.download.DeferredResolution
import com.chaya.app.download.DeferredResolver
import com.chaya.app.download.LookupSource
import com.chaya.app.download.Mp4Merger
import com.chaya.app.download.QualityCap
import com.chaya.app.model.DetectedMedia
import com.chaya.app.model.DetectionSource
import com.chaya.app.subtitles.SubtitlePipeline
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/** One video entry returned by flat playlist/channel listing (`chaya_engine.playlists.list_playlist`). */
data class PlaylistVideo(
    val id: String,
    val title: String,
    val durationSeconds: Long? = null,
    val thumbnailUrl: String? = null,
    val url: String = "https://www.youtube.com/watch?v=$id",
) {
    /** Formatted duration for display (`4:12`, `1:05:30`), or null when unknown. */
    val formattedDuration: String? get() = formatDuration(durationSeconds)

    companion object {
        /** Parses one JSONL entry written by `chaya_engine.playlists.list_playlist`, or null if malformed. */
        fun parseLine(line: String): PlaylistVideo? {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) return null
            val json = try {
                JSONObject(trimmed)
            } catch (_: JSONException) {
                return null
            }
            val id = json.optString("id").trim().ifEmpty { return null }
            val title = json.optString("title").trim().ifEmpty { return null }
            val url = json.optString("url").trim().ifEmpty { "https://www.youtube.com/watch?v=$id" }
            val duration = if (json.isNull("duration")) {
                null
            } else {
                json.optDouble("duration", Double.NaN)
                    .takeIf { !it.isNaN() && it >= 0.0 }
                    ?.toLong()
            }
            val thumbnail = if (json.isNull("thumbnail")) {
                null
            } else {
                json.optString("thumbnail").trim().ifEmpty { null }
            }
            return PlaylistVideo(
                id = id,
                title = title,
                durationSeconds = duration,
                thumbnailUrl = thumbnail,
                url = url,
            )
        }

        fun formatDuration(seconds: Long?): String? {
            if (seconds == null || seconds < 0L) return null
            val hours = seconds / 3600L
            val minutes = (seconds % 3600L) / 60L
            val secs = seconds % 60L
            return if (hours > 0L) {
                String.format(Locale.US, "%d:%02d:%02d", hours, minutes, secs)
            } else {
                String.format(Locale.US, "%d:%02d", minutes, secs)
            }
        }
    }
}

/**
 * Picks the best matching [PlatformChoice] for this [QualityCap], matching Chaya's quality-cap rules
 * (`Best`, `Up to 1080p`, `Up to 720p`, `Audio only`).
 *
 * [choices] is expected in [FormatSelector.choices] order: video choices best-first, followed by audio-only.
 */
fun QualityCap.pick(choices: List<PlatformChoice>): PlatformChoice? {
    if (choices.isEmpty()) return null
    if (audioOnly) return choices.firstOrNull { it.isAudioOnly }
    val videos = choices.filter { !it.isAudioOnly }
    if (videos.isEmpty()) return choices.firstOrNull()
    val ceiling = maxHeight ?: return videos.first()
    return videos.firstOrNull { it.quality == null || it.quality <= ceiling } ?: videos.last()
}

/** Flat-lists a YouTube playlist or channel into [out] (streaming through `<out>.partial`), stopping if [stop] appears. */
fun interface PlaylistListing {
    suspend fun listPlaylist(url: String, out: File, stop: File): String
}

/** What the playlist picker sheet knows about a YouTube playlist or channel link. */
sealed interface PlaylistState {
    val match: PlaylistMatch?

    data object Idle : PlaylistState {
        override val match: PlaylistMatch? = null
    }

    /** Entries are still streaming in from `list_playlist`. */
    data class Listing(
        override val match: PlaylistMatch,
        val title: String? = null,
        val videos: List<PlaylistVideo> = emptyList(),
        val skipped: Int = 0,
    ) : PlaylistState

    /** Listing finished with at least one video to pick from. */
    data class Ready(
        override val match: PlaylistMatch,
        val title: String?,
        val videos: List<PlaylistVideo>,
        val skipped: Int = 0,
    ) : PlaylistState

    /** Listing failed (or the playlist had no downloadable videos). */
    data class Failed(
        override val match: PlaylistMatch,
        val problem: PlatformException,
    ) : PlaylistState
}

/**
 * Streams a YouTube playlist or channel listing for the picker sheet and stops it through `stop_path`
 * whenever the person closes the sheet or opens a different link.
 */
class PlaylistLinks(
    private val scope: CoroutineScope,
    private val listing: PlaylistListing,
    private val workDir: File,
    private val pollIntervalMs: Long = 150L,
) {
    private val _state = MutableStateFlow<PlaylistState>(PlaylistState.Idle)
    val state: StateFlow<PlaylistState> = _state.asStateFlow()

    private val ticket = AtomicInteger(0)
    private var running: Job? = null

    @Volatile
    private var activeStopFile: File? = null

    /** Starts flat-listing [match], cancelling any previous listing first. */
    fun open(match: PlaylistMatch) {
        stopActive()
        val mine = ticket.incrementAndGet()
        val dir = workDir.apply { mkdirs() }
        val outFile = File(dir, "playlist-$mine.jsonl")
        val partialFile = File("${outFile.absolutePath}.partial")
        val stopFile = File(dir, "playlist-$mine.stop")
        runCatching {
            outFile.delete()
            partialFile.delete()
            stopFile.delete()
        }
        activeStopFile = stopFile
        _state.value = PlaylistState.Listing(match = match)

        running = scope.launch {
            val streamed = ArrayList<PlaylistVideo>()
            var readLines = 0
            var listReturned = false
            val poller = launch(Dispatchers.IO) {
                while (isActive && ticket.get() == mine) {
                    val added = readNewEntries(partialFile, readLines, streamed)
                    if (added > 0) {
                        readLines += added
                        // Only while it is still listing: a last read that ends late must not replace the result
                        val soFar = PlaylistState.Listing(match = match, videos = streamed.onePerVideo())
                        _state.update { if (ticket.get() == mine && it is PlaylistState.Listing) soFar else it }
                    }
                    delay(pollIntervalMs)
                }
            }
            try {
                val summaryJson = listing.listPlaylist(match.url, outFile, stopFile)
                listReturned = true
                poller.cancel()
                if (ticket.get() != mine || stopFile.exists()) return@launch

                val parsed = parseSummary(summaryJson)
                if (parsed.stopped) return@launch
                if (parsed.error != null) {
                    _state.value = PlaylistState.Failed(match, parsed.error)
                    return@launch
                }

                val finalVideos = withContext(Dispatchers.IO) {
                    val source = when {
                        outFile.exists() -> outFile
                        partialFile.exists() -> partialFile
                        else -> null
                    }
                    (if (source != null) readAllEntries(source) else streamed).onePerVideo()
                }
                if (ticket.get() != mine) return@launch
                if (finalVideos.isEmpty()) {
                    _state.value = PlaylistState.Failed(
                        match,
                        PlatformException(PlatformException.Kind.UNAVAILABLE, "No videos to save in this playlist."),
                    )
                } else {
                    _state.value = PlaylistState.Ready(
                        match = match,
                        title = parsed.title,
                        videos = finalVideos,
                        skipped = parsed.skipped,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                listReturned = true
                if (ticket.get() == mine) {
                    val problem = e as? PlatformException
                        ?: PlatformException(PlatformException.Kind.UNKNOWN, e.message)
                    _state.value = PlaylistState.Failed(match, problem)
                }
            } finally {
                poller.cancel()
                if (listReturned) {
                    runCatching {
                        outFile.delete()
                        partialFile.delete()
                        stopFile.delete()
                    }
                }
            }
        }
    }

    /** Retries the current playlist/channel match. */
    fun retry() {
        val current = _state.value.match ?: return
        open(current)
    }

    /** Stops any running listing via its `stop_path` and resets the state to [PlaylistState.Idle]. */
    fun clear() {
        stopActive()
        ticket.incrementAndGet()
        _state.value = PlaylistState.Idle
    }

    private fun stopActive() {
        val stop = activeStopFile
        activeStopFile = null
        if (stop != null) {
            runCatching {
                stop.parentFile?.mkdirs()
                stop.createNewFile()
            }
        }
        running?.cancel()
        running = null
    }

    /** A playlist may hold the same video more than once. It is shown, chosen and saved once (rows are keyed by id). */
    private fun List<PlaylistVideo>.onePerVideo(): List<PlaylistVideo> = distinctBy { it.id }

    private data class Summary(
        val stopped: Boolean = false,
        val title: String? = null,
        val skipped: Int = 0,
        val error: PlatformException? = null,
    )

    private fun parseSummary(raw: String): Summary {
        val json = try {
            JSONObject(raw)
        } catch (_: JSONException) {
            return Summary(error = PlatformException(PlatformException.Kind.ENGINE, "Invalid playlist response"))
        }
        if (json.optBoolean("stopped", false)) {
            return Summary(stopped = true)
        }
        val err = json.optJSONObject("error")
        if (err != null) {
            val kind = PlatformException.Kind.fromEngine(err.optString("kind"))
            val detail = err.optString("detail").takeIf { it.isNotBlank() }
            return Summary(error = PlatformException(kind, detail))
        }
        val title = if (json.isNull("title")) null else json.optString("title").trim().ifEmpty { null }
        val skipped = json.optInt("skipped", 0).coerceAtLeast(0)
        return Summary(title = title, skipped = skipped)
    }

    private fun readNewEntries(file: File, alreadyRead: Int, out: MutableList<PlaylistVideo>): Int {
        if (!file.exists()) return 0
        var added = 0
        var seen = 0
        runCatching {
            file.bufferedReader().useLines { lines ->
                lines.forEach { line ->
                    if (seen >= alreadyRead) {
                        PlaylistVideo.parseLine(line)?.let { out += it }
                        added++
                    }
                    seen++
                }
            }
        }
        return added
    }

    private fun readAllEntries(file: File): List<PlaylistVideo> {
        val result = ArrayList<PlaylistVideo>()
        runCatching {
            file.bufferedReader().useLines { lines ->
                lines.forEach { line ->
                    PlaylistVideo.parseLine(line)?.let { result += it }
                }
            }
        }
        return result
    }
}

/**
 * Resolves one deferred video's watch address when its turn in [com.chaya.app.download.DownloadManager] comes.
 * Always runs signed out (`cookieFile = null`) and selects the format matching [QualityCap].
 */
class DeferredLinkResolver(
    private val finder: LinkFinder,
    private val canJoin: (PlatformFormat) -> Boolean = { Mp4Merger.canJoinPicture(it.videoCodec) },
) : DeferredResolver {
    override suspend fun resolve(
        url: String,
        quality: QualityCap,
        subtitlePipeline: SubtitlePipeline?,
    ): DeferredResolution {
        val media = try {
            finder.find(url, cookieFile = null)
        } catch (e: PlatformException) {
            throw DeferredLookupException(
                message = e.message ?: e.kind.message,
                retryable = e.kind.isDeferredRetryable(),
                unreachable = e.kind == PlatformException.Kind.NETWORK,
                cause = e,
            )
        }
        val choices = FormatSelector.choices(media, canJoin)
        val choice = quality.pick(choices)
            ?: throw DeferredLookupException(
                message = "No matching quality available for this video.",
                retryable = false,
            )
        val pipeline = if (choice.isAudioOnly) null else subtitlePipeline
        return if (choice.file.isDirectFile) {
            DeferredResolution.File(
                choice.toDownloadRequest(
                    media = media,
                    pageUrl = url,
                    usedSignIn = false,
                    subtitlePipeline = pipeline,
                )
            )
        } else {
            val isDash = isDashFormat(choice.file)
            val streamMedia = DetectedMedia(
                url = choice.file.url,
                pageUrl = url,
                mimeType = if (isDash) "application/dash+xml" else "application/x-mpegURL",
                source = DetectionSource.MANIFEST,
                suggestedName = MediaNamer.fileBaseName(media.title, choice.quality),
                title = media.title,
                thumbnailUrl = media.thumbnailUrl,
                qualityHeight = choice.quality,
            )
            DeferredResolution.Stream(
                media = streamMedia,
                subtitles = if (choice.isAudioOnly) null else media.subtitlesToSave(choice.file.url, choice.file.headers),
                chapters = media.chapters,
                lookup = LookupSource(
                    url = url,
                    usedSignIn = false,
                    choice = choice.label,
                    picture = choice.file.identity(),
                    sound = choice.audioToMerge?.identity(),
                ),
                requestHeaders = choice.file.headers,
                subtitlePipeline = pipeline,
            )
        }
    }

    private fun PlatformException.Kind.isDeferredRetryable(): Boolean = when (this) {
        PlatformException.Kind.NETWORK,
        PlatformException.Kind.RATE_LIMITED,
        PlatformException.Kind.ENGINE,
        PlatformException.Kind.UNKNOWN,
        -> true
        PlatformException.Kind.BOT_CHECK,
        PlatformException.Kind.PRIVATE,
        PlatformException.Kind.NEEDS_LOGIN,
        PlatformException.Kind.GEO,
        PlatformException.Kind.UNSUPPORTED,
        PlatformException.Kind.NOTHING_HERE,
        PlatformException.Kind.UNAVAILABLE,
        PlatformException.Kind.LIVE,
        PlatformException.Kind.NO_FORMAT,
        -> false
    }

    private fun isDashFormat(format: PlatformFormat): Boolean {
        val protocol = format.protocol?.lowercase(Locale.ROOT).orEmpty()
        return "dash" in protocol || ("m3u" !in protocol && ".mpd" in format.url.lowercase(Locale.ROOT))
    }
}
