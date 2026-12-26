package com.chaya.app.platform

import com.chaya.app.download.DownloadRequest
import com.chaya.app.download.LookupSource
import com.chaya.app.download.TrackIdentity
import com.chaya.app.subtitles.SubtitlePipeline
import com.chaya.app.subtitles.SubtitleSource
import com.chaya.app.subtitles.SubtitleStore
import com.chaya.app.subtitles.Subtitles
import java.util.Locale

/**
 * What the download manager needs to save this choice. A streaming manifest (HLS, DASH) is not a request:
 * those go through the stream downloader instead.
 */
fun PlatformChoice.toDownloadRequest(
    media: PlatformMedia,
    pageUrl: String? = null,
    usedSignIn: Boolean = false,
    subtitlePipeline: SubtitlePipeline? = null,
): DownloadRequest {
    require(file.isDirectFile) { "A streaming manifest is not a plain file" }
    val title = media.title.trim().ifEmpty { "Video" }
    val extension = savedExtension()
    // "Title (720p).mp4", "Title (audio).m4a"; a video with no picture size is just "Title.mp4".
    val tag = when {
        isAudioOnly -> "audio"
        quality == null -> null
        else -> label
    }
    return DownloadRequest(
        url = file.url,
        headers = file.headers,
        audioUrl = audioToMerge?.url,
        audioHeaders = audioToMerge?.headers.orEmpty(),
        pageUrl = pageUrl ?: media.pageUrl,
        fileName = if (tag == null) "$title.$extension" else "$title ($tag).$extension",
        mimeType = mimeTypeFor(extension, isAudioOnly),
        title = title,
        thumbnailUrl = media.thumbnailUrl,
        qualityHeight = quality,
        expectedBytes = sizeBytes,
        subtitles = if (isAudioOnly) null else media.subtitlesToSave(file.url, file.headers),
        // A talk or an album saved as sound alone still plays in Chaya, chapter by chapter
        chapters = media.chapters,
        lookup = (pageUrl ?: media.pageUrl)?.let {
            LookupSource(it, usedSignIn, label, file.identity(), audioToMerge?.identity())
        },
        subtitlePipeline = if (isAudioOnly) null else subtitlePipeline,
    )
}

/**
 * The site's subtitles to keep with a video saved from this lookup, in the language spoken (`Subtitles.pick`), fetched
 * with the headers of the video's file at [fileUrl]: a cookie among them only to the same site.
 */
fun PlatformMedia.subtitlesToSave(fileUrl: String, headers: Map<String, String>): SubtitleSource? =
    Subtitles.toSave(subtitles, language, headers)?.let { it.copy(headers = SubtitleStore.headersFor(it.url, fileUrl, it.headers)) }

/** Joined tracks become MP4 or WebM according to their codec; a ready-made file keeps the container it came in. */
internal fun PlatformChoice.savedExtension(): String =
    savedAs?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
        ?: if (isAudioOnly) "m4a" else "mp4"

internal fun mimeTypeFor(extension: String, audioOnly: Boolean): String = when (extension) {
    "m4a" -> "audio/mp4"
    "mp3" -> "audio/mpeg"
    "ogg", "opus" -> "audio/ogg"
    "flac" -> "audio/flac"
    "wav" -> "audio/wav"
    "aac" -> "audio/aac"
    "mkv" -> "video/x-matroska"
    "avi" -> "video/x-msvideo"
    "3gp" -> "video/3gpp"
    "webm" -> if (audioOnly) "audio/webm" else "video/webm"
    "mov" -> "video/quicktime"
    else -> if (audioOnly) "audio/mp4" else "video/mp4"
}

/**
 * What the download manager needs to save item [number] (from 1) of a post with [count] items: the file as the
 * site serves it, named "Title (2 of 5).jpg", or just "Title.jpg" when the post has one item.
 */
fun PostItem.toDownloadRequest(
    media: PlatformMedia,
    number: Int,
    count: Int,
    pageUrl: String? = null,
    usedSignIn: Boolean = false,
): DownloadRequest {
    val title = media.title.trim().ifEmpty { "Post" }
    val named = if (count > 1) "$title ($number of $count)" else title
    val extension = ext.lowercase().takeIf { it.isNotEmpty() } ?: when (kind) {
        ItemKind.PICTURE -> "jpg"
        ItemKind.VIDEO -> "mp4"
        ItemKind.SOUND -> "mp3"
    }
    val page = pageUrl ?: media.pageUrl
    return DownloadRequest(
        url = url,
        headers = headers,
        pageUrl = pageUrl ?: media.pageUrl,
        fileName = "$named.$extension",
        mimeType = mimeType,
        title = named,
        // A picture is its own poster; a video or a sound has none of its own, so the post's is used.
        thumbnailUrl = if (kind == ItemKind.PICTURE) url else media.thumbnailUrl,
        // The post's address and title: its files share it, so the library shows them as one tile.
        groupKey = if (count > 1) groupKeyOf(page, title) else null,
        lookup = page?.let {
            LookupSource(it, usedSignIn, LinkRelookup.itemChoice(number - 1), TrackIdentity(version = TrackIdentity.versionOf(url)))
        },
    )
}

/** What the files of one post share: its address and its title. */
fun groupKeyOf(pageUrl: String?, title: String): String = "${pageUrl.orEmpty()}\n$title"
