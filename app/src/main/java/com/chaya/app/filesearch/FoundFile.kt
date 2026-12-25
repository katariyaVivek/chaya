package com.chaya.app.filesearch

import com.chaya.app.download.DownloadNotification.formatFileSize
import com.chaya.app.download.DownloadRequest
import com.chaya.app.ui.player.clockOf
import org.json.JSONException
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Where files are looked for (`chaya_engine/search.py`), in the order they are asked. [id] is the engine's name. */
enum class FileSource(
    val id: String,
    val label: String,
    /** What it holds; it is not asked for any other kind. */
    val kinds: Set<SearchKind> = SearchKind.entries.toSet(),
) {
    /** The person's own sites ([MySites]); asked only when there are any. */
    MINE("mine", "Your sites"),
    ODCRAWLER("odcrawler", "ODCrawler"),
    ARCHIVE("archive", "Internet Archive"),
    EYEDEX("eyedex", "Eyedex"),
    SITES("sites", "YouTube", setOf(SearchKind.VIDEO, SearchKind.AUDIO)),
    DAILYMOTION("dailymotion", "Dailymotion", setOf(SearchKind.VIDEO)),
    PEERTUBE("peertube", "PeerTube", setOf(SearchKind.VIDEO)),
    AUDIUS("audius", "Audius", setOf(SearchKind.AUDIO)),
    NASA("nasa", "NASA", setOf(SearchKind.PICTURE, SearchKind.VIDEO, SearchKind.AUDIO)),
    FDROID("fdroid", "F-Droid", setOf(SearchKind.ARCHIVE)),
    ARXIV("arxiv", "arXiv", setOf(SearchKind.DOCUMENT)),
    TORRENTS("torrents", "Torrents"),
}

/** What a result is, and so what tapping it does. */
enum class FoundAs {
    /** A file to download as it is. */
    FILE,

    /** A video's or song's page, looked up as a pasted link is. */
    VIDEO_PAGE,

    /** A page to read, of one of the person's sites. */
    PAGE,

    /** A magnet link, which the person's torrent app opens; Chaya downloads no torrents. */
    TORRENT,
}

/** What a file is. [id] is the engine's name for it. */
enum class SearchKind(val id: String, val label: String) {
    VIDEO("video", "Videos"),
    AUDIO("audio", "Audio"),
    PICTURE("picture", "Pictures"),
    DOCUMENT("document", "Documents"),
    ARCHIVE("archive", "ZIPs and apps"),
}

