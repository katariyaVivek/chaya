package com.chaya.app.download

import java.io.File

/**
 * The single-file transfer seam [DownloadManager] drives for HTTP downloads.
 *
 * [HttpDownloader] is a concrete OkHttp implementation with real network
 * semantics; depending on this minimal interface instead of the class lets
 * DownloadManager tests drive the full state machine (start, pause, resume,
 * complete, fail) deterministically without sockets, while production keeps
 * the real implementation through the default constructor parameter.
 */
interface MediaDownloader {
    /**
     * Start downloading [url] into [saveFile], resuming from [fromBytes]
     * when a partial file already exists. Default values live here (not in
     * overrides) so every implementation inherits them.
     */
    fun start(
        taskId: Long,
        url: String,
        saveFile: File,
        userAgent: String?,
        cookies: String?,
        referer: String? = null,
        fromBytes: Long = 0,
        onMeta: ((suggestedName: String?) -> Unit)? = null,
        onProgress: (downloadedBytes: Long, totalBytes: Long?) -> Unit,
        onComplete: (Result<File>) -> Unit
    )

    /**
     * Stop the transfer for [taskId] silently without blocking the caller: no onComplete afterwards,
     * and the partial file is kept for a later resume.
     */
    fun cancel(taskId: Long)

    /**
     * Cancels any active transfer for [taskId] and waits until all of its I/O workers have closed their
     * file handles and exited, or until a bounded wait expires. Must be called off the main thread.
     */
    fun awaitIdle(taskId: Long) {}

    /**
     * Waits, as [awaitIdle] does, for transfers of [taskId] that were already cancelled, and leaves alone one started
     * since. A pause's wait may only get its turn after the person has pressed resume; cancelling there would leave the
     * resumed download waiting for ever.
     */
    fun awaitStopped(taskId: Long) = awaitIdle(taskId)

    /**
     * Whether the bytes already in [saveFile] are the same as the ones [url] serves at the same place: asks for
     * one range the file already holds (its last [SPOT_CHECK_BYTES], or all it has when fewer) and compares them
     * byte for byte. The answer must be exactly that range (and [expectedTotal] long when it is known). False on any difference, on any answer but 206 for exactly that range, and on failure; the
     * default (a downloader that cannot check) says they are not, so the file starts over.
     */
    fun holdsSameBytes(
        url: String,
        saveFile: File,
        userAgent: String?,
        cookies: String?,
        referer: String?,
        expectedTotal: Long? = null,
    ): Boolean = false

    companion object {
        /** How much of a partial file is compared with a fresh address before it is carried on. */
        const val SPOT_CHECK_BYTES = 64 * 1024
    }
}
