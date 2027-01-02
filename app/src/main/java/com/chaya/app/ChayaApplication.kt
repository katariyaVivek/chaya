package com.chaya.app

import android.annotation.SuppressLint
import android.app.Application
import android.os.Build
import android.os.StrictMode
import androidx.annotation.VisibleForTesting
import com.chaya.app.adblock.AdBlockSettings
import com.chaya.app.adblock.AdBlocker
import com.chaya.app.adblock.FilterLists
import com.chaya.app.database.ChayaDatabase
import com.chaya.app.diagnostics.CrashReporter
import com.chaya.app.diagnostics.EventLog
import com.chaya.app.download.AndroidNetworkMonitor
import com.chaya.app.download.CompletionNotices
import com.chaya.app.download.DownloadManager
import com.chaya.app.download.NetworkMonitor
import com.chaya.app.parts.LibtorrentPart
import com.chaya.app.parts.LibtorrentPartProvider
import com.chaya.app.parts.PinnedPartFetcher
import com.chaya.app.platform.DeferredLinkResolver
import com.chaya.app.platform.EngineSets
import com.chaya.app.platform.EngineUpdater
import com.chaya.app.platform.PlatformEngine
import com.chaya.app.platform.ProfileLister
import com.chaya.app.platform.LinkRelookup
import com.chaya.app.platform.WebViewSignIn
import com.chaya.app.torrent.LibtorrentDownloader
import com.chaya.app.torrent.TorrentDownloader
import com.chaya.app.ui.theme.ThemeSettings
import com.chaya.app.update.AppUpdateChecker
import com.chaya.app.update.AppUpdateState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

class ChayaApplication : Application() {
    lateinit var downloadManager: DownloadManager
        private set

    val database: ChayaDatabase by lazy { ChayaDatabase.getInstance(this) }

    /** On-device diagnostics ring buffer + rotating log (Phase 2.3). */
    val eventLog: EventLog by lazy { EventLog(this) }

    /** Which copy of yt-dlp, yt-dlp-ejs and gallery-dl the engine uses: the app's own, or a newer one from PyPI. */
    val engineSets: EngineSets by lazy {
        EngineSets(
            File(filesDir, "engine"),
            bundled = EngineSets.parsePins(BuildConfig.ENGINE_PACKAGES),
            pythonVersion = BuildConfig.ENGINE_PYTHON_VERSION,
            appVersionCode = BuildConfig.VERSION_CODE,
        )
    }

    /** yt-dlp and gallery-dl running on the phone; one for the whole app, so lookups take turns. */
    val platformEngine: PlatformEngine by lazy { PlatformEngine(this, engineSets) }

    /** What the file searches found lately and last asked, for every search screen. */
    val searchMemory = com.chaya.app.filesearch.SearchMemory()

    /** Fetches newer yt-dlp, yt-dlp-ejs and gallery-dl from PyPI, about once a day. */
    val engineUpdater: EngineUpdater by lazy {
        EngineUpdater(engineSets, compile = platformEngine::compileWheel, installedVersion = platformEngine::installedVersion)
    }

    /** Checks GitHub Releases at most once a day for a newer Android release of Chaya. */
    val appUpdateChecker: AppUpdateChecker by lazy {
        AppUpdateChecker(
            installedVersion = BuildConfig.VERSION_NAME,
            cacheFile = File(filesDir, "app_update.json"),
        )
    }

    private val _appUpdateState = MutableStateFlow<AppUpdateState>(AppUpdateState.Unknown)

    /** Latest known Android app update state; starts from cachedState() off the main thread. */
    val appUpdateState: StateFlow<AppUpdateState> = _appUpdateState.asStateFlow()

    /** Work that outlives any screen: restoring downloads, the engine's daily check. */
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** The browser's history and bookmarks, on the phone only. */
    val browsing: com.chaya.app.history.BrowsingRecord by lazy { com.chaya.app.history.BrowsingRecord.from(this, database) }

    /** Video frames and files taken out of ZIPs for the downloads grid, kept in the cache. */
    val libraryFiles: com.chaya.app.library.LibraryFiles by lazy { com.chaya.app.library.CachedLibraryFiles(this) }

    /** The open tabs on disk, so they come back after Android closes the app. */
    val tabStore: com.chaya.app.browser.TabStore by lazy { com.chaya.app.browser.TabStore(File(filesDir, "tabs")) }

