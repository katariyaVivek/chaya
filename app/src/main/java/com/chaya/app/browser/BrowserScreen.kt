package com.chaya.app.browser

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.webkit.DownloadListener
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.doOnAttach
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.chaya.app.ChayaApplication
import com.chaya.app.SharedLinks
import com.chaya.app.adblock.AdBlockSession
import com.chaya.app.adblock.CosmeticBridge
import com.chaya.app.adblock.NavigationGuard
import com.chaya.app.adblock.PublicSuffixSites
import com.chaya.app.adblock.ScriptletBridge
import com.chaya.app.adblock.engine.FilterEngine
import com.chaya.app.detection.MediaBridge
import com.chaya.app.detection.MediaInterceptor
import com.chaya.app.detection.MediaNamer
import com.chaya.app.detection.MediaRanker
import com.chaya.app.detection.MediaUrlClassifier
import com.chaya.app.detection.RankedMedia
import com.chaya.app.history.BrowsingRecord
import com.chaya.app.history.PagesToOpen
import com.chaya.app.history.Suggestion
import com.chaya.app.home.BarAction
import com.chaya.app.home.BarMiddle
import com.chaya.app.home.ChayaBar
import com.chaya.app.home.Saving
import com.chaya.app.home.Place
import com.chaya.app.download.QualityCap
import com.chaya.app.model.DetectedMedia
import com.chaya.app.model.DetectionSource
import com.chaya.app.model.MediaKind
import com.chaya.app.platform.LinkState
import com.chaya.app.platform.Platform
import com.chaya.app.platform.PlatformChoice
import com.chaya.app.platform.PlaylistState
import com.chaya.app.platform.PlaylistVideo
import com.chaya.app.subtitles.SubtitlePipeline
import com.chaya.app.torrent.TorrentLink
import com.chaya.app.torrent.rememberTorrentStarter
import com.chaya.app.ui.components.AdBlockSheet
import com.chaya.app.ui.components.DetectedMediaSheet
import com.chaya.app.ui.components.NotificationRationaleSheet
import com.chaya.app.ui.components.LinkSheet
import com.chaya.app.ui.components.PlaylistSheet
import com.chaya.app.ui.components.ProfileSheet
import com.chaya.app.ui.components.QualitySelectorSheet
import com.chaya.app.ui.components.ScrollBars
import com.chaya.app.ui.components.TabGrid
import com.chaya.app.ui.components.trackScrollBars
import com.chaya.app.ui.theme.ChayaIcons
import com.chaya.app.ui.theme.ChayaMotion
import com.chaya.app.ui.theme.LocalChayaColors
import com.chaya.app.ui.theme.LocalReducedMotion
import com.chaya.app.ui.theme.PageMargin
import com.chaya.app.ui.theme.pressScale
import kotlinx.coroutines.channels.Channel
import java.net.URLEncoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Holds the open tabs across navigation so each browsing session (history, page, cookies) survives trips
 * to the Downloads screen and back. The tab shown keeps its page state in [BrowserViewModel], which ChayaNavHost
 * scopes to the activity for the same reason.
 */
private object WebViewHolder {
    val tabs = BrowserTabs()
}

/** One lane for tab files, so a later save never lands before an earlier one. */
private val tabDisk = Dispatchers.IO.limitedParallelism(1)

/** The script that runs inside embedded frames ([createChayaWebView]'s frameAgentJs). */
internal const val FRAME_AGENT_ASSET = "detection/chaya_frame_agent.js"

/** What a page says of a file it saves, run at the start of every document ([createChayaWebView]'s pageFilesJs). */
internal const val PAGE_FILES_ASSET = "detection/chaya_page_files.js"

/** The ad lists' scriptlets, run at the start of every document ([createChayaWebView]'s scriptletJs). */
internal const val SCRIPTLETS_ASSET = "adblock/chaya_scriptlets.js"

/** How long the page must stay put before the tabs are saved, so a burst of changes saves once. */
private const val TAB_SAVE_SETTLE_MILLIS = 500L

/** How long typing must pause before the address bar looks for suggestions. */
private const val SUGGEST_AFTER_MILLIS = 150L

/** Bookmarks shown among the start screen's quick sites; the rest are on the Bookmarks screen. */
private const val START_SCREEN_BOOKMARKS = 8

