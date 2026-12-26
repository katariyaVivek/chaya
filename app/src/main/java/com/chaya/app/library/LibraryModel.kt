package com.chaya.app.library

import com.chaya.app.download.DownloadNotification.formatFileSize
import com.chaya.app.download.DownloadState
import com.chaya.app.download.DownloadTask
import com.chaya.app.downloads.displayTitle
import com.chaya.app.downloads.sourceHost
import com.chaya.app.find.FindQuery
import com.chaya.app.find.FindText
import com.chaya.app.find.Kept

/** What a download is, for the library's kind filter and its tiles. */
enum class FileKind(val label: String) {
    VIDEO("Videos"),
    PICTURE("Pictures"),
    AUDIO("Audio"),
    ZIP("ZIPs"),
}

/** Where a download came from, for the library's site filter. */
enum class SourceSite(val label: String) {
    YOUTUBE("YouTube"),
    INSTAGRAM("Instagram"),
    TIKTOK("TikTok"),
    X("X"),
    PINTEREST("Pinterest"),
    OTHER("Other"),
}

private val pictureExtensions = setOf("jpg", "jpeg", "png", "webp", "gif", "heic", "heif", "avif", "bmp")
private val videoExtensions = setOf("mp4", "m4v", "webm", "mkv", "mov", "3gp", "ts")
private val audioExtensions = setOf("mp3", "m4a", "aac", "opus", "ogg", "oga", "wav", "flac")

/** The kind of a file named [name] with type [mimeType]; null for anything else (a document, say). */
fun kindOf(mimeType: String?, name: String): FileKind? {
    val mime = mimeType.orEmpty().lowercase()
    val extension = name.substringAfterLast('.', "").lowercase()
    return when {
        mime == "application/zip" || extension == "zip" -> FileKind.ZIP
        mime.startsWith("image/") -> FileKind.PICTURE
        mime.startsWith("audio/") -> FileKind.AUDIO
        mime.startsWith("video/") -> FileKind.VIDEO
        extension in pictureExtensions -> FileKind.PICTURE
        extension in videoExtensions -> FileKind.VIDEO
        extension in audioExtensions -> FileKind.AUDIO
        else -> null
    }
}

fun kindOf(task: DownloadTask): FileKind? = when {
    task.isArchive -> FileKind.ZIP
    // A stream has no file name of its own worth reading; what it holds is a video unless it says sound.
    task.isStream && task.mimeType?.startsWith("audio/") != true -> FileKind.VIDEO
    else -> kindOf(task.mimeType, task.fileName)
}

/**
 * Whether a saved thing plays in Chaya's own player: a video, file or stream, and anything only Media3's cache holds
 * (no other app can read that). Pictures, sound files and ZIPs are not played in the video player.
 */
fun playsInChaya(task: DownloadTask): Boolean =
    kindOf(task) == FileKind.VIDEO || (task.filePath == null && task.exportedUri == null)

/** Where a saved item or completed download opens when tapped. */
sealed interface SavedOpenTarget {
    /** Opens in Chaya's built-in video player. */
    data class Player(val taskId: Long) : SavedOpenTarget

    /** Opens in Chaya's built-in picture viewer; [post] opens all completed siblings in the post. */
    data class Pictures(val taskId: Long, val post: Boolean) : SavedOpenTarget

    /** Opens in Chaya's built-in ZIP contents viewer. */
    data class Zip(val taskId: Long) : SavedOpenTarget

    /** Opens in another app on the phone (audio, documents, or anything without a built-in viewer). */
    data class External(val task: DownloadTask) : SavedOpenTarget
}

/** Resolves where a completed [task] opens: in-app player, picture viewer, ZIP viewer, or an external app. */
fun openTargetOf(task: DownloadTask): SavedOpenTarget = when {
    kindOf(task) == FileKind.PICTURE -> SavedOpenTarget.Pictures(task.id, post = task.groupKey != null)
    kindOf(task) == FileKind.ZIP && task.filePath != null -> SavedOpenTarget.Zip(task.id)
    playsInChaya(task) -> SavedOpenTarget.Player(task.id)
    else -> SavedOpenTarget.External(task)
}

