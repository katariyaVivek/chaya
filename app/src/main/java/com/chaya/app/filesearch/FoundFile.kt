package com.chaya.app.filesearch

import com.chaya.app.download.DownloadNotification.formatFileSize
import com.chaya.app.download.DownloadRequest
import com.chaya.app.ui.player.clockOf
import org.json.JSONException
import org.json.JSONObject

/** Where files are looked for (`chaya_engine/search.py`), in the order they are asked. [id] is the engine's name. */
enum class FileSource(val id: String, val label: String) {
    ODCRAWLER("odcrawler", "ODCrawler"),
    ARCHIVE("archive", "Internet Archive"),
    EYEDEX("eyedex", "Eyedex"),
    SITES("sites", "YouTube"),
}

/** What a file is. [id] is the engine's name for it. */
enum class SearchKind(val id: String, val label: String) {
    VIDEO("video", "Videos"),
    AUDIO("audio", "Audio"),
    PICTURE("picture", "Pictures"),
    DOCUMENT("document", "Documents"),
    ARCHIVE("archive", "ZIPs and apps"),
}

/** One file found on the internet, or ([isLink]) a video's page, to look up as a pasted link is. */
data class FoundFile(
    val name: String,
    val url: String,
    val source: FileSource,
    /** Null for a file of no kind Chaya filters by. */
    val kind: SearchKind?,
    /** How close its name is to what was typed, 0 to 100. */
    val score: Int,
    val isLink: Boolean = false,
    val host: String = "",
    val mimeType: String? = null,
    val sizeBytes: Long? = null,
    val durationSeconds: Double? = null,
    /** The Archive item the file is in, or the video's channel. */
    val title: String? = null,
    /** The page listing the file: its folder, or its Archive item. */
    val folder: String? = null,
) {
    /** What is said under the name: "851.5 MB · example.org · ODCrawler". */
    val detail: String
        get() = listOfNotNull(
            sizeBytes?.takeIf { it > 0 }?.let(::formatFileSize),
            durationSeconds?.takeIf { it > 0 }?.let { clockOf((it * 1000).toLong()) },
            title?.takeIf { it.isNotBlank() && it != name },
            host.takeIf { it.isNotEmpty() && source != FileSource.ARCHIVE && !isLink },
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
        expectedBytes = sizeBytes,
    )

    companion object {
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
            val url = text("url")?.takeIf { it.startsWith("https://") || it.startsWith("http://") } ?: return null
            return FoundFile(
                name = text("name") ?: return null,
                url = url,
                source = source,
                kind = SearchKind.entries.firstOrNull { it.id == text("kind") },
                score = json.optInt("score"),
                isLink = json.optBoolean("link"),
                host = text("host").orEmpty(),
                mimeType = text("mime"),
                sizeBytes = json.optLong("size").takeIf { it > 0 },
                durationSeconds = json.optDouble("duration").takeIf { !it.isNaN() && it > 0 },
                title = text("title"),
                folder = text("folder"),
            )
        }
    }
}

/** Why a source has no answer, said after its name. */
enum class SearchProblem(val words: String) {
    NETWORK("could not be reached"),
    RATE_LIMITED("is busy, try again in a few minutes"),
    UNAVAILABLE("is not answering searches now");

    companion object {
        fun of(kind: String): SearchProblem = when (kind) {
            "network" -> NETWORK
            "rate_limited" -> RATE_LIMITED
            else -> UNAVAILABLE
        }
    }
}

class FileSearchException(val problem: SearchProblem, cause: Throwable? = null) : Exception(problem.name, cause)