@OptIn(ExperimentalLayoutApi::class)
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun BrowserScreen(
    /** Chaya's places, from the bar: Home and the Library. The browser's own start page is a new tab's, never Home. */
    onPlace: (Place) -> Unit,
    onNavigateToHistory: () -> Unit = {},
    onNavigateToBookmarks: () -> Unit = {},
    /** Opens the file search for these words; blank to type them there. */
    onFindFiles: (String) -> Unit = {},
    /** Whether the browser was opened over the file search, whose results Back then returns to with [onBackToResults]. */
    openedOverResults: () -> Boolean = { false },
    onBackToResults: () -> Unit = {},
    onOpenAiModel: () -> Unit = {},
    viewModel: BrowserViewModel = viewModel()
) {
    val uiState by viewModel.uiState.collectAsState()
    val linkState by viewModel.linkState.collectAsState()
    var urlInput by remember { mutableStateOf("") }
    val snackbarHostState = remember { SnackbarHostState() }
    val startTorrent = rememberTorrentStarter(snackbarHostState, viewModel::startTorrent)
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    // Fullscreen video state (WebChromeClient custom view)
    var customView by remember { mutableStateOf<View?>(null) }
    var customViewCallback by remember {
        mutableStateOf<WebChromeClient.CustomViewCallback?>(null)
    }

    fun hideSystemBars() {
        runCatching {
            val window = (context as? Activity)?.window ?: return
            WindowCompat.setDecorFitsSystemWindows(window, false)
            WindowInsetsControllerCompat(window, window.decorView).apply {
                hide(WindowInsetsCompat.Type.systemBars())
                systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        }
    }

    fun showSystemBars() {
        runCatching {
            val window = (context as? Activity)?.window ?: return
            WindowInsetsControllerCompat(window, window.decorView)
                .show(WindowInsetsCompat.Type.systemBars())
        }
    }

    fun enterFullscreen(view: View, callback: WebChromeClient.CustomViewCallback) {
        customView = view
        customViewCallback = callback
        hideSystemBars()
    }

    fun exitFullscreen() {
        customViewCallback?.onCustomViewHidden()
        customViewCallback = null
        customView = null
        showSystemBars()
    }

    // Sync input when page loads
    LaunchedEffect(uiState.address) {
        if (uiState.address.isNotEmpty()) {
            urlInput = uiState.address
        }
    }

    // Back leaves full screen first; then see BackStep
    BackHandler(enabled = customView != null) { exitFullscreen() }

    // A download asked for before notifications were allowed takes two steps. First a one-line sentence
    // (BrowserSheet.Notifications, Phase 0.5): the download is not obviously notification-related, so explain
    // first, and "Not now" still downloads. Then, after Allow, Android's own question, which this waits for.
    var awaitingPermission by remember { mutableStateOf<AskedDownload?>(null) }

    /** Starts [asked] and says so; [notificationsOn] false says it runs without notifications. */
    fun startAsked(asked: AskedDownload, notificationsOn: Boolean) {
        fun say(message: String) {
            scope.launch { snackbarHostState.showSnackbar(message = message, duration = SnackbarDuration.Short) }
        }
        when (asked) {
            is AskedDownload.File -> {
                viewModel.downloadMedia(asked.media)
                say(if (notificationsOn) "Downloading ${downloadLabel(asked.media)}" else "Downloading (notifications off)")
            }
            is AskedDownload.LinkQuality -> viewModel.downloadLink(asked.choice, asked.subtitlePipeline) { label ->
                say(if (notificationsOn) "Downloading $label" else "Downloading (notifications off)")
            }
            is AskedDownload.PlaylistSelection -> viewModel.savePlaylistVideos(
                videos = asked.videos,
                quality = asked.quality,
                makeSubtitles = asked.makeSubtitles,
            ) { count ->
                val msg = if (count == 1) "Saving 1 video" else "Saving $count videos"
                say(if (notificationsOn) msg else "$msg (notifications off)")
            }
        }
    }

    // First-run hint (Phase 4.5): shown once, persisted in SharedPreferences.
    // Plain SharedPreferences — one boolean, no DataStore dependency warranted.
    var showOnboardingHint by remember {
        mutableStateOf(
            context.getSharedPreferences("chaya_prefs", android.content.Context.MODE_PRIVATE)
                .getBoolean("onboarding_seen", true)
                .not()
        )
    }
    fun dismissOnboardingHint() {
        showOnboardingHint = false
        context.getSharedPreferences("chaya_prefs", android.content.Context.MODE_PRIVATE)
            .edit { putBoolean("onboarding_seen", true) }
    }

    val notifPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        awaitingPermission?.let { asked ->
            awaitingPermission = null
            startAsked(asked, notificationsOn = granted)
        }
    }

    val adBlocker = remember { (context.applicationContext as ChayaApplication).adBlocker }
    val app = remember { context.applicationContext as ChayaApplication }
    val tabStore = remember { app.tabStore }
    val pageBookmarked by remember(uiState.address) { app.browsing.isBookmarked(uiState.address) }.collectAsState(initial = false)
    val bookmarkTiles by remember {
        app.browsing.recentBookmarks(START_SCREEN_BOOKMARKS).map { rows -> rows.map { QuickSite.of(it.url, it.title) } }
    }.collectAsState(initial = emptyList())
    var suggestions by remember { mutableStateOf(emptyList<Suggestion>()) }
    LaunchedEffect(urlInput) {
        // A short pause, so a fast typist does not query on every letter.
        delay(SUGGEST_AFTER_MILLIS)
        suggestions = if (urlInput.isBlank()) emptyList() else app.browsing.suggestions(urlInput)
    }

    /** Tab files are written off the main thread, one at a time and in order. */
    fun onTabDisk(work: () -> Unit) {
        app.appScope.launch(tabDisk) { runCatching(work) }
    }
    LaunchedEffect(Unit) {
        adBlocker.start()
        adBlocker.watchServiceWorkers()
    }
    val detectorJs = remember {
        runCatching {
            context.assets.open("detection/chaya_media_detector.js")
                .bufferedReader().readText()
        }.getOrDefault("")
    }
    val frameAgentJs = remember {
        runCatching { context.assets.open(FRAME_AGENT_ASSET).bufferedReader().readText() }.getOrDefault("")
    }
    val pageFilesJs = remember {
        runCatching { context.assets.open(PAGE_FILES_ASSET).bufferedReader().readText() }.getOrDefault("")
    }
    val scriptletJs = remember {
        runCatching { context.assets.open(SCRIPTLETS_ASSET).bufferedReader().readText() }.getOrDefault("")
    }

    val tabs = WebViewHolder.tabs
    // Read so that opening, closing or showing a tab, or a page loading in a tab not shown, recomposes.
    @Suppress("UNUSED_VARIABLE")
    val tabsVersion = tabs.version.collectAsState().value
    // A link the page wanted in a new window; opened by the effect below, outside the WebView's callback.
    var pendingNewTabUrl by remember { mutableStateOf<String?>(null) }
    // What a long press on the page landed on, for its menu; null when no menu is open.
    var pressedOn by remember { mutableStateOf<PressedOn?>(null) }
    // Files pages asked the browser to save, until each is seen to: a page may save several at once.
    val pageDownloads = remember { Channel<AskedOfTab>(Channel.UNLIMITED) }
    // How far the page is pulled down at its top (0 to 1), and whether it was let go far enough to load again.
    var pulled by remember { mutableFloatStateOf(0f) }
    var pullRefreshRequested by remember { mutableStateOf(false) }

    // Packages all destination-specific WebView callbacks so one atomic router update owns their lifetime together.
    val callbackState = RetainedWebViewCallbackState(
        onNavigationInvalidated = viewModel::onNavigationInvalidated,
        onPageStarted = viewModel::onPageStarted,
        onPageFinished = viewModel::onPageFinished,
        onProgressChanged = viewModel::onProgressChanged,
        onNavigationStateChanged = viewModel::onNavigationStateChanged,
        onEnterFullscreen = ::enterFullscreen,
        onExitFullscreen = ::exitFullscreen,
        onAddressChanged = viewModel::onPageAddressChanged,
        onOpenInNewTab = { pendingNewTabUrl = it },
        onPressed = { pressedOn = it },
        onPulled = { pulled = it },
        onPullToRefresh = { pullRefreshRequested = true },
        onDownload = { download -> tabs.active?.let { pageDownloads.trySend(AskedOfTab(it.id, download)) } },
    )

    /** Routes the tab shown to the browser's state, and every other tab to the state it keeps for itself. */
    fun bindTabs() {
        for (tab in tabs.all) {
            if (tab.id == tabs.activeId) {
                tab.interceptor.updateOnMediaDetected { media, navigationGeneration ->
                    viewModel.onMediaDetected(media, navigationGeneration)
                }
                tab.bridge.updateCallbacks(
                    onMediaDetected = { media, navigationGeneration ->
                        viewModel.onMediaDetected(media, navigationGeneration)
                    },
                    onMediaCandidate = { candidate, navigationGeneration ->
                        viewModel.verifyMediaCandidate(candidate, navigationGeneration)
                    },
                    onPageMeta = viewModel::onPageMeta,
                )
                tab.callbacks.update(callbackState)
            } else {
                tab.interceptor.updateOnMediaDetected { _, _ -> }
                tab.bridge.updateCallbacks(onMediaDetected = { _, _ -> }, onMediaCandidate = { _, _ -> })
                tab.callbacks.update(
                    backgroundCallbacks(
                        tab = tab,
                        nextGeneration = viewModel::nextNavigationGeneration,
                        onChanged = tabs::changed,
                        onOpenInNewTab = { pendingNewTabUrl = it },
                        onDownload = { download -> pageDownloads.trySend(AskedOfTab(tab.id, download)) },
                    ),
                )
            }
        }
    }

    /** Said once when a page's renderer stopped, so a page that vanished and came back is not a mystery. */
    var rendererNotice by remember { mutableStateOf<String?>(null) }
    // A pop-up or redirect Chaya's guard blocked in the tab shown, offered to the person to open anyway.
    var blockedNotice by remember { mutableStateOf<BlockedNotice?>(null) }

    /**
     * Gives [tab] a WebView. A tab coming back from disk ([restore]) gets its back and forward history again;
     * when that cannot be read, it opens its address only.
     */
    fun makeLive(tab: BrowserTab, restore: Boolean) {
        if (tab.webView != null) return
        val web = createChayaWebView(
            ctx = context,
            bridge = tab.bridge,
            interceptor = tab.interceptor,
            adBlock = tab.adBlock,
            detectorJs = detectorJs,
            frameAgentJs = frameAgentJs,
            scriptletJs = scriptletJs,
            pageFilesJs = pageFilesJs,
            callbacks = tab.callbacks,
            onVisited = { url, title -> app.appScope.launch { app.browsing.visited(url, title) } },
            onTitled = { url, title -> app.appScope.launch { app.browsing.titled(url, title) } },
            onBlocked = { page ->
                if (tab.id == tabs.activeId) blockedNotice = BlockedNotice(tab.id, page, (blockedNotice?.sequence ?: 0) + 1)
            },
            onRendererGone = {
                // The page's renderer stopped. This tab's WebView is unusable; the others' get their own call.
                tab.webView?.let { dead ->
                    (dead.parent as? ViewGroup)?.removeView(dead)
                    destroyLater(dead)
                }
                tab.webView = null
                if (tab.id == tabs.activeId) {
                    // The tab shown gets a new WebView at once and its page again, unless that keeps happening.
                    val now = SystemClock.elapsedRealtime()
                    val reload = RendererLoss.shouldReload(tab.rendererGoneAt, now)
                    tab.rendererGoneAt = now
                    makeLive(tab, restore = false)
                    val page = viewModel.uiState.value
                    if (reload && !page.homeVisible && page.address.isNotEmpty()) tab.webView?.loadUrl(page.address)
                    rendererNotice = if (reload) "The page stopped working and was opened again"
                    else "The page keeps stopping. Tap reload to try again"
                }
                tabs.changed()
            },
            onIcon = { icon ->
                // The WebView owns the bitmap it hands over; a copy is written off the main thread.
                val copy = runCatching { icon.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
                if (copy != null) {
                    onTabDisk {
                        tabStore.writeIcon(tab.id) { out -> TabPictures.writePng(copy, out) }
                        copy.recycle()
                        tabs.changed()
                    }
                }
            },
        )
        tab.webView = web
        if (!restore) return
        val bytes = tabStore.readState(tab.id)
        if (bytes == null || !WebViewStates.restore(web, bytes)) {
            val page = tab.saved
            if (page != null && !page.homeVisible && page.address.isNotEmpty()) web.loadUrl(page.address)
        }
    }

    /** A new tab with its own page helpers, not yet shown; [live] gives it its WebView now. */
    fun newTab(id: Long = tabs.nextId(), live: Boolean = true): BrowserTab {
        val interceptor = MediaInterceptor { _, _ -> }
        val tab = BrowserTab(
            id = id,
            interceptor = interceptor,
            bridge = MediaBridge(
                onMediaDetected = { _, _ -> },
                onMediaCandidate = { _, _ -> },
                wasRequested = interceptor::wasRequested,
            ),
            adBlock = adBlocker.newSession(),
            callbacks = RetainedWebViewCallbacks(callbackState),
        )
        tab.saved = BrowserUiState()
        if (live) makeLive(tab, restore = false)
        return tab
    }

    // The tabs, once per process: those saved when Android last closed the app, else one new one. Tabs outlive
    // this screen, as the single WebView did. Restored tabs start discarded; only the one shown gets a WebView.
    remember {
        if (tabs.active == null) {
            val saved = tabStore.load()
            if (saved != null) {
                tabs.reserveIds(saved.tabs.maxOf { it.id })
                for (entry in saved.tabs) {
                    val tab = newTab(id = entry.id, live = false)
                    tab.saved = BrowserUiState(url = entry.url, pageTitle = entry.title, homeVisible = entry.url.isEmpty())
                    tab.from = entry.from
                    tab.openerId = entry.openerId
                    tabs.add(tab)
                    tabs.activate(tab.id) // keeps the saved order: each goes after the one before
                }
                val first = tabs.all.firstOrNull { it.id == saved.activeId } ?: tabs.all.first()
                makeLive(first, restore = true)
                // Its history is back already, before its page has loaded (or offline, when it never does)
                val web = first.webView
                viewModel.switchTab(first.saved, web?.canGoBack() == true, web?.canGoForward() == true)
                first.saved = null
                tabs.activate(first.id)
                urlInput = viewModel.uiState.value.address
            } else {
                val first = newTab()
                first.saved = null
                tabs.add(first)
                tabs.activate(first.id)
            }
        }
        true
    }
    val activeTab = tabs.active
    // Rebind after every composition so retained objects never route to an old screen's state.
    SideEffect { bindTabs() }

    fun activeWebView(): WebView? = tabs.active?.webView

    // Stops old-page callbacks and HEAD work before any explicit top-level navigation request reaches WebView.
    fun invalidateDetectionSession() {
        val tab = tabs.active ?: return
        tab.bridge.invalidateNavigation()
        tab.interceptor.invalidateNavigation()
        tab.callbacks.onNavigationInvalidated()
    }

    /** The tabs as they are now, for [TabStore]: the tab shown is described by the browser's own state. */
    fun savedTabs(): TabStore.Saved = TabStore.Saved(
        tabs = tabs.all.map { tab ->
            val page = if (tab.id == tabs.activeId) viewModel.uiState.value else tab.saved ?: BrowserUiState()
            TabStore.SavedTab(
                id = tab.id,
                url = if (page.homeVisible) "" else page.address,
                title = if (page.homeVisible) "" else page.pageTitle,
                from = tab.from,
                // Not a closed tab's: its number may be another's after a restart
                openerId = tabs.openerOf(tab)?.id,
            )
        },
        activeId = tabs.activeId,
    )

    fun persistTabs() {
        val saved = savedTabs()
        onTabDisk { tabStore.save(saved) }
    }

    /** Keeps [tab]'s history on disk and, unless it is on the start screen, a picture of its page. */
    fun rememberTab(tab: BrowserTab, onStartScreen: Boolean) {
        val web = tab.webView ?: return
        val bytes = WebViewStates.save(web)
        val picture = if (onStartScreen) null else TabPictures.capture(web)
        onTabDisk {
            bytes?.let { tabStore.writeState(tab.id, it) }
            when {
                onStartScreen -> tabStore.thumbnail(tab.id).delete()
                picture != null -> {
                    tabStore.writeThumbnail(tab.id) { out -> TabPictures.writeWebp(picture, out) }
                    picture.recycle()
                }
            }
            tabs.changed()
        }
    }

    /** Destroys a tab's WebView to save memory; its history stays on disk for when it is shown again. */
    fun discard(tab: BrowserTab) {
        val web = tab.webView ?: return
        WebViewStates.save(web)?.let { bytes -> onTabDisk { tabStore.writeState(tab.id, bytes) } }
        (web.parent as? ViewGroup)?.removeView(web)
        web.destroy()
        tab.webView = null
    }

    /** Shows [target]: the tab left keeps its page state, and [target]'s comes back. */
    fun showTab(target: BrowserTab) {
        val current = tabs.active
        if (current?.id == target.id) return
        if (customView != null) exitFullscreen()
        current?.let { rememberTab(it, viewModel.uiState.value.homeVisible) }
        makeLive(target, restore = true)
        val web = target.webView
        val kept = viewModel.switchTab(target.saved, web?.canGoBack() == true, web?.canGoForward() == true)
        current?.saved = kept
        target.saved = null
        tabs.activate(target.id)
        bindTabs()
        urlInput = viewModel.uiState.value.address
        tabs.toDiscard().forEach(::discard)
        persistTabs()
    }

    val noCount = remember { MutableStateFlow(0) }
    val noSite = remember { MutableStateFlow("") }
    val adBlocked by (activeTab?.adBlock?.blocked ?: noCount).collectAsState()
    val adSite by (activeTab?.adBlock?.site ?: noSite).collectAsState()
    val adBlockEnabled by adBlocker.settings.enabled.collectAsState()
    val adAllowedSites by adBlocker.settings.allowedSites.collectAsState()
    val adEngine by adBlocker.engine.collectAsState()
    var showTabGrid by remember { mutableStateOf(false) }
    // A fresh tab's address field asks for focus once; the field says when it has it
    var focusAddress by remember { mutableStateOf(false) }
    // A sheet opening (a link shared from another app, say) shows over the tab grid's place: what was just asked for.
    LaunchedEffect(uiState.sheet) {
        if (uiState.sheet != null) showTabGrid = false
    }

    // Ranks and names the page's media; pure and cheap, so it recomputes only when its inputs change.
    val sheetModel = remember(
        uiState.detectedMedia,
        uiState.pageMeta,
        uiState.url,
        uiState.pageTitle,
        uiState.hiddenSegmentCount,
    ) {
        MediaRanker.rank(
            media = uiState.detectedMedia,
            pageMeta = uiState.pageMeta,
            pageUrl = uiState.url,
            pageTitle = uiState.pageTitle,
            hiddenSegmentCount = uiState.hiddenSegmentCount,
        )
    }

    fun navigateToUrl(rawInput: String) {
        val query = rawInput.trim()
        if (query.isEmpty()) return
        TorrentLink.inText(query)?.let { return startTorrent(it, null) }

        val targetUrl = addressFor(query)
        urlInput = targetUrl
        invalidateDetectionSession()
        activeWebView()?.loadUrl(targetUrl)
    }

    LaunchedEffect(uiState.thoroughScanRequest) {
        val scanRequest = uiState.thoroughScanRequest ?: return@LaunchedEffect
        val tab = tabs.active
        val webView = tab?.webView ?: return@LaunchedEffect
        if (uiState.homeVisible ||
            uiState.url != scanRequest.pageUrl ||
            uiState.navigationGeneration != scanRequest.navigationGeneration ||
            webView.url != scanRequest.pageUrl ||
            !tab.bridge.enableThoroughScan(scanRequest.pageUrl, scanRequest.navigationGeneration)
        ) {
            viewModel.completeThoroughScanRequest(scanRequest)
            return@LaunchedEffect
        }

        viewModel.completeThoroughScanRequest(scanRequest)
        webView.evaluateJavascript(
            "window.__chayaScanMoreThoroughly && window.__chayaScanMoreThoroughly();",
            null,
        )
    }

    fun requestPermissionAndDownload(media: DetectedMedia) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            viewModel.askAboutNotifications(AskedDownload.File(media))
        } else {
            startAsked(AskedDownload.File(media), notificationsOn = true)
        }
    }

    /** Starts a quality chosen in a link's sheet, asking about notifications first as a detected file does. */
    fun requestPermissionAndDownloadLink(choice: PlatformChoice, subtitlePipeline: SubtitlePipeline? = null) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            viewModel.askAboutNotifications(AskedDownload.LinkQuality(choice, subtitlePipeline))
        } else {
            startAsked(AskedDownload.LinkQuality(choice, subtitlePipeline), notificationsOn = true)
        }
    }

    /** Queues videos chosen in the playlist picker, asking about notifications first as a single video does. */
    fun requestPermissionAndSavePlaylist(videos: List<PlaylistVideo>, quality: QualityCap, makeSubtitles: Boolean) {
        if (videos.isEmpty()) return
        val asked = AskedDownload.PlaylistSelection(videos, quality, makeSubtitles)
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            viewModel.askAboutNotifications(asked)
        } else {
            startAsked(asked, notificationsOn = true)
        }
    }

    /** After the notification sentence: Allow asks Android, Not now downloads without notifications. */
    fun proceedFromRationale(allow: Boolean) {
        val asked = viewModel.answerNotifications() ?: return
        if (allow) {
            awaitingPermission = asked
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            startAsked(asked, notificationsOn = false)
        }
    }

    val downloads by viewModel.downloads.collectAsState()
    // How the downloads still going are getting on, as the bar's Library slot shows it on every screen
    val saving = remember(downloads) { Saving.of(downloads) }

    /** What the person copied, as text; read only when they tap Paste or the bar's Paste a link. */
    fun copiedText(): String = context.getSystemService(ClipboardManager::class.java)?.primaryClip
        ?.takeIf { it.itemCount > 0 }
        ?.getItemAt(0)
        ?.coerceToText(context)
        ?.toString()
        ?.trim()
        .orEmpty()

    /** Fills the address bar from the clipboard; a link opens straight away. The clipboard is read only when Paste is tapped. */
    fun pasteFromClipboard() {
        val text = copiedText()
        when {
            text.isEmpty() -> scope.launch {
                snackbarHostState.showSnackbar("Your clipboard is empty", duration = SnackbarDuration.Short)
            }
            TorrentLink.inText(text) != null -> navigateToUrl(text)
            // A link to a video or supported site opens its download sheet; non-media http(s) links fall back to the browser.
            viewModel.openLink(text, allowOther = true, fallbackToBrowser = true, fallbackInNewTab = false) -> Unit
            text.startsWith("http://") || text.startsWith("https://") -> navigateToUrl(text)
            else -> urlInput = text
        }
    }

    /** Replaces any message still showing, so quick successive actions never queue up stale snackbars. */
    fun showMessage(text: String) {
        scope.launch {
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(message = text, duration = SnackbarDuration.Short)
        }
    }

    LaunchedEffect(rendererNotice) {
        rendererNotice?.let(::showMessage)
        rendererNotice = null
    }

    // What the guard blocked, with Open: a guess can be wrong, and the person decides.
    LaunchedEffect(blockedNotice) {
        val notice = blockedNotice ?: return@LaunchedEffect
        scope.launch {
            snackbarHostState.currentSnackbarData?.dismiss()
            val result = snackbarHostState.showSnackbar(
                message = notice.page.message,
                actionLabel = "Open",
                duration = SnackbarDuration.Short,
            )
            if (result != SnackbarResult.ActionPerformed) return@launch
            val tab = tabs.all.firstOrNull { it.id == notice.tabId } ?: return@launch
            if (notice.page.popup) {
                pendingNewTabUrl = notice.page.url
            } else {
                tab.webView?.loadUrl(notice.page.url)
            }
        }
        blockedNotice = null
    }

    /** Reloads the page shown; a new WebView left blank after its page kept stopping opens the page instead. */
    fun reloadPage() {
        val web = activeWebView() ?: return
        val page = viewModel.uiState.value
        if (web.url.isNullOrEmpty() && !page.homeVisible && page.address.isNotEmpty()) web.loadUrl(page.address) else web.reload()
    }

    /**
     * Opens a new tab, on the start screen or at [url]; past the limit, [url] opens in the tab shown instead and this
     * is false, as for a torrent's link, which opens nothing. The tab remembers how it came to be open ([from]), and the tab shown when that has a page: Back returns
     * there ([BackStep]). Not when [overShown] is false: the person was on Home or in the Library, not on that page.
     */
    fun openNewTab(url: String?, from: TabFrom, overShown: Boolean = true): Boolean {
        if (url != null && TorrentLink.isOne(url)) {
            startTorrent(url, null)
            return false
        }
        if (!tabs.canOpenMore) {
            showMessage("Close a tab to open another (up to ${tabs.maxTabs})")
            if (url != null) navigateToUrl(url)
            return false
        }
        val tab = newTab()
        tab.from = from
        tab.openerId = tabs.activeId.takeIf { overShown && !viewModel.uiState.value.homeVisible }
        val target = url?.trim()?.takeIf { it.isNotEmpty() }?.let(::addressFor)
        // A blank tab is for typing in: its field is ready, keyboard up, as a browser's new tab is.
        if (target == null) focusAddress = true
        // A tab opened for a page shows that page from the start, as a tab restored from disk does, rather than its
        // start screen until the page says it began: a link opened from the long-press menu was left on the start
        // screen with its address in the field.
        if (target != null) tab.saved = openingState(target, viewModel.nextNavigationGeneration())
        tabs.add(tab)
        showTab(tab)
        if (target != null) {
            urlInput = target
            // Loaded once its WebView is on screen (at once if it already is).
            tab.webView?.let { web -> web.doOnAttach { web.loadUrl(target) } }
        }
        return true
    }

    /**
     * The bar's Paste a link, from Home or the Library, with what was copied: a video's link opens its sheet, as a link
     * shared to Chaya does; any other link loads in a new tab; words wait in a new tab's field, to search for; with
     * nothing copied, a new tab is ready to type in, and says so.
     */
    fun pasteFromBar(text: String) {
        when {
            text.isEmpty() -> {
                openNewTab(null, TabFrom.START, overShown = false)
                showMessage("Nothing is copied yet. Type or paste a link here")
            }
            TorrentLink.inText(text) != null -> navigateToUrl(text)
            viewModel.openLink(text, allowOther = true, fallbackToBrowser = true, fallbackInNewTab = true) -> Unit
            text.startsWith("http://") || text.startsWith("https://") -> openNewTab(text, TabFrom.OUTSIDE, overShown = false)
            else -> {
                openNewTab(null, TabFrom.START, overShown = false)
                urlInput = text
            }
        }
    }

    /**
     * Closes [target]; closing the tab shown shows [then] when it is given and still open, else its neighbour, and
     * closing the last opens a fresh one.
     */
    fun closeTab(target: BrowserTab, then: BrowserTab? = null) {
        val next = tabs.remove(target.id)?.let { neighbour -> then?.takeIf { it in tabs.all } ?: neighbour }
        target.webView?.let { web ->
            (web.parent as? ViewGroup)?.removeView(web)
            web.destroy()
        }
        target.webView = null
        onTabDisk { tabStore.remove(target.id) }
        when {
            next != null -> showTab(next)
            tabs.active == null -> {
                val fresh = newTab()
                tabs.add(fresh)
                showTab(fresh)
            }
            else -> persistTabs()
        }
    }

    // What was opened from the file search, whose results are under the browser; null when it was not opened from there
    var fromResults by rememberSaveable(stateSaver = FromResultsSaver) { mutableStateOf<FromResults?>(null) }

    /** The tab shown is on its start page again, as when it was opened: its page and history go. */
    fun toStartPage() {
        val tab = tabs.active ?: return
        invalidateDetectionSession()
        tab.webView?.let { web ->
            (web.parent as? ViewGroup)?.removeView(web)
            web.destroy()
        }
        tab.webView = null
        onTabDisk { tabStore.remove(tab.id) }
        makeLive(tab, restore = false)
        tab.from = TabFrom.START
        viewModel.switchTab(incoming = null, canGoBack = false, canGoForward = false)
        urlInput = ""
        tabs.changed()
        persistTabs()
    }

    // One answer to what Back does, for the phone's Back and the bar's arrow
    val backStep = BackStep.of(
        tabId = tabs.activeId,
        page = uiState,
        from = activeTab?.from ?: TabFrom.START,
        openerOpen = tabs.openerOfShown() != null,
        results = fromResults,
    )

    fun goBack() {
        when (backStep) {
            BackStep.PAGE -> {
                invalidateDetectionSession()
                activeWebView()?.goBack()
            }
            BackStep.OPENER -> tabs.active?.let { closeTab(it, then = tabs.openerOfShown()) }
            BackStep.START_PAGE -> toStartPage()
            BackStep.RESULTS -> {
                if (fromResults is FromResults.Page) tabs.active?.let { closeTab(it, then = tabs.openerOfShown()) }
                fromResults = null
                onBackToResults()
            }
            BackStep.LEAVE -> Unit
        }
    }
    BackHandler(enabled = customView == null && backStep != BackStep.LEAVE) { goBack() }

    /** Closes every tab and deletes their files (history, pictures, icons), then opens a fresh one. */
    fun closeAllTabs() {
        if (customView != null) exitFullscreen()
        for (tab in tabs.all) {
            tabs.remove(tab.id)
            tab.webView?.let { web ->
                (web.parent as? ViewGroup)?.removeView(web)
                web.destroy()
            }
            tab.webView = null
        }
        onTabDisk { tabStore.clear() }
        val fresh = newTab()
        tabs.add(fresh)
        showTab(fresh)
    }

    // Saved when a page finishes and when the tab list changes; history and a picture also when the app goes to
    // the background, which is when Android may close it.
    LaunchedEffect(uiState.address, uiState.pageTitle, uiState.homeVisible, uiState.isLoading, tabsVersion) {
        delay(TAB_SAVE_SETTLE_MILLIS)
        if (!uiState.isLoading) tabs.active?.webView?.let { web -> WebViewStates.save(web) }?.let { bytes ->
            val id = tabs.activeId
            onTabDisk { tabStore.writeState(id, bytes) }
        }
        persistTabs()
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            // Out of sight (Home, the Library, another app), the pages stop: a video on one no longer plays on
            // behind them. Back on screen, they carry on.
            if (event == Lifecycle.Event.ON_START) tabs.all.forEach { tab -> tab.webView?.onResume() }
            if (event == Lifecycle.Event.ON_STOP) {
                tabs.all.forEach { tab -> tab.webView?.onPause() }
                tabs.all.forEach { tab ->
                    if (tab.id == tabs.activeId) rememberTab(tab, viewModel.uiState.value.homeVisible)
                    else tab.webView?.let { web -> WebViewStates.save(web) }?.let { bytes -> onTabDisk { tabStore.writeState(tab.id, bytes) } }
                }
                persistTabs()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Whether the browser was opened to show something picked elsewhere, which is waiting; what comes while it is on
    // screen came from its page (a page's Web search).
    var arriving by remember { mutableStateOf(PagesToOpen.pending.value != null || SharedLinks.pending.value != null) }

    // A page picked on the History or Bookmarks screen opens in the tab shown.
    val pageToOpen by PagesToOpen.pending.collectAsState()
    LaunchedEffect(pageToOpen) {
        val page = pageToOpen ?: return@LaunchedEffect
        PagesToOpen.consume(page)
        when {
            page.paste -> pasteFromBar(copiedText())
            page.newTab -> {
                val opened = openNewTab(page.text.ifBlank { null }, if (arriving) TabFrom.OUTSIDE else TabFrom.PAGE)
                if (opened && arriving && openedOverResults()) fromResults = FromResults.Page(tabs.activeId)
            }
            else -> navigateToUrl(page.text)
        }
        arriving = false
    }

    LaunchedEffect(pendingNewTabUrl) {
        val url = pendingNewTabUrl ?: return@LaunchedEffect
        pendingNewTabUrl = null
        openNewTab(url, TabFrom.PAGE)
    }

    /** A file a page saves: its Download button, or a link that is a file. */
    fun takePageDownload(tabId: Long, reported: PageDownload) {
        // A tab opened only for the file never had a page: the file is asked for from the page with the link
        val download = if (reported.pageUrl != null) reported else reported.copy(
            pageUrl = tabs.all.firstOrNull { it.id == tabId && it.from == TabFrom.PAGE }
                ?.let(tabs::openerOf)?.saved?.url?.takeIf { it.isNotEmpty() },
        )
        scope.launch {
            if (!download.asked) {
                val site = download.pageUrl?.let(MediaUrlClassifier::hostOf)?.removePrefix("www.") ?: "This page"
                snackbarHostState.currentSnackbarData?.dismiss()
                val answer = snackbarHostState.showSnackbar("$site wants to save a file", actionLabel = "Save", duration = SnackbarDuration.Long)
                if (answer != SnackbarResult.ActionPerformed) return@launch
            }
            if (download.isMadeByPage) {
                viewModel.savePageFile(download, ::showMessage)
                return@launch
            }
            val file = viewModel.fileOf(download)
            // One question at a time: a second file of the page does not take the first's place under it
            val asking = viewModel.uiState.value.sheet is BrowserSheet.Notifications || awaitingPermission != null
            if (asking) startAsked(AskedDownload.File(file), notificationsOn = false) else requestPermissionAndDownload(file)
        }
        // The tab a link opened for the file has nothing to show: back to where the link was
        if (download.inEmptyTab) {
            val tab = tabs.all.firstOrNull { it.id == tabId }
            when {
                tab == null -> Unit
                tabId != tabs.activeId -> closeTab(tab)
                backStep == BackStep.OPENER || backStep == BackStep.RESULTS -> goBack()
                else -> toStartPage()
            }
        }
    }
    val takeDownload by rememberUpdatedState<(AskedOfTab) -> Unit> { takePageDownload(it.tabId, it.download) }
    LaunchedEffect(Unit) { for (asked in pageDownloads) takeDownload(asked) }

    // The page let go after being pulled down far enough at its top: it loads again.
    LaunchedEffect(pullRefreshRequested) {
        if (!pullRefreshRequested) return@LaunchedEffect
        pullRefreshRequested = false
        pulled = 0f
        if (!viewModel.uiState.value.homeVisible) reloadPage()
    }

    /** Puts [text] on the clipboard; Android 13 and newer say so themselves. */
    fun copy(label: String, text: String, said: String) {
        context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText(label, text))
        if (Build.VERSION.SDK_INT < 33) showMessage(said)
    }

    /** Hands [url] to the app the person picks. */
    fun shareAddress(url: String) {
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, url)
        runCatching { context.startActivity(Intent.createChooser(send, null)) }
            .onFailure { showMessage("No app on this phone can share a link") }
    }

    /** Saves [url]: a video site's link opens its sheet, as a pasted one does; anything else downloads as a file. */
    fun downloadAddress(url: String) {
        if (viewModel.openLink(url, allowOther = false)) return
        val page = viewModel.uiState.value.url.takeIf { it.isNotEmpty() }
        requestPermissionAndDownload(DetectedMedia(url = url, pageUrl = page, mimeType = null, source = DetectionSource.DOM))
    }

    /** One row of a long press's menu, done. */
    fun act(pressed: PressedOn, action: PageAction) {
        val link = (pressed as? PressedOn.Link)?.url ?: (pressed as? PressedOn.Image)?.link
        val picture = (pressed as? PressedOn.Image)?.src
        when (action) {
            PageAction.OPEN_IN_NEW_TAB -> link?.let { openNewTab(it, TabFrom.PAGE) }
            PageAction.COPY_LINK -> link?.let { copy("Link", it, "Link copied") }
            PageAction.COPY_LINK_TEXT -> (pressed as? PressedOn.Link)?.let { copy("Link text", it.text, "Link text copied") }
            PageAction.DOWNLOAD_LINK -> link?.let(::downloadAddress)
            PageAction.SHARE_LINK -> link?.let(::shareAddress)
            PageAction.OPEN_IMAGE_IN_NEW_TAB -> picture?.let { openNewTab(it, TabFrom.PAGE) }
            PageAction.DOWNLOAD_IMAGE -> picture?.let(::downloadAddress)
            PageAction.COPY_IMAGE_ADDRESS -> picture?.let { copy("Image address", it, "Image address copied") }
            PageAction.SHARE_IMAGE -> picture?.let(::shareAddress)
        }
    }

    pressedOn?.let { pressed ->
        PageMenu(
            pressed = pressed,
            onAction = { action ->
                pressedOn = null
                act(pressed, action)
            },
            onDismiss = { pressedOn = null },
        )
    }

    // A link shared to Chaya from another app opens its sheet once the browser is on screen.
    val sharedText by SharedLinks.pending.collectAsState()
    LaunchedEffect(sharedText) {
        val text = sharedText ?: return@LaunchedEffect
        SharedLinks.consume(text)
        if (TorrentLink.inText(text) != null) {
            navigateToUrl(text)
        } else if (!viewModel.openLink(text, allowOther = true, fallbackToBrowser = false)) {
            showMessage("No web link was found in what you shared.")
        }
        if (arriving && openedOverResults()) {
            fromResults = FromResults.Link(tabs.activeId, viewModel.uiState.value.shownAddress)
        }
        arriving = false
    }

    // When an address-bar paste or new-tab submit returns unsupported, load it as a normal webpage.
    LaunchedEffect(viewModel) {
        viewModel.fallbackNavigation.collect { nav ->
            if (nav.inNewTab) openNewTab(nav.url, TabFrom.OUTSIDE, overShown = false) else navigateToUrl(nav.url)
        }
    }

    // What the page has to save, one value, for the bar's ink circle
    val pageFind = PageFind.of(uiState.homeVisible, linkState, uiState.profile, sheetModel, uiState.playlist)

    /** The bar under the page, and over the tab grid with Tabs lit; [newTab] is what its + does there. */
    @Composable
    fun PageBar(tabsShown: Boolean, newTab: () -> Unit = { openNewTab(null, TabFrom.START) }) {
        ChayaBar(
            place = Place.BROWSE,
            middle = BarMiddle.Page(backStep != BackStep.LEAVE, uiState.canGoForward, tabs.size, tabsShown),
            action = if (tabsShown) BarAction.NewTab else pageFind.action,
            progress = saving,
            onPlace = onPlace,
            onAction = {
                if (tabsShown) {
                    showTabGrid = false
                    newTab()
                } else {
                    when (val find = pageFind) {
                        PageFind.Nothing -> newTab()
                        is PageFind.Looking -> viewModel.toggleLinkSheet()
                        is PageFind.Found -> when (find.sheet) {
                            FoundSheet.LINK -> viewModel.toggleLinkSheet()
                            FoundSheet.PLAYLIST -> viewModel.togglePlaylistSheet()
                            FoundSheet.PROFILE -> viewModel.toggleProfileSheet()
                            FoundSheet.MEDIA -> viewModel.toggleMediaSheet()
                        }
                    }
                }
            },
            onBack = ::goBack,
            onForward = {
                invalidateDetectionSession()
                activeWebView()?.goForward()
            },
            onTabs = {
                if (tabsShown) {
                    showTabGrid = false
                } else {
                    // The shown tab's card pictures the page as it is now.
                    tabs.active?.let { rememberTab(it, uiState.homeVisible) }
                    showTabGrid = true
                }
            },
            // Swipe sideways along the bar for the tab beside this one.
            pillModifier = if (tabsShown) {
                Modifier
            } else {
                Modifier.swipeBetweenTabs(
                    hasPrevious = tabs.beside(-1) != null,
                    hasNext = tabs.beside(1) != null,
                ) { step -> tabs.beside(step)?.let { showTab(it) } }
            },
        )
    }

    val pageView = activeTab?.webView
    var editingAddress by remember { mutableStateOf(false) }
    val pinned = uiState.homeVisible || editingAddress || showTabGrid
    val threshold = with(LocalDensity.current) { 12.dp.toPx() }
    val bars = remember(pageView, uiState.navigationGeneration, pinned, threshold) { ScrollBars(threshold) }
    val visible = bars.visibleFraction()
    Box(modifier = Modifier.fillMaxSize()) {
        Scaffold(
            modifier = Modifier.background(MaterialTheme.colorScheme.background).systemBarsPadding().clipToBounds(),
            topBar = {
                Surface(modifier = Modifier.pageBar(visible), color = MaterialTheme.colorScheme.surface) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                // On a new tab it heads the page's own column; over a web page it takes the room
                                .padding(horizontal = if (uiState.homeVisible) PageMargin else 12.dp, vertical = 8.dp)
                        ) {
                            AddressBar(
                                url = uiState.address,
                                homeVisible = uiState.homeVisible,
                                input = urlInput,
                                onInputChange = { urlInput = it },
                                // On a new tab the field is where a link is pasted to save it, as with Home's Paste a link:
                                // a link to a video, post or account opens its sheet; anything else, an address or words, loads.
                                onGo = {
                                    if (!(uiState.homeVisible && viewModel.openLink(urlInput, allowOther = true, fallbackToBrowser = true, fallbackInNewTab = false))) {
                                        navigateToUrl(urlInput)
                                    }
                                },
                                onPaste = { pasteFromClipboard() },
                                onReload = {
                                    invalidateDetectionSession()
                                    reloadPage()
                                },
                                adBlock = AdBlockBadge(
                                    active = adBlockEnabled && adSite !in adAllowedSites,
                                    blocked = adBlocked,
                                ).takeIf { adSite.isNotEmpty() },
                                onAdBlock = { viewModel.openAdBlockSheet() },
                                bookmarked = pageBookmarked,
                                // Only a web page can be starred; the start screen and other pages have no star.
                                onToggleBookmark = if (BrowsingRecord.isWebPage(uiState.address)) {
                                    {
                                        val page = uiState
                                        scope.launch {
                                            val now = app.browsing.toggleBookmark(page.address, page.pageTitle)
                                            showMessage(if (now) "Added to bookmarks" else "Removed from bookmarks")
                                        }
                                    }
                                } else {
                                    null
                                },
                                suggestions = suggestions,
                                onSuggestion = { url -> navigateToUrl(url) },
                                onFindFiles = onFindFiles,
                                focusNow = focusAddress,
                                onFocused = { focusAddress = false },
                                onEditing = { editingAddress = it },
                                onOpenBookmarks = onNavigateToBookmarks,
                                onOpenHistory = onNavigateToHistory,
                            )
                        }

                        AnimatedVisibility(
                            visible = uiState.isLoading,
                            enter = fadeIn(ChayaMotion.tweenShort()),
                            exit = fadeOut(ChayaMotion.tweenShort())
                        ) {
                            LinearProgressIndicator(
                                progress = { uiState.progress / 100f },
                                modifier = Modifier.fillMaxWidth().height(2.dp),
                                color = LocalChayaColors.current.signal,
                                trackColor = Color.Transparent
                            )
                        }
                    }
                }
            },
            // Chaya's one bar: Home and the Library at its ends, the page's Back, Forward and Tabs between, and the
            // ink circle for what the page has to save, else a new tab. The page ends above it.
            bottomBar = {
                Box(Modifier.pageBar(visible, bottom = true).background(MaterialTheme.colorScheme.background)) {
                    PageBar(tabsShown = false)
                }
            },
            snackbarHost = { SnackbarHost(snackbarHostState) },
            containerColor = MaterialTheme.colorScheme.background
        ) { padding ->
            val pageInput = if (pinned) Modifier else Modifier.trackScrollBars(bars) {
                pageView?.canScrollVertically(1) == true
            }
            Box(modifier = Modifier.fillMaxSize().then(pageInput).pageViewport(padding, visible)) {
                // One place on screen for the tab shown; tabs keep their WebViews while not shown.
                val shownWebView = activeTab?.webView
                AndroidView(
                    factory = ::PageHost,
                    update = { host ->
                        if (shownWebView != null &&
                            (host.childCount != 1 || host.getChildAt(0) !== shownWebView)
                        ) {
                            host.removeAllViews()
                            (shownWebView.parent as? ViewGroup)?.removeView(shownWebView)
                            host.addView(
                                shownWebView,
                                FrameLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                ),
                            )
                        }
                    },
                    modifier = Modifier.fillMaxSize(),
                    // The WebViews live on for reattachment; only this screen's container goes.
                    onRelease = { host -> host.removeAllViews() }
                )

                // Pulled down at its top, the page shows how far; let go past the end, it loads again.
                PullIndicator(
                    pulled = if (uiState.homeVisible) 0f else pulled,
                    modifier = Modifier.align(Alignment.TopCenter),
                )

                NewTabPage(
                    visible = uiState.homeVisible,
                    showOnboardingHint = showOnboardingHint,
                    onDismissOnboardingHint = { dismissOnboardingHint() },
                    onSelectUrl = { target -> navigateToUrl(target) },
                    bookmarks = bookmarkTiles,
                    onOpenBookmarks = onNavigateToBookmarks,
                    onOpenHistory = onNavigateToHistory,
                    onFindFiles = { onFindFiles("") },
                )

                // Opt-in inspection stays separate from ordinary detection to avoid background HEAD traffic.
                ThoroughScanFabOverlay(
                    visible = !uiState.homeVisible &&
                            uiState.showThoroughScan &&
                            uiState.detectedMedia.isEmpty(),
                    onClick = { viewModel.requestThoroughScan() },
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(end = 20.dp, bottom = 20.dp),
                )

                // The video behind a link on a supported site: found, with the qualities it can be saved at.
                val watchPlaylist by viewModel.watchPlaylist.collectAsState()
                if (uiState.showLinkSheet && linkState !is LinkState.Idle) {
                    LinkSheet(
                        state = linkState,
                        onDismiss = { viewModel.dismissLinkSheet() },
                        onChoose = ::requestPermissionAndDownloadLink,
                        onSavePost = { indices ->
                            viewModel.downloadPost(indices) { count ->
                                showMessage(if (count == 1) "Saving 1 item" else "Saving $count items")
                            }
                        },
                        onRetry = { viewModel.retryLink() },
                        onRetryWithSignIn = { viewModel.retryLink(useSignIn = true) },
                        onOpenWebpage = { url ->
                            viewModel.dismissLinkSheet()
                            navigateToUrl(url)
                        },
                        onOpenAiModel = {
                            viewModel.dismissLinkSheet()
                            onOpenAiModel()
                        },
                        watchPlaylist = watchPlaylist,
                        onOpenPlaylist = { match -> viewModel.openPlaylist(match) },
                    )
                }

                // A YouTube playlist or channel: videos stream in for multi-select and deferred queueing.
                val playlistState by viewModel.playlistState.collectAsState()
                if (uiState.showPlaylistSheet && playlistState !is PlaylistState.Idle) {
                    PlaylistSheet(
                        state = playlistState,
                        onDismiss = { viewModel.dismissPlaylistSheet() },
                        onSave = ::requestPermissionAndSavePlaylist,
                        onRetry = { viewModel.retryPlaylist() },
                        onOpenWebpage = { url ->
                            viewModel.dismissPlaylistSheet()
                            navigateToUrl(url)
                        },
                    )
                }

                // An account's posts, saved as one ZIP; its sign-in is used only when chosen here.
                val sheetProfile = uiState.profile
                if (uiState.showProfileSheet && sheetProfile != null) {
                    ProfileSheet(
                        profile = sheetProfile,
                        signedIn = remember(sheetProfile) { viewModel.isSignedIn(sheetProfile.platform) },
                        onSave = { useSignIn ->
                            viewModel.saveProfile(useSignIn) { name -> showMessage("Saving $name") }
                        },
                        onSignIn = {
                            viewModel.dismissProfileSheet()
                            navigateToUrl(signInPageOf(sheetProfile.platform))
                        },
                        onDismiss = { viewModel.dismissProfileSheet() },
                    )
                }

                if (uiState.sheet == BrowserSheet.AdBlock) {
                    AdBlockSheet(
                        site = adSite,
                        blocked = adBlocked,
                        enabled = adBlockEnabled,
                        blocksOnSite = adSite !in adAllowedSites,
                        ruleCount = adEngine?.ruleCount,
                        lastUpdated = adBlocker.lists.lastUpdated(),
                        onEnabledChange = { on ->
                            adBlocker.settings.setEnabled(on)
                            invalidateDetectionSession()
                            reloadPage()
                        },
                        onBlocksOnSiteChange = { on ->
                            adBlocker.settings.setAllowed(adSite, allowed = !on)
                            invalidateDetectionSession()
                            reloadPage()
                        },
                        onDismiss = { viewModel.dismissAdBlockSheet() },
                    )
                }

                // Media detection bottom sheet
                if (uiState.showMediaSheet) {
                    DetectedMediaSheet(
                        model = sheetModel,
                        onDismiss = { viewModel.dismissMediaSheet() },
                        onDownload = { item ->
                            viewModel.dismissMediaSheet()
                            if (item.kind == MediaKind.STREAM) {
                                // One tap: best quality, no picker. The Quality button is for choosing.
                                showMessage("Preparing ${item.title.take(40)}…")
                                viewModel.downloadStreamBest(streamMediaFor(item)) { quality ->
                                    showMessage("Downloading ${item.title.take(40)}" + (quality?.let { " ($it)" } ?: ""))
                                }
                            } else {
                                requestPermissionAndDownload(fileMediaFor(item))
                            }
                        },
                        onChooseQuality = { item ->
                            viewModel.dismissMediaSheet()
                            viewModel.analyzeStream(streamMediaFor(item), item.durationSeconds)
                        }
                    )
                }

                // Quality picker for streaming (HLS/DASH) downloads
                uiState.qualityPickerState?.let { pickerState ->
                    QualitySelectorSheet(
                        state = pickerState,
                        onDismiss = { viewModel.dismissQualityPicker() },
                        onDownload = { tracks ->
                            if (tracks.isEmpty()) {
                                viewModel.downloadStreamFallback()
                            } else {
                                viewModel.downloadStream(tracks)
                            }
                        }
                    )
                }

                // Notification rationale (Phase 0.5): one sentence before the
                // system dialog; declining still starts the download.
                (uiState.sheet as? BrowserSheet.Notifications)?.let { sheet ->
                    NotificationRationaleSheet(
                        fileName = when (val asked = sheet.download) {
                            is AskedDownload.File -> downloadLabel(asked.media)
                            is AskedDownload.LinkQuality ->
                                (linkState as? LinkState.Found)?.let { "${it.media.title} (${asked.choice.label})" }
                                    ?: asked.choice.label
                            is AskedDownload.PlaylistSelection ->
                                if (asked.videos.size == 1) "1 video" else "${asked.videos.size} videos"
                        },
                        onAllow = { proceedFromRationale(true) },
                        onNotNow = { proceedFromRationale(false) },
                    )
                }
            }
        }

        // Every tab as a card, over the whole screen.
        TabGridOverlay(visible = showTabGrid) {
            TabGrid(
                tabs = tabs.all.map { tab ->
                    val page = if (tab.id == tabs.activeId) uiState else tab.saved ?: BrowserUiState()
                    TabSummary.of(
                        tab.id,
                        page,
                        thumbnail = tabStore.thumbnail(tab.id).takeUnless { page.homeVisible },
                        icon = tabStore.icon(tab.id).takeUnless { page.homeVisible },
                    )
                },
                activeId = tabs.activeId,
                picturesVersion = tabsVersion,
                onSelect = { id ->
                    showTabGrid = false
                    tabs.all.firstOrNull { it.id == id }?.let(::showTab)
                },
                onClose = { id -> tabs.all.firstOrNull { it.id == id }?.let(::closeTab) },
                onNewTab = {
                    showTabGrid = false
                    openNewTab(null, TabFrom.START)
                },
                onCloseAll = {
                    showTabGrid = false
                    closeAllTabs()
                },
                onDismiss = { showTabGrid = false },
                bottomBar = { newTab -> PageBar(tabsShown = true, newTab = newTab) },
            )
        }

        // Fullscreen video overlay — covers everything including bars.
        customView?.let { view ->
            Surface(
                modifier = Modifier.fillMaxSize(),
                color = Color.Black
            ) {
                AndroidView(
                    factory = { view },
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
    }
}

@Composable
internal fun ThoroughScanFabOverlay(
    visible: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val reducedMotion = LocalReducedMotion.current
    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = if (reducedMotion) fadeIn(ChayaMotion.tweenShort())
        else scaleIn(initialScale = 0.8f, animationSpec = ChayaMotion.springSmooth()) +
                fadeIn(ChayaMotion.tweenShort()),
        exit = if (reducedMotion) fadeOut(ChayaMotion.tweenShort())
        else scaleOut(targetScale = 0.8f, animationSpec = ChayaMotion.tweenShort()) +
                fadeOut(ChayaMotion.tweenShort()),
    ) {
        ExtendedFloatingActionButton(
            onClick = onClick,
            icon = {
                Icon(
                    imageVector = ChayaIcons.Search,
                    contentDescription = null,
                )
            },
            text = { Text("Scan more thoroughly") },
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
            modifier = Modifier.pressScale(0.96f),
        )
    }
}