    /** Last chosen paste-time subtitle translation language and recent picks. */
    val subtitlePipelinePreferences: com.chaya.app.subtitles.SubtitlePipelinePreferences by lazy {
        com.chaya.app.subtitles.SubtitlePipelinePreferences.from(this)
    }

    /** Advances each download's persisted post-download subtitle pipeline (transcribe -> translate). */
    val subtitlePipelineCoordinator: com.chaya.app.subtitles.SubtitlePipelineCoordinator by lazy {
        com.chaya.app.subtitles.SubtitlePipelineCoordinator(
            scope = appScope,
            downloads = downloadManager.downloads,
            speechStates = { speech.states },
            translationStates = { translations.states },
            loadSubtitles = subtitles::load,
            awaitSubtitles = downloadManager::awaitSubtitles,
            startSpeech = { id, engine, length -> speech.carryOn(id, engine, length) },
            stopSpeech = { id -> speech.stop(id) },
            startTranslation = { id, title, to -> translations.start(id, title, to) },
            stopTranslation = { id -> translations.stop(id) },
            updatePipeline = downloadManager::updateSubtitlePipeline,
            defaultEngine = { com.chaya.app.subtitles.SubtitlePipelineCoordinator.preferredOnPhoneEngine(speechModels) },
        )
    }

    /** Settings › AI model: the service chosen and its keys, sealed with a key in the Android Keystore. */
    val aiKeys: com.chaya.app.ai.AiKeys by lazy { com.chaya.app.ai.AiKeys.from(this) }
    /** Asks the person's AI model, only when they ask for something that needs it. */
    val aiClient: com.chaya.app.ai.AiClient by lazy { com.chaya.app.ai.AiClient() }

    /** Videos' subtitles translated by the person's AI model, a version for each language and model. */
    val translationStore: com.chaya.app.subtitles.TranslationStore by lazy { com.chaya.app.subtitles.TranslationStore(File(filesDir, "subtitles")) }
    /** Translations under way, one per video; leaving the player does not stop one. */
    val translations: com.chaya.app.subtitles.TranslationJobs by lazy {
        com.chaya.app.subtitles.TranslationJobs(
            scope = appScope,
            store = translationStore,
            subtitles = subtitles::load,
            translator = com.chaya.app.subtitles.Translator(aiClient),
            settings = { aiKeys.settings },
            endpoint = { aiKeys.endpoint(it) },
        )
    }

    /** The speech models, fetched once from Hugging Face and checked against their pinned sums. */
    val speechModels: com.chaya.app.speech.SpeechModels by lazy { com.chaya.app.speech.SpeechModels(File(filesDir, "speech")) }

    /** On-demand app parts (such as the torrent engine), fetched once over HTTPS and verified against pinned SHA-256 sums. */
    val parts: PinnedPartFetcher by lazy { PinnedPartFetcher(File(filesDir, "parts")) }
    /** Subtitles made by a service with the person's own key, when they choose it. */
    val cloudListener: com.chaya.app.speech.CloudListener by lazy { com.chaya.app.speech.CloudListener() }
    /** The videos whose subtitles were asked for and aren't made yet, to carry on with if Android closes the app. */
    @VisibleForTesting
    internal val speechWanted: com.chaya.app.speech.SpeechWanted by lazy { com.chaya.app.speech.SpeechWanted.from(this) }

    /** The downloads are read, so what needs one can look it up. */
    private val downloadsRestored = CompletableDeferred<Unit>()

    /**
     * Carries on with the subtitles that were being made when Android closed the app or stopped its background work. Asked
     * each time Chaya comes to the front, and when Android starts [com.chaya.app.speech.SpeechService] again.
     */
    fun resumeSpeech(): Job = appScope.launch(Dispatchers.IO) {
        // Anything left at the first asking was being made when the app last ended
        val first = speechResumed.compareAndSet(false, true)
        if (speechWanted.all().isEmpty()) return@launch
        if (first) noteHowTheAppEnded()
        downloadsRestored.await()
        speech.resume { id -> downloadManager.downloads.value.any { it.id == id } && !subtitles.has(id) }
    }

    private val speechResumed = AtomicBoolean(false)

    /** Why Android ended the app in the middle of making subtitles, in Diagnostics: only the phone knows (Android 11 on). */
    private fun noteHowTheAppEnded() {
        if (Build.VERSION.SDK_INT < 30) return
        val last = runCatching {
            getSystemService(android.app.ActivityManager::class.java).getHistoricalProcessExitReasons(packageName, 0, 1).firstOrNull()
        }.getOrNull() ?: return
        eventLog.record(
            com.chaya.app.diagnostics.ChayaEvent.CaughtException(
                "Chaya was closed while making subtitles",
                "reason ${last.reason}, ${last.description ?: "no description"}, ${last.rss / 1024} MB",
            ),
        )
    }

