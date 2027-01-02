package com.chaya.app.downloads

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.OpenableColumns
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.chaya.app.ChayaApplication
import com.chaya.app.ai.AiResult
import com.chaya.app.ai.AiService
import com.chaya.app.ai.Endpoint
import com.chaya.app.ask.AskAnswerer
import com.chaya.app.ask.AskVideo
import com.chaya.app.ask.GroundedAnswer
import com.chaya.app.ask.PassageIndex
import com.chaya.app.ask.SpokenMoment
import com.chaya.app.download.DownloadManager
import com.chaya.app.download.DownloadTask
import com.chaya.app.download.OwnVideos
import com.chaya.app.library.LibraryFiles
import com.chaya.app.library.LibraryIntents
import com.chaya.app.speech.Making
import com.chaya.app.subtitles.LineSearch
import com.chaya.app.subtitles.Translating
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap

class DownloadsViewModel @JvmOverloads constructor(
    application: Application,
    private val undoTimeoutMs: Long = UNDO_TIMEOUT_MS,
    private val deleteAction: ((Long) -> Unit)? = null,
    private val stopPipelineAction: ((Long) -> Unit)? = null,
) : AndroidViewModel(application) {
    private val app: ChayaApplication get() = getApplication()

    private val manager: DownloadManager
        get() = app.downloadManager

    /** Video frames and files taken out of ZIPs, for the grid. */
    val files: LibraryFiles get() = app.libraryFiles

    val downloads: StateFlow<List<DownloadTask>> = manager.downloads
    val speechStates: StateFlow<Map<Long, Making>> = app.speech.states
    val translationStates: StateFlow<Map<Long, Translating>> = app.translations.states

    private val prefs = application.getSharedPreferences("chaya_prefs", Context.MODE_PRIVATE)

    private val _grid = MutableStateFlow(prefs.getBoolean(KEY_GRID, false))
    /** Whether finished downloads show as a grid rather than the list; remembered. */
    val grid: StateFlow<Boolean> = _grid.asStateFlow()

    fun setGrid(on: Boolean) {
        prefs.edit { putBoolean(KEY_GRID, on) }
        _grid.value = on
    }

    /** Swiped-away downloads that stay recoverable until their Undo snackbar finishes. */
    private val _pendingDeletes = MutableStateFlow<Set<Long>>(emptySet())
    val pendingDeletes: StateFlow<Set<Long>> = _pendingDeletes.asStateFlow()

    /** Per-ID fallback timers in [viewModelScope] so a cancelled UI scope never orphans a pending delete. */
    private val pendingDeleteTimers = ConcurrentHashMap<Long, Job>()

    /** When the person last looked at what did not save, from the suns on Home: only what failed since puts a dot there. */
    var failuresSeenAt: Long
        get() = prefs.getLong(KEY_FAILURES_SEEN, 0L)
        set(at) = prefs.edit { putLong(KEY_FAILURES_SEEN, at) }

    fun pause(id: Long) = manager.pauseDownload(id)
    fun resume(id: Long) = manager.resumeDownload(id)
    fun cancel(id: Long) = manager.cancelDownload(id)
    fun delete(id: Long) = deleteNow(id)
    fun saveAsFile(id: Long) = manager.saveAsFile(id)
    fun stopPipeline(id: Long) = app.subtitlePipelineCoordinator.stop(id)
    fun retryPipeline(id: Long) = app.subtitlePipelineCoordinator.retry(id)

    /** Deletes a download with what the library made for it: its frame, files taken out of its ZIP, where it was left. */
    private fun deleteNow(id: Long) {
        deleteAction?.let {
            it(id)
            return
        }
        val task = downloads.value.firstOrNull { it.id == id }
        if (task?.subtitlePipeline != null ||
            speechStates.value[id]?.isWorking == true ||
            translationStates.value[id] is Translating.Running
        ) {
            stopPipelineAction?.invoke(id) ?: app.subtitlePipelineCoordinator.stop(id)
        }
        task?.let(files::forget)
        app.playbackPositions.forget(id)
        manager.deleteTask(id)
    }

    /**
     * Hides downloads right away and schedules a fallback commit after the Undo window. [undoShownForMs] is how long
     * Undo stays on screen: the phone's "Time to take action" setting and TalkBack make that longer, and the fallback
     * always waits until it is gone.
     */
    fun scheduleDelete(ids: Collection<Long>, undoShownForMs: Long = 0L) {
        if (ids.isEmpty()) return
        val uniqueIds = ids.distinct()
        val shownFor = undoShownForMs.coerceIn(0L, Long.MAX_VALUE - UNDO_MARGIN_MS)
        val timeoutMs = maxOf(undoTimeoutMs, shownFor + UNDO_MARGIN_MS)
        _pendingDeletes.update { it + uniqueIds }
        uniqueIds.forEach { id ->
            lateinit var timerJob: Job
            timerJob = viewModelScope.launch(start = CoroutineStart.LAZY) {
                delay(timeoutMs)
                pendingDeleteTimers.remove(id, timerJob)
                commitDelete(id)
            }
            pendingDeleteTimers.put(id, timerJob)?.cancel()
            timerJob.invokeOnCompletion { pendingDeleteTimers.remove(id, timerJob) }
            timerJob.start()
        }
    }

    /** Brings a hidden download back (the user tapped Undo). */
    fun undoDelete(id: Long) {
        _pendingDeletes.getAndUpdate { it - id }
        pendingDeleteTimers.remove(id)?.cancel()
    }

    /** Deletes a download that was hidden and not restored. */
    fun commitDelete(id: Long) {
        val previous = _pendingDeletes.getAndUpdate { it - id }
        pendingDeleteTimers.remove(id)?.cancel()
        if (id in previous) {
            deleteNow(id)
        }
    }

    /** Commits every still-hidden download right away (leaving the screen or clearing the ViewModel). */
    fun commitPendingDeletes() {
        val pending = _pendingDeletes.getAndUpdate { emptySet() }
        pending.forEach { id ->
            pendingDeleteTimers.remove(id)?.cancel()
            deleteNow(id)
        }
    }

    /** Leaving the screen ends the Undo window, so anything still hidden is deleted for real. */
    override fun onCleared() {
        commitPendingDeletes()
        super.onCleared()
    }

    /** Opens a completed download; reports an error message on failure. */
    fun open(task: DownloadTask, onError: (String) -> Unit) {
        val intent = manager.openIntentFor(task)
        if (intent == null) {
            onError("File not found")
            return
        }
        runCatching { app.startActivity(intent) }
            .onFailure { onError("No app can open this file") }
    }

    /** The share sheet for finished downloads, one or several. */
    fun share(tasks: List<DownloadTask>, onError: (String) -> Unit) {
        val shareable = tasks.filter(LibraryIntents::canShare)
        val uris = shareable.mapNotNull { runCatching { LibraryIntents.uriFor(app, it) }.getOrNull() }
        val intent = LibraryIntents.shareIntent(uris, shareable.map { LibraryIntents.mimeOf(it.fileName, it.mimeType) })
        if (intent == null) {
            onError(if (tasks.isEmpty()) "Nothing chosen" else "Nothing here can be shared")
            return
        }
        runCatching { app.startActivity(intent) }.onFailure { onError("No app can take this") }
    }

    fun openFile(file: File, mimeType: String, onError: (String) -> Unit) {
        runCatching { app.startActivity(LibraryIntents.viewIntent(LibraryIntents.uriForFile(app, file), mimeType)) }
            .onFailure { onError("No app can open this file") }
    }

    fun shareFile(file: File, mimeType: String, onError: (String) -> Unit) {
        runCatching {
            val intent = LibraryIntents.shareIntent(listOf(LibraryIntents.uriForFile(app, file)), listOf(mimeType))
            if (intent != null) app.startActivity(intent)
        }.onFailure { onError("No app can take this") }
    }

    /** Saves a file taken out of a ZIP to the phone's own folders, and says how that went. */
    fun saveFile(file: File, name: String, mimeType: String, onMessage: (String) -> Unit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            onMessage("Saving to the phone's folders needs Android 10 or newer")
            return
        }
        viewModelScope.launch {
            val saved = LibraryIntents.saveToPhone(app, file, name, mimeType)
            onMessage(if (saved) "Saved $name to your phone" else "Couldn't save $name")
        }
    }

    private companion object {
        const val KEY_GRID = "downloads_grid"
        const val KEY_FAILURES_SEEN = "home_failures_seen_at"
        // Slightly longer than SnackbarDuration.Short (4s) so snackbar dismissal commits first
        // while still guaranteeing a fallback commit if the UI scope is cancelled.
        const val UNDO_TIMEOUT_MS = 5_000L
        const val UNDO_MARGIN_MS = 1_000L
    }

    private val passageIndex: PassageIndex by lazy { PassageIndex(File(app.filesDir, "subtitles")) }
    private val askAnswerer: AskAnswerer by lazy { AskAnswerer(app.aiClient) }

    /**
     * The lines said in [videos] (finished downloads, in the Library's order) that hold every word of [query], among
     * those whose ids are in [among]; when none does and [reach] allows it, the nearest. The index looks again at the
     * subtitle files first, reading only what changed.
     */
    suspend fun searchLines(query: String, videos: List<DownloadTask>, among: Set<Long>, reach: LineSearch.Reach): LineSearch.Results =
        withContext(Dispatchers.IO) {
            val lines = app.lineSearch
            lines.keepUp(videos.map { LineSearch.Video(it.id, displayTitle(it)) }, SystemClock.elapsedRealtime())
            lines.search(query, among, reach)
        }

    /**
     * Ranks up to five 20 to 60 second spoken moments answering [query] across finished [videos]
     * restricted to [among]. Runs off the main thread on [Dispatchers.Default].
     */
    suspend fun askMoments(query: String, videos: List<DownloadTask>, among: Set<Long>): List<SpokenMoment> =
        withContext(Dispatchers.Default) {
            passageIndex.keepUp(videos.map { AskVideo(it.id, displayTitle(it)) }, SystemClock.elapsedRealtime())
            passageIndex.search(query, among)
        }

    /** The person's AI service, its model and the address with its key; null when one of them is missing. */
    private fun answerModel(): Triple<AiService, String, Endpoint>? {
        val settings = app.aiKeys.settings
        val service = settings.service() ?: return null
        val model = settings.model?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val endpoint = (app.aiKeys.endpoint(settings) as? AiResult.Done)?.value ?: return null
        return Triple(service, model, endpoint)
    }

    /** Who *Answer with AI* would send to, as a sentence names it; null when no AI model is ready, so it isn't offered. */
    suspend fun answerService(): String? = withContext(Dispatchers.IO) {
        answerModel()?.let { (service) -> if (service.id == AiService.CUSTOM) "the service you set up" else service.name }
    }

    /**
     * A short answer to [query] from the person's own AI model, every sentence of it pointing to one of [moments]; null
     * when there is none. Sends the question and the words of the moments, so only *Answer with AI* may call it.
     */
    suspend fun answerQuestion(query: String, moments: List<SpokenMoment>): GroundedAnswer? {
        if (moments.isEmpty()) return null
        val (_, model, endpoint) = withContext(Dispatchers.IO) { answerModel() } ?: return null
        return askAnswerer.answer(endpoint, model, query, moments)
    }

    /**
     * Lists the video or sound at [uri], picked from the phone's files, in the Library: Chaya keeps the right to read
     * it across restarts and leaves the file where it is. [message] says what happened.
     */
    fun addOwnVideo(uri: Uri, message: (String) -> Unit) {
        viewModelScope.launch {
            val resolver = app.contentResolver
            val added = withContext(Dispatchers.IO) {
                val mime = runCatching { resolver.getType(uri) }.getOrNull()
                if (!OwnVideos.plays(mime)) return@withContext null
                runCatching { resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                    .onFailure { return@withContext null }
                var name: String? = null
                var size: Long? = null
                runCatching {
                    resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { row ->
                        if (row.moveToFirst()) {
                            name = row.getString(0)
                            size = if (row.isNull(1)) null else row.getLong(1)
                        }
                    }
                }
                val shown = name ?: uri.lastPathSegment ?: "Video"
                manager.addOwnVideo(uri.toString(), shown, mime, size)
                OwnVideos.titleOf(shown)
            }
            message(if (added == null) "Chaya can't play that file" else "Added $added")
        }
    }
}
