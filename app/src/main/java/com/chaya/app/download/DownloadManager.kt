package com.chaya.app.download

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.StatFs
import android.os.SystemClock
import android.webkit.CookieManager
import android.webkit.MimeTypeMap
import android.webkit.WebSettings
import androidx.annotation.VisibleForTesting
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import androidx.media3.common.StreamKey
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.DatabaseProvider
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.offline.Download
import com.chaya.app.database.DownloadDao
import com.chaya.app.database.DownloadEntity
import com.chaya.app.diagnostics.ChayaEvent
import com.chaya.app.diagnostics.EventLog
import com.chaya.app.model.DetectedMedia
import com.chaya.app.parts.PartFetchException
import com.chaya.app.parts.TorrentPartProvider
import com.chaya.app.streaming.Media3StreamExporter
import com.chaya.app.streaming.StreamDownloader
import com.chaya.app.streaming.StreamExporter
import com.chaya.app.subtitles.Chapter
import com.chaya.app.subtitles.SubtitlePipeline
import com.chaya.app.subtitles.SubtitleSource
import com.chaya.app.subtitles.SubtitleStore
import com.chaya.app.torrent.TorrentDownloader
import com.chaya.app.torrent.TorrentException
import com.chaya.app.torrent.TorrentFiles
import com.chaya.app.torrent.TorrentLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.OutputStream
import kotlin.coroutines.coroutineContext
import java.io.File
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.roundToLong

/**
 * Coordinates all downloads: creates tasks, delegates HTTP transfers to the
 * injected [MediaDownloader] (production: [HttpDownloader]) and streams to
 * [StreamDownloader], persists state through [DownloadDao], and exposes
 * state for UI observation.
 *
 * Task IDs are generated here (seeded from the DB) and used as explicit
 * primary keys, so in-memory tasks, DB rows and downloader callbacks always
 * agree on identity.
 */
