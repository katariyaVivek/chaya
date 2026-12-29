package com.chaya.app.adblock

import android.os.SystemClock
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import androidx.webkit.ServiceWorkerClientCompat
import androidx.webkit.ServiceWorkerControllerCompat
import androidx.webkit.WebViewFeature
import com.chaya.app.adblock.engine.DomainResolver
import com.chaya.app.adblock.engine.FilterEngine
import com.chaya.app.adblock.engine.PageContext
import com.chaya.app.adblock.engine.RequestType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Chaya's ad blocker: one per app. It holds the rules from [FilterLists] and the person's [AdBlockSettings];
 * each browser view asks it through its own [AdBlockSession].
 */
class AdBlocker(
    val settings: AdBlockSettings,
    val lists: FilterLists,
    internal val resolver: DomainResolver = PublicSuffixSites,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    /** Milliseconds that only go forward, for how long ago the person tapped. */
    internal val clock: () -> Long = SystemClock::elapsedRealtime,
    internal val registerServiceWorker: ((WebResourceRequest) -> WebResourceResponse?) -> Unit = ::registerDefaultServiceWorker,
) {
    private val _engine = MutableStateFlow<FilterEngine?>(null)
    /** The rules in use; null until the lists have been read. */
    val engine: StateFlow<FilterEngine?> = _engine.asStateFlow()

    private val started = AtomicBoolean(false)

    /**
     * Reads the lists in the background, then fetches fresh copies when a week has passed. Called when the
     * browser first shows; later calls do nothing. Pages load normally until the lists are read.
     */
    fun start() {
        if (!started.compareAndSet(false, true)) return
        scope.launch {
            runCatching { lists.buildEngine(resolver) }.getOrNull()?.let { _engine.value = it }
            val updated = runCatching { lists.updateIfDue() }
                .onFailure { if (it is CancellationException) throw it }
                .getOrDefault(false)
            if (updated) {
                runCatching { lists.buildEngine(resolver) }.getOrNull()?.let { _engine.value = it }
            }
        }
    }

    fun newSession(): AdBlockSession = AdBlockSession(this)

    private val watchingWorkers = AtomicBoolean(false)

    /**
     * Judges what websites' service workers fetch, as their pages' requests are judged. WebView hands a worker's
     * requests to no page's WebViewClient, so without this a site's worker (a push-ad network's, or one that fetches
     * everything for its pages) could load what the lists block. Called on the main thread when the browser opens:
     * asking for the controller starts WebView.
     */
    fun watchServiceWorkers() {
        if (!watchingWorkers.compareAndSet(false, true)) return
        // A WebView being updated can refuse to start; the browser then works as before, without this.
        runCatching {
            registerServiceWorker { request ->
                runCatching { interceptForWorker(request) }.getOrNull()
            }
        }
    }

    /**
     * A service worker's request, judged by the site the worker belongs to: the page its request names as the referrer
     * (a worker's fetch names the worker's own script), else the request's own site. An empty answer, or the stand-in
     * a rule names, for what the lists block; null to let it through. Nothing is counted: no page asked for it.
     */
    fun interceptForWorker(request: WebResourceRequest): WebResourceResponse? {
        val engine = engine.value ?: return null
        val url = request.url?.toString() ?: return null
        if (!url.startsWith("http")) return null
        val headers = request.requestHeaders.orEmpty()
        fun header(name: String) = headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
        val page = engine.page(header("Referer")?.takeIf { it.startsWith("http") } ?: url)
        if (page.allowAll || !settings.blocksOn(page.site)) return null
        val type = RequestTypes.of(url, headers)
        val block = engine.block(url, type, page) ?: return null
        return RedirectResources.answer(block.redirect, type, header("Origin"), url)
    }

    internal fun useEngine(engine: FilterEngine) {
        _engine.value = engine
    }
}