@Composable
internal fun TabGridOverlay(
    visible: Boolean,
    content: @Composable () -> Unit,
) {
    val reducedMotion = LocalReducedMotion.current
    AnimatedVisibility(
        visible = visible,
        enter = if (reducedMotion) fadeIn(ChayaMotion.tweenShort())
        else fadeIn(ChayaMotion.tweenShort()) + scaleIn(ChayaMotion.tweenStandard(), initialScale = 1.04f),
        exit = if (reducedMotion) fadeOut(ChayaMotion.tweenShort())
        else fadeOut(ChayaMotion.tweenShort()) + scaleOut(ChayaMotion.tweenStandard(), targetScale = 1.04f),
    ) {
        content()
    }
}

// --------------------------------------------------------------------- //
// WebView construction
// --------------------------------------------------------------------- //

/** Tracks whether the active WebView navigation is awaiting document commit or holds a committed capability. */
internal sealed interface DetectorNavigationSession {
    val pageUrl: String
    val navigationGeneration: Long

    /** Navigation has started; any previous capability is revoked until the destination document commits. */
    data class Pending(
        override val pageUrl: String,
        override val navigationGeneration: Long,
    ) : DetectorNavigationSession

    /** The destination document has committed and holds its freshly minted bridge [capability]. */
    data class Committed(
        override val pageUrl: String,
        override val navigationGeneration: Long,
        val capability: String,
    ) : DetectorNavigationSession
}

