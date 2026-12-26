package com.chaya.app.platform

import com.chaya.app.detection.MediaNamer
import com.chaya.app.download.DownloadManager
import com.chaya.app.download.LookupSource
import com.chaya.app.model.DetectedMedia
import com.chaya.app.model.DetectionSource
import com.chaya.app.subtitles.SubtitlePipeline
import java.util.Locale

/**
 * Saves [found] at [choice]'s quality. A plain file, or a picture and sound to join, goes to the engine's downloader; a
 * streaming manifest goes through the stream downloader, as one found in a page does.
 */
fun DownloadManager.save(found: LinkState.Found, choice: PlatformChoice, subtitlePipeline: SubtitlePipeline?) {
    val pipeline = if (choice.isAudioOnly) null else subtitlePipeline
    if (choice.file.isDirectFile) {
        startDownload(
            choice.toDownloadRequest(
                found.media,
                pageUrl = found.match.url,
                usedSignIn = found.usedSignIn,
                subtitlePipeline = pipeline,
            )
        )
    } else {
        startDownload(
            media = streamMediaFor(found, choice),
            subtitles = if (choice.isAudioOnly) null else found.media.subtitlesToSave(choice.file.url, choice.file.headers),
            chapters = found.media.chapters,
            subtitlePipeline = pipeline,
            lookup = LookupSource(
                url = found.match.url,
                usedSignIn = found.usedSignIn,
                choice = choice.label,
                picture = choice.file.identity(),
                sound = choice.audioToMerge?.identity(),
            ),
            requestHeaders = choice.file.headers,
        )
    }
}

/** Saves the items at [indices] (from 0) of [post], each as its own file. */
fun DownloadManager.save(post: LinkState.FoundPost, indices: List<Int>) = indices.forEach { index ->
    startDownload(
        post.items[index].toDownloadRequest(
            post.media, number = index + 1, count = post.items.size, pageUrl = post.match.url, usedSignIn = post.usedSignIn,
        )
    )
}

/**
 * A streaming quality (an HLS or DASH manifest) in the form the stream downloader takes for a stream found in
 * a page, named after the video and the quality.
 */
internal fun streamMediaFor(found: LinkState.Found, choice: PlatformChoice): DetectedMedia = DetectedMedia(
    url = choice.file.url,
    pageUrl = found.match.url,
    mimeType = if (isDash(choice.file)) "application/dash+xml" else "application/x-mpegURL",
    source = DetectionSource.MANIFEST,
    suggestedName = MediaNamer.fileBaseName(found.media.title, choice.quality),
    title = found.media.title,
    thumbnailUrl = found.media.thumbnailUrl,
    qualityHeight = choice.quality,
)

/** The engine names a DASH stream in its protocol; an address can say `.mpd` too, but need not. */
private fun isDash(format: PlatformFormat): Boolean {
    val protocol = format.protocol?.lowercase(Locale.ROOT).orEmpty()
    return "dash" in protocol || ("m3u" !in protocol && ".mpd" in format.url.lowercase(Locale.ROOT))
}