private fun registerDefaultServiceWorker(intercept: (WebResourceRequest) -> WebResourceResponse?) {
    if (WebViewFeature.isFeatureSupported(WebViewFeature.SERVICE_WORKER_BASIC_USAGE) &&
        WebViewFeature.isFeatureSupported(WebViewFeature.SERVICE_WORKER_SHOULD_INTERCEPT_REQUEST)
    ) {
        ServiceWorkerControllerCompat.getInstance().setServiceWorkerClient(object : ServiceWorkerClientCompat() {
            override fun shouldInterceptRequest(request: WebResourceRequest): WebResourceResponse? =
                intercept(request)
        })
    }
}

/**
 * The ad blocker for one browser view: the page it shows, and how much was blocked there. Called from the
 * WebView's network thread for each request, and from the main thread when a page starts.
 */
class AdBlockSession internal constructor(private val blocker: AdBlocker) {
    /** Chaya's own pop-up and redirect blocker, for what the lists do not name. */
    private val guard = NavigationGuard(blocker.resolver::siteOf, blocker.clock)

    @Volatile private var pageUrl: String? = null
    @Volatile private var page: PageContext? = null
    @Volatile private var pageEngine: FilterEngine? = null

    private val _blocked = MutableStateFlow(0)
    /** Requests blocked on the page shown now. */
    val blocked: StateFlow<Int> = _blocked.asStateFlow()

    private val _site = MutableStateFlow("")
    /** The site of the page shown now (example.com), which the person can let show ads. */
    val site: StateFlow<String> = _site.asStateFlow()

    /**
     * The WebView reports a page started. Usually its request already began the page in [intercept] (the
     * page's first files can be asked for before this report arrives); a page shown without a request, from
     * the back-forward cache or the start screen, begins here. The guard times a page sending itself on from now.
     */
    fun pageStarted(url: String) {
        if (url != pageUrl) beginPage(url)
        guard.documentStarted()
    }

    /** A new page is loading: count afresh, and work out what the lists say about it. */
    fun beginPage(url: String) {
        pageUrl = url
        page = null
        pageEngine = null
        _blocked.value = 0
        val host = FilterEngine.hostOf(url)
        _site.value = if (host.isEmpty() || !url.startsWith("http")) "" else blocker.resolver.siteOf(host)
        contextOf(blocker.engine.value)
    }

    /** The page and the rules to judge it by, when ads are blocked on it; null to let everything through. */
    private fun active(): Pair<FilterEngine, PageContext>? {
        val engine = blocker.engine.value ?: return null
        val context = page?.takeIf { pageEngine === engine } ?: contextOf(engine) ?: return null
        if (!blocker.settings.blocksOn(context.site)) return null
        return engine to context
    }

    private fun contextOf(engine: FilterEngine?): PageContext? {
        val url = pageUrl ?: return null
        if (engine == null || !url.startsWith("http")) return null
        return engine.page(url).also {
            page = it
            pageEngine = engine
        }
    }

    /** Whether to block a request for [url] of [type]; counts it when blocked. */
    fun shouldBlock(url: String, type: Int): Boolean {
        val (engine, context) = active() ?: return false
        val block = engine.shouldBlock(url, type, context)
        if (block) _blocked.update { it + 1 }
        return block
    }

    /** For WebViewClient.shouldInterceptRequest: an empty answer for a blocked request, null to load it. Pages themselves are never blocked. */
    fun intercept(request: WebResourceRequest): WebResourceResponse? {
        val url = request.url?.toString() ?: return null
        if (request.isForMainFrame) {
            // Before any of the page's own files: they are judged by this page, not the one before it.
            beginPage(url)
            return null
        }
        val headers = request.requestHeaders.orEmpty()
        val type = RequestTypes.of(url, headers)
        val block = block(url, type) ?: return null
        val origin = headers.entries.firstOrNull { it.key.equals("Origin", ignoreCase = true) }?.value
        return RedirectResources.answer(block.redirect, type, origin, url)
    }

    /** The lists' answer to a request for [url] of [type], counted when blocked; null to let it through. */
    private fun block(url: String, type: Int): FilterEngine.Block? {
        val (engine, context) = active() ?: return null
        val block = engine.block(url, type, context) ?: return null
        _blocked.update { it + 1 }
        return block
    }