/** Whether [input] is words to search for, not an address ([addressFor]). */
internal fun isWords(input: String): Boolean {
    val query = input.trim()
    return query.isNotEmpty() && "://" !in query && (" " in query || "." !in query)
}

/** What the address bar's [input] opens: an address as it is, a bare site with https://, anything else searched. */
internal fun addressFor(input: String): String {
    val query = input.trim()
    return when {
        query.startsWith("http://") || query.startsWith("https://") -> query
        query.contains(".") && !query.contains(" ") -> "https://$query"
        else -> "https://www.google.com/search?q=${URLEncoder.encode(query, "UTF-8")}"
    }
}

/** Keeps what was opened from the file search while Android has the screen away; null saves as nothing. */
internal val FromResultsSaver = Saver<FromResults?, ArrayList<String>>(
    save = { opened ->
        when (opened) {
            is FromResults.Page -> arrayListOf("${opened.tabId}")
            is FromResults.Link -> arrayListOf("${opened.tabId}", opened.address)
            null -> null
        }
    },
    restore = { saved -> if (saved.size == 1) FromResults.Page(saved[0].toLong()) else FromResults.Link(saved[0].toLong(), saved[1]) },
)

/** A new tab's state when it opens for [url]: that page, loading, never the start screen. */
internal fun openingState(url: String, navigationGeneration: Long): BrowserUiState =
    BrowserUiState().startedPage(url, navigationGeneration)

