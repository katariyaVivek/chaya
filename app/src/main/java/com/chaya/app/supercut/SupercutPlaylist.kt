package com.chaya.app.supercut

import android.content.Context
import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ClippingMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import com.chaya.app.download.DownloadManager
import com.chaya.app.download.DownloadTask
import com.chaya.app.streaming.StreamMime
import com.chaya.app.subtitles.LineSearch
import com.chaya.app.subtitles.SubtitleWord
import java.io.File

/** Playback source resolved for one download in the supercut reel. */
sealed interface SupercutSource {
    data class LocalFile(val file: File) : SupercutSource
    data class ExportedUri(val uriString: String) : SupercutSource
    data class CachedStream(val playback: DownloadManager.StreamPlayback) : SupercutSource
}

/** One playable clipped moment in the supercut reel. */
data class SupercutMoment(
    val taskId: Long,
    val title: String,
    val phrase: String,
    val lineText: String,
    val startMs: Long,
    val endMs: Long,
    val wordTimed: Boolean,
    val source: SupercutSource,
)

/**
 * Resolves search hits into playable clipped moments and builds the single-ExoPlayer Media3 playlist.
 */
object SupercutPlaylist {

    /**
     * Resolves [task] to its local file, exported document URI, or cached Media3 stream, matching the
     * resolution order in `PlaybackCommands.kt`. Returns null when [task] is missing or unplayable.
     */
    fun resolveSource(
        task: DownloadTask?,
        streamPlayback: (Long) -> DownloadManager.StreamPlayback?,
    ): SupercutSource? {
        if (task == null) return null
        task.filePath?.let(::File)?.takeIf { it.isFile }?.let { return SupercutSource.LocalFile(it) }
        task.exportedUri?.takeIf { it.isNotBlank() }?.let { return SupercutSource.ExportedUri(it) }
        return streamPlayback(task.id)?.let { SupercutSource.CachedStream(it) }
    }

    /**
     * Interleaves [hits] across videos, loads per-word timestamps at most once per video, resolves each
     * moment's playback source and clip window, and drops unplayable/deleted/zero-length items.
     */
    fun buildMoments(
        hits: List<LineSearch.Hit>,
        tasksById: Map<Long, DownloadTask>,
        loadWords: (Long) -> List<SubtitleWord>,
        streamPlayback: (Long) -> DownloadManager.StreamPlayback?,
    ): List<SupercutMoment> {
        if (hits.isEmpty()) return emptyList()
        val sourceCache = HashMap<Long, SupercutSource?>()
        val playableHits = hits.filter { hit ->
            sourceCache.getOrPut(hit.id) { resolveSource(tasksById[hit.id], streamPlayback) } != null
        }
        if (playableHits.isEmpty()) return emptyList()

        val ordered = SupercutTiming.interleaveHits(playableHits)
        val wordsCache = HashMap<Long, List<SubtitleWord>>()
        val moments = ArrayList<SupercutMoment>(ordered.size)

        for (hit in ordered) {
            val source = sourceCache[hit.id] ?: continue
            val words = wordsCache.getOrPut(hit.id) { loadWords(hit.id) }
            val window = SupercutTiming.resolveClipWindow(hit, words)
            if (window.endMs <= window.startMs) continue
            moments += SupercutMoment(
                taskId = hit.id,
                title = hit.title,
                phrase = SupercutTiming.matchedPhrase(hit),
                lineText = hit.text,
                startMs = window.startMs,
                endMs = window.endMs,
                wordTimed = window.wordTimed,
                source = source,
            )
        }
        return moments
    }

    /**
     * Builds the single [ExoPlayer] used for the reel, with decoder fallback enabled and media
     * [AudioAttributes] handling audio focus and becoming-noisy events.
     */
    @OptIn(UnstableApi::class)
    fun buildExoPlayer(context: Context): ExoPlayer {
        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()
        return ExoPlayer.Builder(
            context,
            DefaultRenderersFactory(context).setEnableDecoderFallback(true),
        )
            .setAudioAttributes(audioAttributes, /* handleAudioFocus = */ true)
            .setHandleAudioBecomingNoisy(true)
            .build()
    }

    /**
     * Wraps each [SupercutMoment] in a [ClippingMediaSource], using `DefaultMediaSourceFactory(cached.factory)`
     * for cached streams and `DefaultMediaSourceFactory(context)` for local files and content URIs.
     */
    @OptIn(UnstableApi::class)
    fun buildClippedMediaSources(
        context: Context,
        moments: List<SupercutMoment>,
    ): List<MediaSource> {
        val defaultFactory = DefaultMediaSourceFactory(context)
        return moments.map { moment ->
            val baseSource = when (val src = moment.source) {
                is SupercutSource.LocalFile -> {
                    val item = MediaItem.Builder()
                        .setMediaId(moment.taskId.toString())
                        .setUri(src.file.toUri())
                        .build()
                    defaultFactory.createMediaSource(item)
                }
                is SupercutSource.ExportedUri -> {
                    val item = MediaItem.Builder()
                        .setMediaId(moment.taskId.toString())
                        .setUri(src.uriString.toUri())
                        .build()
                    defaultFactory.createMediaSource(item)
                }
                is SupercutSource.CachedStream -> {
                    val item = MediaItem.Builder()
                        .setMediaId(moment.taskId.toString())
                        .setUri(src.playback.uri)
                        .apply { StreamMime.forMedia3(src.playback.mimeType)?.let { setMimeType(it) } }
                        .build()
                    DefaultMediaSourceFactory(src.playback.factory).createMediaSource(item)
                }
            }
            ClippingMediaSource(
                baseSource,
                moment.startMs * 1_000L,
                moment.endMs * 1_000L,
            )
        }
    }
}