    /** Whether a new window for [url] is an ad pop-up. */
    fun shouldBlockPopup(url: String): Boolean {
        val (engine, context) = active() ?: return false
        val block = engine.shouldBlockPopup(url, context)
        if (block) _blocked.update { it + 1 }
        return block
    }

    /**
     * Whether the page may not go to [url] on its own, or a tapped window may not open it: an ad pop-up, a host the
     * lists block outright, or a page they keep people from. Counted when blocked.
     */
    fun shouldBlockNavigation(url: String): Boolean {
        val (engine, context) = active() ?: return false
        val block = engine.shouldBlockNavigation(url, context)
        if (block) _blocked.update { it + 1 }
        return block
    }

    /**
     * Whether the page shown, [page], may go to [target] ([NavigationGuard.navigation]): by the lists, and by what the
     * person asked for. Counted when blocked; everything goes where ads are not blocked.
     */
    fun judgeNavigation(
        target: String,
        page: String,
        hasGesture: Boolean,
        isRedirect: Boolean,
        historySites: () -> Collection<String>,
    ): NavigationGuard.Verdict {
        val (engine, context) = active() ?: return NavigationGuard.Verdict.ALLOW
        val listed = engine.shouldBlockNavigation(target, context)
        val verdict = guard.navigation(target, page, hasGesture, isRedirect, listed, historySites)
        if (verdict != NavigationGuard.Verdict.ALLOW) _blocked.update { it + 1 }
        return verdict
    }

    /**
     * Whether the page shown, [page], may open a new window (a new tab) for [target] ([NavigationGuard.window]).
     * Counted when blocked; where ads are not blocked, a window the person tapped for opens.
     */
    fun judgeWindow(target: String, page: String, userGesture: Boolean): NavigationGuard.Verdict {
        val (engine, context) = active() ?: return if (userGesture) {
            NavigationGuard.Verdict.ALLOW
        } else {
            NavigationGuard.Verdict.BLOCK_QUIETLY
        }
        val listed = engine.shouldBlockNavigation(target, context)
        val verdict = guard.window(target, page, userGesture, listed)
        if (verdict != NavigationGuard.Verdict.ALLOW) _blocked.update { it + 1 }
        return verdict
    }

    /**
     * Whether an app's link ([url]: `intent:`, `market:`...) the page sends the person to on a tap was a link they
     * tapped, or a server's redirect ([isRedirect]) of one, not a page's script sending them to the Play Store.
     * Counted when not.
     */
    fun appLinkAsked(url: String, isRedirect: Boolean): Boolean {
        active() ?: return true
        val asked = guard.appLink(url, isRedirect)
        if (!asked) _blocked.update { it + 1 }
        return asked
    }

    /** The guard script saw the person tap [target] (a link or form; empty for anything else) in [frameUrl]. */
    fun tapped(target: String, frameUrl: String, top: Boolean) = guard.tapped(target, frameUrl, top)

    /** The person opened an address in this view themselves: what follows from it moments later was asked for. */
    fun personNavigated() = guard.personNavigated()

    /** A finger touched the browser view, so the guard script's report of a tapped link may be the person's. */
    fun fingerOnPage() = guard.fingerOnPage()

    /** The person tapped the page (not a scroll) or activated a link with a keyboard or TalkBack. */
    fun personTapped() = guard.personTapped()

    /** Whether the person tapped or activated something on the page in the last [millis]. */
    fun personTappedWithin(millis: Long): Boolean = guard.personTappedWithin(millis)

    /**
     * The scriptlets for a document at [frameUrl] (the page, or a frame in it) as JSON, `[[name, arg...], ...]`; `[]`
     * when ads are not blocked on the page shown.
     */
    fun scriptletsFor(frameUrl: String): String {
        val (engine, top) = active() ?: return "[]"
        if (!frameUrl.startsWith("http")) return "[]"
        val frame = engine.page(frameUrl)
        if (frame.allowAll) return "[]"
        val hide = engine.procedural(frame)
        val calls = BUILT_IN + engine.scriptlets(frame, top) + if (hide.isEmpty()) emptyList() else listOf(listOf(HIDE) + hide)
        return JSONArray().apply { calls.forEach { call -> put(JSONArray(call)) } }.toString()
    }