/** Creates a WebView whose clients always dispatch through the mutable retained callback router. */
@SuppressLint("SetJavaScriptEnabled")
internal fun createChayaWebView(
    ctx: android.content.Context,
    bridge: MediaBridge,
    interceptor: MediaInterceptor,
    adBlock: AdBlockSession,
    detectorJs: String,
    callbacks: RetainedWebViewCallbacks,
    /** Runs at the start of every embedded frame's document (not the page's own), where WebView allows it. */
    frameAgentJs: String = "",
    /** The ad lists' scriptlets: runs at the start of every document, the page's and its frames', before their scripts. */
    scriptletJs: String = "",
    /** What the page says of a file it saves, its name and, for one it made itself, its bytes: at the start of every document. */
    pageFilesJs: String = "",
    /** The site's icon for this tab, for its card in the tab grid. */
    onIcon: (Bitmap) -> Unit = {},
    /** A page finished loading in this tab, or moved within itself to another address, for history. */
    onVisited: (url: String, title: String) -> Unit = { _, _ -> },
    /** The page at url gave its title after its visit was recorded, for history. */
    onTitled: (url: String, title: String) -> Unit = { _, _ -> },
    /** Chaya's guard blocked a pop-up or redirect the person may still want; offer it. */
    onBlocked: (BlockedPage) -> Unit = {},
    /** The page's renderer stopped; this WebView can no longer be used and must be replaced. */
    onRendererGone: () -> Unit = {},
): WebView {
    // Every address loaded here by Chaya (the address bar, a bookmark, Open on a blocked page) is the person's own.
    val web = object : ChayaWebView(ctx, callbacks) {
        override fun loadUrl(url: String) {
            adBlock.personNavigated()
            super.loadUrl(url)
        }

        override fun loadUrl(url: String, additionalHttpHeaders: MutableMap<String, String>) {
            adBlock.personNavigated()
            super.loadUrl(url, additionalHttpHeaders)
        }

        private val touchSlop = ViewConfiguration.get(ctx).scaledTouchSlop.toFloat()
        private var tapDownX = 0f
        private var tapDownY = 0f
        private var trackingTap = false

        @SuppressLint("ClickableViewAccessibility") // Only notes the touch; ChayaWebView and WebView handle it.
        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    adBlock.fingerOnPage()
                    tapDownX = event.x
                    tapDownY = event.y
                    trackingTap = true
                }
                MotionEvent.ACTION_POINTER_DOWN -> trackingTap = false
                MotionEvent.ACTION_MOVE -> if (trackingTap) {
                    val dx = event.x - tapDownX
                    val dy = event.y - tapDownY
                    if (dx * dx + dy * dy > touchSlop * touchSlop) trackingTap = false
                }
                MotionEvent.ACTION_UP -> {
                    adBlock.fingerOnPage()
                    if (trackingTap) {
                        val dx = event.x - tapDownX
                        val dy = event.y - tapDownY
                        if (dx * dx + dy * dy <= touchSlop * touchSlop) adBlock.personTapped()
                    }
                    trackingTap = false
                }
                MotionEvent.ACTION_CANCEL -> trackingTap = false
            }
            return super.onTouchEvent(event)
        }

        // A key that opens a link (a keyboard's Enter, a remote's centre button) counts as the person's tap.
        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            if (event.keyCode in OPENING_KEYS &&
                (event.action == KeyEvent.ACTION_DOWN || event.action == KeyEvent.ACTION_UP)
            ) {
                adBlock.fingerOnPage()
                adBlock.personTapped()
            }
            return super.dispatchKeyEvent(event)
        }

        override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
            if (action == AccessibilityNodeInfo.ACTION_CLICK) {
                adBlock.fingerOnPage()
                adBlock.personTapped()
            }
            return super.performAccessibilityAction(action, arguments)
        }
    }
    return web.apply {
        // Tracks injection eligibility so a superseded redirect cannot reintroduce an old capability on finish.
        var activeDetectorSession: DetectorNavigationSession? = null
        // When the person last tapped for a navigation in this page, so a redirect from that tap counts as asked for.
        var lastTapAt: Long? = null
        // The address last added to history from this WebView, so a page and its own report of it count once.
        var lastVisited: String? = null
        // The page shown, from the moment it is; none in a tab opened for a link that turns out to be a file.
        var pageShown: String? = null
        val pageFiles = PageFiles()

        fun visited(url: String, title: String) {
            if (url == lastVisited) return
            lastVisited = url
            onVisited(url, title)
        }

        /**
         * Opens an address that is not a web page in its app, when the person asked ([ExternalLinks.route]). True when
         * the WebView must not load it, which is always: it cannot show `tel:` or `intent:`.
         */
        fun openOutside(url: String, hasGesture: Boolean, isRedirect: Boolean): Boolean {
            val now = SystemClock.elapsedRealtime()
            if (hasGesture) lastTapAt = now
            val route = ExternalLinks.route(url, hasGesture, isRedirect, lastTapAt?.let { now - it })
            if (route == ExternalLinks.Route.WEB) return false
            if (route == ExternalLinks.Route.BLOCK) return true
            // A tap on the page that opens an external app (like the Play Store) or a magnet: torrent link, not a link
            // they tapped: an ad's or page script's doing.
            if (!adBlock.appLinkAsked(url, isRedirect)) return true
            if (TorrentLink.isOne(url)) {
                callbacks.onOpenInNewTab(url)
                return true
            }
            val opened = ExternalLinks.intentFor(url)?.let { intent ->
                runCatching { context.startActivity(intent) }.isSuccess
            } == true
            // No app takes it: an intent: link may name a web page for that case.
            if (!opened) ExternalLinks.fallbackOf(url)?.let { fallback -> post { loadUrl(fallback) } }
            return true
        }

        // Invalidates every page-scoped collaborator before a transition can deliver stale callbacks.
        fun invalidateDetectorNavigation() {
            activeDetectorSession = null
            bridge.invalidateNavigation()
            interceptor.invalidateNavigation()
            // Not the files offered: this navigation may turn out to be the download of one. onPageStarted ends those.
            callbacks.onNavigationInvalidated()
        }

        // Mints a capability and injects the detector only after the destination document has committed.
        fun commitDetectorSession(
            view: WebView?,
            pending: DetectorNavigationSession.Pending,
        ): DetectorNavigationSession.Committed {
            val capability = bridge.beginNavigation(pending.pageUrl, pending.navigationGeneration)
            val committed = DetectorNavigationSession.Committed(
                pageUrl = pending.pageUrl,
                navigationGeneration = pending.navigationGeneration,
                capability = capability,
            )
            activeDetectorSession = committed
            if (detectorJs.isNotEmpty()) {
                view?.evaluateJavascript(
                    detectorScriptWithCapability(detectorJs, capability),
                    null,
                )
            }
            return committed
        }

        layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )

        settings.apply {
            disableLocalAccess()
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            loadsImagesAutomatically = true
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            loadWithOverviewMode = true
            useWideViewPort = true
            // A link that asks for a new window (target="_blank", window.open on a tap) reaches onCreateWindow below,
            // which opens it in a new tab or blocks it. Without this WebView loaded every such window over the page
            // itself, so a click-anywhere ad replaced the page, and the pop-up rules in the ad lists never ran. A page
            // still cannot open one without a tap: javaScriptCanOpenWindowsAutomatically stays off.
            setSupportMultipleWindows(true)
        }

        // The bridge is visible to every frame, so its callbacks validate a per-navigation capability.
        addJavascriptInterface(bridge, "ChayaBridge")
        // Players embedded from another server are out of the page detector's reach; a small agent runs inside
        // them instead and tells the page's detector what they loaded.
        if (frameAgentJs.isNotEmpty() && WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            runCatching { WebViewCompat.addDocumentStartJavaScript(this, frameAgentJs, setOf("*")) }
        }
        if (pageFilesJs.isNotEmpty() && WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) &&
            WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
        ) {
            runCatching {
                WebViewCompat.addWebMessageListener(this, PageFiles.LISTENER, setOf("*")) { _, message, sourceOrigin, _, reply ->
                    pageFiles.heardFrom(message.data.orEmpty(), sourceOrigin.toString()) { reply.postMessage(it) }
                }
                WebViewCompat.addDocumentStartJavaScript(this, pageFilesJs, setOf("*"))
            }
        }
        // What WebView cannot show is a file to save. Without this, a site's Download button did nothing.
        val takeDownload = DownloadListener { url, _, disposition, mimeType, length ->
            callbacks.onDownload(
                PageDownload(
                    url = url,
                    pageUrl = pageShown,
                    disposition = disposition,
                    mimeType = mimeType,
                    sizeBytes = length.takeIf { it > 0 },
                    // A tab without a page was opened by the person's tap, or for an address they gave
                    asked = pageShown == null || adBlock.personTappedWithin(ASKED_FOR_MILLIS),
                    inEmptyTab = pageShown == null,
                    files = pageFiles,
                ),
            )
        }
        setDownloadListener(takeDownload)
        // Hands out only selectors from the public ad lists, so it needs no capability.
        addJavascriptInterface(CosmeticBridge(adBlock), "ChayaCosmetic")
        // The same for the lists' scriptlets: what a document's address gets, asked by the script below. With
        // TalkBack's touch exploration, links are opened without a finger on the view, so taps are believed then.
        val accessibility = ctx.getSystemService(android.content.Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
        addJavascriptInterface(
            ScriptletBridge(adBlock) { accessibility?.isTouchExplorationEnabled == true },
            "ChayaScriptlets",
        )
        // Before the page's own scripts, so a player's ads are gone before it reads them and a pop-under's
        // window.open is off before it is called. A WebView too old for that runs it as the page starts, later.
        val scriptletsAtStart = scriptletJs.isNotEmpty() &&
            WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) &&
            runCatching { WebViewCompat.addDocumentStartJavaScript(this, scriptletJs, setOf("*")) }.isSuccess

        webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                val pageUrl = url ?: run {
                    pageFiles.beginNavigation(null)
                    invalidateDetectorNavigation()
                    return
                }
                val navigationGeneration = callbacks.onPageStarted(pageUrl)
                adBlock.pageStarted(pageUrl)
                if (pageUrl == "about:blank") {
                    activeDetectorSession = null
                    bridge.invalidateNavigation()
                    interceptor.invalidateNavigation()
                    pageFiles.beginNavigation(null)
                    return
                }

                // Revoke the outgoing document's capability now and wait for commit before minting the next one.
                bridge.invalidateNavigation()
                interceptor.beginNavigation(pageUrl, navigationGeneration)
                pageFiles.beginNavigation(pageUrl)
                activeDetectorSession = DetectorNavigationSession.Pending(
                    pageUrl = pageUrl,
                    navigationGeneration = navigationGeneration,
                )
                adBlock.cosmeticScript()?.let { view?.evaluateJavascript(it, null) }
                if (!scriptletsAtStart && scriptletJs.isNotEmpty()) view?.evaluateJavascript(scriptletJs, null)
            }

            override fun onPageCommitVisible(view: WebView?, url: String?) {
                val pageUrl = url ?: return
                val session = activeDetectorSession
                if (session is DetectorNavigationSession.Pending && session.pageUrl == pageUrl) {
                    commitDetectorSession(view, session)
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                val pageUrl = url ?: return
                val session = activeDetectorSession
                if (session?.pageUrl == pageUrl) {
                    val committed = when (session) {
                        is DetectorNavigationSession.Pending -> commitDetectorSession(view, session)
                        is DetectorNavigationSession.Committed -> session
                    }
                    callbacks.onPageFinished(
                        pageUrl,
                        view?.title.orEmpty(),
                        committed.navigationGeneration,
                    )
                    visited(pageUrl, view?.title.orEmpty())
                    // Re-evaluate after finish when already committed; the script is idempotent via __chayaInjected.
                    if (session is DetectorNavigationSession.Committed && detectorJs.isNotEmpty()) {
                        view?.evaluateJavascript(
                            detectorScriptWithCapability(detectorJs, committed.capability),
                            null,
                        )
                    }
                    // Again after commit, as for the detector; the script runs once per document.
                    adBlock.cosmeticScript()?.let { view?.evaluateJavascript(it, null) }
                }
                view?.let {
                    callbacks.onNavigationStateChanged(it.canGoBack(), it.canGoForward())
                }
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                if (request?.isForMainFrame != true) return false
                val target = request.url?.toString() ?: return false
                if (openOutside(target, request.hasGesture(), request.isRedirect)) return true
                // A page sending itself somewhere the person did not ask for (an ad host by the lists, or another site
                // on a tap that was not on a link to it) is stopped; a link the person tapped, and its redirects, go
                // where they lead (NavigationGuard).
                val verdict = adBlock.judgeNavigation(
                    target = target,
                    page = view?.url.orEmpty(),
                    hasGesture = request.hasGesture(),
                    isRedirect = request.isRedirect,
                ) { historySitesOf(view) }
                if (verdict != NavigationGuard.Verdict.ALLOW) {
                    if (verdict == NavigationGuard.Verdict.BLOCK_AND_OFFER) onBlocked(BlockedPage(target, popup = false))
                    return true
                }
                if (request.hasGesture() || (request.isRedirect && adBlock.personTappedWithin(ASKED_FOR_MILLIS))) {
                    adBlock.personTapped()
                }
                invalidateDetectorNavigation()
                return false
            }

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                if (request == null) return null
                // A blocked ad never reaches media detection, so it is never offered for download either.
                adBlock.intercept(request)?.let { return it }
                return interceptor.shouldInterceptRequest(request)
            }

            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                if (url != null && url != "about:blank") {
                    pageShown = url
                    if (pageFiles.currentOrigin != PageFiles.originOf(url)) pageFiles.beginNavigation(url)
                }
                view?.let {
                    callbacks.onNavigationStateChanged(it.canGoBack(), it.canGoForward())
                }
                // Also fires when a video site moves to another video without loading a new document: that address
                // is the page's now, and goes into history as the page would have.
                url?.let { address ->
                    callbacks.onAddressChanged(address)
                    val document = activeDetectorSession?.pageUrl
                    if (!isReload && document != null && address != document) visited(address, view?.title.orEmpty())
                }
                super.doUpdateVisitedHistory(view, url, isReload)
            }

            // Android ends the whole app when a page's renderer stops (a crash, or its memory taken back) unless
            // every WebView handles it, so the person lost everything to one bad page. Now only the page goes.
            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                pageFiles.beginNavigation(null)
                invalidateDetectorNavigation()
                onRendererGone()
                return true
            }
        }

        webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                activeDetectorSession?.let { session ->
                    callbacks.onProgressChanged(newProgress, session.navigationGeneration)
                }
            }

            override fun onShowCustomView(view: View?, callback: CustomViewCallback) {
                view?.let { callbacks.onEnterFullscreen(it, callback) }
            }

            override fun onHideCustomView() {
                callbacks.onExitFullscreen()
            }

            override fun onReceivedTitle(view: WebView?, title: String?) {
                val name = title?.takeIf { it.isNotBlank() } ?: return
                activeDetectorSession?.let { session -> callbacks.onTitleChanged(name, session.navigationGeneration) }
                view?.url?.let { onTitled(it, name) }
            }

            override fun onReceivedIcon(view: WebView?, icon: Bitmap?) {
                icon?.let(onIcon)
            }

            /** target="_blank" links open in a new tab when tapped, else in this tab, instead of doing nothing. */
            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: android.os.Message?
            ): Boolean {
                if (view == null || resultMsg == null) return false
                // A window the person did not tap for is a pop-up: blocked, as browsers block them. It used to load
                // over the page itself.
                if (!isUserGesture) {
                    adBlock.judgeWindow("", view.url.orEmpty(), userGesture = false)
                    return false
                }
                adBlock.personTapped()
                val page = view.url.orEmpty()
                // Set once the window is sent somewhere or its renderer is lost: destroyed then, never twice.
                var done = false
                val tempWebView = WebView(view.context).apply {
                    settings.disableLocalAccess()
                    setDownloadListener(takeDownload)
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(
                            wv: WebView?,
                            request: WebResourceRequest?
                        ): Boolean {
                            request?.url?.toString()?.let { target ->
                                when (ExternalLinks.route(target, hasGesture = true, isRedirect = false, sinceTapMillis = null)) {
                                    // An app's link in a new window opens in its app, as from the page itself, when
                                    // it is a link the person tapped.
                                    ExternalLinks.Route.APP ->
                                        openOutside(target, hasGesture = true, isRedirect = false)
                                    // Local file: and content: popups are dropped unconditionally.
                                    ExternalLinks.Route.BLOCK -> Unit
                                    // An ad pop-up by the lists, or a window to another site the person did not tap a
                                    // link to (a pop-under), is blocked; a link they tapped opens in a new tab.
                                    ExternalLinks.Route.WEB -> when (adBlock.judgeWindow(target, page, userGesture = true)) {
                                        NavigationGuard.Verdict.ALLOW -> callbacks.onOpenInNewTab(target)
                                        NavigationGuard.Verdict.BLOCK_AND_OFFER -> onBlocked(BlockedPage(target, popup = true))
                                        NavigationGuard.Verdict.BLOCK_QUIETLY -> Unit
                                    }
                                }
                            }
                            if (!done) destroyLater(wv)
                            done = true
                            return true
                        }

                        // The window a page opens shares the renderer: it must survive its loss too, or the app goes.
                        override fun onRenderProcessGone(wv: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                            if (!done) destroyLater(wv)
                            done = true
                            return true
                        }
                    }
                }
                (resultMsg.obj as WebView.WebViewTransport).webView = tempWebView
                resultMsg.sendToTarget()
                // A window a page writes into itself and never sends anywhere is never shown; it goes in a while. (It
                // is never on screen, so its own postDelayed would never run.)
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                    if (!done) tempWebView.destroy()
                    done = true
                }, UNUSED_WINDOW_MILLIS)
                return true
            }
        }
    }
}

