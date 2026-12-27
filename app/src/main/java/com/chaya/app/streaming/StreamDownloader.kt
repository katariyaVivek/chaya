package com.chaya.app.streaming

import android.content.Context
import androidx.core.net.toUri
import com.chaya.app.diagnostics.ChayaEvent
import com.chaya.app.diagnostics.DiagnosticLog
import androidx.media3.common.StreamKey
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.cache.CacheDataSink
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.database.DatabaseProvider
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.exoplayer.offline.DefaultDownloadIndex
import androidx.media3.exoplayer.offline.DefaultDownloaderFactory
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DownloadManager
import androidx.media3.exoplayer.offline.DownloadRequest
import androidx.media3.exoplayer.offline.DownloaderFactory
import androidx.media3.exoplayer.scheduler.Requirements
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Handles HLS/DASH stream downloads using Media3's [DownloadManager].
 *
 * Media3 content IDs are derived from the Room task id (`chaya_task_<taskId>`)
 * rather than a process-local counter, so a fresh instance resolves the
 * persisted download index by computing the same ID after process death.
 * Earlier the IDs came from an in-memory counter plus two lookup maps that
 * died with the process: after a restart, pause/delete silently no-oped and
 * resume re-added the download from scratch under a brand-new ID, orphaning
 * the cached segments of the original.
 *
 * Pause = [DownloadManager.setStopReason] (state STOPPED, cache kept),
 * resume = setStopReason back to [Download.STOP_REASON_NONE], delete =
 * [DownloadManager.removeDownload].
 */