    /** A script that hides the page's ad boxes, for the page's main document; null when nothing is hidden there. */
    fun cosmeticScript(): String? {
        val (engine, context) = active() ?: return null
        val css = engine.pageCss(context)
        val generic = engine.hidesGenerically(context)
        if (css.isEmpty() && !generic) return null
        return CosmeticScript.build(css, generic)
    }

    /** CSS hiding the rules for every site that start with one of [tokens] (`.class`, `#id`). */
    fun genericCss(tokens: List<String>): String {
        val (engine, context) = active() ?: return ""
        return engine.genericCss(context, tokens)
    }

    internal companion object {
        /**
         * Chaya's own scriptlets, run in every document where ads are blocked, before the lists' (see
         * chaya_scriptlets.js): the guard that tells the app which link the person tapped (no link, for an invisible
         * one laid over the page), the one that empties video ads' answers and players' ad settings on every site, and
         * the one that runs a YouTube ad that still plays to its end (it does nothing on other sites).
         */
        val BUILT_IN = listOf(listOf("chaya-guard"), listOf("chaya-video-ads"), listOf("chaya-youtube"))

        /** Chaya's script that runs the document's procedural element-hiding rules, given as its arguments. */
        const val HIDE = "chaya-hide"
    }
}

/**
 * What the page script asks for: the CSS for the classes and ids it found. Exposed to pages as `ChayaCosmetic`;
 * it hands out only selectors from the public ad lists, so any frame may call it.
 */
class CosmeticBridge(private val session: AdBlockSession) {
    @JavascriptInterface
    fun generic(tokensJson: String?): String {
        if (tokensJson.isNullOrEmpty() || tokensJson.length > MAX_REQUEST_CHARS) return ""
        val tokens = runCatching {
            val array = JSONArray(tokensJson)
            List(minOf(array.length(), MAX_TOKENS)) { array.optString(it) }.filter { it.length in 2..MAX_TOKEN_CHARS }
        }.getOrNull() ?: return ""
        return session.genericCss(tokens)
    }

    private companion object {
        const val MAX_REQUEST_CHARS = 200_000
        const val MAX_TOKENS = 4_000
        const val MAX_TOKEN_CHARS = 200
    }
}

/**
 * What the scriptlet script asks for at the start of each document: the scriptlets for its address. Exposed to
 * pages as `ChayaScriptlets`; it hands out only rules from the public ad lists, so any frame may call it.
 * [assisted]: links are opened without a finger on the view now (TalkBack), so a reported tap is believed.
 */
class ScriptletBridge(private val session: AdBlockSession, private val assisted: () -> Boolean = { false }) {
    @JavascriptInterface
    fun forPage(url: String?): String {
        if (url.isNullOrEmpty() || url.length > MAX_URL_CHARS) return "[]"
        return runCatching { session.scriptletsFor(url) }.getOrDefault("[]")
    }

    /**
     * The guard scriptlet: the person tapped [target] (the link's or form's address; empty for anything else) in the
     * document at [frameUrl], the page itself when [top]. A page could report a tap it made up, but only to let its
     * own pop-ups through, as if Chaya had no guard; it cannot make anything else happen.
     */
    @JavascriptInterface
    fun tap(target: String?, frameUrl: String?, top: Boolean) {
        val address = target.orEmpty().takeIf { it.length <= MAX_URL_CHARS && !it.startsWith("javascript:", ignoreCase = true) }
        val frame = frameUrl.orEmpty().takeIf { it.length <= MAX_URL_CHARS } ?: return
        if (address != null && address.isNotEmpty() && assisted()) {
            session.fingerOnPage()
            session.personTapped()
        }
        session.tapped(address.orEmpty(), frame, top)
    }

    private companion object {
        const val MAX_URL_CHARS = 8_192
    }
}

/** The script that adds the hiding CSS to a page and keeps asking for more as the page adds elements. */
internal object CosmeticScript {
    fun build(css: String, generic: Boolean): String =
        TEMPLATE.replace("%CSS%", JSONObject.quote(css)).replace("%GENERIC%", generic.toString())