class DownloadManager(
    private val context: Context,
    private val dao: DownloadDao,
    private val downloader: MediaDownloader = HttpDownloader(piecesAtOnce = HttpDownloader.PIECES_AT_ONCE),
    /** Null in unit tests that construct the manager directly. */
    private val eventLog: EventLog? = null,
    // Injected for tests: reports usable bytes at a path. Production reads
    // the filesystem; tests return a fixed number. No StatFs mocking needed.
    // Robolectric shadows StatFs with zeroes, so the default must mean
    // "unknown, allow" rather than "no space" — otherwise every
    // pre-existing test would fail fast under unit tests.
    private val freeBytes: (File) -> Long = { path ->
        runCatching { StatFs(path.absolutePath).availableBytes }
            .getOrDefault(Long.MAX_VALUE)
            .takeIf { it > 0 } ?: Long.MAX_VALUE
    },
    /** Joins a picture file and a sound file into one MP4; replaced in tests, where no real media exists. */
    private val merger: MediaMerger = Mp4Merger(),
    /** Lists what goes into a ZIP archive (an account's posts); null where archives are not offered. */
    private val archiveLister: ArchiveLister? = null,
    /** How long an archive waits before asking again for a file that failed on the way, one wait per attempt. */
    private val archiveRetryDelaysMillis: List<Long> = ARCHIVE_RETRY_DELAYS_MILLIS,
    /** Saves finished streams as MP4 files; null builds the Media3 one when first needed. Replaced in tests. */
    private val streamExporter: StreamExporter? = null,
    /** Where a site's subtitles are kept with its videos; null in tests that have none to keep. */
    private val subtitles: SubtitleStore? = null,
    /** Looks a download's link up again when its address has expired; null where that is not offered. */
    private val relookup: Relookup? = null,
    /** Process-scoped connectivity monitor for auto-resume; null in tests that do not exercise network recovery. */
    private val networkMonitor: NetworkMonitor? = null,
    /** Fetches torrents; null where Chaya can't. */
    private val torrents: TorrentDownloader? = null,
    /** Supplies the native torrent library on demand; null when bundled or in unit tests using the Linux library. */
    private val torrentPart: TorrentPartProvider? = null,
    /** Monotonic clock in milliseconds for transfer speed sampling; replaced in tests. */
    private val nowMillis: () -> Long = SystemClock::elapsedRealtime,
    /** Copies finished files to public storage (MediaStore); replaced in tests. */
    private val galleryExporter: GalleryExporter = MediaStoreGalleryExporter(context),
    /** Resolves a deferred video's watch address when its turn in the queue comes; null where playlists are not offered. */
    private val deferredResolver: DeferredResolver? = null,
    /** How many deferred videos may resolve/download at once so playlists do not flood the network or engine. */
    private val maxConcurrentDeferred: Int = MAX_CONCURRENT_DEFERRED,
) {
    /** Parent of all fire-and-forget persistence and transfer work; [drainBackgroundWork] cancels and joins it. */
    @Volatile
    private var backgroundJob = SupervisorJob()
    @Volatile
    private var scope = CoroutineScope(backgroundJob + Dispatchers.IO)
    private val saveDir = File(context.filesDir, "downloads").also { it.mkdirs() }

    /** Completed once [restore] has seeded state and reconciled Media3 — actions during startup queue until then. */
    private val ready = CompletableDeferred<Unit>()
    @Volatile
    private var startupSettled = false
    private val startupActionsLock = Any()
    private val pendingStartupActions = ArrayDeque<() -> Unit>()
    private val idCounter = AtomicLong(0)

    /**
     * Lets tests finish in-flight Room writes before closing their in-memory
     * database. Otherwise a write still mid-transaction fails after its test
     * ends and surfaces as an uncaught exception in whichever test runs next.
     * Work that would never finish on its own (a fake transfer left suspended)
     * is cancelled after a short settle period.
     */
    @VisibleForTesting
    internal suspend fun drainBackgroundWork(settleMillis: Long = 500) {
        val job = backgroundJob
        withTimeoutOrNull(settleMillis) {
            while (true) {
                val active = job.children.filter { it.isActive && it != networkJob && it != stallWatch }.toList()
                if (active.isEmpty()) break
                active.joinAll()
            }
        }
        job.cancel()
        job.join()
        networkJob = null
        deferredLookups.clear()
        deferredSlots.clear()
        torrentPartWaits.clear()
        // Replace with a fresh SupervisorJob only after every child of the drained job has finished, so nothing
        // in flight during drain can spawn a surviving child while mid-test callers can still reuse the manager.
        val next = SupervisorJob()
        backgroundJob = next
        scope = CoroutineScope(next + Dispatchers.IO)
        releaseStreamDownloaders()
    }

    private val _downloads = MutableStateFlow<List<DownloadTask>>(emptyList())
    val downloads: StateFlow<List<DownloadTask>> = _downloads.asStateFlow()

    private val _restored = MutableStateFlow(false)

    /**
     * Whether [downloads] holds what was stored, not yet the empty list it starts as. A screen opened on a download
     * by id (one brought back after Android closed the app) waits for it before it decides that download is gone.
     */
    val restored: StateFlow<Boolean> = _restored.asStateFlow()

    private data class SpeedSample(
        val bytes: Long,
        val timeMillis: Long,
        val smoothedBytesPerSecond: Long,
    )

    private val speedSamples = ConcurrentHashMap<Long, SpeedSample>()

    /** Drops a speed to zero once no bytes have come for a while; runs only while some download has a speed. */
    @Volatile
    private var stallWatch: Job? = null
    private val stallLock = Any()

    @Volatile
    private var streamDownloader: StreamDownloader? = null
    @Volatile
    private var engineStreamDownloader: StreamDownloader? = null
    private val streamDownloaderLock = Any()

    /** Guards [reservedPaths] and atomic filename checks; never acquires [lockOf] or suspends. */
    private val fileNameLock = Any()

    /**
     * How many hold each name. A download deleted as it starts is held twice, by its start and by its deletion, and
     * the start giving its own back must not free the name while the deletion still has files to remove.
     */
    private val reservedPaths = HashMap<String, Int>()

    /** Called after one hold on a name is given back; tests wait for a start's here. */
    @VisibleForTesting
    internal var afterNameRelease: (String) -> Unit = {}

    @VisibleForTesting
    internal val hasStreamDownloader: Boolean get() = streamDownloader != null || engineStreamDownloader != null

    @VisibleForTesting
    internal fun streamDownloaderForTest(): StreamDownloader? = streamDownloader

    private var networkJob: Job? = null

    /** In-flight site-subtitle fetches keyed by download id, so post-download pipelines can wait for them. */
    private val subtitleFetches = ConcurrentHashMap<Long, Job>()

    /** In-flight chapter writes keyed by download id, so deletion cancels and awaits them. */
    private val chapterWrites = ConcurrentHashMap<Long, Job>()

    /** Called before a fetched site subtitle is written; tests inject delete races here. */
    @VisibleForTesting
    internal var beforeSubtitleWrite: (Long) -> Unit = {}

    /** Called before chapters are written; tests inject delete races here. */
    @VisibleForTesting
    internal var beforeChapterWrite: (Long) -> Unit = {}

    /** In-flight post-commit gallery exports keyed by download id, so deletion cancels and cleans them up. */
    private val galleryExports = ConcurrentHashMap<Long, Job>()

    /** Task ids currently holding a deferred lookup/transfer slot (bounded by [maxConcurrentDeferred]). */
    private val deferredSlots = ConcurrentHashMap.newKeySet<Long>()

    /** In-flight deferred lookup jobs keyed by download id, so pause/cancel/delete stop them promptly. */
    private val deferredLookups = ConcurrentHashMap<Long, Job>()

    /** Serializes slot selection when pumping the deferred queue. */
    private val deferredPumpMutex = Mutex()

    /** Called after a deferred lookup returns and before its resolved transfer commits; tests inject pause/cancel/delete races here. */
    @VisibleForTesting
    internal var beforeDeferredCommit: (Long) -> Unit = {}

    init {
        DownloadNotification.createChannel(context)
    }

    // ------------------------------------------------------------------ //
    // Restore / lifecycle
    // ------------------------------------------------------------------ //

    @VisibleForTesting
    internal var beforeReconcileStreams: suspend () -> Unit = {}

    /**
     * Runs [action] immediately once startup restoration has settled, or queues it in call order to run off the main
     * thread as soon as [restore] finishes. Never blocks the caller and never drops an action pressed during startup.
     */
    private fun runAfterRestore(action: () -> Unit) {
        if (startupSettled) {
            action()
            return
        }
        val runNow = synchronized(startupActionsLock) {
            if (startupSettled) {
                true
            } else {
                pendingStartupActions.addLast(action)
                false
            }
        }
        if (runNow) action()
    }

    private fun flushPendingStartupActions() {
        while (true) {
            val next = synchronized(startupActionsLock) {
                if (pendingStartupActions.isEmpty()) {
                    startupSettled = true
                    return
                }
                pendingStartupActions.removeFirst()
            }
            // One that fails (a stream cache that can't be opened) must not leave every later press queued for good.
            try {
                next()
            } catch (e: Exception) {
                recordStartupFailure("queued action", e)
            }
        }
    }

    private fun recordStartupFailure(what: String, e: Exception) {
        eventLog?.record(
            ChayaEvent.CaughtException(
                tag = "stream-reconcile",
                message = ChayaEvent.scrubbedText("$what: ${e::class.simpleName}: ${e.message}").take(300),
            ),
        )
    }

    /**
     * The stream downloader with its Media3 entries reconciled, still paused; null when it can't be made. One whose
     * reconciliation failed is returned too: it is kept for the session, and left paused every stream would wait at 0%.
     */
    @androidx.annotation.OptIn(UnstableApi::class)
    private suspend fun reconcileStreamDownloader(
        cookieFree: Boolean,
        reconcileAction: (Long, Int) -> StreamDownloader.ReconcileAction,
        headersForKept: (Long) -> RequestHeaders?,
    ): StreamDownloader? = withContext(Dispatchers.IO) {
        val which = if (cookieFree) "engine" else "browser"
        val sd = try {
            obtainStreamDownloader(cookieFree = cookieFree, resumeImmediately = false)
        } catch (e: Exception) {
            recordStartupFailure(which, e)
            return@withContext null
        }
        try {
            sd.reconcile { taskId, media3State ->
                val action = reconcileAction(taskId, media3State)
                if (action == StreamDownloader.ReconcileAction.KEEP && media3State != Download.STATE_COMPLETED) {
                    headersForKept(taskId)?.let { headers ->
                        sd.setTaskHeaders(taskId, headers.userAgent, headers.referer)
                    }
                }
                action
            }
        } catch (e: Exception) {
            recordStartupFailure(which, e)
        }
        sd
    }

    /**
     * Loads persisted downloads. Rows stuck in DOWNLOADING/QUEUED (app was
     * killed mid-download) are moved to PAUSED — partial files are kept, so
     * the user can resume them. Sweeps orphaned `*.saving` files and reconciles
     * Media3's persisted [DownloadIndex] before publishing restored tasks and
     * resuming Media3 downloads.
     */
    @androidx.annotation.OptIn(UnstableApi::class)
    suspend fun restore() {
        if (ready.isCompleted) return
        val itemsAtStart = withContext(Dispatchers.IO) {
            sweepOrphanedSavingFiles()
            saveDir.listFiles().orEmpty()
                .filter { it.isDirectory && it.name.endsWith(ITEMS_SUFFIX) }
                .mapTo(HashSet()) { it.absolutePath }
        }
        val entities = dao.getAllOnce()
        val tasks = entities.map { e ->
            if (e.state.isActive) {
                dao.updateState(e.id, DownloadState.PAUSED)
                e.copy(state = DownloadState.PAUSED).toTask()
            } else {
                e.toTask()
            }
        }
        if (itemsAtStart.isNotEmpty()) {
            withContext(Dispatchers.IO) { sweepOrphanedItemsFolders(itemsAtStart, tasks) }
        }
        val maxId = dao.getMaxId()
        val tasksById = tasks.associateBy { it.id }
        val reconcileAction: (Long, Int) -> StreamDownloader.ReconcileAction = { taskId, media3State ->
            val task = tasksById[taskId]
            when {
                task == null || (task.state == DownloadState.COMPLETED && task.filePath != null) ->
                    StreamDownloader.ReconcileAction.REMOVE
                task.state.canResume &&
                    (media3State == Download.STATE_QUEUED || media3State == Download.STATE_DOWNLOADING) ->
                    StreamDownloader.ReconcileAction.PAUSE
                else -> StreamDownloader.ReconcileAction.KEEP
            }
        }
        val needsBrowserReconcile = tasks.any { it.isStream && !it.usesCookieFreeStreamDownloader() } ||
            withContext(Dispatchers.IO) {
                runCatching {
                    StreamDownloader.hasPersistedState(context, StreamDownloader.DEFAULT_CACHE_DIR_NAME)
                }.getOrDefault(false)
            }
        val needsEngineReconcile = tasks.any { it.isStream && it.usesCookieFreeStreamDownloader() } ||
            withContext(Dispatchers.IO) {
                runCatching {
                    StreamDownloader.hasPersistedState(context, StreamDownloader.ENGINE_CACHE_DIR_NAME)
                }.getOrDefault(false)
            }
        val headersForKept: (Long) -> RequestHeaders? = { taskId ->
            tasksById[taskId]?.let(::streamHeadersFor)
        }
        beforeReconcileStreams()
        val reconciledDownloaders = mutableListOf<StreamDownloader>()
        if (needsBrowserReconcile) {
            reconcileStreamDownloader(
                cookieFree = false,
                reconcileAction = reconcileAction,
                headersForKept = headersForKept,
            )?.let(reconciledDownloaders::add)
        }
        if (needsEngineReconcile) {
            reconcileStreamDownloader(
                cookieFree = true,
                reconcileAction = reconcileAction,
                headersForKept = headersForKept,
            )?.let(reconciledDownloaders::add)
        }
        val alreadyFinished = tasks.filter { it.state == DownloadState.COMPLETED }.map { it.id }.toSet()
        _downloads.value = tasks
        idCounter.set(maxId)
        ready.complete(Unit)
        _restored.value = true
        val hasPending = synchronized(startupActionsLock) {
            if (pendingStartupActions.isEmpty()) {
                startupSettled = true
                false
            } else {
                true
            }
        }
        if (hasPending) {
            withContext(Dispatchers.IO) { flushPendingStartupActions() }
        }
        for (sd in reconciledDownloaders) {
            try {
                sd.resumeDownloads()
            } catch (e: Exception) {
                recordStartupFailure("resume", e)
            }
        }
        scope.launch(Dispatchers.IO) {
            onRecoveringCompleted()
            reattachMissingFiles()
            recoverCompletedTasks(alreadyFinished)
        }

        val waiting = tasks.filter { it.state == DownloadState.WAITING_FOR_NETWORK }
        if (waiting.isNotEmpty()) {
            if (networkMonitor == null || networkMonitor.isCurrentlyOnline()) {
                waiting.forEach { resumeDownloadInternal(it.id, onlyIfWaiting = true, expectedRun = null) }
            } else {
                ensureServiceRunning()
            }
        }
        startNetworkObserver()
    }

    /** Deletes any `*.saving` temp files left behind by an export that died with the previous process. */
    private fun sweepOrphanedSavingFiles() {
        saveDir.listFiles().orEmpty()
            .filter { it.isFile && it.name.endsWith(SAVING_SUFFIX) }
            .forEach { runCatching { it.delete() } }
    }

    /** Deletes any `*.items` folders present at startup that are not claimed by any restored download. */
    private fun sweepOrphanedItemsFolders(candidates: Set<String>, tasks: List<DownloadTask>) {
        val claimed = HashSet<String>()
        tasks.forEach { t ->
            t.filePath?.let { p -> claimed.add(File("$p$ITEMS_SUFFIX").absolutePath) }
            if (t.isTorrent) claimed.add(torrentFolder(t).absolutePath)
        }
        _downloads.value.forEach { t ->
            t.filePath?.let { p -> claimed.add(File("$p$ITEMS_SUFFIX").absolutePath) }
            if (t.isTorrent) claimed.add(torrentFolder(t).absolutePath)
        }
        synchronized(fileNameLock) {
            reservedPaths.keys.forEach { p -> claimed.add(File("$p$ITEMS_SUFFIX").absolutePath) }
        }
        for (path in candidates) {
            if (path !in claimed) {
                runCatching { File(path).deleteRecursively() }
            }
        }
    }

    private fun startNetworkObserver() {
        val monitor = networkMonitor ?: return
        if (networkJob?.isActive == true) return
        networkJob = scope.launch {
            monitor.isOnline.collect { online ->
                if (!online) {
                    pauseOfflineArchiveRetries()
                    stopOfflineTorrents()
                } else {
                    resumeWaitingTasks()
                }
            }
        }
    }

    /**
     * Finished downloads whose file is not where they say, found again. A server that suggested a name
     * (Content-Disposition) used to move the download's record to that name before its file existed, while the
     * bytes went on arriving under the first name: the video was saved, but would not play, share or reach the
     * gallery. Each such download gets back the file left in the folder that no download claims, when that file is
     * the only one of its size and the download the only one missing a file of that size; it is moved to the name
     * the download records and goes to the gallery as any finished download does.
     */
    private suspend fun reattachMissingFiles() {
        val all = _downloads.value
        val missing = all.filter { t ->
            t.state == DownloadState.COMPLETED && t.exportedUri == null && !t.isStream && !t.isArchive &&
                t.filePath?.let { !File(it).isFile } == true && t.downloadedBytes > 0
        }
        if (missing.isEmpty()) return
        val claimed = all.mapNotNull { it.filePath }.toSet()
        val loose = saveDir.listFiles().orEmpty().filter { f ->
            f.isFile && f.absolutePath !in claimed && WORK_SUFFIXES.none { f.name.endsWith(it) }
        }
        val found = LooseFiles.match(
            missing = missing.associate { it.id to it.downloadedBytes },
            loose = loose.associate { it.absolutePath to it.length() },
        )
        for ((id, path) in found) {
            val t = find(id) ?: continue
            val target = File(t.filePath ?: continue)
            if (target.exists() || !File(path).renameTo(target)) continue
            eventLog?.record(ChayaEvent.CaughtException("reattached", "task $id found its file again"))
        }
    }

    /**
     * Finishes post-commit housekeeping for already-completed rows after a restart: deletes any leftover work files
     * (from a process kill between persisting COMPLETED and cleaning up) and launches background gallery export for
     * finished files that have not reached MediaStore yet. Only those [alreadyFinished] when the app started: this runs
     * beside new downloads, and one that finishes meanwhile keeps its work files until its own row is stored.
     */
    private fun recoverCompletedTasks(alreadyFinished: Set<Long>) {
        for (task in _downloads.value) {
            if (task.id !in alreadyFinished || task.state != DownloadState.COMPLETED || task.isOwn) continue
            val path = task.filePath ?: continue
            if (task.isTorrent) tidyTorrent(task) else cleanWorkFiles(path, isArchive = task.isArchive)
            if (task.exportedUri == null && File(path).isFile) {
                launchGalleryExport(task.id)
            }
        }
    }

    /** Called before the tidying of finished downloads that follows [restore]; tests hold it here to run it late. */
    @VisibleForTesting
    internal var onRecoveringCompleted: suspend () -> Unit = {}

    /** Deletes intermediate work files beside a finished file at [path]. */
    private fun cleanWorkFiles(path: String, isArchive: Boolean) {
        (trackFiles(path) + File("$path$JOINING_SUFFIX") + File("$path$ZIPPING_SUFFIX") + File("$path$SAVING_SUFFIX"))
            .forEach { runCatching { it.delete() } }
        (listOf(File(path)) + trackFiles(path)).forEach { PieceLog.deleteRecordAndTemps(it) }
        if (isArchive) {
            runCatching { File("$path$ITEMS_SUFFIX").deleteRecursively() }
        }
    }

    // ------------------------------------------------------------------ //
    // Public API
    // ------------------------------------------------------------------ //

    fun startDownload(media: DetectedMedia) {
        scope.launch {
            val id = nextId()
            if (isStream(media.url, media.mimeType)) {
                startStream(id, media, userAgent(), null)
            } else if (!checkStorageForNewDownload(id, media)) {
                return@launch
            } else {
                val (ua, ck) = sessionHeaders(media.url)
                startHttp(id, media, ua, ck, fromBytes = 0)
            }
        }
    }

    /**
     * A stream the engine found for a link, with the site's [subtitles] and [chapters] for it, kept as the stream
     * saves.
     */
    fun startDownload(
        media: DetectedMedia,
        subtitles: SubtitleSource?,
        chapters: List<Chapter> = emptyList(),
        subtitlePipeline: SubtitlePipeline? = null,
        lookup: LookupSource? = null,
        requestHeaders: Map<String, String> = emptyMap(),
    ) {
        scope.launch {
            val id = nextId()
            startStream(
                id = id,
                media = media,
                ua = null,
                streamKeys = null,
                subtitlePipeline = subtitlePipeline,
                lookup = lookup,
                requestHeaders = requestHeaders,
                beforeStart = {
                    keepSubtitles(id, subtitles)
                    keepChapters(id, chapters)
                },
            )
        }
    }

    /**
     * Fetches a site's [source] subtitles for download [id], beside the download and never in its way: they are
     * fetched now, as their addresses expire, and a failure leaves the video without them.
     */
    private fun keepSubtitles(id: Long, source: SubtitleSource?) {
        val store = subtitles ?: return
        source ?: return
        lateinit var job: Job
        job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            store.save(id, source) {
                beforeSubtitleWrite(id)
                synchronized(lockOf(id)) { find(id) != null }
            }
        }
        subtitleFetches[id] = job
        job.invokeOnCompletion { subtitleFetches.remove(id, job) }
        job.start()
    }

    /** Waits for any site-subtitle fetch started with download [id] to settle before checking local subtitles. */
    suspend fun awaitSubtitles(id: Long) {
        subtitleFetches[id]?.join()
    }

    /** Updates download [id]'s persisted subtitle pipeline state both in memory and in Room. */
    fun updateSubtitlePipeline(id: Long, transform: (SubtitlePipeline) -> SubtitlePipeline) {
        var updated: SubtitlePipeline? = null
        changeNow(id) { task ->
            val current = task.subtitlePipeline ?: return@changeNow task
            val next = transform(current)
            if (next == current) return@changeNow task
            updated = next
            task.copy(subtitlePipeline = next)
        }
        val persisted = updated ?: return
        scope.launch {
            rowWrites.withLock {
                dao.updateSubtitlePipeline(id, persisted.stage.name, persisted.error)
            }
        }
    }

    /** Keeps a video's [chapters] with download [id], for the player; a video with none keeps nothing. */
    private fun keepChapters(id: Long, chapters: List<Chapter>) {
        val store = subtitles ?: return
        if (chapters.isEmpty()) return
        lateinit var job: Job
        job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            beforeChapterWrite(id)
            if (!synchronized(lockOf(id)) { find(id) != null }) return@launch
            store.saveChapters(id, chapters)
        }
        chapterWrites[id] = job
        job.invokeOnCompletion { chapterWrites.remove(id, job) }
        job.start()
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    fun startDownload(media: DetectedMedia, streamKeys: List<StreamKey>) {
        scope.launch {
            val id = nextId()
            startStream(id, media, userAgent(), streamKeys)
        }
    }

    /**
     * Starts a download the engine worked out: one file, or a picture and a sound that are joined into one
     * MP4 once both have arrived. A joined download briefly needs room for the parts and the result, so the
     * space check allows for both.
     */
    fun startDownload(request: DownloadRequest) {
        scope.launch {
            val id = nextId()
            val saveFile = reserveFileName(sanitizeKeepingExtension(request.fileName))
            // One that does not fit takes no file, so it is listed only after its name is given back: a start on seeing
            // it then gets the plain name.
            val failed = try {
                val task = DownloadTask(
                    id = id,
                    url = request.url,
                    pageUrl = request.pageUrl,
                    fileName = saveFile.name,
                    mimeType = request.mimeType,
                    filePath = saveFile.absolutePath,
                    totalBytes = request.expectedBytes,
                    state = DownloadState.DOWNLOADING,
                    title = request.title,
                    thumbnailUrl = request.thumbnailUrl,
                    qualityHeight = request.qualityHeight,
                    requestHeaders = request.headers,
                    audioUrl = request.audioUrl,
                    audioRequestHeaders = request.audioHeaders,
                    groupKey = request.groupKey,
                    lookup = request.lookup,
                    subtitlePipeline = request.subtitlePipeline,
                )

                val copies = if (request.audioUrl != null) 2 else 1
                val needed = (request.expectedBytes ?: 0L) * copies + MIN_FREE_BYTES_TO_START
                if (freeBytes(saveDir) < needed) {
                    task.copy(state = DownloadState.FAILED, error = DownloadError.StorageFull, filePath = null)
                } else {
                    storeThenStart(task) {
                        keepSubtitles(id, request.subtitles)
                        keepChapters(id, request.chapters)
                        transfer(task)
                    }
                    null
                }
            } finally {
                releaseReservedPath(saveFile)
            } ?: return@launch
            dao.insert(DownloadEntity.fromTask(failed))
            append(failed)
        }
    }

    /**
     * Queues a batch of deferred videos (such as a playlist or channel selection). Every video is persisted in Room
     * with its watch address and [QualityCap] before any lookup starts so restarts resume cleanly, and its media
     * address is looked up only when its turn in the bounded queue comes.
     */
    fun enqueueDeferred(requests: List<DeferredDownloadRequest>) {
        if (requests.isEmpty()) return
        scope.launch {
            ready.await()
            val now = System.currentTimeMillis()
            val tasks = requests.mapIndexed { index, req ->
                val id = idCounter.incrementAndGet()
                val title = req.title.trim().ifEmpty { "Video" }
                val ext = if (req.quality.audioOnly) "m4a" else "mp4"
                DownloadTask(
                    id = id,
                    url = req.url,
                    pageUrl = req.url,
                    fileName = sanitizeKeepingExtension("$title.$ext"),
                    mimeType = if (req.quality.audioOnly) "audio/mp4" else "video/mp4",
                    filePath = null,
                    state = DownloadState.QUEUED,
                    createdAt = now + index,
                    updatedAt = now + index,
                    title = title,
                    thumbnailUrl = req.thumbnailUrl,
                    groupKey = null,
                    lookup = LookupSource(url = req.url, usedSignIn = false),
                    subtitlePipeline = if (req.quality.audioOnly) null else req.subtitlePipeline,
                    deferredQuality = req.quality,
                )
            }
            rowWrites.withLock {
                tasks.forEach { dao.insert(DownloadEntity.fromTask(it)) }
            }
            tasks.forEach { append(it) }
            ensureServiceRunning()
            pumpDeferredQueue()
        }
    }

    /** Starts queued deferred videos up to [maxConcurrentDeferred]. */
    private suspend fun pumpDeferredQueue() {
        val toStart = mutableListOf<DeferredStart>()
        deferredPumpMutex.withLock {
            val limit = maxConcurrentDeferred.coerceAtLeast(1)
            while (deferredSlots.size < limit) {
                val candidate = _downloads.value.firstOrNull {
                    it.isDeferred && it.state == DownloadState.QUEUED && it.id !in deferredSlots
                } ?: break
                val claimed = synchronized(lockOf(candidate.id)) {
                    val current = find(candidate.id)
                    val quality = current?.deferredQuality
                    if (current == null || quality == null || current.state != DownloadState.QUEUED) {
                        null
                    } else {
                        deferredSlots.add(current.id)
                        val run = newRun(current.id)
                        apply(
                            current.copy(
                                state = DownloadState.DOWNLOADING,
                                step = DownloadStep.FindingVideo,
                                error = null,
                                updatedAt = System.currentTimeMillis(),
                            )
                        )
                        DeferredStart(current.id, run, current.url, quality, current.subtitlePipeline)
                    }
                }
                if (claimed != null) toStart += claimed
            }
        }
        for (start in toStart) {
            ensureServiceRunning()
            lateinit var job: Job
            job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                try {
                    resolveAndStartDeferred(start)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    if (e is DeferredLookupException && e.unreachable) {
                        dropped(start.id, start.run) { failRun(start.id, start.run, e) }
                    } else {
                        failRun(start.id, start.run, e)
                    }
                }
            }
            deferredLookups[start.id] = job
            job.invokeOnCompletion { deferredLookups.remove(start.id, job) }
            job.start()
        }
    }

    private data class DeferredStart(
        val id: Long,
        val run: Long,
        val url: String,
        val quality: QualityCap,
        val subtitlePipeline: SubtitlePipeline?,
    )

    private suspend fun resolveAndStartDeferred(start: DeferredStart) {
        val resolver = deferredResolver
        if (resolver == null) {
            failRun(start.id, start.run, DeferredLookupException("Can't look up this video right now.", retryable = false))
            return
        }
        // Without a connection every lookup would fail in turn and take the whole queue with it
        if (networkMonitor?.isCurrentlyOnline() == false) return waitForNetwork(start.id, start.run)
        val resolution = resolver.resolve(start.url, start.quality, start.subtitlePipeline)
        beforeDeferredCommit(start.id)
        if (!stillRunning(start.id, start.run)) return

        when (resolution) {
            is DeferredResolution.File -> {
                val req = resolution.request
                val copies = if (req.audioUrl != null) 2 else 1
                val needed = (req.expectedBytes ?: 0L) * copies + MIN_FREE_BYTES_TO_START
                if (freeBytes(saveDir) < needed) {
                    failRun(start.id, start.run, IOException("No space left on device"))
                    return
                }
                val saveFile = reserveFileName(sanitizeKeepingExtension(req.fileName))
                try {
                    val updated = synchronized(lockOf(start.id)) {
                        if (!stillRunning(start.id, start.run)) return@synchronized null
                        val current = find(start.id) ?: return@synchronized null
                        val resolved = current.copy(
                            url = req.url,
                            pageUrl = req.pageUrl ?: current.pageUrl,
                            fileName = saveFile.name,
                            mimeType = req.mimeType,
                            filePath = saveFile.absolutePath,
                            totalBytes = req.expectedBytes,
                            title = req.title.takeIf { it.isNotBlank() } ?: current.title,
                            thumbnailUrl = req.thumbnailUrl ?: current.thumbnailUrl,
                            qualityHeight = req.qualityHeight,
                            requestHeaders = req.headers,
                            audioUrl = req.audioUrl,
                            audioRequestHeaders = req.audioHeaders,
                            groupKey = null,
                            lookup = req.lookup,
                            subtitlePipeline = req.subtitlePipeline,
                            deferredQuality = null,
                            step = null,
                            error = null,
                            updatedAt = System.currentTimeMillis(),
                        )
                        apply(resolved)
                        resolved
                    } ?: return
                    persist(updated.id)
                    synchronized(lockOf(start.id)) {
                        if (!stillRunning(start.id, start.run)) return
                        val live = find(start.id) ?: return
                        keepSubtitles(live.id, req.subtitles)
                        keepChapters(live.id, req.chapters)
                        transfer(live)
                    }
                } finally {
                    releaseReservedPath(saveFile)
                }
            }
            is DeferredResolution.Stream -> {
                val updated = synchronized(lockOf(start.id)) {
                    if (!stillRunning(start.id, start.run)) return@synchronized null
                    val current = find(start.id) ?: return@synchronized null
                    val resolved = current.copy(
                        url = resolution.media.url,
                        pageUrl = resolution.media.pageUrl ?: current.pageUrl,
                        fileName = resolution.media.suggestedName ?: current.fileName,
                        mimeType = resolution.media.mimeType,
                        filePath = null,
                        title = resolution.media.title ?: current.title,
                        thumbnailUrl = resolution.media.thumbnailUrl ?: current.thumbnailUrl,
                        qualityHeight = resolution.media.qualityHeight,
                        requestHeaders = resolution.requestHeaders,
                        groupKey = null,
                        lookup = resolution.lookup,
                        subtitlePipeline = resolution.subtitlePipeline,
                        deferredQuality = null,
                        step = null,
                        error = null,
                        updatedAt = System.currentTimeMillis(),
                    )
                    apply(resolved)
                    resolved
                } ?: return
                persist(updated.id)
                val sd = obtainStreamDownloader(updated.usesCookieFreeStreamDownloader())
                val fallbackUa = userAgent()
                synchronized(lockOf(start.id)) {
                    if (!stillRunning(start.id, start.run)) return
                    val live = find(start.id) ?: return
                    keepSubtitles(live.id, resolution.subtitles)
                    keepChapters(live.id, resolution.chapters)
                    val headers = streamHeadersFor(live, fallbackUserAgent = fallbackUa)
                    sd.startStreamDownload(
                        taskId = live.id,
                        url = live.url,
                        mimeType = live.mimeType,
                        userAgent = headers.userAgent,
                        referer = headers.referer,
                        streamKeys = null,
                        run = start.run,
                    )
                }
            }
        }
    }

    /**
     * Starts a ZIP archive of many files, such as everything an account has posted: its contents are listed,
     * then fetched one by one, then packed. Like a two-file download, it works out what is left from the files
     * it has, so pause, resume and a killed app all carry on where it stopped.
     */
    fun startArchive(request: ArchiveRequest) {
        scope.launch {
            val id = nextId()
            val saveFile = reserveFileName(sanitizeKeepingExtension(request.fileName))
            try {
                val task = DownloadTask(
                    id = id,
                    url = request.source,
                    pageUrl = request.pageUrl,
                    fileName = saveFile.name,
                    mimeType = ARCHIVE_MIME,
                    filePath = saveFile.absolutePath,
                    state = DownloadState.DOWNLOADING,
                    title = request.title,
                    thumbnailUrl = request.thumbnailUrl,
                    step = DownloadStep.FindingPosts(found = 0),
                )
                if (freeBytes(saveDir) < MIN_FREE_BYTES_TO_START) {
                    val failed = task.copy(state = DownloadState.FAILED, error = DownloadError.StorageFull)
                    dao.insert(DownloadEntity.fromTask(failed))
                    synchronized(lockOf(id)) { append(failed) }
                    return@launch
                }
                storeThenStart(task) { runArchive(id, runOf(id)) }
            } finally {
                releaseReservedPath(saveFile)
            }
        }
    }

    /**
     * Fetches the torrent of the link [magnet] from the people who share it; it is called [name] until its files say what
     * they are called. One that is here already and unfinished goes on instead: two of it would share one set of people.
     */
    fun startTorrent(magnet: String, name: String? = null) {
        val which = TorrentLink.idOf(magnet) ?: return
        scope.launch {
            torrentStarts.withLock {
                ready.await()
                val same = _downloads.value.firstOrNull {
                    it.isTorrent && it.state != DownloadState.COMPLETED && TorrentLink.idOf(it.url) == which
                }
                if (same != null) {
                    resumeDownload(same.id)
                    return@launch
                }
                val id = nextId()
                val title = name ?: TorrentLink.nameIn(magnet)
                // Its files go in a folder beside this name; nothing is ever written to the name itself
                val place = reserveFileName(sanitize(title ?: "Torrent"))
                try {
                    val task = DownloadTask(
                        id = id,
                        url = magnet,
                        pageUrl = null,
                        fileName = place.name,
                        mimeType = null,
                        filePath = place.absolutePath,
                        state = DownloadState.DOWNLOADING,
                        title = title,
                        step = initialTorrentStep(),
                    )
                    if (freeBytes(saveDir) < MIN_FREE_BYTES_TO_START) {
                        val failed = task.copy(state = DownloadState.FAILED, step = null, error = DownloadError.StorageFull)
                        dao.insert(DownloadEntity.fromTask(failed))
                        synchronized(lockOf(id)) { append(failed) }
                        return@launch
                    }
                    storeThenStart(task) { runTorrent(id, runOf(id)) }
                } finally {
                    releaseReservedPath(place)
                }
            }
        }
    }

    fun pauseDownload(id: Long) {
        runAfterRestore { pauseDownloadNow(id) }
    }

    private fun pauseDownloadNow(id: Long) {
        val before = find(id) ?: return
        if (before.state != DownloadState.DOWNLOADING &&
            before.state != DownloadState.QUEUED &&
            before.state != DownloadState.WAITING_FOR_NETWORK &&
            before.state != DownloadState.PAUSED
        ) return
        if (stopSavingAsFile(id)) return
        // Commit PAUSED and bump the run atomically inside lockOf(id) before releasing the lock and stopping transfers,
        // so concurrent resumes cannot race against WAITING_FOR_NETWORK or DOWNLOADING and an earlier pause cannot
        // overwrite a newer run.
        val (t, stopRun) = synchronized(lockOf(id)) {
            val current = find(id) ?: return@synchronized null
            if (current.state != DownloadState.DOWNLOADING &&
                current.state != DownloadState.QUEUED &&
                current.state != DownloadState.WAITING_FOR_NETWORK
            ) {
                // Bump the run even if already PAUSED so an earlier resume still awaiting pre-flight checks aborts.
                if (current.state == DownloadState.PAUSED) newRun(id)
                return@synchronized null
            }
            val stopRun = newRun(id)
            deferredLookups.remove(id)?.cancel()
            torrentPartWaits.remove(id)?.cancel()
            archiveListFreshness.remove(id)
            archiveDeferredRefusals.remove(id)
            val paused = current.copy(
                state = DownloadState.PAUSED,
                bytesPerSecond = 0L,
                updatedAt = System.currentTimeMillis(),
            )
            apply(paused)
            paused to stopRun
        } ?: return

        if (t.isDeferred) {
            scope.launch { persist(id) }
        } else if (t.isTorrent) {
            torrents?.stop(id)
            scope.launch { persist(id) }
        } else if (t.isArchive) {
            stopArchive(t)
            scope.launch {
                downloader.awaitStopped(id)
                synchronized(lockOf(id)) {
                    if (runOf(id) == stopRun) {
                        find(id)?.takeIf { it.state == DownloadState.PAUSED }?.let { current ->
                            apply(current.copy(downloadedBytes = partialBytes(current)))
                        }
                    }
                }
                persist(id)
            }
        } else if (t.isStream) {
            obtainStreamDownloader(t.usesCookieFreeStreamDownloader()).pauseStream(id)
            scope.launch { persist(id) }
        } else {
            downloader.cancel(id)
            // Refresh downloadedBytes off the main thread once writers have closed their files, only if this pause still owns the download.
            scope.launch {
                downloader.awaitStopped(id)
                synchronized(lockOf(id)) {
                    if (runOf(id) == stopRun) {
                        find(id)?.takeIf { it.state == DownloadState.PAUSED }?.let { current ->
                            apply(current.copy(downloadedBytes = partialBytes(current)))
                        }
                    }
                }
                persist(id)
            }
        }
    }

    /** Moves all tasks waiting for connectivity to PAUSED (used when the offline grace window expires). */
    fun pauseWaitingTasks() {
        runAfterRestore {
            _downloads.value
                .filter { it.state == DownloadState.WAITING_FOR_NETWORK }
                .forEach { pauseDownloadNow(it.id) }
        }
    }

    /** Resume a paused download, or retry a failed/cancelled one (keeps partial data). */
    fun resumeDownload(id: Long) = resumeDownloadInternal(id, onlyIfWaiting = false, expectedRun = null)

    private fun resumeDownloadInternal(id: Long, onlyIfWaiting: Boolean, expectedRun: Long?) {
        runAfterRestore { resumeDownloadInternalNow(id, onlyIfWaiting, expectedRun) }
    }

    private fun resumeDownloadInternalNow(id: Long, onlyIfWaiting: Boolean, expectedRun: Long?) {
        val canTake: (DownloadTask) -> Boolean = { current ->
            if (onlyIfWaiting) current.state == DownloadState.WAITING_FOR_NETWORK else current.state.canResume
        }
        val (t0, startRun) = synchronized(lockOf(id)) {
            val current = find(id) ?: return
            if (expectedRun != null && runOf(id) != expectedRun) return
            if (!canTake(current)) return
            current to runOf(id)
        }

        scope.launch {
            val t = if (onlyIfWaiting) {
                synchronized(lockOf(id)) {
                    if (runOf(id) != startRun) return@launch
                    find(id)?.takeIf(canTake) ?: return@launch
                }
            } else {
                find(id) ?: return@launch
            }
            if (!checkStorageForResume(t, startRun, onlyIfWaiting = onlyIfWaiting)) return@launch

            if (t.isDeferred) {
                beforeResumeTakes(id)
                val queued = synchronized(lockOf(id)) {
                    if (runOf(id) != startRun) return@synchronized false
                    val current = find(id)?.takeIf { it.isDeferred && canTake(it) } ?: return@synchronized false
                    newRun(id)
                    apply(
                        current.copy(
                            state = DownloadState.QUEUED,
                            error = null,
                            updatedAt = System.currentTimeMillis(),
                        )
                    )
                    true
                }
                if (queued) {
                    persist(id)
                    ensureServiceRunning()
                    pumpDeferredQueue()
                }
            } else if (t.isTorrent) {
                beforeResumeTakes(id)
                val resumed = synchronized(lockOf(id)) {
                    if (runOf(id) != startRun) return@synchronized false
                    val current = find(id)?.takeIf(canTake) ?: return@synchronized false
                    apply(current.copy(state = DownloadState.DOWNLOADING, error = null, step = initialTorrentStep()))
                    runTorrent(id, newRun(id))
                    true
                }
                if (resumed) {
                    ensureServiceRunning()
                    scope.launch { persist(id) }
                }
            } else if (t.isArchive) {
                downloader.awaitStopped(id)
                beforeResumeTakes(id)
                val resumed = synchronized(lockOf(id)) {
                    if (runOf(id) != startRun) return@synchronized false
                    val current = find(id)?.takeIf(canTake) ?: return@synchronized false
                    val forceRelist = current.state == DownloadState.FAILED &&
                        (current.error?.isDenied == true || current.error is DownloadError.Listing)
                    archiveFailures.remove(id) // asked again by the person: every file gets its full set of tries
                    archiveListFreshness.remove(id)
                    archiveDeferredRefusals.remove(id)
                    val run = newRun(id)
                    apply(current.copy(state = DownloadState.DOWNLOADING, error = null))
                    runArchive(id, run, forceRelist = forceRelist)
                    true
                }
                if (resumed) {
                    ensureServiceRunning()
                    scope.launch { persist(id) }
                }
            } else if (t.isStream && t0.state == DownloadState.FAILED && t.lookup != null &&
                t.error?.isDenied == true
            ) {
                // Tried again after the site refused a looked-up stream: its address has expired, so look it up first.
                retryDeniedStream(t, startRun)
            } else if (t.isStream) {
                val sd = obtainStreamDownloader(t.usesCookieFreeStreamDownloader())
                val fallbackUa = userAgent()
                beforeResumeTakes(id)
                val resumed = synchronized(lockOf(id)) {
                    if (runOf(id) != startRun) return@synchronized false
                    val current = find(id)?.takeIf(canTake) ?: return@synchronized false
                    val run = newRun(id)
                    apply(current.copy(state = DownloadState.DOWNLOADING, error = null))
                    val headers = streamHeadersFor(current, fallbackUserAgent = fallbackUa)
                    sd.resumeStream(
                        id, current.url, current.mimeType, headers.userAgent, headers.referer, run = run
                    )
                    true
                }
                if (resumed) {
                    ensureServiceRunning()
                    scope.launch { persist(id) }
                }
            } else if (t.hasOwnRequest || t.audioUrl != null) {
                resumeEngineTask(t, startRun = startRun, onlyIfWaiting = onlyIfWaiting)
            } else {
                val (ua, ck) = sessionHeaders(t.url)
                downloader.awaitStopped(id)
                beforeResumeTakes(id)
                val resumed = synchronized(lockOf(id)) {
                    if (runOf(id) != startRun) return@synchronized false
                    val current = find(id)?.takeIf(canTake) ?: return@synchronized false
                    val hadFilePath = current.filePath != null
                    val f = ensureFileFor(current)
                    try {
                        val bytes = if (current.isHttp416Failure()) {
                            clearPartialFiles(current, f)
                            0L
                        } else {
                            partialBytes(current)
                        }
                        val run = newRun(id)
                        apply(
                            current.copy(
                                state = DownloadState.DOWNLOADING,
                                filePath = f.absolutePath,
                                downloadedBytes = bytes,
                                error = null,
                            )
                        )
                        downloader.start(
                            taskId = id,
                            url = current.url,
                            saveFile = f,
                            userAgent = ua,
                            cookies = ck,
                            referer = current.pageUrl,
                            fromBytes = bytes,
                            onMeta = { suggested -> onServerFileName(id, suggested) },
                            onProgress = { d, total -> progress(id, d, total) },
                            onComplete = { result ->
                                result.fold(
                                    onSuccess = { finishFile(id, run) },
                                    onFailure = { handleHttpFailure(id, run, it) }
                                )
                            }
                        )
                        true
                    } finally {
                        if (!hadFilePath) releaseReservedPath(f)
                    }
                }
                if (resumed) {
                    ensureServiceRunning()
                    scope.launch { persist(id) }
                }
            }
        }
    }

    fun cancelDownload(id: Long) {
        runAfterRestore { cancelDownloadNow(id) }
    }

    private fun cancelDownloadNow(id: Long) {
        val before = find(id) ?: return
        if (!before.state.isUnderway) return
        if (stopSavingAsFile(id)) return
        // Commit CANCELLED and bump the run atomically inside lockOf(id) before releasing the lock and stopping
        // transfers, so an earlier cancel never clobbers a newer run.
        val t = synchronized(lockOf(id)) {
            val current = find(id) ?: return@synchronized null
            if (!current.state.isUnderway) return@synchronized null
            newRun(id)
            deferredLookups.remove(id)?.cancel()
            torrentPartWaits.remove(id)?.cancel()
            archiveListFreshness.remove(id)
            archiveDeferredRefusals.remove(id)
            val cancelled = current.copy(
                state = DownloadState.CANCELLED,
                bytesPerSecond = 0L,
                updatedAt = System.currentTimeMillis(),
            )
            apply(cancelled)
            cancelled
        } ?: return
        if (t.isDeferred) {
            // Lookup job was cancelled and slot released via apply(); nothing else to stop.
        } else if (t.isArchive) {
            stopArchive(t)
        } else if (t.isTorrent) {
            torrents?.stop(id)
        } else {
            downloader.cancel(id)
            if (t.isStream) obtainStreamDownloader(t.usesCookieFreeStreamDownloader()).stopStream(id)
        }
        scope.launch { persist(id) }
    }

    fun cancelAll() {
        runAfterRestore {
            _downloads.value
                .filter { it.state.isUnderway }
                .forEach { cancelDownloadNow(it.id) }
        }
    }

    /**
     * Lists one of the person's own videos (or sounds), the document at [uri] the phone's picker gave, as a finished
     * download that plays in Chaya. The same file added again is the one already listed. Its id.
     */
    suspend fun addOwnVideo(uri: String, name: String, mimeType: String?, sizeBytes: Long?): Long {
        ready.await()
        _downloads.value.firstOrNull { it.ownUri == uri }?.let { return it.id }
        val task = OwnVideos.task(nextId(), uri, name, mimeType, sizeBytes, System.currentTimeMillis())
        dao.insert(DownloadEntity.fromTask(task))
        synchronized(lockOf(task.id)) {
            append(task)
        }
        return task.id
    }

    /** How saving a file that arrived some other way than a transfer ended ([saveReceived]). */
    enum class Received { SAVED, NO_ROOM, FAILED }

    /**
     * Saves a file a page made itself, which no server has: [write] writes its [sizeBytes], and then it is in the
     * Library as any finished download is. It is listed only once it is whole: it cannot be paused or asked for again.
     */
    suspend fun saveReceived(
        fileName: String,
        mimeType: String?,
        pageUrl: String?,
        sizeBytes: Long,
        write: suspend (OutputStream) -> Unit,
    ): Received = withContext(Dispatchers.IO) {
        ready.await()
        val available = freeBytes(saveDir)
        if (sizeBytes < 0L || available < MIN_FREE_BYTES_TO_START || sizeBytes > available - MIN_FREE_BYTES_TO_START) {
            return@withContext Received.NO_ROOM
        }
        val file = reserveFileName(sanitizeKeepingExtension(fileName))
        val arriving = File("${file.path}$SAVING_SUFFIX")
        try {
            arriving.outputStream().buffered().use { buffered ->
                val bounded = object : OutputStream() {
                    private var written = 0L

                    override fun write(b: Int) {
                        if (written >= sizeBytes) throw IOException("file exceeded declared size")
                        buffered.write(b)
                        written++
                    }

                    override fun write(b: ByteArray, off: Int, len: Int) {
                        if (off < 0 || len < 0 || off > b.size - len) throw IndexOutOfBoundsException()
                        if (len == 0) return
                        if (len.toLong() > sizeBytes - written) throw IOException("file exceeded declared size")
                        buffered.write(b, off, len)
                        written += len
                    }

                    override fun flush() = buffered.flush()

                    override fun close() = buffered.close()
                }
                write(bounded)
                bounded.flush()
            }
            if (arriving.length() != sizeBytes || !arriving.renameTo(file)) return@withContext Received.FAILED
            val now = System.currentTimeMillis()
            val task = DownloadTask(
                id = nextId(),
                // Not an address to fetch: the file was in the page
                url = "blob:${pageUrl.orEmpty()}",
                pageUrl = pageUrl,
                fileName = file.name,
                mimeType = mimeType,
                filePath = file.absolutePath,
                downloadedBytes = sizeBytes,
                totalBytes = sizeBytes,
                state = DownloadState.COMPLETED,
                createdAt = now,
                updatedAt = now,
            )
            dao.insert(DownloadEntity.fromTask(task))
            synchronized(lockOf(task.id)) { append(task) }
            launchGalleryExport(task.id)
            Received.SAVED
        } catch (e: CancellationException) {
            // A page that stopped answering ends its own wait this way too
            if (!coroutineContext.isActive) throw e
            Received.FAILED
        } catch (_: IOException) {
            Received.FAILED
        } finally {
            arriving.delete()
            releaseReservedPath(file)
        }
    }

    /**
     * Remove a task and delete its files (private copy + public MediaStore copy). One of the person's own videos is
     * only taken out of Chaya: the file stays where it is, and Chaya gives back the right to read it.
     */
    fun deleteTask(id: Long) {
        runAfterRestore { deleteTaskNow(id) }
    }

    private fun deleteTaskNow(id: Long) {
        var activeSubtitleFetch: Job? = null
        var activeChapterWrite: Job? = null
        val own = synchronized(lockOf(id)) {
            val found = find(id)?.takeIf { it.isOwn } ?: return@synchronized null
            activeSubtitleFetch = subtitleFetches.remove(id)?.also { it.cancel() }
            activeChapterWrite = chapterWrites.remove(id)?.also { it.cancel() }
            speedSamples.remove(id)
            _downloads.update { list -> list.filterNot { it.id == id } }
            found
        }
        if (own != null) {
            subtitles?.forget(id)
            own.ownUri?.let { u ->
                runCatching {
                    context.contentResolver.releasePersistableUriPermission(u.toUri(), Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }
            scope.launch {
                activeSubtitleFetch?.join()
                activeChapterWrite?.join()
                if (activeSubtitleFetch != null || activeChapterWrite != null) {
                    subtitles?.forget(id)
                }
                dao.delete(id)
            }
            return
        }
        // One step, so a join, MP4 finalization, or gallery export ending in between cannot commit or see its files
        // gone while its run still goes on.
        var activeListing: Listing? = null
        var activeJoin: Job? = null
        var activePack: Job? = null
        var activeSaving: Saving? = null
        val current = synchronized(lockOf(id)) {
            savingAsFile[id]?.let { saving ->
                saving.phase = ExportPhase.DELETING
                saving.job?.cancel()
                activeSaving = saving
            }
            trackSets.merge(id, 1L, Long::plus)
            newRun(id)
            deferredLookups.remove(id)?.cancel()
            if (deferredSlots.remove(id)) {
                scope.launch { pumpDeferredQueue() }
            }
            refreshedRuns.remove(id)
            archiveFailures.remove(id)
            archiveListFreshness.remove(id)
            archiveDeferredRefusals.remove(id)
            galleryExports.remove(id)?.cancel()
            activeSubtitleFetch = subtitleFetches.remove(id)?.also { it.cancel() }
            activeChapterWrite = chapterWrites.remove(id)?.also { it.cancel() }
            val latest = find(id)
            speedSamples.remove(id)
            // Its name stays taken until its files are gone: a new download given the name would lose its file to them.
            latest?.filePath?.takeUnless { latest.isTorrent }?.let(::keepNameReserved)
            _downloads.update { list -> list.filterNot { it.id == id } }
            activeJoin = joins[id]?.job
            activePack = packs[id]?.job
            if (latest != null && latest.isArchive) {
                listing[id]?.let { active ->
                    activeListing = active
                    archiveRetries.remove(id)?.cancel()
                    active.deleteFolder = true
                    active.deleteInProgress = true
                    archiveFolder(latest)?.let { runCatching { File(it, ARCHIVE_STOP).createNewFile() } }
                }
            }
            latest
        }
        subtitles?.forget(id)
        if (current != null && current.isTorrent) {
            deleteTorrent(current, activePack)
            return
        }
        if (current != null && current.isArchive) {
            if (activeListing == null) stopArchive(current) else downloader.cancel(id)
        } else {
            downloader.cancel(id)
        }
        if (activeSaving == null) {
            deleteStreamFor(current, id)
        }
        val keepArchiveFolder = activeListing != null
        scope.launch {
            // Before the wait: an app closed during it must not bring the deleted download back, or keep its files.
            rowWrites.withLock { dao.delete(id) }
            try {
                if (current != null && activeSaving == null) {
                    deleteFilesOf(current, keepArchiveFolder = keepArchiveFolder)
                }
                current?.exportedUri?.let { u -> galleryExporter.delete(u) }
                // A writer still closing can put a file back; once it has gone, nothing does.
                downloader.awaitIdle(id)
                activeSaving?.let { saving ->
                    saving.job?.join()
                    saving.partial?.let { runCatching { it.delete() } }
                    synchronized(lockOf(id)) { savingAsFile.remove(id, saving) }
                    deleteStreamFor(current, id)
                }
                activeJoin?.join()
                activePack?.join()
                activeSubtitleFetch?.join()
                activeChapterWrite?.join()
                if (activeSubtitleFetch != null || activeChapterWrite != null) {
                    subtitles?.forget(id)
                }
                if (current != null) deleteFilesOf(current, keepArchiveFolder = keepArchiveFolder)
            } finally {
                val releaseNow = if (activeListing != null) {
                    synchronized(lockOf(id)) {
                        activeListing.deleteInProgress = false
                        activeListing.folderDeleted
                    }
                } else {
                    true
                }
                if (releaseNow) {
                    current?.filePath?.let { releaseReservedPath(File(it)) }
                }
            }
        }
    }

    private fun deleteStreamFor(current: DownloadTask?, id: Long) {
        onDeleteStream(id)
        if (current != null && current.isStream) {
            obtainStreamDownloader(current.usesCookieFreeStreamDownloader()).deleteStream(id)
        } else if (current != null) {
            existingStreamDownloader(current.usesCookieFreeStreamDownloader())?.deleteStream(id)
        } else {
            streamDownloader?.deleteStream(id)
            engineStreamDownloader?.deleteStream(id)
        }
    }

    /** Deletes the file [t] was saved to and everything it was working on beside it. */
    private fun deleteFilesOf(t: DownloadTask, keepArchiveFolder: Boolean = false) {
        t.filePath?.let { p ->
            runCatching { File(p).delete() }
            cleanWorkFiles(p, isArchive = t.isArchive && !keepArchiveFolder)
        }
        deleteSavingFilesFor(t)
    }

    /**
     * Stops torrent [t] and deletes its files; one file of a torrent that is whole is deleted alone, and the folder with
     * the last of them.
     */
    private fun deleteTorrent(t: DownloadTask, activePack: Job? = null) {
        val folder = torrentFolder(t)
        torrentPartWaits.remove(t.id)?.cancel()
        val stopped = torrents?.stop(t.id)
        t.exportedUri?.let(galleryExporter::delete)
        scope.launch {
            // After a storing of the finished torrent that is under way, which would put the row back
            rowWrites.withLock { dao.delete(t.id) }
            // What it still has in memory is written as it stops
            stopped?.join()
            activePack?.join()
            if (t.state == DownloadState.COMPLETED) t.filePath?.let { File(it).delete() }
            val others = _downloads.value.any { it.filePath?.startsWith("${folder.path}/") == true }
            if (!others) folder.deleteRecursively()
        }
    }

    /** Removes any `*.saving` partial files belonging to [t] without touching sibling tasks. */
    private fun deleteSavingFilesFor(t: DownloadTask) {
        t.filePath?.let { p -> runCatching { File("$p$SAVING_SUFFIX").delete() } }
        if (t.isStream) {
            val taskMarker = ".task-${t.id}-"
            val base = sanitize(t.fileName.substringBeforeLast('.').ifBlank { "video" })
            val exactLegacy = "$base.mp4$SAVING_SUFFIX"
            saveDir.listFiles().orEmpty().forEach { file ->
                if (!file.isFile) return@forEach
                val name = file.name
                if (name.contains(taskMarker) && name.endsWith(SAVING_SUFFIX)) {
                    runCatching { file.delete() }
                } else if (name == exactLegacy) {
                    val targetPath = file.absolutePath.removeSuffix(SAVING_SUFFIX)
                    val activeElsewhere = synchronized(fileNameLock) { targetPath in reservedPaths }
                    if (!activeElsewhere) {
                        runCatching { file.delete() }
                    }
                }
            }
        }
    }

    /** Build an ACTION_VIEW intent for a completed download, or null if impossible. */
    fun openIntentFor(task: DownloadTask): Intent? {
        if (task.state != DownloadState.COMPLETED) return null
        val mime = task.mimeType
            ?: MimeTypeMap.getSingleton()
                .getMimeTypeFromExtension(task.fileName.substringAfterLast('.', ""))
            ?: "*/*"
        val uri: Uri = task.exportedUri?.let(Uri::parse)
            ?: task.filePath?.let {
                if (!File(it).exists()) return@let null
                FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", File(it))
            }
            ?: return null
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    /** Playback info for a completed stream download (cache-backed). */
    data class StreamPlayback(
        val factory: DataSource.Factory,
        val uri: Uri,
        val mimeType: String?
    )

    /** Returns cache-aware playback for a stream task, or null for plain files. */
    fun streamPlaybackFor(taskId: Long): StreamPlayback? {
        if (!ready.isCompleted) return null
        val t = find(taskId) ?: return null
        if (!t.isStream) return null
        val sd = obtainStreamDownloader(t.usesCookieFreeStreamDownloader())
        val headers = streamHeadersFor(t)
        return StreamPlayback(
            factory = sd.playbackDataSourceFactory(headers.userAgent, headers.referer),
            uri = t.url.toUri(),
            mimeType = t.mimeType
        )
    }

    // ------------------------------------------------------------------ //
    // Starters
    // ------------------------------------------------------------------ //

    private suspend fun startHttp(
        id: Long,
        media: DetectedMedia,
        ua: String?,
        ck: String?,
        fromBytes: Long
    ) {
        val name = sanitizeKeepingExtension(fileNameForMedia(media))
        val saveFile = reserveFileName(name)
        try {
            val task = DownloadTask(
                id = id,
                url = media.url,
                pageUrl = media.requestPage,
                fileName = saveFile.name,
                mimeType = media.mimeType,
                filePath = saveFile.absolutePath,
                downloadedBytes = fromBytes,
                state = DownloadState.DOWNLOADING,
                title = media.title,
                thumbnailUrl = media.thumbnailUrl,
                qualityHeight = media.qualityHeight,
            )
            storeThenStart(task) {
                val run = runOf(id)
                downloader.start(
                    taskId = id,
                    url = task.url,
                    saveFile = saveFile,
                    userAgent = ua,
                    cookies = ck,
                    referer = media.requestPage,
                    fromBytes = fromBytes,
                    onMeta = { suggested -> onServerFileName(id, suggested) },
                    onProgress = { d, total -> progress(id, d, total) },
                    onComplete = { result ->
                        result.fold(
                            onSuccess = { finishFile(id, run) },
                            onFailure = { handleHttpFailure(id, run, it) }
                        )
                    }
                )
            }
        } finally {
            releaseReservedPath(saveFile)
        }
    }

    /**
     * Stores a new download, then lists it and starts its transfer in one step under its lock. The person can pause,
     * resume or remove only what is listed, so nothing they do comes before its row is stored (a removal that reached
     * Room first used to be undone by the insert), and a pause or removal that finds it waits until [start] has run,
     * then stops it. Nothing else knows the download yet, so there is no run to check.
     */
    private suspend fun storeThenStart(task: DownloadTask, start: () -> Unit) {
        dao.insert(DownloadEntity.fromTask(task))
        synchronized(lockOf(task.id)) {
            append(task)
            start()
        }
        // Asked for once the download is listed: asked for before, it found nothing to show and could stop itself.
        ensureServiceRunning()
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private suspend fun startStream(
        id: Long,
        media: DetectedMedia,
        ua: String?,
        streamKeys: List<StreamKey>?,
        subtitlePipeline: SubtitlePipeline? = null,
        lookup: LookupSource? = null,
        requestHeaders: Map<String, String> = emptyMap(),
        beforeStart: () -> Unit = {},
    ) {
        val task = DownloadTask(
            id = id,
            url = media.url,
            pageUrl = media.requestPage,
            fileName = sanitizeKeepingExtension(fileNameForMedia(media)),
            mimeType = media.mimeType,
            filePath = null,
            state = DownloadState.DOWNLOADING,
            title = media.title,
            thumbnailUrl = media.thumbnailUrl,
            qualityHeight = media.qualityHeight,
            requestHeaders = requestHeaders,
            lookup = lookup,
            subtitlePipeline = subtitlePipeline,
        )
        val headers = streamHeadersFor(task, fallbackUserAgent = ua)
        val sd = obtainStreamDownloader(task.usesCookieFreeStreamDownloader())
        storeThenStart(task) {
            beforeStart()
            sd.startStreamDownload(
                taskId = id,
                url = task.url,
                mimeType = task.mimeType,
                userAgent = headers.userAgent,
                referer = headers.referer,
                streamKeys = streamKeys,
                run = runOf(id),
            )
        }
    }

    // ------------------------------------------------------------------ //
    // Torrents
    // ------------------------------------------------------------------ //

    /** Held while a torrent is looked for among the downloads and added, so two taps of one link add it once. */
    private val torrentStarts = Mutex()

    /** In-flight on-demand torrent-engine part waits keyed by download id, cancelled on pause/cancel/delete. */
    private val torrentPartWaits = ConcurrentHashMap<Long, Job>()

    private fun initialTorrentStep(): DownloadStep {
        val part = torrentPart
        return if (part != null && !part.isInstalledFast()) {
            DownloadStep.GettingPart(part.label, 0L, part.downloadBytes)
        } else {
            DownloadStep.FindingPeople
        }
    }

    /** Where torrent [t] keeps its files, which stay there once it is whole. */
    private fun torrentFolder(t: DownloadTask): File {
        val path = File(t.filePath ?: File(saveDir, t.fileName).path)
        return if (t.state != DownloadState.COMPLETED) File("${path.path}$ITEMS_SUFFIX")
        else generateSequence(path) { it.parentFile }.firstOrNull { it.parentFile == saveDir } ?: path
    }

    /** Begins torrent [id], or goes on with it, for [run]. Called under its lock, once it is DOWNLOADING. */
    private fun runTorrent(id: Long, run: Long) {
        val t = find(id) ?: return
        val torrents = torrents ?: return failRun(id, run, TorrentException("Torrents can't be downloaded here"))
        val part = torrentPart
        if (part == null) {
            // It would only look for people it cannot reach
            if (networkMonitor?.isCurrentlyOnline() == false) return waitForNetwork(id, run)
            startTorrentEngine(id, run, t, torrents)
            return
        }
        val installed = part.isInstalledFast()
        if (!installed) {
            if (networkMonitor?.isCurrentlyOnline() == false) {
                return failRun(id, run, PartFetchException.offline(part.label, part.downloadBytes))
            }
            if (freeBytes(saveDir) < part.requiredFreeBytes) {
                return failRun(id, run, IOException("No space left on device"))
            }
            setStep(id, DownloadStep.GettingPart(part.label, 0L, part.downloadBytes))
        } else if (networkMonitor?.isCurrentlyOnline() == false) {
            return waitForNetwork(id, run)
        }
        torrentPartWaits.remove(id)?.cancel()
        lateinit var waitJob: Job
        // Started only once it is kept below: it takes itself out again as it ends, which may be at once
        waitJob = scope.launch(start = CoroutineStart.LAZY) {
            try {
                part.ensureReady { done, total ->
                    withRun(id, run) {
                        setStep(id, DownloadStep.GettingPart(part.label, done, total))
                    }
                }
                // Re-check after the wait: a pause, cancel, delete, or newer run wins.
                synchronized(lockOf(id)) {
                    if (runOf(id) != run) return@launch
                    val current = find(id)?.takeIf { it.state == DownloadState.DOWNLOADING } ?: return@launch
                    if (networkMonitor?.isCurrentlyOnline() == false) {
                        waitForNetwork(id, run)
                        return@launch
                    }
                    setStep(id, DownloadStep.FindingPeople)
                    startTorrentEngine(id, run, current, torrents)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failRun(id, run, e)
            } finally {
                torrentPartWaits.remove(id, waitJob)
            }
        }
        torrentPartWaits[id] = waitJob
        waitJob.start()
    }

    private fun startTorrentEngine(id: Long, run: Long, t: DownloadTask, torrents: TorrentDownloader) {
        torrents.start(id, t.url, torrentFolder(t), object : TorrentDownloader.Listener {
            override fun found(name: String, totalBytes: Long, hereBytes: Long) {
                val here = find(id) ?: return
                if (freeBytes(saveDir) < totalBytes - hereBytes + MIN_FREE_BYTES_TO_START) {
                    throw IOException("No space left on device")
                }
                if (here.title == null) {
                    withRun(id, run) { find(id)?.let { apply(it.copy(title = name.ifBlank { null })) } }
                }
            }

            override fun progress(downloadedBytes: Long, totalBytes: Long?, people: Int) {
                withRun(id, run) {
                    setStep(id, if (people == 0) DownloadStep.FindingPeople else DownloadStep.FromPeople(people))
                    this@DownloadManager.progress(id, downloadedBytes, totalBytes ?: find(id)?.totalBytes)
                }
            }

            override fun finished() = torrentFinished(id, run)

            override fun failed(error: Throwable) = failRun(id, run, error)
        })
    }

    /** Torrent [id] is whole: its files are finished downloads from here on, all of them at once. */
    private fun torrentFinished(id: Long, run: Long) {
        val folder = torrentFolder(find(id) ?: return)
        val inside = TorrentDownloader.filesIn(folder)
        val files = TorrentFiles.wholeIn(inside)
        if (files.isEmpty()) return failRun(id, run, TorrentException("There was nothing to save"))
        if (TorrentFiles.needZip(files)) {
            withRun(id, run) {
                setStep(id, DownloadStep.FetchingFiles(saved = files.size, found = files.size))
                val name = find(id)?.fileName ?: return@withRun
                packArchive(id, run, inside, files.map { it.relativeTo(inside).path }, File(folder, "$name.zip"))
            }
            return
        }
        val ids = files.indices.map { if (it == 0) id else idCounter.incrementAndGet() }
        val committed = withRun(id, run) {
            val task = find(id) ?: return@withRun
            val tasks = TorrentFiles.asTasks(task, files, ids, ::mimeTypeOf, System.currentTimeMillis())
            commitCompletedLocked(id) { tasks.first() }
            tasks.drop(1).forEach(::append)
        }
        if (!committed) return
        scope.launch {
            // As they are now: one removed meanwhile is not stored
            rowWrites.withLock { dao.insertAll(ids.mapNotNull(::find).map(DownloadEntity::fromTask)) }
            find(id)?.let(::tidyTorrent)
            ids.forEach(::launchGalleryExport)
        }
    }

    /** Deletes what only an unfinished torrent needs, beside the files of [t]. */
    private fun tidyTorrent(t: DownloadTask) {
        val folder = torrentFolder(t)
        TorrentDownloader.resumeFileIn(folder).delete()
        // The files are in the ZIP
        if (t.filePath?.let { File(it).parentFile } == folder) TorrentDownloader.filesIn(folder).deleteRecursively()
    }

    private fun mimeTypeOf(name: String): String? =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())

    /** Torrents wait for the connection when the phone has lost it, and go on with the rest when it is back. */
    private fun stopOfflineTorrents() {
        for (t in _downloads.value) {
            if (!t.isTorrent || t.state != DownloadState.DOWNLOADING) continue
            synchronized(lockOf(t.id)) {
                // Not one whose files are all here and only being packed
                if (find(t.id)?.step is DownloadStep.FetchingFiles) return@synchronized
                torrentPartWaits.remove(t.id)?.cancel()
                waitForNetwork(t.id)
                torrents?.stop(t.id)
            }
        }
    }

    // ------------------------------------------------------------------ //
    // Engine downloads: one file, or a picture and a sound joined at the end
    // ------------------------------------------------------------------ //

    /** Begins, or carries on with, the transfer for a task that brings its own request. */
    private fun transfer(t: DownloadTask) {
        if (t.audioUrl != null) runTracks(t.id) else startSingleFile(t)
    }

    private fun startSingleFile(t: DownloadTask) {
        val file = t.filePath?.let(::File) ?: return
        val headers = headersFor(t.requestHeaders, t.pageUrl)
        val run = runOf(t.id)
        downloader.awaitIdle(t.id)
        downloader.start(
            taskId = t.id,
            url = t.url,
            saveFile = file,
            userAgent = headers.userAgent,
            cookies = headers.cookies,
            referer = headers.referer,
            fromBytes = partialBytes(t),
            onProgress = { downloaded, total -> progress(t.id, downloaded, total ?: find(t.id)?.totalBytes) },
            onComplete = { result ->
                result.fold(
                    onSuccess = {
                        val committed = withRun(t.id, run) { commitCompletedLocked(t.id) }
                        if (committed) {
                            scope.launch {
                                persist(t.id)
                                launchGalleryExport(t.id)
                            }
                        }
                    },
                    onFailure = { transferFailed(t.id, run, it) },
                )
            },
        )
    }

    /** Picks an interrupted engine task up where it stopped. */
    private suspend fun resumeEngineTask(
        asked: DownloadTask,
        startRun: Long,
        onlyIfWaiting: Boolean = false,
    ) {
        val (t, resumed, run) = takeForResume(asked.id, startRun = startRun, onlyIfWaiting = onlyIfWaiting) ?: return
        ensureServiceRunning()
        // Eagerly look the link up only after a denial (401/403/RefusedAgain) when at least one track still needs to
        // be fetched: non-expiry failures and join-only retries keep their saved bytes and tracks on disk.
        val lookUpFirst = t.state == DownloadState.FAILED &&
            t.error?.isDenied == true &&
            !hasAllTracksOnDisk(resumed)
        if (lookUpFirst) {
            when (val result = refreshAddresses(resumed, run, afterLookUp = { refreshedRuns[t.id] = run })) {
                is Refresh.Done -> return
                is Refresh.Failed -> {
                    failRun(t.id, run, result.error)
                    return
                }
                Refresh.Stale -> return
                Refresh.Unavailable -> Unit
            }
        }
        // Paused, cancelled or removed while the link was looked up: the person's choice stands.
        downloader.awaitStopped(t.id)
        withRun(t.id, run) { transfer(find(t.id) ?: resumed) }
    }

    /** True when a two-track download already has both whole track files on disk and only needs to join them. */
    private fun hasAllTracksOnDisk(t: DownloadTask): Boolean {
        if (t.audioUrl == null) return false
        val path = t.filePath ?: return false
        return File("$path$PICTURE_SUFFIX").exists() && File("$path$SOUND_SUFFIX").exists()
    }

    /**
     * Takes download [id] for a tap of Resume or Try again: the task as it was, the task resumed, and the new run; null
     * if it cannot be resumed now (another tap took it, or it was removed). A refresh still storing the fresh addresses
     * it gave the download finishes that first, so the run never fetches from an address Room does not hold yet, and
     * starts from the task as that refresh left it. Taking it is one step under its lock: it can resume, no addresses
     * are waiting to be stored, it is marked downloading, a run begins, and Room is told. A tap that finds another tap's
     * run going stops there, rather than waiting for that run's addresses and resuming the download after a pause or
     * cancel that came later; fresh addresses handed over between the wait and the lock (by a run since paused) send it
     * back to wait for them.
     */
    private suspend fun takeForResume(
        id: Long,
        startRun: Long,
        onlyIfWaiting: Boolean = false,
    ): Triple<DownloadTask, DownloadTask, Long>? {
        while (true) {
            handovers[id]?.await()
            downloader.awaitStopped(id)
            beforeResumeTakes(id)
            val taken = synchronized(lockOf(id)) {
                if (runOf(id) != startRun) return null
                val t = find(id)?.takeIf {
                    if (onlyIfWaiting) it.state == DownloadState.WAITING_FOR_NETWORK else it.state.canResume
                } ?: return null
                if (handovers.containsKey(id)) return@synchronized null // handed over since the wait: wait for it too
                val hadFilePath = t.filePath != null
                val file = ensureFileFor(t)
                try {
                    val is416Retry = t.isHttp416Failure()
                    if (is416Retry) {
                        clearPartialFiles(t, file)
                    }
                    val resumed = t.copy(state = DownloadState.DOWNLOADING, filePath = file.absolutePath, error = null)
                        .let { it.copy(downloadedBytes = if (is416Retry) 0L else partialBytes(it)) }
                    apply(resumed)
                    // Asked again by the person: a denial after this one gets its own automatic refresh again.
                    val nextRun = newRun(t.id)
                    refreshedRuns.remove(t.id)
                    Triple(t, resumed, nextRun)
                } finally {
                    if (!hadFilePath) releaseReservedPath(file)
                }
            }
            if (taken != null) {
                // Stored, so a restart lists it as resumable (paused) rather than as whatever it was before, a failure
                // with no Try again among them.
                scope.launch { persist(id) }
                return taken
            }
        }
    }

    /**
     * The run of each download that has already used its one automatic refresh, so a second denial in the same run is
     * final. Read and mutated only under [lockOf] for that download.
     */
    private val refreshedRuns = ConcurrentHashMap<Long, Long>()

    /** Downloads given fresh addresses that are not stored yet; done once they are. A resume waits for it. */
    private val handovers = ConcurrentHashMap<Long, CompletableDeferred<Unit>>()

    /**
     * Called by a resume once it has waited for [handovers] and before it takes the download's lock. Tests hold a
     * resume here: nothing else runs in that moment, and a refresh can hand fresh addresses over in it.
     */
    @VisibleForTesting
    internal var beforeResumeTakes: (Long) -> Unit = {}

    /** Held while a download's row is read and written, so its writes land one at a time. */
    private val rowWrites = Mutex()

    /**
     * Stores download [id] in Room as it is now in memory; a removed one is not stored, nor one being saved as MP4,
     * whose row keeps what it was until the saving ends. A change to a download is made in memory first, then stored
     * with this, never by storing a copy made earlier: writes are launched and could land in any order, and a late copy
     * put an expired address back over fresh bytes (or a cancel over a finished download). Read under the lock, each
     * write reads the download after every write that landed before it, so the last to land holds the last change.
     */
    private suspend fun persist(id: Long) {
        rowWrites.withLock {
            find(id)?.takeUnless { it.step is DownloadStep.SavingAsMp4 }?.let { dao.update(DownloadEntity.fromTask(it)) }
        }
    }

    /** Changes download [id] as it is now, under its lock. */
    private fun changeNow(id: Long, change: (DownloadTask) -> DownloadTask) {
        synchronized(lockOf(id)) { find(id)?.let { apply(change(it)) } }
    }

    /**
     * Which run of a download is current. A pause, cancel, delete or start by the person begins a new run, so a lookup
     * that was asked for by an earlier run, and answers after the person has moved on, changes nothing. A download that
     * has never been paused or resumed is in run 0.
     */
    private val runs = ConcurrentHashMap<Long, Long>()

    /** Held while a run is checked and acted on, and while the person ends it, so the two cannot interleave. */
    private val runLocks = ConcurrentHashMap<Long, Any>()

    private fun lockOf(id: Long): Any = runLocks.getOrPut(id) { Any() }

    private fun runOf(id: Long): Long = runs[id] ?: 0L

    private fun newRun(id: Long): Long = synchronized(lockOf(id)) { runs.merge(id, 1L, Long::plus) ?: 1L }

    /** Does [action] only if the download is still DOWNLOADING in [run], and without a pause or cancel in between. */
    private fun withRun(id: Long, run: Long, action: () -> Unit): Boolean = synchronized(lockOf(id)) {
        if (runOf(id) == run && find(id)?.state == DownloadState.DOWNLOADING) {
            action()
            true
        } else {
            false
        }
    }

    private fun stillRunning(id: Long, run: Long): Boolean = synchronized(lockOf(id)) {
        runOf(id) == run && find(id)?.state == DownloadState.DOWNLOADING
    }

    /** Fails the download for [error], unless the person has paused, cancelled or restarted it meanwhile. */
    private fun failRun(id: Long, run: Long, error: Throwable) {
        withRun(id, run) {
            archiveListFreshness.remove(id)
            archiveDeferredRefusals.remove(id)
            val failed = find(id)?.copy(state = DownloadState.FAILED, error = DownloadError.from(error), updatedAt = System.currentTimeMillis())
                ?: return@withRun
            apply(failed)
            scope.launch { persist(id) }
        }
    }

    /**
     * Try again on a looked-up stream the site refused (401 or 403): the old address has expired, so the link is looked
     * up again and the stream restarts on the fresh address and headers. It stays on the downloader its [LookupSource]
     * chose, so a lookup made without the person's sign-in still sends no browser cookies. A lookup that finds nothing
     * carries on with the old address, as [resumeEngineTask] does. A pause, cancel or delete while the link is looked
     * up wins: nothing is started.
     */
    private suspend fun retryDeniedStream(t: DownloadTask, startRun: Long) {
        val source = t.lookup ?: return
        beforeResumeTakes(t.id)
        val run = synchronized(lockOf(t.id)) {
            if (runOf(t.id) != startRun) return
            val now = find(t.id)?.takeIf { it.state.canResume } ?: return
            apply(now.copy(state = DownloadState.DOWNLOADING, error = null))
            newRun(t.id)
        }
        ensureServiceRunning()
        val fresh = try {
            relookup?.findStream(source)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        var updated: DownloadTask? = null
        withRun(t.id, run) {
            val now = find(t.id) ?: return@withRun
            // No fresh address (no lookup here, or it failed or lost the choice): carry on with the old one, as
            // resumeEngineTask does; a denial again fails the download with Try again still offered.
            updated = if (fresh == null) {
                now
            } else {
                now.copy(
                    url = fresh.picture.url,
                    requestHeaders = fresh.picture.headers,
                    lookup = source.copy(picture = fresh.picture.identity),
                ).also { apply(it) }
            }
        }
        if (updated == null) return
        // Persist DOWNLOADING (and any fresh address) before starting Media3, so a restart never sees FAILED in Room
        // while Media3 is actively downloading. persist(id) reads live state, so a concurrent pause or cancel stands.
        persist(t.id)
        val sd = obtainStreamDownloader(updated.usesCookieFreeStreamDownloader())
        val fallbackUa = userAgent()
        withRun(t.id, run) {
            val task = find(t.id) ?: return@withRun
            val headers = streamHeadersFor(task, fallbackUserAgent = fallbackUa)
            sd.startStreamDownload(
                taskId = task.id,
                url = task.url,
                mimeType = task.mimeType,
                userAgent = headers.userAgent,
                referer = headers.referer,
                run = run,
            )
        }
    }

    /** How a refresh of a download's addresses ended. */
    private sealed interface Refresh {
        /** The fresh addresses were given to the task and its transfer started, in the same step. */
        data object Done : Refresh

        /** No fresh addresses (no link, the lookup failed, or the same choice is not there): use the old ones. */
        data object Unavailable : Refresh

        /** The person paused, cancelled or restarted the download meanwhile; nothing was changed. */
        data object Stale : Refresh

        /** Saved bytes that are not the fresh file could not be cleared, so the download cannot safely go on. */
        class Failed(val error: Throwable) : Refresh
    }

    /**
     * A transfer of a looked-up download failed. A first denial (401 or 403) looks the link up again once and carries
     * on; a second one, with the fresh address, fails the download. Anything else fails it as it is.
     */
    private fun transferFailed(id: Long, run: Long, error: Throwable) {
        val classified = DownloadError.from(error)
        if (classified is DownloadError.Network && networkMonitor != null) {
            if (!stillRunning(id, run)) return
            dropped(id, run) { failRun(id, run, error) }
            return
        }
        val startRefresh = synchronized(lockOf(id)) {
            val task = find(id)
            // A transfer of a run the person has since paused, cancelled or restarted: what happened since owns the task.
            if (runOf(id) != run || task?.state != DownloadState.DOWNLOADING) {
                return@synchronized false
            }
            when {
                // Failed only if the person has not paused or cancelled it since: their choice stands.
                task.lookup == null || relookup == null || !classified.isDenied -> {
                    failRun(id, run, error)
                    false
                }
                refreshedRuns[id] == run -> {
                    failRun(id, run, RefusedAgainException())
                    false
                }
                else -> {
                    refreshedRuns[id] = run
                    true
                }
            }
        }
        if (startRefresh) {
            scope.launch {
                val current = synchronized(lockOf(id)) {
                    if (runOf(id) == run) find(id)?.takeIf { it.state == DownloadState.DOWNLOADING } else null
                } ?: return@launch
                when (val result = refreshAddresses(current, run)) {
                    Refresh.Done, Refresh.Stale -> Unit
                    is Refresh.Failed -> failRun(id, run, result.error)
                    Refresh.Unavailable -> failRun(id, run, error)
                }
            }
        }
    }

    /**
     * Looks [t]'s link up again for the run [run], gives it the fresh addresses and starts its transfer. Each track keeps
     * what it has saved only if it is shown to be the same file as the fresh one ([savedBytesAreSame]); a track that is
     * not starts over, and does not change what the other track does. Nothing is deleted or changed unless the download
     * is still in the same run, and the check, the deleting and the start of the transfer are one step that a pause or
     * cancel cannot come between. [afterLookUp] runs in that step, once the addresses are fresh.
     */
    private suspend fun refreshAddresses(t: DownloadTask, run: Long, afterLookUp: () -> Unit = {}): Refresh {
        val source = t.lookup ?: return Refresh.Unavailable
        val path = t.filePath ?: return Refresh.Unavailable
        val fresh = try {
            relookup?.find(source, wantSound = t.audioUrl != null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        if (!stillRunning(t.id, run)) return Refresh.Stale
        if (fresh == null) return Refresh.Unavailable
        downloader.awaitStopped(t.id)
        if (!stillRunning(t.id, run)) return Refresh.Stale

        // (the files of a track, whether they are rejected)
        val decisions = mutableListOf<Pair<List<File>, Boolean>>()
        if (t.audioUrl != null) {
            val sound = fresh.sound ?: return Refresh.Unavailable
            val picture = listOf(File("$path$PICTURE_SUFFIX"), File("$path$PICTURE_SUFFIX$PART_SUFFIX"))
            val soundFiles = listOf(File("$path$SOUND_SUFFIX"), File("$path$SOUND_SUFFIX$PART_SUFFIX"))
            decisions += picture to !savedBytesAreSame(t, source.picture, fresh.picture, picture)
            if (!stillRunning(t.id, run)) return Refresh.Stale
            decisions += soundFiles to !savedBytesAreSame(t, source.sound ?: TrackIdentity(), sound, soundFiles)
        } else {
            val files = listOf(File(path))
            decisions += files to !savedBytesAreSame(t, source.picture, fresh.picture, files)
        }
        if (!stillRunning(t.id, run)) return Refresh.Stale
        var outcome: Refresh = Refresh.Stale
        var updated: DownloadTask? = null
        // This refresh's own marker: completed by this refresh whatever else is handed over meanwhile, so whoever waits
        // on it is never left waiting.
        val handover = CompletableDeferred<Unit>()
        withRun(t.id, run) {
            // A join of the tracks about to be thrown away, still running, must not keep its result: marked before the
            // first file goes, so a discard that fails halfway has marked them too.
            if (decisions.any { (_, rejected) -> rejected }) trackSets.merge(t.id, 1L, Long::plus)
            for ((files, rejected) in decisions) {
                if (rejected && !files.all(::discard)) {
                    outcome = Refresh.Failed(IOException("Couldn't clear what was saved of the old file"))
                    return@withRun
                }
            }
            val current = find(t.id) ?: return@withRun
            updated = current.copy(
                url = fresh.picture.url,
                requestHeaders = fresh.picture.headers,
                audioUrl = fresh.sound?.url,
                audioRequestHeaders = fresh.sound?.headers.orEmpty(),
                lookup = (current.lookup ?: source).copy(picture = fresh.picture.identity, sound = fresh.sound?.identity),
            ).let { it.copy(downloadedBytes = partialBytes(it)) }
                .also {
                    afterLookUp()
                    apply(it)
                    handovers[t.id] = handover
                }
        }
        val given = updated ?: return outcome
        // The fresh addresses and their identity are stored before a byte of the fresh file arrives, by this run or by
        // a resume that came meanwhile (it waits for [handovers]). Stopped at any point (Android may end the app), what
        // is kept on disk and what is stored always belong to the same file: rejected bytes are already gone, and kept
        // bytes were shown to be the fresh file. What is stored is whatever the task is by now, so a pause that came
        // meanwhile is not overwritten, and no write launched before it can land after it with the expired address.
        try {
            persist(t.id)
        } finally {
            handovers.remove(t.id, handover)
            handover.complete(Unit)
        }
        downloader.awaitStopped(t.id)
        return if (withRun(t.id, run) { transfer(find(t.id) ?: given) }) Refresh.Done else Refresh.Stale
    }

    /**
     * Whether the bytes saved in [files] (a track's whole file and its part) are the same file as [fresh]'s: the saved
     * identity and the fresh one must both have a format id, an exact size and a version, all equal, and then a range
     * the files hold must read the same from the fresh address. The cheap comparison decides first; the byte check runs
     * only when it passes. Whole files are never hashed. Nothing saved means nothing to reject.
     */
    private fun savedBytesAreSame(t: DownloadTask, saved: TrackIdentity, fresh: FreshTrack, files: List<File>): Boolean {
        downloader.awaitStopped(t.id)
        val held = files.filter { it.exists() }
        if (held.isEmpty()) return true
        val headers = headersFor(fresh.headers, t.pageUrl)
        return saved.sameFileAs(fresh.identity) && held.all {
            downloader.holdsSameBytes(fresh.url, it, headers.userAgent, headers.cookies, headers.referer, fresh.identity.exactSize)
        }
    }

    /** Deletes a partial file and the record of its pieces; false if any is still there. */
    private fun discard(file: File): Boolean {
        file.delete()
        return !file.exists() && PieceLog.deleteRecordAndTemps(file)
    }

    private fun DownloadTask.isHttp416Failure(): Boolean =
        state == DownloadState.FAILED && error == DownloadError.HttpStatus(416)

    private fun clearPartialFiles(t: DownloadTask, file: File) {
        if (t.audioUrl != null) {
            trackSets.merge(t.id, 1L, Long::plus)
            trackFiles(file.absolutePath).forEach(::discard)
        }
        discard(file)
    }

    /**
     * What is left of a picture-plus-sound task: the picture, then the sound, then the join. It works out
     * where it is from which files exist, so it is safe to call again after any interruption.
     */
    private fun runTracks(id: Long) {
        val t = find(id) ?: return
        // Paused, cancelled or removed since the last step: leave it alone.
        if (t.state != DownloadState.DOWNLOADING) return
        val path = t.filePath ?: return
        val picture = File("$path$PICTURE_SUFFIX")
        val sound = File("$path$SOUND_SUFFIX")
        when {
            !picture.exists() -> {
                setStep(id, DownloadStep.FetchingPicture)
                fetchTrack(t, t.url, t.requestHeaders, picture, bytesBefore = 0L)
            }
            !sound.exists() -> {
                val soundUrl = t.audioUrl ?: return
                setStep(id, DownloadStep.FetchingSound)
                fetchTrack(t, soundUrl, t.audioRequestHeaders, sound, bytesBefore = picture.length())
            }
            else -> joinTracks(id, picture, sound)
        }
    }

    /** Downloads one track into `<name>.part`, renames it once whole, then goes back for the next step. */
    private fun fetchTrack(
        t: DownloadTask,
        url: String,
        requestHeaders: Map<String, String>,
        whole: File,
        bytesBefore: Long,
    ) {
        val part = File("${whole.path}$PART_SUFFIX")
        val headers = headersFor(requestHeaders, t.pageUrl)
        val run = runOf(t.id)
        downloader.awaitIdle(t.id)
        downloader.start(
            taskId = t.id,
            url = url,
            saveFile = part,
            userAgent = headers.userAgent,
            cookies = headers.cookies,
            referer = headers.referer,
            fromBytes = part.length(),
            onProgress = { downloaded, _ -> progress(t.id, bytesBefore + downloaded, find(t.id)?.totalBytes) },
            onComplete = { result ->
                result.fold(
                    onSuccess = {
                        // Only in this transfer's run: a success can arrive after a pause it was too late to see, and
                        // a later run owns the files by then. The whole ".part" is left; that run asks for the rest of
                        // it, the server has nothing left to send (416), and that run renames it.
                        withRun(t.id, run) {
                            if (part.renameTo(whole)) runTracks(t.id)
                            else failRun(t.id, run, IOException("Couldn't keep the downloaded file"))
                        }
                    },
                    onFailure = { transferFailed(t.id, run, it) },
                )
            },
        )
    }

    /**
     * A join of a download's picture and sound under way: the set of track files it read ([tracks], see [trackSets])
     * and the run that last asked for it ([askedBy]), whose result it is. Both, and its place in [joins], change only
     * under the download's lock.
     */
    private class Join(val tracks: Long, var askedBy: Long, var job: Job? = null)

    /** The join under way for each download, so a resume asks the running one rather than starting a second. */
    private val joins = ConcurrentHashMap<Long, Join>()

    /**
     * Which set of track files each download has: a new number whenever its tracks are thrown away (a refresh found
     * them to be another file, or the download was removed), so a join can tell that the files it read are gone.
     */
    private val trackSets = ConcurrentHashMap<Long, Long>()

    private fun trackSetOf(id: Long): Long = trackSets[id] ?: 0L

    /**
     * Joins the two finished tracks into the saved file, tidies up, and completes the task. A join cannot be stopped
     * halfway, so a pause or cancel during it takes effect when it ends: the joined file is thrown away and both
     * tracks stay, so a resume repeats only the join. Resumed while the join still runs, that join carries on, now for
     * the resume's run. A join whose tracks were thrown away meanwhile (a Try again looked the link up and fetched
     * other files) is not kept, and the files there now get their own join once they are whole.
     */
    private fun joinTracks(id: Long, picture: File, sound: File) {
        setStep(id, DownloadStep.Joining)
        synchronized(lockOf(id)) {
            joins[id]?.let {
                it.askedBy = runOf(id)
                return
            }
            val join = Join(trackSetOf(id), runOf(id))
            joins[id] = join
            join.job = scope.launch { joinNow(id, join, picture, sound) }
        }
    }

    @VisibleForTesting
    internal var beforeJoinStart: (Long) -> Unit = {}

    private suspend fun joinNow(id: Long, join: Join, picture: File, sound: File) {
        beforeJoinStart(id)
        val output = synchronized(lockOf(id)) {
            val current = stillRunning(id, join.askedBy) && trackSetOf(id) == join.tracks
            val file = if (current) find(id)?.filePath?.let(::File) else null
            if (file == null) {
                joins.remove(id, join)
                if (stillRunning(id, join.askedBy) && trackSetOf(id) != join.tracks) runTracks(id)
            }
            file
        } ?: return
        val joined = File("${output.path}$JOINING_SUFFIX")
        val container = JoinContainer.forFile(output)
        val failure = try {
            merger.merge(picture, sound, joined, container)
            null
        } catch (e: CancellationException) {
            joined.delete()
            synchronized(lockOf(id)) { joins.remove(id, join) }
            throw e
        } catch (e: Exception) {
            e
        }
        // The result, the end of this join and a join of newer files are one step: a pause, resume or Try again cannot
        // come between them, so none is lost and none is overwritten.
        val committed = synchronized(lockOf(id)) {
            joins.remove(id, join)
            val current = stillRunning(id, join.askedBy) && trackSetOf(id) == join.tracks
            when {
                !current -> {
                    joined.delete()
                    // Asked for by a run that is still going, of tracks that are other files now: join those instead.
                    if (stillRunning(id, join.askedBy)) runTracks(id)
                    false
                }
                failure != null -> {
                    // The two tracks stay on disk, so a retry only repeats the join.
                    joined.delete()
                    failRun(id, join.askedBy, failure)
                    false
                }
                else -> {
                    output.delete()
                    if (joined.renameTo(output)) {
                        val length = output.length()
                        commitCompletedLocked(id) { it.copy(downloadedBytes = length, totalBytes = length) }
                    } else {
                        joined.delete()
                        failRun(id, join.askedBy, CombineException("Couldn't keep the combined file"))
                        false
                    }
                }
            }
        }
        if (committed) {
            persist(id)
            picture.delete()
            sound.delete()
            launchGalleryExport(id)
        }
    }

    /**
     * The engine's headers when it gave any; otherwise only the default user agent and fallback referer, never the
     * browser's cookies (the engine puts cookies in [engineHeaders] itself only when the person tapped Use my sign-in).
     */
    private fun headersFor(engineHeaders: Map<String, String>, pageUrl: String?): RequestHeaders {
        val engine = RequestHeaders.from(engineHeaders, fallbackReferer = pageUrl)
        return engine.copy(userAgent = engine.userAgent ?: userAgent())
    }

    /** The files a picture-plus-sound task keeps next to its saved file until it is joined. */
    private fun trackFiles(path: String): List<File> = listOf(
        "$path$PICTURE_SUFFIX",
        "$path$PICTURE_SUFFIX$PART_SUFFIX",
        "$path$SOUND_SUFFIX",
        "$path$SOUND_SUFFIX$PART_SUFFIX",
    ).map(::File)

    // ------------------------------------------------------------------ //
    // ZIP archives: list, fetch each file, pack
    // ------------------------------------------------------------------ //

    /**
     * What is left of an archive: its list, then each file not yet fetched, then the ZIP. It works out where it
     * is from the files in its folder, so it is safe to call again after any interruption.
     */
    private fun runArchive(id: Long, run: Long, forceRelist: Boolean = false) {
        withRun(id, run) {
            val t = find(id) ?: return@withRun
            val folder = archiveFolder(t) ?: return@withRun
            val list = File(folder, ARCHIVE_LIST)
            val activeListing = listing[id]
            if (!list.exists() || forceRelist || activeListing != null) {
                listArchive(t, run, folder, list, refresh = activeListing?.refresh ?: list.exists())
                return@withRun
            }
            val entries = ArchiveEntry.readAll(list)
            if (entries.isEmpty()) {
                failRun(id, run, ArchiveListingException("There was nothing to save", retryable = false))
                return@withRun
            }
            val deferred = archiveDeferredRefusals[id]?.takeIf { it.run == run }?.names.orEmpty()
            val done = entries.count {
                File(folder, it.name).exists() || File(folder, it.name + SKIPPED_SUFFIX).exists() || it.name in deferred
            }
            val next = entries.firstOrNull {
                !File(folder, it.name).exists() && !File(folder, it.name + SKIPPED_SUFFIX).exists() && it.name !in deferred
            }
            setStep(id, DownloadStep.FetchingFiles(saved = done, found = entries.size))
            if (next != null) {
                fetchArchiveEntry(t, run, folder, next)
                return@withRun
            }
            if (deferred.isNotEmpty()) {
                val anySaved = entries.any { File(folder, it.name).exists() }
                if (!anySaved) {
                    archiveDeferredRefusals.remove(id)
                    archiveListFreshness.remove(id)
                    failRun(id, run, RefusedAgainException())
                    return@withRun
                }
                for (name in deferred) {
                    File(folder, name + SKIPPED_SUFFIX).createNewFile()
                }
                archiveDeferredRefusals.remove(id)
            }
            packArchive(id, run, folder, entries.map { it.name })
        }
    }

    private fun listArchive(t: DownloadTask, run: Long, folder: File, list: File, refresh: Boolean = false) {
        val lister = archiveLister ?: run {
            failRun(t.id, run, ArchiveListingException("Saving a whole account isn't available here", retryable = false))
            return
        }
        val stop = File(folder, ARCHIVE_STOP).apply { delete() }
        // Resumed while a listing it had asked to stop is still winding down: removing the stop file above lets
        // that listing carry on for this run, rather than starting a second one beside it.
        listing[t.id]?.let { existing ->
            existing.askedBy = run
            setStep(t.id, DownloadStep.FindingPosts(found = 0))
            return
        }
        val target = if (refresh) {
            File(folder, ARCHIVE_LIST_REFRESH).also { staged -> cleanStagedList(staged) }
        } else {
            list
        }
        val entry = Listing(askedBy = run, refresh = refresh)
        listing[t.id] = entry
        setStep(t.id, DownloadStep.FindingPosts(found = 0))
        scope.launch {
            val (proceed, deleteBeforeStart) = synchronized(lockOf(t.id)) {
                if (stillRunning(t.id, entry.askedBy)) {
                    true to false
                } else {
                    listing.remove(t.id, entry)
                    false to entry.deleteFolder
                }
            }
            if (!proceed) {
                if (refresh) cleanStagedList(target)
                if (deleteBeforeStart) finishDeferredListingDelete(t, entry, folder)
                return@launch
            }
            try {
                lister.list(t.url, target, stop) { found ->
                    setStep(t.id, DownloadStep.FindingPosts(found))
                }
            } catch (e: CancellationException) {
                if (refresh) cleanStagedList(target)
                val shouldDelete = synchronized(lockOf(t.id)) {
                    listing.remove(t.id, entry)
                    entry.deleteFolder
                }
                if (shouldDelete) finishDeferredListingDelete(t, entry, folder)
                throw e
            } catch (e: Exception) {
                if (refresh) cleanStagedList(target)
                val (activeRun, shouldDelete) = synchronized(lockOf(t.id)) {
                    listing.remove(t.id, entry)
                    val active = if (coroutineContext.isActive && stillRunning(t.id, entry.askedBy)) entry.askedBy else null
                    active to entry.deleteFolder
                }
                if (shouldDelete) {
                    finishDeferredListingDelete(t, entry, folder)
                    return@launch
                }
                if (activeRun != null) {
                    if (networkMonitor != null && DownloadError.from(e) is DownloadError.Network) {
                        dropped(t.id, activeRun) { failRun(t.id, activeRun, e) }
                    } else {
                        failRun(t.id, activeRun, e)
                    }
                }
                return@launch
            }
            // No list means a pause or cancel stopped the listing. If it was resumed in the meantime, list again.
            val shouldDelete = synchronized(lockOf(t.id)) {
                listing.remove(t.id, entry)
                val active = !entry.deleteFolder && coroutineContext.isActive && stillRunning(t.id, entry.askedBy)
                if (!active) {
                    if (refresh) cleanStagedList(target)
                } else if (refresh) {
                    if (target.exists()) {
                        try {
                            ArchiveEntry.mergeRefresh(folder, list, target, SKIPPED_SUFFIX)
                            archiveListFreshness[t.id] = ArchiveRunList(entry.askedBy, ArchiveListFreshness.Refreshed)
                            archiveDeferredRefusals.remove(t.id)
                            runArchive(t.id, entry.askedBy)
                        } catch (e: Exception) {
                            cleanStagedList(target)
                            failRun(t.id, entry.askedBy, e)
                        }
                    } else {
                        cleanStagedList(target)
                        listArchive(t, entry.askedBy, folder, list, refresh = true)
                    }
                } else {
                    runArchive(t.id, entry.askedBy)
                }
                entry.deleteFolder
            }
            if (shouldDelete) finishDeferredListingDelete(t, entry, folder)
        }
    }

    private fun cleanStagedList(staged: File) {
        staged.delete()
        File(staged.path + ".partial").delete()
    }

    private fun finishDeferredListingDelete(t: DownloadTask, entry: Listing, folder: File) {
        runCatching { folder.deleteRecursively() }
        val releaseNow = synchronized(lockOf(t.id)) {
            entry.folderDeleted = true
            !entry.deleteInProgress
        }
        if (releaseNow) {
            t.filePath?.let { releaseReservedPath(File(it)) }
        }
    }

    /** Fetches one file of an archive into `<name>.part`, renames it once whole, then goes back for the next. */
    private fun fetchArchiveEntry(t: DownloadTask, run: Long, folder: File, entry: ArchiveEntry) {
        val whole = File(folder, entry.name)
        val part = File(folder, entry.name + PART_SUFFIX)
        // Never the browser's cookies: an archive uses the person's sign-in only for listing, and only if chosen.
        val headers = headersFor(entry.headers, t.pageUrl)
        val bytesBefore = folderBytes(folder) - part.length()
        downloader.start(
            taskId = t.id,
            url = entry.url,
            saveFile = part,
            userAgent = headers.userAgent,
            cookies = headers.cookies,
            referer = headers.referer,
            fromBytes = part.length(),
            onProgress = { downloaded, _ -> progress(t.id, bytesBefore + downloaded, null) },
            onComplete = { result ->
                result.fold(
                    onSuccess = {
                        withRun(t.id, run) {
                            archiveFailures.remove(t.id)
                            if (part.renameTo(whole)) runArchive(t.id, run)
                            else failRun(t.id, run, IOException("Couldn't keep the downloaded file"))
                        }
                    },
                    onFailure = { error -> afterArchiveFileFailed(t.id, run, folder, entry, error) },
                )
            },
        )
    }

    /**
     * One file of an archive failed. A file the site no longer has is left out at once. Anything that may pass
     * (a dropped connection, a busy or overloaded server, an unexplained failure) is asked for again after a
     * wait, a few times. After that, a connection or server that is still failing stops the archive so the
     * person can retry later; a file that keeps failing by itself is left out, so one bad file never holds up
     * the rest. Left-out files are named in the archive's note.
     */
    private fun afterArchiveFileFailed(id: Long, run: Long, folder: File, entry: ArchiveEntry, error: Throwable) {
        withRun(id, run) {
            val kind = DownloadError.from(error)
            if (kind is DownloadError.StorageFull) {
                archiveFailures.remove(id)
                failRun(id, run, error)
                return@withRun
            }
            if (kind.isDenied) {
                archiveFailures.remove(id)
                File(folder, entry.name + PART_SUFFIX).delete()
                when (archiveFreshnessOf(id, run)) {
                    ArchiveListFreshness.Initial -> {
                        val task = find(id) ?: return@withRun
                        listArchive(task, run, folder, File(folder, ARCHIVE_LIST), refresh = true)
                    }
                    ArchiveListFreshness.Refreshed -> {
                        val bucket = archiveDeferredRefusals[id]?.takeIf { it.run == run }
                            ?: DeferredRefusals(run).also { archiveDeferredRefusals[id] = it }
                        bucket.names += entry.name
                        runArchive(id, run)
                    }
                }
                return@withRun
            }
            // Offline, the files wait for the connection; a network error while online is retried as before.
            if (networkMonitor != null && kind is DownloadError.Network && !networkMonitor.isCurrentlyOnline()) {
                archiveRetries.remove(id)?.cancel()
                waitForNetwork(id, run)
                return@withRun
            }
            if (!isGone(error) && kind.retryable) {
                if (networkMonitor != null && !networkMonitor.isCurrentlyOnline()) {
                    archiveRetries.remove(id)?.cancel()
                    waitForNetwork(id, run)
                    return@withRun
                }
                val failures = (archiveFailures[id]?.takeIf { it.first == entry.name }?.second ?: 0) + 1
                val wait = archiveRetryDelaysMillis.getOrNull(failures - 1)
                if (wait != null) {
                    archiveFailures[id] = entry.name to failures
                    val retryJob = scope.launch(start = CoroutineStart.LAZY) {
                        delay(wait)
                        onArchiveRetryWaking(id)
                        val myJob = coroutineContext[Job]
                        withRun(id, run) {
                            if (!isActive || archiveRetries[id] !== myJob) return@withRun
                            archiveRetries.remove(id, myJob)
                            if (networkMonitor?.isCurrentlyOnline() == false) {
                                waitForNetwork(id, run)
                            } else {
                                runArchive(id, run)
                            }
                        }
                    }
                    archiveRetries.put(id, retryJob)?.cancel()
                    retryJob.invokeOnCompletion { archiveRetries.remove(id, retryJob) }
                    retryJob.start()
                    return@withRun
                }
                val serverBusy = (kind as? DownloadError.HttpStatus)?.code?.let { it == 429 || it >= 500 } == true
                if (kind is DownloadError.Network || serverBusy) {
                    archiveFailures.remove(id)
                    failRun(id, run, error)
                    return@withRun
                }
            }
            archiveFailures.remove(id)
            File(folder, entry.name + PART_SUFFIX).delete()
            File(folder, entry.name + SKIPPED_SUFFIX).createNewFile()
            runArchive(id, run)
        }
    }

    /** Called inside [packNow] while `<output>.zipping` is open for writing; tests inject mid-pack races here. */
    @VisibleForTesting
    internal var onArchivePackWriting: (Long) -> Unit = {}

    /**
     * A ZIP pack of an archive under way: the run that last asked for it ([askedBy]), whose result it is.
     * Read, updated, and its place in [packs] changed only under [lockOf] for that archive.
     */
    private class Pack(var askedBy: Long, var job: Job? = null)

    /** The ZIP pack under way for each archive, so a resume adopts the running one rather than starting a second. */
    private val packs = ConcurrentHashMap<Long, Pack>()

    /**
     * Packs every fetched file into the ZIP, names the ones that could not be fetched, tidies up, and completes.
     * Like [joinTracks], only one packer writes `<output>.zipping` at a time: a pause and resume while packing
     * adopts the active [Pack] instead of launching a second writer, and a pause, cancel, or delete takes effect
     * when the packer finishes by discarding `<output>.zipping` while keeping `.items/` intact. The ZIP is [into], or else
     * the download's own file.
     */
    private fun packArchive(id: Long, run: Long, folder: File, names: List<String>, into: File? = null) {
        synchronized(lockOf(id)) {
            if (!stillRunning(id, run)) return
            packs[id]?.let {
                it.askedBy = run
                return
            }
            val pack = Pack(askedBy = run)
            packs[id] = pack
            pack.job = scope.launch { packNow(id, pack, folder, names, into) }
        }
    }

    @VisibleForTesting
    internal var beforeArchivePackStart: (Long) -> Unit = {}

    private suspend fun packNow(id: Long, pack: Pack, folder: File, names: List<String>, into: File?) {
        beforeArchivePackStart(id)
        val output = synchronized(lockOf(id)) {
            val file = if (stillRunning(id, pack.askedBy)) into ?: find(id)?.filePath?.let(::File) else null
            if (file == null) packs.remove(id, pack)
            file
        } ?: return
        val packing = File("${output.path}$ZIPPING_SUFFIX")
        var stoppedEarly = false
        val failure = try {
            ZipOutputStream(packing.outputStream().buffered()).use { zip ->
                onArchivePackWriting(id)
                // Pictures and videos are compressed already; storing them as they are is faster and no bigger.
                zip.setLevel(Deflater.NO_COMPRESSION)
                val missing = mutableListOf<String>()
                for (name in names) {
                    if (!synchronized(lockOf(id)) { stillRunning(id, pack.askedBy) }) {
                        stoppedEarly = true
                        break
                    }
                    val file = File(folder, name)
                    if (!file.exists()) {
                        missing += name
                        continue
                    }
                    zip.putNextEntry(ZipEntry(name).apply { time = file.lastModified() })
                    file.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
                if (!stoppedEarly && missing.isNotEmpty()) {
                    if (!synchronized(lockOf(id)) { stillRunning(id, pack.askedBy) }) {
                        stoppedEarly = true
                    } else {
                        zip.putNextEntry(ZipEntry(NOT_SAVED_NOTE))
                        zip.write(
                            ("Chaya couldn't save these: the site no longer had them, or would not send them.\n\n" +
                                missing.joinToString("\n") + "\n").toByteArray()
                        )
                        zip.closeEntry()
                    }
                }
            }
            null
        } catch (e: CancellationException) {
            packing.delete()
            synchronized(lockOf(id)) { packs.remove(id, pack) }
            throw e
        } catch (e: Exception) {
            e
        }
        val committed = synchronized(lockOf(id)) {
            packs.remove(id, pack)
            when {
                !stillRunning(id, pack.askedBy) -> {
                    packing.delete()
                    false
                }
                stoppedEarly -> {
                    packing.delete()
                    packArchive(id, pack.askedBy, folder, names, into)
                    false
                }
                failure != null -> {
                    // The fetched files stay, so a retry only packs them again.
                    packing.delete()
                    failRun(id, pack.askedBy, failure)
                    false
                }
                else -> {
                    output.delete()
                    if (packing.renameTo(output)) {
                        val length = output.length()
                        commitCompletedLocked(id) {
                            it.copy(
                                fileName = output.name,
                                filePath = output.absolutePath,
                                mimeType = ARCHIVE_MIME,
                                downloadedBytes = length,
                                totalBytes = length,
                            )
                        }
                    } else {
                        packing.delete()
                        failRun(id, pack.askedBy, IOException("Couldn't keep the archive"))
                        false
                    }
                }
            }
        }
        if (committed) {
            persist(id)
            folder.deleteRecursively()
            find(id)?.takeIf { it.isTorrent }?.let(::tidyTorrent)
            launchGalleryExport(id)
        }
    }

    /** Stops whatever an archive is doing: the file being fetched, or the listing, which checks for a stop file. */
    private fun stopArchive(t: DownloadTask) {
        archiveRetries.remove(t.id)?.cancel()
        downloader.cancel(t.id)
        archiveFolder(t)?.let { runCatching { File(it, ARCHIVE_STOP).createNewFile() } }
    }

    /** Per archive: the file it is fetching and how many times that file has failed on the way. */
    private val archiveFailures = java.util.concurrent.ConcurrentHashMap<Long, Pair<String, Int>>()

    /** Per archive: a wait before asking for a failed file again, which a pause, cancel or delete stops. */
    private val archiveRetries = java.util.concurrent.ConcurrentHashMap<Long, Job>()

    /** Freshness of an archive's `list.jsonl` in the current run. */
    private enum class ArchiveListFreshness {
        /** The list from the start of the run (freshly listed when none existed, or reused from disk). */
        Initial,
        /** Re-listed once in this run after an expired-address refusal or on Try again. */
        Refreshed,
    }

    private data class ArchiveRunList(val run: Long, val freshness: ArchiveListFreshness)

    /** Per-run archive list freshness, read and mutated only under [lockOf] for that archive. */
    private val archiveListFreshness = ConcurrentHashMap<Long, ArchiveRunList>()

    private fun archiveFreshnessOf(id: Long, run: Long): ArchiveListFreshness =
        archiveListFreshness[id]?.takeIf { it.run == run }?.freshness ?: ArchiveListFreshness.Initial

    private data class DeferredRefusals(val run: Long, val names: MutableSet<String> = LinkedHashSet())

    /**
     * Post-refresh HTTP 401/403 refusals deferred until the fetch pass finishes, so an interruption (pause, cancel,
     * delete, or transient network error) never leaks permanent `.gone` markers onto disk. Guarded by [lockOf].
     */
    private val archiveDeferredRefusals = ConcurrentHashMap<Long, DeferredRefusals>()

    /**
     * A profile listing under way for an archive: the run that last asked for it ([askedBy]), whether it is a
     * staged relist ([refresh]), and whether [deleteTaskNow] deferred deleting its `.items/` folder until the listing
     * exits so the stop file stays on disk. Read, updated, and its place in [listing] changed only under [lockOf]
     * for that archive.
     */
    private class Listing(
        var askedBy: Long,
        val refresh: Boolean = false,
        var deleteFolder: Boolean = false,
        var deleteInProgress: Boolean = false,
        var folderDeleted: Boolean = false,
    )

    /** Archives whose contents are being listed right now, guarded by [lockOf] for each archive id. */
    private val listing = ConcurrentHashMap<Long, Listing>()

    private fun archiveFolder(t: DownloadTask): File? =
        t.filePath?.let { File("$it$ITEMS_SUFFIX").apply { mkdirs() } }

    private fun folderBytes(folder: File): Long =
        folder.listFiles()?.filter {
            it.isFile &&
                it.name != ARCHIVE_LIST &&
                it.name != ARCHIVE_LIST_REFRESH &&
                it.name != ARCHIVE_STOP &&
                !it.name.endsWith(".partial") &&
                !it.name.endsWith(".merged")
        }?.sumOf { it.length() } ?: 0L

    /**
     * Shows [step] on a task that is still downloading. Atomic, so a report racing a pause cannot write a step back
     * onto a task that has stopped.
     */
    private fun setStep(id: Long, step: DownloadStep) {
        val transfer = isTransferStep(step)
        if (!transfer) speedSamples.remove(id)
        _downloads.update { tasks ->
            tasks.map {
                if (it.id == id && it.state == DownloadState.DOWNLOADING) {
                    if (transfer) it.copy(step = step) else it.copy(step = step, bytesPerSecond = 0L)
                } else {
                    it
                }
            }
        }
    }

    /** The site answered that the file is not there (any more), rather than that something failed on the way. */
    private fun isGone(error: Throwable): Boolean {
        val code = (DownloadError.from(error) as? DownloadError.HttpStatus)?.code ?: return false
        return code in GONE_CODES
    }

    // ------------------------------------------------------------------ //
    // Streams saved as files
    // ------------------------------------------------------------------ //

    /** Single-value lifecycle phase for an in-flight stream MP4 export; mutated only under [lockOf]. */
    private enum class ExportPhase { RUNNING, STOPPING, DELETING }

    /**
     * Per-task MP4 export handle, synchronized under [lockOf] (matching [Join] and [Pack]).
     * Kept in [savingAsFile] across [ExportPhase.STOPPING] and [ExportPhase.DELETING] until [job] has wound down.
     */
    private class Saving(
        var phase: ExportPhase = ExportPhase.RUNNING,
        var job: Job? = null,
        var stopJob: Job? = null,
        var partial: File? = null,
    )

    /** Exports running or unwinding now, by task, so a pause, cancel, retry or delete coordinates cleanly. */
    private val savingAsFile = ConcurrentHashMap<Long, Saving>()
    private val savingToken = AtomicLong(0)

    /** Called by [saveStreamAsFile] right after [StreamExporter.export] returns and before finalization takes the lock. */
    @VisibleForTesting
    internal var beforeSaveFinalize: (Long) -> Unit = {}

    /** Called right before [deleteStreamFor] removes a task's Media3 cached stream. */
    @VisibleForTesting
    internal var onDeleteStream: (Long) -> Unit = {}

    private var browserExporter: StreamExporter? = null
    private var engineExporter: StreamExporter? = null

    private fun exporterFor(task: DownloadTask): StreamExporter {
        streamExporter?.let { return it }
        return if (task.usesCookieFreeStreamDownloader()) {
            engineExporter ?: Media3StreamExporter(context, obtainStreamDownloader(cookieFree = true))
                .also { engineExporter = it }
        } else {
            browserExporter ?: Media3StreamExporter(context, obtainStreamDownloader(cookieFree = false))
                .also { browserExporter = it }
        }
    }

    /** Media3 has every piece of a stream: save it as a file. */
    @VisibleForTesting
    internal fun streamCompleted(id: Long) = startSavingAsFile(id)

    /**
     * Saves a finished stream that lives only in the cache as an MP4 file: the card's *Save as MP4*, for streams
     * downloaded before Chaya did this itself or whose saving failed.
     */
    fun saveAsFile(id: Long) {
        runAfterRestore {
            val shouldStart = synchronized(lockOf(id)) {
                val t = find(id) ?: return@synchronized false
                t.canSaveAsFile || (t.isStream && t.filePath == null && savingAsFile[id]?.phase == ExportPhase.STOPPING)
            }
            if (shouldStart) startSavingAsFile(id)
        }
    }

    private fun startSavingAsFile(id: Long) {
        var toStart: Job? = null
        val waitFor: Job? = synchronized(lockOf(id)) {
            val existing = savingAsFile[id]
            when (existing?.phase) {
                null -> {
                    val handle = Saving(ExportPhase.RUNNING)
                    val job = scope.launch(start = CoroutineStart.LAZY) { saveStreamAsFile(id, handle) }
                    handle.job = job
                    savingAsFile[id] = handle
                    toStart = job
                    null
                }
                ExportPhase.RUNNING, ExportPhase.DELETING -> null
                ExportPhase.STOPPING -> existing.stopJob ?: existing.job
            }
        }
        toStart?.start()
        if (waitFor != null) {
            scope.launch {
                waitFor.join()
                val nextJob = synchronized(lockOf(id)) {
                    val t = find(id) ?: return@synchronized null
                    if (!t.isStream || t.filePath != null || savingAsFile[id] != null) return@synchronized null
                    val handle = Saving(ExportPhase.RUNNING)
                    val job = scope.launch(start = CoroutineStart.LAZY) { saveStreamAsFile(id, handle) }
                    handle.job = job
                    savingAsFile[id] = handle
                    job
                }
                nextJob?.start()
            }
        }
    }

    /**
     * Exports the cached stream to `<base>.task-<id>-<token>.mp4.saving`, renames it once Media3 is done and the file
     * checks out, removes the cached copy and completes the task with the file, which then goes to Movies like any
     * other download. Whatever goes wrong, the cached copy stays, so the stream still plays and can be saved again.
     */
    private suspend fun saveStreamAsFile(id: Long, handle: Saving) {
        val reserved = mutableListOf<File>()
        // Once each: a name given back may be another download's a moment later
        fun giveNamesBack() {
            reserved.forEach(::releaseReservedPath)
            reserved.clear()
        }
        var committedExporter: StreamExporter? = null
        try {
            ready.await()
            val t = synchronized(lockOf(id)) {
                if (savingAsFile[id] !== handle || handle.phase != ExportPhase.RUNNING) return@synchronized null
                find(id)
            } ?: return
            val activeExporter = exporterFor(t)
            val cached = activeExporter.cachedBytes(id)
            if (cached == null) {
                finishKeepInCache(id, handle, "Plays in Chaya · not all of it is downloaded, so it can't be saved as MP4")
                return
            }
            // Both copies exist for a while: the cached pieces and the new file.
            if (freeBytes(saveDir) < cached + MIN_FREE_BYTES_TO_START) {
                finishKeepInCache(id, handle, "Plays in Chaya · not enough space to save it as MP4")
                return
            }
            val base = sanitize(t.fileName.substringBeforeLast('.').ifBlank { "video" })
            val output = reserveFileName("$base.mp4")
            reserved += output
            val partial = File(saveDir, "$base.task-$id-${savingToken.incrementAndGet()}.mp4$SAVING_SUFFIX")
            val entered = synchronized(lockOf(id)) {
                if (savingAsFile[id] !== handle || handle.phase != ExportPhase.RUNNING) return@synchronized false
                val latest = find(id) ?: return@synchronized false
                handle.partial = partial
                apply(latest.copy(state = DownloadState.DOWNLOADING, step = DownloadStep.SavingAsMp4(0f), saveNote = null, error = null))
                true
            }
            if (!entered) return
            ensureServiceRunning()
            val result = try {
                activeExporter.export(id, partial) { fraction ->
                    synchronized(lockOf(id)) {
                        if (savingAsFile[id] === handle && handle.phase == ExportPhase.RUNNING) {
                            find(id)?.takeIf { it.step is DownloadStep.SavingAsMp4 }?.let { current ->
                                apply(current.copy(step = DownloadStep.SavingAsMp4(fraction)))
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                partial.delete()
                throw e
            } catch (e: Exception) {
                partial.delete()
                val stillRunning = synchronized(lockOf(id)) {
                    savingAsFile[id] === handle && handle.phase == ExportPhase.RUNNING
                }
                if (stillRunning) {
                    // Why, in Diagnostics: a stream that a server answered with a decoy or an error reads as a failed save.
                    eventLog?.record(
                        ChayaEvent.CaughtException(
                            tag = "stream-save",
                            message = ChayaEvent.scrubbedText(
                                "task $id, $cached bytes downloaded: ${e::class.simpleName}: ${e.message}" +
                                    (e.cause?.let { " (cause ${it::class.simpleName}: ${it.message})" } ?: ""),
                            ).take(600),
                        ),
                    )
                    // Before it is said: downloaded again on seeing that, the video would be "Clip (2)" for nothing
                    giveNamesBack()
                    finishKeepInCache(id, handle, "Plays in Chaya · couldn't save it as MP4")
                }
                return
            }
            beforeSaveFinalize(id)
            var persistFailure = false
            val committed = synchronized(lockOf(id)) {
                // Nothing was renamed to [target] yet: a file there now is another download's, so only the partial goes.
                if (savingAsFile[id] !== handle || handle.phase != ExportPhase.RUNNING || !coroutineContext.isActive) {
                    partial.delete()
                    return@synchronized false
                }
                if (find(id) == null) {
                    partial.delete() // deleted while it was being saved
                    savingAsFile.remove(id, handle)
                    return@synchronized false
                }
                // A sound-only stream is an M4A, not a video.
                val target = if (result.hasVideo) {
                    output
                } else {
                    reserveFileName(output.nameWithoutExtension + ".m4a").also { reserved += it }
                }
                if (!partial.renameTo(target)) {
                    partial.delete()
                    giveNamesBack()
                    persistFailure = keepInCacheLocked(id, "Plays in Chaya · couldn't keep the MP4")
                    savingAsFile.remove(id, handle)
                    return@synchronized false
                }
                // Before it shows as saved: the MP4 name was not needed, and nothing is left under it
                if (target != output && reserved.remove(output)) releaseReservedPath(output)
                val length = target.length()
                val ok = commitCompletedLocked(id) {
                    it.copy(
                        fileName = target.name,
                        filePath = target.absolutePath,
                        mimeType = if (result.hasVideo) "video/mp4" else "audio/mp4",
                        downloadedBytes = length,
                        totalBytes = length,
                        saveNote = if (result.reencoded) "re-encoded to fit MP4" else null,
                    )
                }
                savingAsFile.remove(id, handle)
                ok
            }
            if (!committed) {
                giveNamesBack()
                if (persistFailure) persist(id)
                return
            }
            committedExporter = activeExporter
        } finally {
            giveNamesBack()
            synchronized(lockOf(id)) {
                if (savingAsFile[id] === handle && handle.phase == ExportPhase.RUNNING) {
                    savingAsFile.remove(id, handle)
                }
            }
        }
        // Committed COMPLETED with filePath and step = null: persist to Room before removing the cached stream.
        withContext(NonCancellable) {
            persist(id)
            runCatching { committedExporter.removeCached(id) }
            launchGalleryExport(id)
        }
    }

    /** Leaves a finished stream in the cache under [lockOf], saying why it is not a file. */
    private fun keepInCacheLocked(id: Long, note: String): Boolean {
        val t = find(id) ?: return false
        val kept = t.copy(
            state = DownloadState.COMPLETED,
            step = null,
            saveNote = note,
            error = null,
            updatedAt = System.currentTimeMillis(),
        )
        apply(kept)
        return true
    }

    /** Atomically records a failed/skipped export in cache if [handle] still owns [id], then persists outside the lock. */
    private suspend fun finishKeepInCache(id: Long, handle: Saving, note: String) {
        val updated = synchronized(lockOf(id)) {
            if (savingAsFile[id] !== handle || handle.phase != ExportPhase.RUNNING) return@synchronized false
            val changed = keepInCacheLocked(id, note)
            savingAsFile.remove(id, handle)
            changed
        }
        if (updated) persist(id)
    }

    /** Stops a stream being saved as a file, if one is; it stays in the cache, still playable. */
    private fun stopSavingAsFile(id: Long): Boolean {
        val stopJob: Job = synchronized(lockOf(id)) {
            val handle = savingAsFile[id] ?: return false
            when (handle.phase) {
                ExportPhase.STOPPING, ExportPhase.DELETING -> return true
                ExportPhase.RUNNING -> {
                    handle.phase = ExportPhase.STOPPING
                    handle.job?.cancel()
                    val job = scope.launch(start = CoroutineStart.LAZY) {
                        handle.job?.join()
                        val updated = synchronized(lockOf(id)) {
                            if (savingAsFile[id] !== handle || handle.phase == ExportPhase.DELETING) {
                                return@synchronized false
                            }
                            val current = find(id)
                            val alreadySaved = current == null || (current.state == DownloadState.COMPLETED && current.filePath != null)
                            val changed = if (!alreadySaved) {
                                keepInCacheLocked(id, "Plays in Chaya · saving as MP4 was stopped")
                            } else {
                                false
                            }
                            savingAsFile.remove(id, handle)
                            changed
                        }
                        if (updated) persist(id)
                    }
                    handle.stopJob = job
                    job
                }
            }
        }
        stopJob.start()
        return true
    }

    // ------------------------------------------------------------------ //
    // State transitions
    // ------------------------------------------------------------------ //

    /**
     * Atomically commits download [id] to [DownloadState.COMPLETED] in memory on top of the latest task snapshot.
     * Must be called while holding [lockOf]. Returns true if the task existed and was committed.
     */
    private fun commitCompletedLocked(
        id: Long,
        transform: (DownloadTask) -> DownloadTask = { it },
    ): Boolean {
        val current = find(id) ?: return false
        val prepared = transform(current)
        val total = prepared.totalBytes?.takeIf { it > 0 } ?: prepared.downloadedBytes
        val finished = prepared.copy(
            state = DownloadState.COMPLETED,
            step = null,
            error = null,
            totalBytes = total,
            downloadedBytes = prepared.downloadedBytes.takeIf { it > 0 } ?: total,
            updatedAt = System.currentTimeMillis(),
        )
        refreshedRuns.remove(id)
        archiveListFreshness.remove(id)
        archiveDeferredRefusals.remove(id)
        apply(finished)
        return true
    }

    /**
     * Exports a committed [DownloadState.COMPLETED] download to public storage asynchronously. Tracked per task so
     * [deleteTask] cancels it and deletes any MediaStore entry it created; updates only [DownloadTask.exportedUri]
     * on the latest task state so concurrent updates (such as [updateSubtitlePipeline]) survive.
     */
    private fun launchGalleryExport(id: Long) {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val current = find(id) ?: return@launch
            if (current.state != DownloadState.COMPLETED || current.exportedUri != null || current.isOwn) return@launch
            // The copy runs to the end even when a delete cancels it: MediaStore's copy cannot be interrupted, and a
            // cancelled withContext would drop the Uri it made, leaving the copy in the gallery. Checked below instead.
            val exported = try {
                withContext(NonCancellable) { exportToPublicStorage(current) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            } ?: return@launch

            val myJob = coroutineContext[Job]
            val kept = synchronized(lockOf(id)) {
                val latest = find(id)
                if (latest == null || latest.state != DownloadState.COMPLETED || !coroutineContext.isActive || galleryExports[id] != myJob) {
                    false
                } else {
                    apply(latest.copy(exportedUri = exported))
                    true
                }
            }
            if (kept) {
                persist(id)
            } else {
                galleryExporter.delete(exported)
            }
        }
        if (galleryExports.putIfAbsent(id, job) != null) {
            job.cancel()
            return
        }
        job.invokeOnCompletion { galleryExports.remove(id, job) }
        job.start()
    }

    /** Routes HTTP transfer failures: network drops enter WAITING_FOR_NETWORK when a monitor is active. */
    private fun handleHttpFailure(id: Long, run: Long, error: Throwable) {
        if (networkMonitor != null && DownloadError.from(error) is DownloadError.Network) {
            dropped(id, run) { failRun(id, run, error) }
        } else {
            failRun(id, run, error)
        }
    }

    /**
     * A transfer of [run] ended on a network error. It waits for the connection only when the phone has lost it, or
     * loses it within [OFFLINE_SETTLE_MILLIS] (the transfer often hears first). A timeout, refusal or reset while the
     * phone stays online is the site's: it [fail]s as before, with Try again, rather than wait for a reconnect that
     * never comes.
     */
    private fun dropped(id: Long, run: Long, fail: () -> Unit) {
        val monitor = networkMonitor ?: return fail()
        if (!monitor.isCurrentlyOnline()) return waitForNetwork(id, run)
        scope.launch {
            val offline = withTimeoutOrNull(OFFLINE_SETTLE_MILLIS) { monitor.isOnline.first { !it } } != null
            // The person may have paused, cancelled or restarted it meanwhile: what they did stands.
            if (runOf(id) != run || find(id)?.state != DownloadState.DOWNLOADING) return@launch
            if (offline) waitForNetwork(id, run) else fail()
        }
    }

    /** Called right after an archive retry wait elapses and before it acquires [lockOf]; tests inject races here. */
    @VisibleForTesting
    internal var onArchiveRetryWaking: (Long) -> Unit = {}

    /** Called right before [waitForNetwork] acquires [lockOf]; tests inject reconnect or pause/cancel races here. */
    @VisibleForTesting
    internal var onBeforeWaitForNetwork: (Long) -> Unit = {}

    /**
     * Moves an active download to [DownloadState.WAITING_FOR_NETWORK], preserving partial files and
     * [PieceLog] records so it can resume automatically when validated connectivity returns.
     */
    @VisibleForTesting
    internal fun waitForNetwork(id: Long, run: Long? = null, autoResumeIfOnline: Boolean = true) {
        onBeforeWaitForNetwork(id)
        var shouldResume = false
        var waitRun = 0L
        val transitioned = synchronized(lockOf(id)) {
            val current = find(id) ?: return@synchronized false
            if (current.state != DownloadState.DOWNLOADING) return@synchronized false
            if (run != null && runOf(id) != run) return@synchronized false
            val savedBytes = if (current.isStream) {
                current.downloadedBytes
            } else {
                partialBytes(current).coerceAtLeast(current.downloadedBytes)
            }
            archiveListFreshness.remove(id)
            archiveDeferredRefusals.remove(id)
            apply(
                current.copy(
                    state = DownloadState.WAITING_FOR_NETWORK,
                    downloadedBytes = savedBytes,
                    error = null,
                    updatedAt = System.currentTimeMillis(),
                )
            )
            waitRun = runOf(id)
            shouldResume = autoResumeIfOnline && networkMonitor?.isCurrentlyOnline() == true
            true
        }
        if (transitioned) {
            scope.launch {
                persist(id)
                if (shouldResume) {
                    resumeDownloadInternal(id, onlyIfWaiting = true, expectedRun = waitRun)
                }
            }
        }
    }

    /** Pauses pending archive fixed-timer retry waits while offline so retries do not burn through attempts. */
    private fun pauseOfflineArchiveRetries() {
        val ids = archiveRetries.keys.toList()
        for (id in ids) {
            synchronized(lockOf(id)) {
                archiveRetries.remove(id)?.cancel()
                val current = find(id)
                if (current != null && current.isArchive && current.state == DownloadState.DOWNLOADING) {
                    downloader.cancel(id)
                    waitForNetwork(id)
                }
            }
        }
    }

    /**
     * Resumes all tasks waiting for connectivity once validated internet returns. Told late, the connection may be
     * gone again: they go on waiting, and the next one tells ([AndroidNetworkMonitor] leaves its debounce between).
     */
    private suspend fun resumeWaitingTasks() {
        ready.await()
        if (networkMonitor?.isCurrentlyOnline() != true) return
        val waiting = _downloads.value.filter { it.state == DownloadState.WAITING_FOR_NETWORK }
        for (task in waiting) {
            resumeDownloadInternal(task.id, onlyIfWaiting = true, expectedRun = null)
        }
    }

    /** Marks a stream task active again when Media3 resumes it natively after connectivity returns. */
    @VisibleForTesting
    internal fun onStreamWaitingForNetwork(taskId: Long) {
        waitForNetwork(taskId, autoResumeIfOnline = false)
    }

    @VisibleForTesting
    internal fun onStreamResumedFromNetwork(taskId: Long) {
        val transitioned = synchronized(lockOf(taskId)) {
            val current = find(taskId) ?: return@synchronized false
            if (current.state != DownloadState.WAITING_FOR_NETWORK) return@synchronized false
            apply(
                current.copy(
                    state = DownloadState.DOWNLOADING,
                    error = null,
                    updatedAt = System.currentTimeMillis(),
                )
            )
            true
        }
        if (transitioned) {
            ensureServiceRunning()
            scope.launch { persist(taskId) }
        }
    }

    // ------------------------------------------------------------------ //
    // Storage pre-flight (Phase 3.2)
    // ------------------------------------------------------------------ //

    /**
     * Refuses a brand-new download when the device is already too full to
     * plausibly hold it. Fails the task immediately with StorageFull so the
     * user can free space and try again, instead of starting a transfer doomed
     * to die mid-way.
     */
    private suspend fun checkStorageForNewDownload(id: Long, media: DetectedMedia): Boolean {
        if (freeBytes(saveDir) >= MIN_FREE_BYTES_TO_START) return true
        val task = DownloadTask(
            id = id,
            url = media.url,
            pageUrl = media.requestPage,
            fileName = sanitizeKeepingExtension(fileNameForMedia(media)),
            mimeType = media.mimeType,
            state = DownloadState.FAILED,
            error = DownloadError.StorageFull,
            title = media.title,
            thumbnailUrl = media.thumbnailUrl,
            qualityHeight = media.qualityHeight,
        )
        dao.insert(DownloadEntity.fromTask(task))
        append(task)
        return false
    }

    /**
     * Same guard on resume/retry: a paused task from better days must not
     * restart into a full disk either.
     */
    private suspend fun checkStorageForResume(
        t: DownloadTask,
        startRun: Long,
        onlyIfWaiting: Boolean = false,
    ): Boolean {
        if (freeBytes(saveDir) >= MIN_FREE_BYTES_TO_START) return true
        // Failed as it is now, and only while it still waits to be resumed in the same run: a pause, cancel,
        // or another tap that ran meanwhile owns the download and must not be overwritten with StorageFull.
        val failed = synchronized(lockOf(t.id)) {
            if (runOf(t.id) != startRun) return@synchronized false
            val now = find(t.id)?.takeIf {
                if (onlyIfWaiting) it.state == DownloadState.WAITING_FOR_NETWORK else it.state.canResume
            } ?: return@synchronized false
            val failed = now.copy(state = DownloadState.FAILED, error = DownloadError.StorageFull)
            apply(failed.copy(updatedAt = System.currentTimeMillis()))
            true
        }
        if (failed) persist(t.id)
        return false
    }

    // ---- progress ---- //

    private fun progress(id: Long, downloadedBytes: Long, totalBytes: Long?) {
        val current = find(id)
        val speed = if (current != null && current.state == DownloadState.DOWNLOADING && isTransferStep(current.step)) {
            sampleSpeed(id, downloadedBytes)
        } else {
            0L
        }
        _downloads.update { list ->
            list.map {
                if (it.id == id) {
                    val liveSpeed = if (it.state == DownloadState.DOWNLOADING && isTransferStep(it.step)) speed else 0L
                    it.copy(downloadedBytes = downloadedBytes, totalBytes = totalBytes, bytesPerSecond = liveSpeed)
                } else {
                    it
                }
            }
        }
    }

    private fun sampleSpeed(id: Long, downloadedBytes: Long): Long {
        val now = nowMillis()
        val updated = speedSamples.compute(id) { _, prev ->
            if (prev == null || downloadedBytes < prev.bytes || now < prev.timeMillis) {
                SpeedSample(downloadedBytes, now, 0L)
            } else {
                val elapsed = now - prev.timeMillis
                if (elapsed < MIN_SPEED_WINDOW_MS) {
                    prev
                } else {
                    val deltaBytes = downloadedBytes - prev.bytes
                    val instant = (deltaBytes * 1000.0 / elapsed).roundToLong()
                    val smoothed = if (prev.smoothedBytesPerSecond == 0L) {
                        instant
                    } else {
                        (SPEED_EMA_ALPHA * instant + (1.0 - SPEED_EMA_ALPHA) * prev.smoothedBytesPerSecond).roundToLong()
                    }
                    SpeedSample(downloadedBytes, now, smoothed)
                }
            }
        }
        watchForStalls()
        return updated?.smoothedBytesPerSecond ?: 0L
    }

    /**
     * A speed changes only when bytes arrive, so a transfer that stalls (a dead connection, a server that stopped
     * sending) would go on showing its last speed, and a time left that never comes. This clears it instead.
     */
    private fun watchForStalls() = synchronized(stallLock) {
        if (stallWatch?.isActive == true) return@synchronized
        stallWatch = scope.launch {
            while (true) {
                delay(STALL_CHECK_MS)
                dropStalledSpeeds()
                synchronized(stallLock) {
                    if (speedSamples.isEmpty()) {
                        stallWatch = null
                        return@launch
                    }
                }
            }
        }
    }

    private fun dropStalledSpeeds() {
        val now = nowMillis()
        val stalled = speedSamples.keys.filter { id ->
            var dropped = false
            speedSamples.computeIfPresent(id) { _, sample ->
                if (sample.smoothedBytesPerSecond > 0L && now - sample.timeMillis >= STALL_MILLIS) {
                    dropped = true
                    sample.copy(smoothedBytesPerSecond = 0L)
                } else {
                    sample
                }
            }
            dropped
        }.toSet()
        if (stalled.isEmpty()) return
        _downloads.update { list ->
            list.map {
                // Unless bytes came in the meantime and measured a speed again
                val stillStalled = it.id in stalled && speedSamples[it.id]?.smoothedBytesPerSecond == 0L
                if (stillStalled && it.bytesPerSecond != 0L) it.copy(bytesPerSecond = 0L) else it
            }
        }
    }

    private fun isTransferStep(step: DownloadStep?): Boolean = when (step) {
        null,
        DownloadStep.FetchingPicture,
        DownloadStep.FetchingSound -> true
        is DownloadStep.FetchingFiles -> !step.packing
        is DownloadStep.FromPeople -> true
        is DownloadStep.FindingPosts,
        DownloadStep.FindingVideo,
        DownloadStep.FindingPeople,
        is DownloadStep.GettingPart,
        DownloadStep.Joining,
        is DownloadStep.SavingAsMp4 -> false
    }

    private fun apply(changed: DownloadTask) {
        // Single choke point for terminal transitions: every state flip is
        // recorded here, not scattered across complete/fail/pause paths.
        val previous = find(changed.id)?.state
        val running = changed.state == DownloadState.DOWNLOADING
        val transfer = running && isTransferStep(changed.step)
        val enteringDownload = running && previous != DownloadState.DOWNLOADING
        if (!transfer || enteringDownload) speedSamples.remove(changed.id)
        // A step is what a running download is doing, so a download that is not running has none.
        val task = when {
            !running -> changed.copy(step = null, bytesPerSecond = 0L)
            !transfer || enteringDownload -> changed.copy(bytesPerSecond = 0L)
            else -> changed
        }
        _downloads.update { list -> list.map { if (it.id == task.id) task else it } }
        if (!running && deferredSlots.remove(task.id)) {
            scope.launch { pumpDeferredQueue() }
        }
        if (previous != null && previous != task.state) {
            eventLog?.record(
                ChayaEvent.DownloadStateChanged(task.id, previous.name, task.state.name)
            )
            val error = task.error
            if (task.state == DownloadState.FAILED && error != null) {
                eventLog?.record(
                    ChayaEvent.DownloadFailed(
                        task.id,
                        error::class.simpleName ?: "Unknown",
                        error.retryable,
                    )
                )
            }
        }
    }

    // Downloads start and finish on several threads at once, so the list is only ever changed with update {}:
    // reading it and writing it back separately would let one change overwrite another, and a download
    // started alongside others (a post's pictures) could go missing from the list.
    private fun append(task: DownloadTask) {
        _downloads.update { it + task }
        eventLog?.record(
            ChayaEvent.DownloadStateChanged(task.id, "NONE", task.state.name)
        )
    }

    private fun find(id: Long): DownloadTask? =
        _downloads.value.firstOrNull { it.id == id }

    private suspend fun nextId(): Long {
        ready.await()
        return idCounter.incrementAndGet()
    }

    // ------------------------------------------------------------------ //
    // Helpers
    // ------------------------------------------------------------------ //

    /**
     * Promotes [DownloadService] to the foreground before any transfer begins.
     *
     * Without this call the service class exists but is never instantiated,
     * so Android is free to kill the download the instant the app backgrounds
     * and the "Pause"/"Cancel" notification actions never appear — the
     * foreground-service guarantee documented in docs/BUILD_AND_TEST.md was pure
     * fiction until a caller actually started the service.
     */
    private fun ensureServiceRunning() {
        val intent = Intent(context, DownloadService::class.java)
        try {
            ContextCompat.startForegroundService(context, intent)
        } catch (e: RuntimeException) {
            // Android 12 and later refuse a foreground service to an app that has just gone to the background
            // (ForegroundServiceStartNotAllowedException). The download goes on; it has no notification until the next.
            eventLog?.record(ChayaEvent.CaughtException("download service", e::class.simpleName ?: "RuntimeException"))
        }
    }

    /** Fresh UA + WebView session cookies for the given URL. */
    private fun sessionHeaders(url: String): Pair<String?, String?> {
        val ck = runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()
        return userAgent() to ck
    }

    /** A stream needs no cookies here: its data source asks the browser's store at every request (StreamDownloader). */
    private fun userAgent(): String? = WebSettings.getDefaultUserAgent(context)

    /** Bytes already on disk for a partial HTTP download; for a picture-plus-sound task, across both files. */
    private fun partialBytes(t: DownloadTask): Long {
        val path = t.filePath ?: return 0L
        if (t.isTorrent) return t.downloadedBytes // Its pieces arrive in any order: only the downloader knows
        if (t.isArchive) return File("$path$ITEMS_SUFFIX").takeIf { it.isDirectory }?.let(::folderBytes) ?: 0L
        // A file fetched several pieces at a time has gaps until it is whole: count what its piece record says.
        return if (t.audioUrl != null) trackFiles(path).sumOf(PieceLog::bytesOnDisk) else PieceLog.bytesOnDisk(File(path))
    }

    private fun ensureFileFor(t: DownloadTask): File =
        t.filePath?.let { File(it) } ?: reserveFileName(sanitizeKeepingExtension(t.fileName))

    /**
     * Reserves a unique target path inside [saveDir] for [fileName], treating a candidate as occupied
     * when it exists on disk, any work artifact exists on disk, any task in [_downloads] claims it, or
     * another in-flight caller has it in [reservedPaths].
     *
     * Lock order: callers holding [lockOf] may acquire [fileNameLock]; [fileNameLock] never acquires
     * [lockOf] or calls suspending functions. Callers must release the returned path via
     * [releaseReservedPath] once the task is recorded in [_downloads] or if the operation aborts.
     */
    private fun reserveFileName(fileName: String): File = synchronized(fileNameLock) {
        val claimedPaths = _downloads.value.mapNotNullTo(HashSet()) { it.filePath }
        val initial = File(saveDir, fileName)
        val chosen = if (!isPathOccupiedLocked(initial, claimedPaths)) {
            initial
        } else {
            val dot = fileName.lastIndexOf('.')
            val base = if (dot >= 0) fileName.substring(0, dot) else fileName
            val ext = if (dot >= 0) fileName.substring(dot) else ""
            var counter = 2
            var candidate = File(saveDir, "$base ($counter)$ext")
            while (isPathOccupiedLocked(candidate, claimedPaths)) {
                counter++
                candidate = File(saveDir, "$base ($counter)$ext")
            }
            candidate
        }
        holdPathLocked(chosen.absolutePath)
        chosen
    }

    /** Counts one more holder of [path]; each gives back only its own hold. Call it under [fileNameLock]. */
    private fun holdPathLocked(path: String) {
        reservedPaths.merge(path, 1, Int::plus)
    }

    /** Keeps the name of a download being deleted from new ones, until [releaseReservedPath]. */
    private fun keepNameReserved(path: String) {
        synchronized(fileNameLock) {
            holdPathLocked(File(path).absolutePath)
        }
    }

    private fun releaseReservedPath(file: File) {
        synchronized(fileNameLock) {
            reservedPaths.computeIfPresent(file.absolutePath) { _, holds -> (holds - 1).takeIf { it > 0 } }
        }
        afterNameRelease(file.absolutePath)
    }

    private fun isPathOccupiedLocked(candidate: File, claimedPaths: Set<String>): Boolean {
        val path = candidate.absolutePath
        if (path in reservedPaths || path in claimedPaths) return true
        if (candidate.exists()) return true
        if (File("$path$PART_SUFFIX").exists()) return true
        if (File("$path$JOINING_SUFFIX").exists()) return true
        if (File("$path$SAVING_SUFFIX").exists()) return true
        if (File("$path$ZIPPING_SUFFIX").exists()) return true
        if (File("$path$ITEMS_SUFFIX").exists()) return true
        if (PieceLog.fileFor(candidate).exists()) return true
        for (track in trackFiles(path)) {
            if (track.exists() || PieceLog.fileFor(track).exists()) return true
        }
        return false
    }

    /**
     * The names servers suggested (Content-Disposition) for downloads still arriving. The file keeps the name the
     * downloader writes to until it is whole ([finishFile]): renaming it then, not as the answer arrives, is what
     * keeps the record and the bytes together. Renamed early, the record pointed at a file that never existed.
     */
    private val serverNames = ConcurrentHashMap<Long, String>()

    /** Server suggested a better filename via Content-Disposition; used once the file is whole. */
    private fun onServerFileName(id: Long, suggested: String?) {
        if (suggested.isNullOrBlank()) return
        serverNames[id] = suggested
    }

    /** A plain file download arrived whole: it takes the server's name, if one was suggested, and is finished. */
    private fun finishFile(id: Long, run: Long) {
        val committed = withRun(id, run) {
            serverNames.remove(id)?.let { renameToServerName(id, it) }
            commitCompletedLocked(id)
        }
        if (committed) {
            scope.launch {
                persist(id)
                launchGalleryExport(id)
            }
        }
    }

    /**
     * Gives the file the server's name, when the download has no title of its own: a name worked out from the page
     * (the video's title in the media sheet) beats a server's, which on many sites is a hash (6cf38ed09...92.mp4).
     */
    private fun renameToServerName(id: Long, suggested: String) {
        val current = find(id) ?: return
        if (!current.title.isNullOrBlank()) return
        val clean = sanitizeKeepingExtension(suggested)
        if (clean.equals(current.fileName, ignoreCase = true)) return

        // Keep an extension if the suggestion lacks one.
        val finalName = if ('.' in clean) clean else {
            val ext = current.fileName.substringAfterLast('.', "")
            if (ext.isEmpty()) clean else "$clean.$ext"
        }
        // Only a file that is there is renamed, and the record follows only a rename that happened.
        val old = current.filePath?.let(::File)?.takeIf { it.isFile } ?: return
        val newFile = reserveFileName(finalName)
        try {
            if (!old.renameTo(newFile)) return
            PieceLog.fileFor(old).delete()

            apply(current.copy(fileName = newFile.name, filePath = newFile.absolutePath, updatedAt = System.currentTimeMillis()))
        } finally {
            releaseReservedPath(newFile)
        }
    }

    /** Whether a stream task must use the cookie-free engine [StreamDownloader] (platform lookup without sign-in). */
    private fun DownloadTask.usesCookieFreeStreamDownloader(): Boolean =
        lookup != null && !lookup.usedSignIn

    /**
     * User-Agent and Referer for a stream task: engine headers when present (platform streams), falling back to the
     * default user agent and [DownloadTask.pageUrl]. Never queries [CookieManager].
     */
    private fun streamHeadersFor(t: DownloadTask, fallbackUserAgent: String? = null): RequestHeaders {
        val parsed = RequestHeaders.from(t.requestHeaders, fallbackReferer = t.pageUrl)
        return parsed.copy(userAgent = parsed.userAgent ?: fallbackUserAgent ?: userAgent())
    }

    /** Media3's one database (exoplayer_internal.db), shared by both stream downloaders instead of each opening it. */
    @androidx.annotation.OptIn(UnstableApi::class)
    private val streamDatabase: DatabaseProvider by lazy { StandaloneDatabaseProvider(context) }

    private fun existingStreamDownloader(cookieFree: Boolean): StreamDownloader? = synchronized(streamDownloaderLock) {
        if (cookieFree) engineStreamDownloader else streamDownloader
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun obtainStreamDownloader(
        cookieFree: Boolean,
        resumeImmediately: Boolean = true,
    ): StreamDownloader = synchronized(streamDownloaderLock) {
        val existing = if (cookieFree) engineStreamDownloader else streamDownloader
        if (existing != null) return existing
        val onFetch: (String) -> Unit = { answer ->
            eventLog?.record(ChayaEvent.CaughtException("stream-fetch", ChayaEvent.scrubbedText(answer).take(300)))
        }
        val listener = streamListener()
        val created = if (cookieFree) {
            StreamDownloader(
                context = context,
                listener = listener,
                onFetch = onFetch,
                cookiesFor = { null },
                cacheDirName = StreamDownloader.ENGINE_CACHE_DIR_NAME,
                indexName = StreamDownloader.ENGINE_INDEX_NAME,
                databaseProvider = streamDatabase,
                resumeImmediately = resumeImmediately,
            )
        } else {
            StreamDownloader(
                context = context,
                listener = listener,
                onFetch = onFetch,
                databaseProvider = streamDatabase,
                resumeImmediately = resumeImmediately,
            )
        }
        if (cookieFree) engineStreamDownloader = created else streamDownloader = created
        created
    }

    @VisibleForTesting
    internal fun onStreamFailed(taskId: Long, reason: Int, cause: Exception?, run: Long) {
        // The cause, when there is one, lets a refused or dropped connection be explained as such.
        val error = cause ?: IOException("Stream download failed (reason $reason)")
        if (networkMonitor != null && cause != null && DownloadError.from(cause) is DownloadError.Network) {
            dropped(taskId, run) { failRun(taskId, run, cause) }
        } else {
            failRun(taskId, run, error)
        }
    }

    @VisibleForTesting
    internal fun onStreamPaused(taskId: Long, run: Long) {
        // pauseDownload, cancelDownload, and restore() already commit PAUSED or CANCELLED under lockOf(id)
        // before signaling Media3. Late STATE_STOPPED callbacks must not overwrite DOWNLOADING, CANCELLED,
        // FAILED, COMPLETED, WAITING_FOR_NETWORK, or a newer run.
        val transitioned = synchronized(lockOf(taskId)) {
            if (runOf(taskId) != run) return@synchronized false
            val t = find(taskId) ?: return@synchronized false
            if (t.state != DownloadState.QUEUED) return@synchronized false
            apply(t.copy(state = DownloadState.PAUSED, updatedAt = System.currentTimeMillis()))
            true
        }
        if (transitioned) {
            scope.launch { persist(taskId) }
        }
    }

    @VisibleForTesting
    internal fun currentRunForTest(id: Long): Long = runOf(id)

    private fun streamListener(): StreamDownloader.Listener = object : StreamDownloader.Listener {
        override fun onStreamProgress(taskId: Long, downloadedBytes: Long, totalBytes: Long?) {
            val state = find(taskId)?.state ?: return
            if (state == DownloadState.WAITING_FOR_NETWORK) {
                onStreamResumedFromNetwork(taskId)
            } else if (state != DownloadState.DOWNLOADING) {
                return
            }
            progress(taskId, downloadedBytes, totalBytes)
        }

        override fun onStreamCompleted(taskId: Long) = streamCompleted(taskId)

        override fun onStreamFailed(taskId: Long, reason: Int, cause: Exception?, run: Long) {
            this@DownloadManager.onStreamFailed(taskId, reason, cause, run)
        }

        override fun onStreamPaused(taskId: Long, run: Long) {
            this@DownloadManager.onStreamPaused(taskId, run)
        }

        override fun onStreamWaitingForNetwork(taskId: Long) {
            this@DownloadManager.onStreamWaitingForNetwork(taskId)
        }

        override fun onStreamResumedFromNetwork(taskId: Long) {
            this@DownloadManager.onStreamResumedFromNetwork(taskId)
        }
    }

    @VisibleForTesting
    internal fun releaseStreamDownloaders() = synchronized(streamDownloaderLock) {
        streamDownloader?.let { runCatching { it.release() } }
        streamDownloader = null
        browserExporter = null
        engineStreamDownloader?.let { runCatching { it.release() } }
        engineStreamDownloader = null
        engineExporter = null
    }

    /**
     * Copy a completed file into public storage (MediaStore) so users can see
     * it in their Files/Gallery apps. Returns the content URI, or null.
     */
    private suspend fun exportToPublicStorage(task: DownloadTask): String? {
        val src = task.filePath?.let(::File)?.takeIf { it.exists() } ?: return null
        val mime = task.mimeType ?: "application/octet-stream"
        return galleryExporter.export(src, task.fileName, mime)
    }

    companion object {
        /** Maximum number of deferred playlist/channel videos resolving or downloading concurrently. */
        const val MAX_CONCURRENT_DEFERRED = 2
        /** Refuse (re)starts below this much free space; transfers need headroom. */
        const val MIN_FREE_BYTES_TO_START = 50L * 1024 * 1024

        /** Suffixes of the files a picture-plus-sound download keeps next to its saved file until they are joined. */
        private const val PICTURE_SUFFIX = ".video"
        private const val SOUND_SUFFIX = ".audio"
        private const val PART_SUFFIX = ".part"
        private const val JOINING_SUFFIX = ".joining"

        /** A stream being written out as a file, until it is checked and renamed. */
        private const val SAVING_SUFFIX = ".saving"

        /** Files in the folder that are a download's work in progress, never a finished file of its own. */
        private val WORK_SUFFIXES = listOf(
            PICTURE_SUFFIX, SOUND_SUFFIX, PART_SUFFIX, JOINING_SUFFIX, SAVING_SUFFIX, PieceLog.SUFFIX, ".tmp",
        )

        /** An archive keeps its list and fetched files in `<saved file>.items/` until they are packed. */
        private const val ITEMS_SUFFIX = ".items"
        private const val ARCHIVE_LIST = "list.jsonl"
        private const val ARCHIVE_LIST_REFRESH = "list.jsonl.refresh"
        private const val ARCHIVE_STOP = "stop"
        private const val SKIPPED_SUFFIX = ".gone"
        private const val ZIPPING_SUFFIX = ".zipping"
        private const val NOT_SAVED_NOTE = "not-saved.txt"
        const val ARCHIVE_MIME = "application/zip"

        /** Answers that mean a file is no longer there, as opposed to a failure worth retrying. */
        private val GONE_CODES = setOf(404, 410)

        /** An archive asks for a failed file again after 3 s, 15 s and a minute before giving up on it. */
        private val ARCHIVE_RETRY_DELAYS_MILLIS = listOf(3_000L, 15_000L, 60_000L)

        private val ILLEGAL_CHARS = Regex("[\\\\/:*?\"<>|]")

        fun isStreamingUrl(url: String): Boolean = StreamDownloader.isStreamingUrl(url)

        fun isStream(url: String, mimeType: String?): Boolean =
            StreamDownloader.isStreamingUrl(url) || StreamDownloader.isStreamingMime(mimeType)

        private const val MAX_FILE_NAME_LENGTH = 100

        fun sanitize(name: String): String =
            ILLEGAL_CHARS.replace(name.trim(), "_").take(MAX_FILE_NAME_LENGTH)
                .ifEmpty { "media_${System.currentTimeMillis()}" }

        /**
         * Like [sanitize], but a long title is shortened instead of losing its extension, which a plain cut
         * at 100 characters would do to "<long title> (720p).mp4".
         */
        fun sanitizeKeepingExtension(name: String): String {
            val dot = name.lastIndexOf('.')
            val extension = if (dot > 0) name.substring(dot) else ""
            // Only a short run of letters and digits is an extension; ".... and more" is just a long title.
            if (extension.length !in 2..6 || !extension.drop(1).all { it.isLetterOrDigit() }) return sanitize(name)
            return sanitize(name.substring(0, dot)).take(MAX_FILE_NAME_LENGTH - extension.length) + extension
        }

        fun fileNameForMedia(media: DetectedMedia): String {
            val url = media.url
            val path = url.substringBefore("?").substringBefore("#")
            val segments = path.split("/")
            val last = segments.lastOrNull { it.isNotBlank() }

            media.fileName?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }

            // A title chosen in the media sheet beats any URL-derived name.
            media.suggestedName?.trim()?.takeIf { it.isNotEmpty() }?.let { base ->
                return "$base.${extensionForTitled(media, last)}"
            }

            if (!last.isNullOrBlank() && last.contains('.')) {
                return last
            }

            val ext = when {
                media.mimeType?.startsWith("video/") == true -> ".mp4"
                media.mimeType?.startsWith("audio/") == true -> ".mp3"
                StreamDownloader.isStreamingMime(media.mimeType) -> ".ts"
                else -> ""
            }
            val encoded = URLEncoder.encode(url, "UTF-8").take(40)
            return "${encoded}$ext"
        }

        /** How long a network error waits for the phone to say it is offline before it counts as the site's. */
        internal const val OFFLINE_SETTLE_MILLIS = 3_000L

        /** Minimum elapsed time between speed samples to avoid noisy spikes. */
        private const val MIN_SPEED_WINDOW_MS = 300L

        /** Exponential moving average weight for newly measured transfer rate. */
        private const val SPEED_EMA_ALPHA = 0.3

        /** With no bytes for this long, a download shows no speed rather than its last one. */
        private const val STALL_MILLIS = 3_000L

        /** How often a stall is looked for. */
        private const val STALL_CHECK_MS = 500L

        /** Media container extensions a URL may carry; anything else (php, m3u8, …) is ignored. */
        private val FILE_EXTENSIONS = setOf(
            "mp4", "m4v", "webm", "mov", "mkv", "avi", "wmv", "3gp",
            "mp3", "m4a", "aac", "ogg", "oga", "opus", "wav", "flac", "mka",
        )

        /** Streams save as MP4; files keep their own extension, else one implied by the MIME type. */
        private fun extensionForTitled(media: DetectedMedia, lastSegment: String?): String {
            if (isStream(media.url, media.mimeType)) return "mp4"
            lastSegment?.substringAfterLast('.', "")?.lowercase()
                ?.takeIf { it in FILE_EXTENSIONS }
                ?.let { return it }
            val mime = media.mimeType?.substringBefore(';')?.trim()?.lowercase()
            return when (mime) {
                "video/webm", "audio/webm" -> "webm"
                "audio/mp4", "audio/x-m4a" -> "m4a"
                "audio/aac" -> "aac"
                "audio/ogg" -> "ogg"
                "audio/wav", "audio/x-wav" -> "wav"
                "audio/flac" -> "flac"
                else -> if (mime?.startsWith("audio/") == true) "mp3" else "mp4"
            }
        }
    }
}

/**
 * The page a download's requests name as their referrer, kept as the task's page: the embedded player's page for
 * media found inside a frame, else the page itself.
 */
private val DetectedMedia.requestPage: String? get() = refererUrl ?: pageUrl