/** How long after a tap a page's download still counts as asked for; a page that prepares it longer has it offered. */
private const val ASKED_FOR_MILLIS = 5_000L

/** [download], which the page in the tab [tabId] asked for. */
private data class AskedOfTab(val tabId: Long, val download: PageDownload)

/** Keys that open the link in focus. */
private val OPENING_KEYS = setOf(
    KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_SPACE,
)

/** A pop-up or redirect Chaya's guard blocked, which the person may open anyway. */
internal data class BlockedPage(val url: String, val popup: Boolean) {
    val message: String
        get() {
            val host = FilterEngine.hostOf(url.lowercase()).removePrefix("www.").ifEmpty { url.take(40) }
            return if (popup) "Blocked a pop-up to $host" else "Blocked a redirect to $host"
        }
}

/** [page], blocked in the tab [tabId]; [sequence] tells a second block of the same address from the first. */
internal data class BlockedNotice(val tabId: Long, val page: BlockedPage, val sequence: Int)

/** How long a window a page opened may stay unused before it is destroyed. */
private const val UNUSED_WINDOW_MILLIS = 30_000L

/** The sites in [view]'s back history: a site this tab came from may send the person back (a sign-in returning). */
private fun historySitesOf(view: WebView?): Collection<String> {
    val list = view?.copyBackForwardList() ?: return emptyList()
    return (0 until list.size).mapNotNullTo(HashSet()) { i ->
        list.getItemAtIndex(i)?.url?.let { FilterEngine.hostOf(it.lowercase()) }?.takeIf { it.isNotEmpty() }
            ?.let(PublicSuffixSites::siteOf)
    }
}