@androidx.annotation.OptIn(UnstableApi::class)
class StreamDownloader(
    context: Context,
    private val listener: Listener,
    /** Told what the server answered for the first requests of each stream (see [ReportingDataSource]). */
    private val onFetch: (String) -> Unit = {},
    /** The cookies the browser would send to an address; asked at every request and redirect. */
    private val cookiesFor: (url: String) -> String? = ::browserCookies,
    /** Subdirectory under [Context.getCacheDir] where Media3 caches segments. */
    cacheDirName: String = DEFAULT_CACHE_DIR_NAME,
    /** Namespace for Media3's [DefaultDownloadIndex] table; empty string is Media3's default table. */
    indexName: String = "",
    /**
     * Media3's database (exoplayer_internal.db), which holds the cache index and the download index. Every downloader in
     * the process must share one, as [com.chaya.app.download.DownloadManager] does: each provider is its own SQLite
     * connection to the same file.
     */
    private val databaseProvider: DatabaseProvider = StandaloneDatabaseProvider(context),
    /**
     * Whether Media3's [DownloadManager] resumes queued downloads immediately on construction. Pass `false` on
     * restart so persisted entries can be reconciled via [reconcileAndResume] before Media3 resumes anything.
     */
    resumeImmediately: Boolean = true,
) {
    enum class ReconcileAction { KEEP, PAUSE, REMOVE }
    interface Listener {
        fun onStreamProgress(taskId: Long, downloadedBytes: Long, totalBytes: Long?)
        fun onStreamCompleted(taskId: Long)
        /** [cause] is what Media3 reported, when it reported one; it decides how the failure is explained. */
        fun onStreamFailed(taskId: Long, reason: Int, cause: Exception?, run: Long)
        fun onStreamPaused(taskId: Long, run: Long)
        /** Media3 paused this stream because the network requirement is not met. */
        fun onStreamWaitingForNetwork(taskId: Long) {}
        /** Media3's network requirement is met again and this stream is resuming. */
        fun onStreamResumedFromNetwork(taskId: Long) {}
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val cacheDir = File(context.cacheDir, cacheDirName).also { it.mkdirs() }
    private val cache = SimpleCache(cacheDir, NoOpCacheEvictor(), databaseProvider)

    /** Shared OkHttpClient across all per-stream and playback data source factories. */
    private val httpClient = BrowserCookieHttpDataSource.Factory.newClient(
        connectTimeoutMs = 30_000L,
        readTimeoutMs = 60_000L,
    )

    /** Non-credential headers (User-Agent, Referer, Origin) keyed by Room task id. */
    private val headersByTaskId = ConcurrentHashMap<Long, Map<String, String>>()

    /** Builds a per-request [CacheDataSource.Factory] so concurrent streams never share mutable headers or reporting counters. */
    private val downloaderFactory = DownloaderFactory { request ->
        val taskId = taskIdFor(request.id)
        val headers = taskId?.let(headersByTaskId::get).orEmpty()
        val requestCacheFactory = cacheDataSourceFactoryFor(
            headersFor = { headers },
            reportRequests = true,
        )
        DefaultDownloaderFactory(requestCacheFactory, Runnable::run).createDownloader(request)
    }

    val downloadManager: DownloadManager = DownloadManager(
        context,
        DefaultDownloadIndex(databaseProvider, indexName),
        downloaderFactory,
    ).apply {
        maxParallelDownloads = 3
        requirements = Requirements(Requirements.NETWORK)
        // Used directly instead of through a DownloadService, Media3's manager starts out paused, so every
        // download would sit in the queue at 0% for ever. Pausing is per download (stop reasons, below),
        // so nothing pauses the manager as a whole once any startup reconciliation has finished.
        if (resumeImmediately) {
            resumeDownloads()
        }

        addListener(object : DownloadManager.Listener {
            override fun onRequirementsStateChanged(
                downloadManager: DownloadManager,
                requirements: Requirements,
                notMetRequirements: Int
            ) {
                val networkUnmet = (notMetRequirements and Requirements.NETWORK) != 0
                for (download in downloadManager.currentDownloads) {
                    if (download.stopReason != Download.STOP_REASON_NONE) continue
                    if (download.state != Download.STATE_QUEUED && download.state != Download.STATE_DOWNLOADING) continue
                    val taskId = taskIdFor(download.request.id) ?: continue
                    if (networkUnmet) {
                        listener.onStreamWaitingForNetwork(taskId)
                    } else {
                        listener.onStreamResumedFromNetwork(taskId)
                    }
                }
            }

            override fun onDownloadChanged(
                downloadManager: DownloadManager,
                download: Download,
                finalException: Exception?
            ) {
                val taskId = taskIdFor(download.request.id)
                when (download.state) {
                    Download.STATE_COMPLETED -> {
                        if (taskId != null) {
                            headersByTaskId.remove(taskId)
                            listener.onStreamCompleted(taskId)
                        }
                    }
                    Download.STATE_FAILED -> {
                        val scrubbedUri = ChayaEvent.scrubbed(download.request.uri.toString()) ?: download.request.uri.toString()
                        DiagnosticLog.w(TAG, "Stream download failed (reason ${download.failureReason}): $scrubbedUri", finalException)
                        val run = decodeRun(download.request.data) ?: 0L
                        taskId?.let { listener.onStreamFailed(it, download.failureReason, finalException, run) }
                    }
                    Download.STATE_STOPPED -> {
                        val run = decodeRun(download.request.data) ?: 0L
                        taskId?.let { listener.onStreamPaused(it, run) }
                    }
                    Download.STATE_QUEUED -> {
                        taskId?.let {
                            val networkUnmet = (downloadManager.notMetRequirements and Requirements.NETWORK) != 0
                            if (networkUnmet && download.stopReason == Download.STOP_REASON_NONE) {
                                listener.onStreamWaitingForNetwork(it)
                            } else {
                                val total = download.contentLength.takeIf { len -> len > 0 }
                                listener.onStreamProgress(it, download.bytesDownloaded, total)
                            }
                        }
                    }
                    Download.STATE_DOWNLOADING -> {
                        taskId?.let {
                            val total = download.contentLength.takeIf { len -> len > 0 }
                            listener.onStreamProgress(it, download.bytesDownloaded, total)
                        }
                    }
                    // Removal is asked for by Chaya (delete), which has already let the task go; a restart is
                    // Media3's own, and the download reports again as it goes on.
                    Download.STATE_REMOVING, Download.STATE_RESTARTING -> Unit
                }
            }
        })
    }

    init {
        // Smooth progress reporting — onDownloadChanged alone is too coarse.
        scope.launch {
            while (isActive) {
                delay(500)
                tickProgress()
            }
        }
    }

    /**
     * Reconciles persisted Media3 [DownloadIndex] entries against Room without resuming Media3's manager yet.
     * Iterates `downloadIndex.getDownloads()` directly because `currentDownloads` omits completed and failed entries.
     */
    fun reconcile(actionFor: (taskId: Long, media3State: Int) -> ReconcileAction) {
        downloadManager.downloadIndex.getDownloads().use { cursor ->
            while (cursor.moveToNext()) {
                // One entry Media3 can't read must not leave the ones after it unreconciled, free to start again.
                val download = try {
                    cursor.download
                } catch (e: RuntimeException) {
                    DiagnosticLog.w(TAG, "Skipped a stream entry Media3 couldn't read", e)
                    continue
                }
                val contentId = download.request.id
                val taskId = taskIdFor(contentId) ?: continue
                when (actionFor(taskId, download.state)) {
                    ReconcileAction.REMOVE -> {
                        headersByTaskId.remove(taskId)
                        downloadManager.removeDownload(contentId)
                    }
                    ReconcileAction.PAUSE -> downloadManager.setStopReason(contentId, STOP_REASON_PAUSED)
                    ReconcileAction.KEEP -> Unit
                }
            }
        }
    }

    /** Resumes Media3's manager after startup reconciliation and task list publication have completed. */
    fun resumeDownloads() {
        downloadManager.resumeDownloads()
    }

    /**
     * Reconciles persisted Media3 [DownloadIndex] entries against Room before resuming Media3's manager.
     * Iterates `downloadIndex.getDownloads()` directly because `currentDownloads` omits completed and failed entries.
     */
    fun reconcileAndResume(actionFor: (taskId: Long, media3State: Int) -> ReconcileAction) {
        reconcile(actionFor)
        resumeDownloads()
    }

    /** Registers or updates non-credential headers (User-Agent, Referer, Origin) for [taskId]. */
    fun setTaskHeaders(taskId: Long, userAgent: String?, referer: String? = null) {
        headersByTaskId[taskId] = StreamHeaders.of(userAgent, referer)
    }

    fun startStreamDownload(
        taskId: Long,
        url: String,
        mimeType: String?,
        userAgent: String?,
        referer: String? = null,
        streamKeys: List<StreamKey>? = null,
        run: Long = 0L,
    ) {
        if (completedDownload(taskId) != null) {
            headersByTaskId.remove(taskId)
            listener.onStreamCompleted(taskId)
            return
        }
        setTaskHeaders(taskId, userAgent, referer)
        val contentId = contentIdFor(taskId)
        val effectiveKeys = if (streamKeys.isNullOrEmpty()) {
            existingStreamKeys(contentId)
        } else {
            streamKeys
        }
        val builder = DownloadRequest.Builder(contentId, url.toUri())
            .setData(encodeRun(run))
        StreamMime.forMedia3(mimeType)?.let { builder.setMimeType(it) }
        if (effectiveKeys.isNotEmpty()) builder.setStreamKeys(effectiveKeys)
        // Always merge through addDownload(request, STOP_REASON_NONE) so Media3 updates request.data with the
        // current run token (and any refreshed URL) and clears STOP_REASON_PAUSED while preserving contentId
        // and cached segments in SimpleCache.
        downloadManager.addDownload(builder.build(), Download.STOP_REASON_NONE)
    }

    fun pauseStream(taskId: Long) {
        val contentId = contentIdFor(taskId)
        // setStopReason targets a single content id (verified against the
        // media3-exoplayer 1.5.1 API) and is queued in FIFO order after
        // addDownload() — unknown ids are safe no-ops in Media3, so pausing
        // immediately after start works even before currentDownloads updates.
        downloadManager.setStopReason(contentId, STOP_REASON_PAUSED)
    }

    fun resumeStream(
        taskId: Long,
        url: String,
        mimeType: String?,
        userAgent: String?,
        referer: String? = null,
        run: Long = 0L,
    ) {
        startStreamDownload(taskId, url, mimeType, userAgent, referer, run = run)
    }

    /** Cancel but keep cached segments so a later resume is cheap. */
    fun stopStream(taskId: Long) = pauseStream(taskId)

    /** Isolated cache-aware data source factory for in-app playback of finished streams. */
    fun playbackDataSourceFactory(
        userAgent: String?,
        referer: String?,
    ): DataSource.Factory {
        val headers = StreamHeaders.of(userAgent, referer)
        return cacheDataSourceFactoryFor(
            headersFor = { headers },
            reportRequests = false,
        )
    }

    /**
     * The finished download of a task, or null when it is not finished. Read from the index:
     * [DownloadManager.getCurrentDownloads] leaves completed downloads out.
     */
    fun completedDownload(taskId: Long): Download? =
        downloadManager.downloadIndex.getDownload(contentIdFor(taskId))?.takeIf { it.state == Download.STATE_COMPLETED }

    /**
     * Reads the cache and nothing else: a piece missing from it fails the read instead of being fetched, so a
     * stream is only ever saved as a file from what was downloaded.
     */
    fun cacheOnlyDataSourceFactory(): DataSource.Factory =
        CacheDataSource.Factory()
            .setCache(cache)
            .setCacheWriteDataSinkFactory(null)

    fun deleteStream(taskId: Long) {
        headersByTaskId.remove(taskId)
        // Safe for any taskId: removing an id absent from Media3's index is a
        // no-op on the index, so HTTP task ids pass through harmlessly.
        downloadManager.removeDownload(contentIdFor(taskId))
    }

    fun cancelAll() {
        headersByTaskId.clear()
        downloadManager.removeAllDownloads()
    }

    fun release() {
        scope.cancel()
        downloadManager.release()
        cache.release()
    }

    // ------------------------------------------------------------------ //

    /** Stable Media3 content id for a task id — computable after process death. */
    private fun contentIdFor(taskId: Long): String = "$CONTENT_ID_PREFIX$taskId"

    /** Inverse of [contentIdFor]; null for ids Chaya did not create. */
    internal fun taskIdFor(contentId: String): Long? =
        contentId.removePrefix(CONTENT_ID_PREFIX)
            .takeIf { it != contentId }
            ?.toLongOrNull()

    private fun existingStreamKeys(contentId: String): List<StreamKey> {
        val fromCurrent = downloadManager.currentDownloads
            .firstOrNull { it.request.id == contentId }
            ?.request?.streamKeys
        if (!fromCurrent.isNullOrEmpty()) return fromCurrent
        return downloadManager.downloadIndex.getDownload(contentId)?.request?.streamKeys.orEmpty()
    }

    private fun cacheDataSourceFactoryFor(
        headersFor: (url: String) -> Map<String, String>,
        reportRequests: Boolean,
    ): CacheDataSource.Factory {
        val httpFactory = BrowserCookieHttpDataSource.Factory(
            client = httpClient,
            headersFor = headersFor,
            cookiesFor = cookiesFor,
        )
        val upstreamFactory = if (reportRequests) {
            val remaining = AtomicInteger(REPORTED_REQUESTS)
            DataSource.Factory {
                val source = httpFactory.createDataSource()
                if (remaining.getAndDecrement() > 0) ReportingDataSource(source, onFetch) else source
            }
        } else {
            httpFactory
        }
        // The sink factory needs the cache itself: handed over bare, every data source created from this
        // factory threw a NullPointerException, so no stream download or playback could ever start.
        return CacheDataSource.Factory()
            .setCache(cache)
            .setUpstreamDataSourceFactory(upstreamFactory)
            .setCacheWriteDataSinkFactory(CacheDataSink.Factory().setCache(cache).setFragmentSize(2 * 1024 * 1024))
    }

    private fun tickProgress() {
        for (d in downloadManager.currentDownloads) {
            if (d.state != Download.STATE_DOWNLOADING) continue
            val taskId = taskIdFor(d.request.id) ?: continue
            // A stream's size is unknown until it is all fetched; the share of pieces done gives an estimate.
            val total = StreamProgress.totalBytes(d.contentLength, d.bytesDownloaded, d.percentDownloaded)
            listener.onStreamProgress(taskId, d.bytesDownloaded, total)
        }
    }

    companion object {
        const val DEFAULT_CACHE_DIR_NAME = "media3-cache"
        const val ENGINE_CACHE_DIR_NAME = "media3-cache-engine"
        const val ENGINE_INDEX_NAME = "engine"

        private const val REPORTED_REQUESTS = 6

        /** True when a previous process left Media3's cache or download database on disk and no live cache holds it. */
        fun hasPersistedState(
            context: Context,
            cacheDirName: String = DEFAULT_CACHE_DIR_NAME,
            checkDatabase: Boolean = cacheDirName == DEFAULT_CACHE_DIR_NAME,
        ): Boolean {
            val cacheDir = File(context.cacheDir, cacheDirName)
            if (SimpleCache.isCacheFolderLocked(cacheDir)) return false
            val hasCache = cacheDir.isDirectory && !cacheDir.list().isNullOrEmpty()
            val hasDb = checkDatabase && context.getDatabasePath(StandaloneDatabaseProvider.DATABASE_NAME).exists()
            return hasCache || hasDb
        }

        /** Judges the path only, so signed manifests such as `master.m3u8?token=…` still route as streams. */
        fun isStreamingUrl(url: String): Boolean {
            val path = url.substringBefore('#').substringBefore('?').lowercase()
            return path.endsWith(".m3u8") || path.endsWith(".mpd")
        }

        /** Case-insensitive: servers send both `application/x-mpegurl` and `application/x-mpegURL`. */
        fun isStreamingMime(mimeType: String?): Boolean {
            if (mimeType == null) return false
            val lower = mimeType.lowercase()
            return lower.contains("mpegurl") || lower.contains("dash+xml")
        }

        /** Encodes a DownloadManager run token into [DownloadRequest.data]. */
        internal fun encodeRun(run: Long): ByteArray =
            ByteBuffer.allocate(java.lang.Long.BYTES).putLong(run).array()

        /** Decodes a DownloadManager run token from [DownloadRequest.data], or null if absent/legacy. */
        internal fun decodeRun(data: ByteArray?): Long? =
            if (data != null && data.size == java.lang.Long.BYTES) {
                ByteBuffer.wrap(data).long
            } else {
                null
            }

        /** Any non-zero value marks a download STOPPED without touching sibling downloads. */
        private const val STOP_REASON_PAUSED = 1

        private const val CONTENT_ID_PREFIX = "chaya_task_"

        private const val TAG = "StreamDownloader"
    }
}