    private val TEMPLATE = """
        (function () {
          if (window.__chayaHide) return;
          Object.defineProperty(window, '__chayaHide', { value: true });
          var css = %CSS%;
          var generic = %GENERIC%;
          function add(text) {
            if (!text) return;
            var style = document.createElement('style');
            style.textContent = text;
            (document.head || document.documentElement).appendChild(style);
          }
          function start() {
            add(css);
            var bridge = window.ChayaCosmetic;
            if (!generic || !bridge) return;
            var seen = Object.create(null), pending = [], timer = 0;
            function note(el) {
              if (el.id && !seen['#' + el.id]) { seen['#' + el.id] = 1; pending.push('#' + el.id); }
              var list = el.classList;
              if (list) for (var i = 0; i < list.length; i++) {
                var name = '.' + list[i];
                if (!seen[name]) { seen[name] = 1; pending.push(name); }
              }
            }
            function scan(root) {
              note(root);
              if (root.querySelectorAll) {
                var found = root.querySelectorAll('[id],[class]');
                for (var i = 0; i < found.length; i++) note(found[i]);
              }
            }
            function flush() {
              timer = 0;
              if (!pending.length) return;
              var batch = pending;
              pending = [];
              try { add(bridge.generic(JSON.stringify(batch))); } catch (e) {}
            }
            scan(document.documentElement);
            flush();
            new MutationObserver(function (mutations) {
              for (var i = 0; i < mutations.length; i++) {
                var added = mutations[i].addedNodes;
                for (var j = 0; j < added.length; j++) if (added[j].nodeType === 1) scan(added[j]);
              }
              if (pending.length && !timer) timer = setTimeout(flush, 150);
            }).observe(document.documentElement, { childList: true, subtree: true });
          }
          if (document.documentElement) start();
          else document.addEventListener('DOMContentLoaded', start);
        })();
    """.trimIndent()
}

/**
 * What a WebView request is for, from what it shows: the Sec-Fetch-Dest and Accept headers when present, else
 * the address's file extension. [RequestType.UNKNOWN] when nothing tells.
 */
object RequestTypes {
    fun of(url: String, headers: Map<String, String>): Int {
        val dest = header(headers, "Sec-Fetch-Dest")
        when (dest) {
            "script", "worker", "sharedworker", "serviceworker" -> return RequestType.SCRIPT
            "image" -> return RequestType.IMAGE
            "style" -> return RequestType.STYLESHEET
            "iframe", "frame" -> return RequestType.SUBDOCUMENT
            "font" -> return RequestType.FONT
            "audio", "video", "track" -> return RequestType.MEDIA
            "object", "embed" -> return RequestType.OBJECT
            "empty" -> return RequestType.XHR
        }
        val accept = header(headers, "Accept").orEmpty()
        when {
            accept.startsWith("text/css") -> return RequestType.STYLESHEET
            accept.startsWith("image/") -> return RequestType.IMAGE
            accept.contains("text/html") -> return RequestType.SUBDOCUMENT
        }
        val path = url.substringBefore('#').substringBefore('?').substringAfter("://").substringAfter('/', "")
        val ext = path.substringAfterLast('/').substringAfterLast('.', "").lowercase(Locale.ROOT)
        return when (ext) {
            "js", "mjs" -> RequestType.SCRIPT
            "css" -> RequestType.STYLESHEET
            "png", "jpg", "jpeg", "gif", "webp", "svg", "ico", "avif", "bmp" -> RequestType.IMAGE
            "woff", "woff2", "ttf", "otf", "eot" -> RequestType.FONT
            "mp4", "webm", "m4a", "m4v", "mp3", "ogg", "oga", "opus", "wav", "m3u8", "mpd", "m4s" -> RequestType.MEDIA
            "html", "htm" -> RequestType.SUBDOCUMENT
            else -> RequestType.UNKNOWN
        }
    }

    private fun header(headers: Map<String, String>, name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.trim()?.lowercase(Locale.ROOT)
}
