package com.chaya.app.browser

import android.os.Message
import android.os.SystemClock
import android.view.MotionEvent
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.chaya.app.adblock.AdBlockSettings
import com.chaya.app.adblock.AdBlocker
import com.chaya.app.adblock.FilterLists
import com.chaya.app.adblock.PublicSuffixSites
import com.chaya.app.adblock.engine.FilterEngine
import com.chaya.app.detection.MediaBridge
import com.chaya.app.detection.MediaInterceptor
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * On-device verification of `WebChromeClient.onCreateWindow` in [createChayaWebView]:
 * non-gesture popup blocking, `NavigationGuard` routing for allowed and blocked popups,
 * and process survival when the renderer crashes while a throwaway popup WebView is alive.
 */
@RunWith(AndroidJUnit4::class)
class PopupWindowOnDeviceTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val server = MockWebServer()

    @Before
    fun setUp() {
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun nonGesturePopupIsBlockedAndCounted() {
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/html")
                .setBody("<html><head><title>Page</title></head><body>Ready</body></html>"),
        )
        val adBlock = createBlocker("popup-non-gesture-test").newSession()
        val loaded = CountDownLatch(1)
        val opened = CopyOnWriteArrayList<String>()
        val blocked = CopyOnWriteArrayList<BlockedPage>()
        var web: WebView? = null
        try {
            instrumentation.runOnMainSync {
                val interceptor = MediaInterceptor { _, _ -> }
                web = createChayaWebView(
                    ctx = instrumentation.targetContext,
                    bridge = MediaBridge(onMediaDetected = { _, _ -> }, wasRequested = interceptor::wasRequested),
                    interceptor = interceptor,
                    adBlock = adBlock,
                    detectorJs = "",
                    callbacks = RetainedWebViewCallbacks(
                        RetainedWebViewCallbackState(
                            onNavigationInvalidated = {},
                            onPageStarted = { 1L },
                            onPageFinished = { _, _, _ -> loaded.countDown() },
                            onProgressChanged = { _, _ -> },
                            onNavigationStateChanged = { _, _ -> },
                            onEnterFullscreen = { _, _ -> },
                            onExitFullscreen = {},
                            onOpenInNewTab = { opened += it },
                        ),
                    ),
                    onBlocked = { blocked += it },
                ).also { it.loadUrl("http://127.0.0.1:${server.port}/page") }
            }
            assertTrue("the page never finished loading", loaded.await(30, TimeUnit.SECONDS))
            assertEquals(0, adBlock.blocked.value)

            var created = true
            instrumentation.runOnMainSync {
                val targetWeb = checkNotNull(web)
                val chromeClient = checkNotNull(targetWeb.webChromeClient)
                val message = Message.obtain()
                try {
                    created = chromeClient.onCreateWindow(
                        targetWeb,
                        /* isDialog = */ false,
                        /* isUserGesture = */ false,
                        message,
                    )
                } finally {
                    message.recycle()
                }
            }

            assertFalse("a non-gesture popup must be rejected", created)
            assertEquals(1, adBlock.blocked.value)
            assertTrue("a non-gesture popup must not open a tab", opened.isEmpty())
            assertTrue("a non-gesture popup must be blocked quietly", blocked.isEmpty())
        } finally {
            destroyWebView(web)
        }
    }

    @Test
    fun tappedBlankLinkToAllowedLocalUrlOpensInNewTab() {
        val target = "http://127.0.0.1:${server.port}/allowed"
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = "<html><body style=\"margin:0\">" +
                    "<a href=\"$target\" target=\"_blank\" " +
                    "style=\"display:block;position:fixed;left:0;top:0;width:100%;height:100%\">Open</a>" +
                    "</body></html>"
                return MockResponse().setHeader("Content-Type", "text/html").setBody(body)
            }
        }

        val adBlock = createBlocker("popup-allowed-link-test").newSession()
        val loaded = CountDownLatch(1)
        val openedLatch = CountDownLatch(1)
        val opened = CopyOnWriteArrayList<String>()
        val blocked = CopyOnWriteArrayList<BlockedPage>()
        var web: WebView? = null

        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            lateinit var activity: ComponentActivity
            try {
                scenario.onActivity {
                    activity = it
                    val interceptor = MediaInterceptor { _, _ -> }
                    web = createChayaWebView(
                        ctx = it,
                        bridge = MediaBridge(onMediaDetected = { _, _ -> }, wasRequested = interceptor::wasRequested),
                        interceptor = interceptor,
                        adBlock = adBlock,
                        detectorJs = "",
                        callbacks = RetainedWebViewCallbacks(
                            RetainedWebViewCallbackState(
                                onNavigationInvalidated = {},
                                onPageStarted = { 1L },
                                onPageFinished = { _, _, _ -> loaded.countDown() },
                                onProgressChanged = { _, _ -> },
                                onNavigationStateChanged = { _, _ -> },
                                onEnterFullscreen = { _, _ -> },
                                onExitFullscreen = {},
                                onOpenInNewTab = { url ->
                                    opened += url
                                    openedLatch.countDown()
                                },
                            ),
                        ),
                        onBlocked = { blocked += it },
                    ).also { view ->
                        it.setContentView(view)
                        view.loadUrl("http://127.0.0.1:${server.port}/link")
                    }
                }

                val targetWeb = checkNotNull(web)
                awaitPageReadyForTap(activity, targetWeb, loaded)
                tapCenter(targetWeb)

                assertTrue("the allowed target=_blank link never opened in a new tab", openedLatch.await(30, TimeUnit.SECONDS))
                assertEquals(listOf(target), opened.toList())
                assertTrue("an allowed popup link must not be reported as blocked", blocked.isEmpty())
            } finally {
                destroyWebView(web)
            }
        }
    }

    @Test
    fun tappedCrossSiteWindowOpenIsBlockedAndOfferedAsPopup() {
        val target = "http://localhost:${server.port}/prize"
        val asked = CopyOnWriteArrayList<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                asked += request.path.orEmpty()
                val body = "<html><body style=\"margin:0\">" +
                    "<button type=\"button\" onclick=\"window.open('$target')\" " +
                    "style=\"position:fixed;left:0;top:0;width:100%;height:100%;border:0\">Play</button>" +
                    "</body></html>"
                return MockResponse().setHeader("Content-Type", "text/html").setBody(body)
            }
        }

        val adBlock = createBlocker("popup-blocked-cross-site-test").newSession()
        val loaded = CountDownLatch(1)
        val blockedLatch = CountDownLatch(1)
        val opened = CopyOnWriteArrayList<String>()
        val blocked = CopyOnWriteArrayList<BlockedPage>()
        var web: WebView? = null

        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            lateinit var activity: ComponentActivity
            try {
                scenario.onActivity {
                    activity = it
                    val interceptor = MediaInterceptor { _, _ -> }
                    web = createChayaWebView(
                        ctx = it,
                        bridge = MediaBridge(onMediaDetected = { _, _ -> }, wasRequested = interceptor::wasRequested),
                        interceptor = interceptor,
                        adBlock = adBlock,
                        detectorJs = "",
                        callbacks = RetainedWebViewCallbacks(
                            RetainedWebViewCallbackState(
                                onNavigationInvalidated = {},
                                onPageStarted = { 1L },
                                onPageFinished = { _, _, _ -> loaded.countDown() },
                                onProgressChanged = { _, _ -> },
                                onNavigationStateChanged = { _, _ -> },
                                onEnterFullscreen = { _, _ -> },
                                onExitFullscreen = {},
                                onOpenInNewTab = { opened += it },
                            ),
                        ),
                        onBlocked = { page ->
                            blocked += page
                            blockedLatch.countDown()
                        },
                    ).also { view ->
                        it.setContentView(view)
                        view.loadUrl("http://127.0.0.1:${server.port}/popup")
                    }
                }

                val targetWeb = checkNotNull(web)
                awaitPageReadyForTap(activity, targetWeb, loaded)
                tapCenter(targetWeb)

                assertTrue("the cross-site popup was never blocked and offered", blockedLatch.await(30, TimeUnit.SECONDS))
                assertEquals(listOf(BlockedPage(target, popup = true)), blocked.toList())
                assertTrue("a blocked popup must not open in a new tab", opened.isEmpty())
                assertFalse("the blocked cross-site target was requested", asked.any { it.startsWith("/prize") })
            } finally {
                destroyWebView(web)
            }
        }
    }

    @Test
    fun crashedRendererWithActiveThrowawayPopupKeepsProcessAlive() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = "<html><head><title>Ready</title></head><body style=\"margin:0\">" +
                    "<button type=\"button\" onclick=\"window.open('about:blank'); document.title = 'popup-opened';\" " +
                    "style=\"position:fixed;left:0;top:0;width:100%;height:100%;border:0\">Open blank</button>" +
                    "</body></html>"
                return MockResponse().setHeader("Content-Type", "text/html").setBody(body)
            }
        }

        val adBlock = createBlocker("popup-renderer-crash-test").newSession()
        val loaded = CountDownLatch(1)
        val popupOpened = CountDownLatch(1)
        val gone = CountDownLatch(1)
        var web: WebView? = null
        var recovery: WebView? = null

        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            lateinit var activity: ComponentActivity
            try {
                scenario.onActivity {
                    activity = it
                    val interceptor = MediaInterceptor { _, _ -> }
                    web = createChayaWebView(
                        ctx = it,
                        bridge = MediaBridge(onMediaDetected = { _, _ -> }, wasRequested = interceptor::wasRequested),
                        interceptor = interceptor,
                        adBlock = adBlock,
                        detectorJs = "",
                        callbacks = RetainedWebViewCallbacks(
                            RetainedWebViewCallbackState(
                                onNavigationInvalidated = {},
                                onPageStarted = { 1L },
                                onPageFinished = { _, _, _ -> loaded.countDown() },
                                onProgressChanged = { _, _ -> },
                                onNavigationStateChanged = { _, _ -> },
                                onEnterFullscreen = { _, _ -> },
                                onExitFullscreen = {},
                                onTitleChanged = { title, _ ->
                                    if (title == "popup-opened") popupOpened.countDown()
                                },
                            ),
                        ),
                        onRendererGone = { gone.countDown() },
                    ).also { view ->
                        it.setContentView(view)
                        view.loadUrl("http://127.0.0.1:${server.port}/blank-popup")
                    }
                }

                val targetWeb = checkNotNull(web)
                awaitPageReadyForTap(activity, targetWeb, loaded)
                tapCenter(targetWeb)

                assertTrue("the about:blank popup was never opened", popupOpened.await(30, TimeUnit.SECONDS))

                // Crash the shared renderer while the throwaway tempWebView is still alive (done == false).
                instrumentation.runOnMainSync { targetWeb.loadUrl("chrome://crash") }
                assertTrue("the renderer's loss was never reported", gone.await(30, TimeUnit.SECONDS))

                // Still here: a fresh WebView loads after both the main and throwaway popup WebViews lost the renderer.
                val recovered = CountDownLatch(1)
                destroyWebView(web)
                web = null
                instrumentation.runOnMainSync {
                    recovery = WebView(activity).apply {
                        webViewClient = object : WebViewClient() {
                            override fun onPageFinished(view: WebView?, url: String?) {
                                recovered.countDown()
                            }
                        }
                        loadData("<p>back</p>", "text/html", null)
                    }
                }
                assertTrue("a fresh WebView did not load after the crash", recovered.await(30, TimeUnit.SECONDS))
            } finally {
                destroyWebView(web)
                destroyWebView(recovery)
            }
        }
    }

    private fun createBlocker(prefsName: String): AdBlocker {
        val context = instrumentation.targetContext
        val prefs = context.getSharedPreferences(prefsName, 0).apply { edit().clear().commit() }
        return AdBlocker(
            AdBlockSettings(prefs),
            FilterLists(File(context.cacheDir, "unused"), { error("unused") }, prefs),
        ).apply {
            useEngine(FilterEngine.Builder(PublicSuffixSites).apply { add("||ads.invalid^") }.build())
        }
    }

    private fun awaitPageReadyForTap(activity: ComponentActivity, web: WebView, loaded: CountDownLatch) {
        assertTrue("the page never finished loading", loaded.await(30, TimeUnit.SECONDS))

        val focusedAndLaidOut = CountDownLatch(1)
        instrumentation.runOnMainSync {
            fun isReady(): Boolean = activity.hasWindowFocus() && web.width > 0 && web.height > 0
            if (isReady()) {
                focusedAndLaidOut.countDown()
                return@runOnMainSync
            }
            val observer = web.viewTreeObserver
            var layoutListener: ViewTreeObserver.OnGlobalLayoutListener? = null
            var focusListener: ViewTreeObserver.OnWindowFocusChangeListener? = null
            fun completeIfReady() {
                if (!isReady()) return
                val currentObserver = web.viewTreeObserver
                if (currentObserver.isAlive) {
                    layoutListener?.let(currentObserver::removeOnGlobalLayoutListener)
                    focusListener?.let(currentObserver::removeOnWindowFocusChangeListener)
                }
                focusedAndLaidOut.countDown()
            }
            layoutListener = ViewTreeObserver.OnGlobalLayoutListener { completeIfReady() }
            focusListener = ViewTreeObserver.OnWindowFocusChangeListener { completeIfReady() }
            observer.addOnGlobalLayoutListener(layoutListener)
            observer.addOnWindowFocusChangeListener(focusListener)
        }
        assertTrue("the WebView never gained window focus and layout", focusedAndLaidOut.await(30, TimeUnit.SECONDS))

        val painted = CountDownLatch(1)
        instrumentation.runOnMainSync {
            web.postVisualStateCallback(
                1L,
                object : WebView.VisualStateCallback() {
                    override fun onComplete(requestId: Long) {
                        painted.countDown()
                    }
                },
            )
        }
        assertTrue("the page never painted before tapping", painted.await(30, TimeUnit.SECONDS))
    }

    private fun tapCenter(web: WebView) {
        val at = IntArray(2)
        var width = 0
        var height = 0
        instrumentation.runOnMainSync {
            web.getLocationOnScreen(at)
            width = web.width
            height = web.height
        }
        val x = at[0] + width / 2f
        val y = at[1] + height / 2f
        val downTime = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0)
        val up = MotionEvent.obtain(downTime, downTime + 50, MotionEvent.ACTION_UP, x, y, 0)
        try {
            instrumentation.sendPointerSync(down)
            instrumentation.sendPointerSync(up)
        } finally {
            down.recycle()
            up.recycle()
        }
    }

    private fun destroyWebView(web: WebView?) {
        if (web == null) return
        instrumentation.runOnMainSync {
            (web.parent as? ViewGroup)?.removeView(web)
            web.destroy()
        }
    }
}