/** One thing found on the internet: a file or, by [foundAs], a page or a torrent. */
data class FoundFile(
    val name: String,
    val url: String,
    val source: FileSource,
    /** Null for a file of no kind Chaya filters by. */
    val kind: SearchKind?,
    /** How close its name is to what was typed, 0 to 100. */
    val score: Int,
    val foundAs: FoundAs = FoundAs.FILE,
    val host: String = "",
    val mimeType: String? = null,
    val sizeBytes: Long? = null,
    val durationSeconds: Double? = null,
    /** The Archive item the file is in, or the video's channel. */
    val title: String? = null,
    /** The page listing the file: its folder, or its Archive item. */
    val folder: String? = null,
    /** A picture of it to show in the list, over https. */
    val thumbnailUrl: String? = null,
    /** When it was published or last changed, in seconds since 1970; to the month at least. */
    val dateSeconds: Long? = null,
    /** How many people are sharing a torrent whole. */
    val seeds: Int? = null,
) {
    /** What is said under the name: "851.5 MB · example.org · ODCrawler". */
    val detail: String
        get() = listOfNotNull(
            sizeBytes?.takeIf { it > 0 }?.let(::formatFileSize),
            durationSeconds?.takeIf { it > 0 }?.let { clockOf((it * 1000).toLong()) },
            seeds?.let { if (it == 1) "1 seed" else "$it seeds" },
            dateSeconds?.let(::dateLabel),
            title?.takeIf { it.isNotBlank() && it != name },
            host.takeIf { it.isNotEmpty() && source in SHOWS_HOST },
            if (host.endsWith("soundcloud.com")) "SoundCloud" else source.label,
        ).joinToString(" · ")

    /**
     * The download of a file; a link is looked up first instead. It brings its own headers, as the engine's search did
     * when it checked the file: they are what keeps the browser's cookies from a stranger's server, when it is resumed
     * too ([com.chaya.app.download.DownloadTask.hasOwnRequest]).
     */
    fun toDownload(): DownloadRequest = DownloadRequest(
        url = url,
        headers = mapOf("User-Agent" to "Mozilla/5.0"),
        pageUrl = folder,
        fileName = name,
        mimeType = mimeType,
        title = name.substringBeforeLast('.').ifBlank { name },
        thumbnailUrl = thumbnailUrl,
        expectedBytes = sizeBytes,
    )

    /** Which torrent a magnet link is of, however else two sources write it; null for anything else. */
    internal val torrent: String?
        get() = if (foundAs == FoundAs.TORRENT) INFOHASH.find(url)?.groupValues?.get(1)?.lowercase() else null

    companion object {
        private val INFOHASH = Regex("[?&]xt=urn:btih:(\\w+)", RegexOption.IGNORE_CASE)

        /** Where the server a result is on says more than the source's name does. */
        private val SHOWS_HOST = setOf(FileSource.MINE, FileSource.ODCRAWLER, FileSource.EYEDEX)

        /**
         * What the engine answered for [source].
         * @throws FileSearchException when it says why there is no answer, or its answer cannot be read.
         */
        fun parse(source: FileSource, json: String): List<FoundFile> {
            try {
                val answer = JSONObject(json)
                answer.optJSONObject("error")?.let { throw FileSearchException(SearchProblem.of(it.optString("kind"))) }
                val results = answer.getJSONArray("results")
                return (0 until results.length()).mapNotNull { read(source, results.getJSONObject(it)) }
            } catch (e: JSONException) {
                throw FileSearchException(SearchProblem.UNAVAILABLE, e)
            }
        }

        private fun read(source: FileSource, json: JSONObject): FoundFile? {
            fun text(name: String) = if (json.isNull(name)) null else json.optString(name).takeIf { it.isNotBlank() }
            val url = text("url") ?: return null
            val foundAs = when {
                // Torrents, and the person's search plugins
                url.startsWith("magnet:?") -> FoundAs.TORRENT.takeIf { source == FileSource.TORRENTS || source == FileSource.MINE }
                source == FileSource.TORRENTS -> null
                !url.startsWith("https://") && !url.startsWith("http://") -> null
                json.optBoolean("page") -> FoundAs.PAGE
                json.optBoolean("link") -> FoundAs.VIDEO_PAGE
                else -> FoundAs.FILE
            } ?: return null
            return FoundFile(
                name = text("name") ?: return null,
                url = url,
                source = source,
                kind = SearchKind.entries.firstOrNull { it.id == text("kind") },
                score = json.optInt("score"),
                foundAs = foundAs,
                host = text("host").orEmpty(),
                mimeType = text("mime"),
                sizeBytes = json.optLong("size").takeIf { it > 0 },
                durationSeconds = json.optDouble("duration").takeIf { !it.isNaN() && it > 0 },
                title = text("title"),
                folder = text("folder"),
                thumbnailUrl = text("thumbnail")?.takeIf { it.startsWith("https://") },
                dateSeconds = json.optLong("date").takeIf { it > 0 },
                seeds = if (json.isNull("seeds")) null else json.optInt("seeds"),
            )
        }
    }
}

/** "24 Dec", or "Dec 2024" for what is older than ten months: a site may tell only how many months or years ago it was. */
internal fun dateLabel(
    seconds: Long,
    now: Instant = Instant.now(),
    zone: ZoneId = ZoneId.systemDefault(),
    locale: Locale = Locale.getDefault(),
): String {
    val day = Instant.ofEpochSecond(seconds).atZone(zone)
    val recent = day.isAfter(now.atZone(zone).minusMonths(10))
    return day.format(DateTimeFormatter.ofPattern(if (recent) "d MMM" else "MMM yyyy", locale))
}

/** Why a source has no answer, said after its name. */
enum class SearchProblem(val words: String, val wordsOfMany: String = words) {
    NETWORK("could not be reached"),
    RATE_LIMITED("is busy, try again in a few minutes", "are busy, try again in a few minutes"),
    UNAVAILABLE("is not answering searches now", "are not answering searches now");

    companion object {
        fun of(kind: String): SearchProblem = when (kind) {
            "network" -> NETWORK
            "rate_limited" -> RATE_LIMITED
            else -> UNAVAILABLE
        }
    }
}

class FileSearchException(val problem: SearchProblem, cause: Throwable? = null) : Exception(problem.name, cause)