    /** *Make subtitles*: a video listened to on the phone, its lines kept as its subtitles. */
    val speech: com.chaya.app.speech.SpeechJobs by lazy {
        com.chaya.app.speech.SpeechJobs(
            scope = appScope,
            models = speechModels,
            decode = { id, onPiece ->
                val task = downloadManager.downloads.value.firstOrNull { it.id == id }
                val uri = task?.filePath?.let(::File)?.takeIf { it.isFile }?.let(android.net.Uri::fromFile)
                    ?: task?.exportedUri?.let(android.net.Uri::parse)
                var sound: com.chaya.app.speech.Sound16k? = null
                val decoded = uri != null && com.chaya.app.ui.player.ClipMedia.decodePcm(
                    this,
                    uri,
                    onFormat = { rate, channels -> sound = com.chaya.app.speech.Sound16k(rate, channels, onChunk = onPiece) },
                ) { sound?.add(it) }
                sound?.finish()
                decoded
            },
            listen = { file, samples, language, heard, stopped ->
                com.chaya.app.speech.Transcriber.transcribe(file, samples, com.chaya.app.speech.CpuChoice.threads(), language, heard, stopped)
            },
            keep = { id, language, lines -> subtitles.write(id, "$id.$language.srt", com.chaya.app.subtitles.Subtitles.toSrt(lines)) },
            keepWords = { id, words -> subtitles.saveWords(id, words) },
            stopListening = com.chaya.app.speech.Transcriber::stop,
            stopCloud = { cloudListener.cancel() },
            listenTinyAsr = { folder, language, samples, heard, stopped ->
                com.chaya.app.speech.TinyAsr.transcribe(folder, language, samples, com.chaya.app.speech.CpuChoice.threads(), heard, stopped)
            },
            progress = com.chaya.app.speech.SpeechProgress(File(filesDir, "subtitles")),
            wanted = speechWanted,
            // Kept running in the background while it works, with a notification and Stop
            onBusy = { com.chaya.app.speech.SpeechService.start(this) },
            onFinished = { id, ended ->
                val task = downloadManager.downloads.value.firstOrNull { it.id == id }
                com.chaya.app.speech.SpeechService.finished(this, id, task?.title ?: task?.fileName ?: "Subtitles", ended)
            },
            done = {
                com.chaya.app.speech.Transcriber.release()
                com.chaya.app.speech.TinyAsr.release()
            },
            listenCloud = listen@{ speech, samples, language ->
                // The service's own address, with the key saved for it under AI model; or the person's own service, as
                // it is set up now
                val own = aiKeys.ownSpeech
                val endpoint = if (speech == com.chaya.app.speech.CloudSpeech.OWN) {
                    if (!own.ready) return@listen com.chaya.app.speech.CloudHeard.Failed("Set up your service under ${com.chaya.app.settings.Directions.AI_MODEL} first.")
                    aiKeys.ownSpeechEndpoint(own)
                } else {
                    aiKeys.endpoint(com.chaya.app.ai.AiSettings(service = speech.service))
                }
                val model = if (speech == com.chaya.app.speech.CloudSpeech.OWN) own.model.orEmpty().trim() else speech.model
                when (endpoint) {
                    is com.chaya.app.ai.AiResult.Failed ->
                        com.chaya.app.speech.CloudHeard.Failed(endpoint.error.message(speech.label))
                    is com.chaya.app.ai.AiResult.Done -> when (val heard = cloudListener.transcribe(endpoint.value, speech, samples, language, model)) {
                        is com.chaya.app.ai.AiResult.Done -> com.chaya.app.speech.CloudHeard.Said(heard.value)
                        is com.chaya.app.ai.AiResult.Failed -> com.chaya.app.speech.CloudHeard.Failed(heard.error.message(speech.label))
                    }
                }
            },
        )
    }

    /** Each video's clips, kept beside its subtitles. */
    val clipStore: com.chaya.app.subtitles.ClipStore by lazy { com.chaya.app.subtitles.ClipStore(File(filesDir, "subtitles")) }

