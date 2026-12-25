package com.chaya.app.browser

import android.webkit.WebView
import com.chaya.app.adblock.AdBlockSession
import com.chaya.app.detection.MediaBridge
import com.chaya.app.detection.MediaInterceptor
import com.chaya.app.detection.MediaUrlClassifier
import com.chaya.app.find.FindText
import com.chaya.app.history.pageText
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File

/**
 * One tab: its WebView and the page helpers that WebView's clients captured. Only the tab shown reports to
 * the browser's state; the others keep their own page state in [saved] until they are shown again.
 *
 * A tab can be *discarded*: its WebView destroyed to save memory, its history kept on disk ([TabStore]), and a
 * new WebView made from it when the tab is shown again. Tabs restored after the app was closed start that way.
 */
internal class BrowserTab(
    val id: Long,
    val interceptor: MediaInterceptor,
    val bridge: MediaBridge,
    val adBlock: AdBlockSession,
    val callbacks: RetainedWebViewCallbacks,
) {
    /** Null while the tab is discarded. */
    var webView: WebView? = null

    /** The browser state of this tab while another one is shown; null while this one is. */
    var saved: BrowserUiState? = null

    /** When the tab was last shown, as an order rather than a time; the smallest is discarded first. */
    var lastShown: Long = 0

    /** How this tab came to be open: with [openerId], where Back goes from it ([BackStep]). */
    var from: TabFrom = TabFrom.START

    /** The tab that was shown when this one was opened from the browser; null when that had no page to return to. */
    var openerId: Long? = null

    /** When this tab's page last lost its renderer ([android.os.SystemClock.elapsedRealtime]); 0 if never. */
    var rendererGoneAt: Long = 0
}

/**
 * A page whose renderer stopped (it crashed, or Android took its memory back) is opened again once; if it stops
 * again within [RETRY_WINDOW_MILLIS], it waits for the person to tap reload instead of crashing in a loop.
 */
internal object RendererLoss {
    const val RETRY_WINDOW_MILLIS = 10_000L

    fun shouldReload(lastGoneAt: Long, now: Long): Boolean =
        lastGoneAt == 0L || now - lastGoneAt >= RETRY_WINDOW_MILLIS
}

/** What the tab grid shows for one tab. */
data class TabSummary(
    val id: Long,
    /** The page's title, else its site; empty for the start screen. */
    val title: String,
    val url: String,
    /** The page as last seen, when there is a picture of it. */
    val thumbnail: File? = null,
    /** The site's icon, when the page gave one. */
    val icon: File? = null,
) {
    val isStartScreen: Boolean get() = url.isEmpty()

    /** What the tab is found by: its title and address. */
    val findText: FindText get() = pageText(url, title)

    companion object {
        fun of(id: Long, state: BrowserUiState, thumbnail: File? = null, icon: File? = null): TabSummary {
            val url = if (state.homeVisible) "" else state.address
            val title = when {
                url.isEmpty() -> ""
                state.pageTitle.isNotBlank() -> state.pageTitle
                else -> MediaUrlClassifier.hostOf(url)?.removePrefix("www.") ?: url
            }
            return TabSummary(id, title, url, thumbnail, icon)
        }
    }
}

/**
 * The open tabs, in the order they sit in the list, and which one is shown. Lives as long as the app's
 * process, as the single WebView did before tabs. Used from the main thread only.
 */
internal class BrowserTabs(val maxTabs: Int = MAX_TABS, val maxLive: Int = MAX_LIVE) {
    private val tabs = ArrayList<BrowserTab>()
    private var lastId = 0L
    private var shownCount = 0L

    /** Changes whenever a tab opens, closes, is shown, or a tab not shown changes its page. */
    private val _version = MutableStateFlow(0)
    val version: StateFlow<Int> = _version.asStateFlow()

    var activeId: Long = NONE
        private set

    val all: List<BrowserTab> get() = tabs.toList()
    val size: Int get() = tabs.size
    val active: BrowserTab? get() = tabs.firstOrNull { it.id == activeId }
    val canOpenMore: Boolean get() = tabs.size < maxTabs

    fun nextId(): Long = ++lastId

    /** Makes later ids follow ones restored from disk, so a new tab never takes a saved tab's files. */
    fun reserveIds(upTo: Long) {
        if (upTo > lastId) lastId = upTo
    }

