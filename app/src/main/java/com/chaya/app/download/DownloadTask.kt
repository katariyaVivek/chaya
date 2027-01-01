package com.chaya.app.download

import com.chaya.app.streaming.StreamDownloader
import com.chaya.app.subtitles.SubtitlePipeline
import com.chaya.app.torrent.TorrentLink

data class DownloadTask(
    val id: Long,
    val url: String,
    val pageUrl: String?,
    val fileName: String,
    val mimeType: String?,
    val filePath: String? = null,
    /** MediaStore URI of the copy exported to public storage (API 29+). */
    val exportedUri: String? = null,
    /** Classified failure shown on the downloads screen; persisted as the encoded form. */
    val error: DownloadError? = null,
    val downloadedBytes: Long = 0,
    val totalBytes: Long? = null,
    val state: DownloadState = DownloadState.QUEUED,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    /** Display title (no quality or extension); null for downloads made before v4. */
    val title: String? = null,
    val thumbnailUrl: String? = null,
    val qualityHeight: Int? = null,
    /** Headers the engine says [url] needs; empty for downloads started from the browser. */
    val requestHeaders: Map<String, String> = emptyMap(),
    /** A separate sound file joined to the picture at [url] when both have arrived; null for ordinary downloads. */
    val audioUrl: String? = null,
    val audioRequestHeaders: Map<String, String> = emptyMap(),
    /** Shared by the files saved from one post, so the library shows them as one tile; null otherwise. */
    val groupKey: String? = null,
    /** What it is doing besides fetching a file (finding an account's posts, joining, saving as MP4); not stored. */
    val step: DownloadStep? = null,
    /** What became of saving a stream as a file, when there is something to say (re-encoded, or why not); not stored. */
    val saveNote: String? = null,
    /** Smoothed live transfer rate in bytes per second while downloading; not stored. */
    val bytesPerSecond: Long = 0L,
    /** The link this was looked up from, kept so an expired address can be looked up again; null for a file saved from a page. */
    val lookup: LookupSource? = null,
    /** Post-download subtitle plan chosen at paste time, persisted in Room (v9+); null when none was requested. */
    val subtitlePipeline: SubtitlePipeline? = null,
    /** Quality cap for a deferred video whose address has not been looked up yet (v11+); cleared once resolved. */
    val deferredQuality: QualityCap? = null,
) {
    /** A video queued from a playlist or channel whose media address is looked up only when its turn comes. */
    val isDeferred: Boolean get() = deferredQuality != null

    val progressFraction: Float
        get() = if (totalBytes != null && totalBytes > 0) {
            downloadedBytes.toFloat() / totalBytes
        } else 0f

    /** A ZIP archive of many files (everything an account has posted), not one file. */
    val isArchive: Boolean get() = url.startsWith(ARCHIVE_SCHEME)

    /** A torrent, or one file of it once it is whole: fetched from the people who share it, not from a site. */
    val isTorrent: Boolean get() = TorrentLink.isOne(url)

    /** An HLS or DASH stream, downloaded into Media3's cache rather than to a file. */
    val isStream: Boolean
        get() = !isTorrent && (StreamDownloader.isStreamingUrl(url) || StreamDownloader.isStreamingMime(mimeType))

    /** A finished stream that still lives only in the cache: it plays in the app and can be saved as an MP4 file. */
    val canSaveAsFile: Boolean
        get() = state == DownloadState.COMPLETED && isStream && filePath == null && exportedUri == null

    /** Started from what the engine found (a link or a file search), so it never uses this browser's session. */
    val hasOwnRequest: Boolean get() = lookup != null || requestHeaders.isNotEmpty()

    /**
     * A failed download offers "Try again" when the error says it could help, and also after a denied address when it was
     * looked up from a link or is an archive: a fresh lookup or relist gives new addresses. A plain file saved from a page
     * has nothing to look up, so a denial there is final.
     */
    val canTryAgain: Boolean
        get() {
            val failure = error ?: return true
            return failure.retryable || (failure.isDenied && (lookup != null || isArchive))
        }
}