    /** The moments of each video worth watching, found by the person's AI model, kept beside its subtitles. */
    val highlightStore: com.chaya.app.subtitles.HighlightStore by lazy { com.chaya.app.subtitles.HighlightStore(File(filesDir, "subtitles")) }
    val highlights: com.chaya.app.subtitles.HighlightJobs by lazy {
        com.chaya.app.subtitles.HighlightJobs(
            scope = appScope,
            store = highlightStore,
            subtitles = subtitles::load,
            finder = com.chaya.app.subtitles.HighlightFinder(aiClient),
            settings = { aiKeys.settings },
            endpoint = { aiKeys.endpoint(it) },
        )
    }

    /** Light, dark, or the same as the phone. */
    val themeSettings: ThemeSettings by lazy { ThemeSettings.from(this) }

    /** A site's subtitles kept with the videos saved from it, in the app's own files. */
    val subtitles: com.chaya.app.subtitles.SubtitleStore by lazy { com.chaya.app.subtitles.SubtitleStore(File(filesDir, "subtitles")) }
    /** Every line said in the saved videos, kept in memory for the Library's search; read from the subtitles above. */
    /** Subtitles put right from the player, with Undo while the app runs. */
    val subtitleEdits: com.chaya.app.subtitles.SubtitleEdits by lazy { com.chaya.app.subtitles.SubtitleEdits(subtitles) }
    val lineSearch: com.chaya.app.subtitles.LineSearch by lazy { com.chaya.app.subtitles.LineSearch(File(filesDir, "subtitles")) }

    /** Where each saved video was left, for the player to resume and Home to carry on with. */
    val playbackPositions: com.chaya.app.ui.player.PlaybackPositions by lazy { com.chaya.app.ui.player.PlaybackPositions.from(this) }

    /** Which finished downloads still need their "complete" notification; one for the whole process. */
    val completionNotices = CompletionNotices(appStartedAt = System.currentTimeMillis())

    private val networkMonitorDelegate = lazy<NetworkMonitor> { AndroidNetworkMonitor(this, appScope) }

    /** Process-scoped connectivity monitor for auto-resuming interrupted downloads. */
    val networkMonitor: NetworkMonitor by networkMonitorDelegate

    /** Blocks ads and trackers in the browser; reads its lists when the browser first shows. */
    val adBlocker: AdBlocker by lazy { AdBlocker(AdBlockSettings.from(this), FilterLists.from(this)) }

    override fun onCreate() {
        super.onCreate()
        if (BuildConfig.DEBUG) {
            // Fail fast on main-thread disk/network during development; release
            // builds never pay for this. Log-only (no penaltyDeath) so a single
            // slip in a manual walkthrough doesn't kill the debug session.
            StrictMode.setThreadPolicy(
                StrictMode.ThreadPolicy.Builder()
                    .detectDiskReads()
                    .detectDiskWrites()
                    .detectNetwork()
                    .penaltyLog()
                    .build()
            )
            StrictMode.setVmPolicy(
                StrictMode.VmPolicy.Builder()
                    .detectLeakedSqlLiteObjects()
                    .detectLeakedClosableObjects()
                    .penaltyLog()
                    .build()
            )
        }
        LeakWatching.install(this)
        CrashReporter.install(this, eventLog)
        val dao = database.downloadDao()
        val torrentPart = if (TorrentDownloader.runsOn()) {
            LibtorrentPart.forAbis()?.let { LibtorrentPartProvider(parts, it) }
        } else {
            null
        }
        downloadManager = DownloadManager(
            this, dao, eventLog = eventLog,
            archiveLister = ProfileLister(platformEngine, WebViewSignIn(this)),
            subtitles = subtitles,
            relookup = LinkRelookup(platformEngine, WebViewSignIn(this)),
            networkMonitor = networkMonitor,
            torrents = if (TorrentDownloader.runsOn()) {
                LibtorrentDownloader(prepareNative = torrentPart?.let { provider -> { provider.ensureReady() } })
            } else {
                null
            },
            torrentPart = torrentPart,
            deferredResolver = DeferredLinkResolver(platformEngine),
        )
        // Read any cached Android update off the main thread so a known update shows straight away.
        loadCachedAppUpdateState()
        // Sweep any orphaned sign-in cookie files left by a killed process before restoring downloads
        // (off the main thread so debug StrictMode does not flag startup disk I/O), then start the
        // subtitle pipeline coordinator lazily once an in-flight pipeline exists (avoids initializing
        // speech/AI clients on cold start when unused).
        appScope.launch {
            WebViewSignIn.clearStaleCookieFiles(cacheDir)
            downloadManager.restore()
            downloadsRestored.complete(Unit)
            speechModels.deleteRetired()
            downloadManager.downloads.first { tasks ->
                tasks.any { it.subtitlePipeline?.isInFlight == true }
            }
            subtitlePipelineCoordinator.start()
        }
    }