    /** Adds [tab] just after the tab shown, as browsers place a tab opened from a page. */
    fun add(tab: BrowserTab) {
        val at = tabs.indexOfFirst { it.id == activeId }
        if (at < 0) tabs += tab else tabs.add(at + 1, tab)
        changed()
    }

    fun activate(id: Long) {
        tabs.firstOrNull { it.id == id }?.let {
            activeId = id
            it.lastShown = ++shownCount
        }
        changed()
    }

    /**
     * The tabs to discard so that at most [maxLive] keep a WebView: those shown least recently, never the one
     * shown now.
     */
    fun toDiscard(): List<BrowserTab> {
        val live = tabs.filter { it.webView != null }
        val excess = live.size - maxLive
        if (excess <= 0) return emptyList()
        return live.filter { it.id != activeId }.sortedBy { it.lastShown }.take(excess)
    }

    /**
     * Removes the tab [id]. When it was the one shown, nothing is shown until the caller shows the tab this
     * returns: the one after it, else the one before. Null when it was not shown or no tab is left.
     */
    fun remove(id: Long): BrowserTab? {
        val at = tabs.indexOfFirst { it.id == id }
        if (at < 0) return null
        tabs.removeAt(at)
        changed()
        if (id != activeId) return null
        activeId = NONE
        return tabs.getOrNull(at) ?: tabs.getOrNull(at - 1)
    }

    /**
     * The tab [step] places from the one shown in the list (-1 the one before, 1 the one after); null at either
     * end, which a swipe does not wrap past.
     */
    fun beside(step: Int): BrowserTab? {
        val at = tabs.indexOfFirst { it.id == activeId }
        if (at < 0) return null
        return tabs.getOrNull(at + step)
    }

    /**
     * The tab the one shown was opened from, while that is still open: Back returns to it ([BackStep.OPENER]), as
     * browsers close a tab opened from a link and go back to the page it came from.
     */
    fun openerOfShown(): BrowserTab? = active?.let(::openerOf)

    /** The tab [tab] was opened from, while that is still open. */
    fun openerOf(tab: BrowserTab): BrowserTab? = tab.openerId?.let { id -> tabs.firstOrNull { it.id == id } }

    fun changed() {
        _version.update { it + 1 }
    }

    companion object {
        /** Tabs not shown recently are discarded (see [toDiscard]), so many can be open. */
        const val MAX_TABS = 50

        /** Each live tab keeps a whole WebView in memory; past this many a phone starts to struggle. */
        const val MAX_LIVE = 4
        const val NONE = -1L
    }
}

/**
 * Callbacks for a tab that is not shown: its page keeps loading, and what the browser would show for it is
 * kept in [BrowserTab.saved], so showing the tab later shows where it got to. Media it finds is not kept; the
 * page is looked at again when it is shown and reloaded.
 */
internal fun backgroundCallbacks(
    tab: BrowserTab,
    nextGeneration: () -> Long,
    onChanged: () -> Unit,
    onOpenInNewTab: (String) -> Unit,
    onDownload: (PageDownload) -> Unit = {},
) = RetainedWebViewCallbackState(
    onNavigationInvalidated = {},
    onPageStarted = { url ->
        val generation = nextGeneration()
        tab.saved = (tab.saved ?: BrowserUiState()).startedPage(url, generation)
        onChanged()
        generation
    },
    onPageFinished = { url, title, generation ->
        tab.saved = tab.saved?.finishedPage(url, title, generation)
        onChanged()
    },
    onProgressChanged = { progress, generation -> tab.saved = tab.saved?.withProgress(progress, generation) },
    onNavigationStateChanged = { back, forward ->
        tab.saved = tab.saved?.copy(canGoBack = back, canGoForward = forward)
    },
    // A page not shown moves and retitles itself too: its card and its saved address follow.
    onAddressChanged = { address ->
        tab.saved?.let { page -> page.movedWithin(address).takeIf { it != page }?.let { tab.saved = it; onChanged() } }
    },
    onTitleChanged = { title, generation ->
        tab.saved?.let { page -> page.withTitle(title, generation).takeIf { it != page }?.let { tab.saved = it; onChanged() } }
    },
    // A tab not shown cannot take over the screen.
    onEnterFullscreen = { _, callback -> callback.onCustomViewHidden() },
    onExitFullscreen = {},
    onOpenInNewTab = onOpenInNewTab,
    onDownload = onDownload,
)