/** Resolves where a [LibraryItem] tile opens: posts open in the picture viewer; singles follow [openTargetOf]. */
fun openTargetOf(item: LibraryItem): SavedOpenTarget = when (item) {
    is LibraryItem.Post -> SavedOpenTarget.Pictures(item.cover.id, post = true)
    is LibraryItem.Single -> when {
        kindOf(item.task) == FileKind.PICTURE -> SavedOpenTarget.Pictures(item.task.id, post = false)
        else -> openTargetOf(item.task)
    }
}

/** Whether [task] opens in one of Chaya's built-in viewers rather than an external app. */
fun opensInChaya(task: DownloadTask): Boolean = openTargetOf(task) !is SavedOpenTarget.External

/** Resolved pages and starting index for [PictureViewer] when opened for a download or post. */
data class PictureViewerPages(val tasks: List<DownloadTask>, val startIndex: Int)

/**
 * Resolves the list of tasks and starting page for [PictureViewer] given [taskId] and [post] mode.
 * Returns null if [taskId] is no longer present in [tasks].
 */
fun resolvePictureViewerPages(
    tasks: List<DownloadTask>,
    taskId: Long,
    post: Boolean,
): PictureViewerPages? {
    val target = tasks.firstOrNull { it.id == taskId } ?: return null
    val groupKey = target.groupKey
    val shown = if (post && groupKey != null) {
        tasks.filter { it.state == DownloadState.COMPLETED && it.groupKey == groupKey }
            .sortedBy { it.id }
            .ifEmpty { listOf(target) }
    } else {
        libraryItems(tasks)
            .filterIsInstance<LibraryItem.Single>()
            .map { it.task }
            .filter { kindOf(it) == FileKind.PICTURE }
            .takeIf { list -> list.any { it.id == taskId } }
            ?: listOf(target)
    }
    val start = shown.indexOfFirst { it.id == taskId }.coerceAtLeast(0)
    return PictureViewerPages(shown, start)
}

/** pinterest.com and its country sites: pinterest.co.uk, de.pinterest.com... */
private val PINTEREST_HOST = Regex("""(?:[a-z0-9-]+\.)*pinterest\.(?:com|[a-z]{2}|co\.[a-z]{2}|com\.[a-z]{2})""")

/** The site a download came from, by the page's address (or the file's, without one). */
fun siteOf(task: DownloadTask): SourceSite {
    val host = sourceHost(task)?.lowercase() ?: return SourceSite.OTHER
    fun on(domain: String) = host == domain || host.endsWith(".$domain")
    return when {
        on("youtube.com") || on("youtu.be") || on("googlevideo.com") -> SourceSite.YOUTUBE
        on("instagram.com") || on("cdninstagram.com") -> SourceSite.INSTAGRAM
        on("tiktok.com") -> SourceSite.TIKTOK
        on("x.com") || on("twitter.com") || on("twimg.com") -> SourceSite.X
        on("pin.it") || on("pinimg.com") || PINTEREST_HOST.matches(host) -> SourceSite.PINTEREST
        else -> SourceSite.OTHER
    }
}

/** What the library is narrowed to: a kind, a site, and words in the title or the file's name. Each is optional. */
data class LibraryFilter(
    val kind: FileKind? = null,
    val site: SourceSite? = null,
    val query: String = "",
) {
    val isEmpty: Boolean get() = kind == null && site == null && query.isBlank()

    /** Of [tasks], those of the kind and site that hold every word; when none does, the nearest to the words. */
    fun keep(tasks: List<DownloadTask>): Kept<DownloadTask> =
        FindQuery(query).keep(tasks.filter(::isOfKindAndSite)) { FindText(listOf(displayTitle(it), it.fileName)) }

    private fun isOfKindAndSite(task: DownloadTask): Boolean =
        (kind == null || kindOf(task) == kind) && (site == null || siteOf(task) == site)
}

/** One tile of the library: a finished download, or the files of one post together. */
sealed interface LibraryItem {
    /** Stable across updates, for the grid and for selection. */
    val key: String