    // Application.onTerminate() is only invoked in emulated/Robolectric test environments,
    // never on production Android devices, so calling @VisibleForTesting teardown helpers here is intentional.
    @SuppressLint("VisibleForTests")
    override fun onTerminate() {
        if (networkMonitorDelegate.isInitialized()) {
            networkMonitorDelegate.value.stop()
        }
        appScope.cancel()
        runBlocking {
            appScope.coroutineContext[Job]?.join()
            if (::downloadManager.isInitialized) {
                downloadManager.drainBackgroundWork()
            }
        }
        ChayaDatabase.closeAndResetForTests()
        super.onTerminate()
    }

    private val engineCheckStarted = AtomicBoolean(false)
    private val appUpdateCheckStarted = AtomicBoolean(false)

    @VisibleForTesting
    internal var appUpdateDelayMillis: Long = APP_UPDATE_CHECK_DELAY_MILLIS

    @VisibleForTesting
    internal var appUpdateCheckerOverride: AppUpdateChecker? = null

    @VisibleForTesting
    @Volatile
    internal var cachedUpdateLoadJob: Job? = null

    @VisibleForTesting
    @Volatile
    internal var appUpdateCheckJob: Job? = null

    private fun currentAppUpdateChecker(): AppUpdateChecker = appUpdateCheckerOverride ?: appUpdateChecker

    /**
     * Loads the cached update state off the main thread so a known update shows straight away without
     * blocking startup or waiting for a network check.
     */
    @VisibleForTesting
    internal fun loadCachedAppUpdateState(): Job {
        val job = appScope.launch {
            val cached = runCatching { currentAppUpdateChecker().cachedState() }.getOrNull() ?: return@launch
            applyCachedUpdateState(cached)
        }
        cachedUpdateLoadJob = job
        return job
    }

    @VisibleForTesting
    internal fun resetAppUpdateForTests(
        checker: AppUpdateChecker? = null,
        delayMillis: Long = 0L,
    ) {
        cachedUpdateLoadJob?.cancel()
        appUpdateCheckJob?.cancel()
        cachedUpdateLoadJob = null
        appUpdateCheckJob = null
        appUpdateCheckerOverride = checker
        appUpdateDelayMillis = delayMillis
        appUpdateCheckStarted.set(false)
        _appUpdateState.value = AppUpdateState.Unknown
    }

    /**
     * Asks PyPI for a newer engine if a day has passed; once per run of the app, a little after the person opens
     * it (not from [onCreate], which also runs for a share, a notification action, or a test).
     */
    fun checkEngineSoon() {
        if (!engineCheckStarted.compareAndSet(false, true)) return
        appScope.launch {
            delay(ENGINE_CHECK_DELAY_MILLIS)
            runCatching { engineUpdater.updateIfDue() }
        }
    }

    /**
     * Asks GitHub Releases for a newer Android release if a day has passed; once per run of the app, a little
     * after the person opens it (not from [onCreate], which also runs for a share, a notification action, or a test).
     */
    fun checkAppUpdateSoon() {
        if (!appUpdateCheckStarted.compareAndSet(false, true)) return
        appUpdateCheckJob = appScope.launch {
            if (appUpdateDelayMillis > 0L) {
                delay(appUpdateDelayMillis)
            }
            val checker = currentAppUpdateChecker()
            runCatching { checker.cachedState() }.getOrNull()?.let(::applyCachedUpdateState)
            val result = runCatching { checker.checkIfDue() }.getOrNull() ?: return@launch
            applyUpdateCheckResult(result)
        }
    }

    private fun applyCachedUpdateState(cached: AppUpdateState) {
        _appUpdateState.update { current ->
            if (current is AppUpdateState.Unknown) cached else current
        }
    }

    private fun applyUpdateCheckResult(result: AppUpdateState) {
        _appUpdateState.update { current ->
            if (result is AppUpdateState.Failed && current is AppUpdateState.Available) current else result
        }
    }

    private companion object {
        const val ENGINE_CHECK_DELAY_MILLIS = 20_000L
        const val APP_UPDATE_CHECK_DELAY_MILLIS = 20_000L
    }
}