/** The media a stream download starts from; the chosen rendition later adds its height to the name. */
private fun streamMediaFor(item: RankedMedia): DetectedMedia = item.media.copy(
    suggestedName = MediaNamer.fileBaseName(item.title, null),
    title = item.title,
    thumbnailUrl = item.thumbnailUrl,
)

/** The media a plain file download starts from. */
private fun fileMediaFor(item: RankedMedia): DetectedMedia = item.media.copy(
    suggestedName = item.fileBaseName,
    title = item.title,
    thumbnailUrl = item.thumbnailUrl,
    qualityHeight = item.videoHeight,
)

/** Short label for snackbars and the notification rationale: the chosen title, else the URL's file name. */
private fun downloadLabel(media: DetectedMedia): String =
    media.fileName ?: media.suggestedName?.takeIf { it.isNotBlank() }
        ?: media.url.substringBefore('?').substringAfterLast('/').take(32)

/** Invokes the detector with the random main-document capability scoped to its closure. */
internal fun detectorScriptWithCapability(detectorJs: String, capability: String): String {
    return "(${detectorJs.trimEnd().removeSuffix(";")})('$capability');"
}

/** Where to sign in to an account's site, inside Chaya's browser. */
private fun signInPageOf(platform: Platform): String = when (platform) {
    Platform.TWITTER -> "https://x.com/i/flow/login"
    else -> "https://www.instagram.com/accounts/login/"
}

/**
 * Disables file and content provider access so untrusted web pages cannot read app-private storage.
 */
private fun WebSettings.disableLocalAccess() {
    allowFileAccess = false
    allowContentAccess = false
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
        @Suppress("DEPRECATION") // Deprecated in API 30; still configurable on API 26-29.
        allowFileAccessFromFileURLs = false
        @Suppress("DEPRECATION") // Deprecated in API 30; still configurable on API 26-29.
        allowUniversalAccessFromFileURLs = false
    }
}

/**
 * Destroys a WebView once the callback running on it has returned: destroying it from inside its own callback
 * pulls it out from under WebView's code.
 */
private fun destroyLater(webView: WebView?) {
    webView ?: return
    android.os.Handler(android.os.Looper.getMainLooper()).post { webView.destroy() }
}