    /** The downloads the tile stands for, in the post's order. */
    val tasks: List<DownloadTask>

    val title: String

    /** When the newest of them finished. */
    val finishedAt: Long get() = tasks.maxOf { it.updatedAt }

    /** What the tile shows first. */
    val cover: DownloadTask get() = tasks.first()

    data class Single(val task: DownloadTask) : LibraryItem {
        override val key get() = "task:${task.id}"
        override val tasks get() = listOf(task)
        override val title get() = displayTitle(task)
    }

    data class Post(val groupKey: String, override val tasks: List<DownloadTask>) : LibraryItem {
        override val key get() = "post:$groupKey"
        override val title get() = postTitle(tasks.first())
    }
}

private val placeInPost = Regex("""\s*\(\d+ of \d+\)$""")

/** "Sunset (2 of 5)" is from the post "Sunset". */
fun postTitle(task: DownloadTask): String = displayTitle(task).replace(placeInPost, "").ifBlank { displayTitle(task) }

/**
 * The finished downloads [filter] keeps, newest first, a post's files together on one tile (in the order they
 * were saved). A post with only one file left after filtering is an ordinary tile.
 */
fun libraryItems(tasks: List<DownloadTask>, filter: LibraryFilter = LibraryFilter()): List<LibraryItem> {
    val kept = filter.keep(tasks).items.filter { it.state == DownloadState.COMPLETED }
    val posts = kept.filter { it.groupKey != null }.groupBy { it.groupKey!! }
    val items = mutableListOf<LibraryItem>()
    kept.forEach { task ->
        val key = task.groupKey
        val siblings = key?.let { posts[it] }
        when {
            siblings == null || siblings.size < 2 -> items += LibraryItem.Single(task)
            siblings.first() === task -> items += LibraryItem.Post(key, siblings.sortedBy { it.id })
        }
    }
    return items.sortedByDescending { it.finishedAt }
}

/** How many downloads are still running, waiting or paused: the grid only shows what is done. */
fun unfinishedCount(tasks: List<DownloadTask>): Int =
    tasks.count { it.state.isUnfinished }

/**
 * The line under a Library card (Stage): where it came from, then its size, or for a post how many files it holds.
 * A site the filter doesn't name is called by its own name ("example.com"), not "Other", which read as what the file
 * is rather than where it came from.
 */
fun cardDetails(item: LibraryItem): String {
    val rest = when (item) {
        is LibraryItem.Post -> "${item.tasks.size} files"
        is LibraryItem.Single -> (item.task.totalBytes?.takeIf { it > 0 } ?: item.task.downloadedBytes)
            .takeIf { it > 0 }
            ?.let(::formatFileSize)
    }
    return listOfNotNull(sourceName(item.cover), rest).joinToString(" · ")
}

/** Where [task] came from by name: "YouTube", or the site's own address where Chaya has no name for it. */
fun sourceName(task: DownloadTask): String? =
    if (task.isTorrent) "Torrent" else siteOf(task).let { site -> if (site == SourceSite.OTHER) sourceHost(task) else site.label }

/** The kinds and sites worth offering to narrow the Library by, in their own order. */
data class NarrowChoices(val kinds: List<FileKind>, val sites: List<SourceSite>) {
    val isEmpty: Boolean get() = kinds.isEmpty() && sites.isEmpty()
}

/**
 * What the Library of [tasks] can be narrowed by: the kinds it holds when it holds more than one, the sites likewise,
 * and always the [kind] and [site] chosen now, so a choice can be let go after its last download is deleted.
 */
fun narrowChoices(tasks: List<DownloadTask>, kind: FileKind?, site: SourceSite?): NarrowChoices {
    val kinds = tasks.mapNotNullTo(mutableSetOf()) { kindOf(it) }.apply { kind?.let(::add) }
    val sites = tasks.mapTo(mutableSetOf()) { siteOf(it) }.apply { site?.let(::add) }
    return NarrowChoices(
        kinds = if (kinds.size > 1 || kind != null) kinds.sorted() else emptyList(),
        sites = if (sites.size > 1 || site != null) sites.sorted() else emptyList(),
    )
}
