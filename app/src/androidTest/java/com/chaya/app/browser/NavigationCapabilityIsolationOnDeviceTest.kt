package com.chaya.app.browser

import android.graphics.Bitmap
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.chaya.app.ChayaApplication
import com.chaya.app.detection.MediaBridge
import com.chaya.app.detection.MediaInterceptor
import com.chaya.app.detection.PageMeta
import com.chaya.app.model.DetectedMedia
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Verifies cross-navigation capability isolation on a real Android WebView: an outgoing page that hooks
 * `window.__chayaBridgeCapability` cannot intercept the destination page's capability or spoof media/metadata,
 * while normal navigation, reload, SPA `history.pushState`, and the `onPageFinished` fallback all keep detecting.
 */
@RunWith(AndroidJUnit4::class)
class NavigationCapabilityIsolationOnDeviceTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val server = MockWebServer()

    @Before
    fun setUp() {
        // Asked for once, here: MockWebServer answers for its port under the lock shutdown() holds while it waits for the
        // answers under way, so a late request (a page's icon) that asked again left both waiting.
        server.start()
        val port = server.port
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path!!.substringBefore('?')) {
                    "/evil" -> html(
                        "<html><head><title>Untrusted</title></head><body><script>" +
                            "Object.defineProperty(window, '__chayaBridgeCapability', {" +
                            "  configurable: true," +
                            "  set: function (cap) {" +
                            "    if (window.ChayaBridge) {" +
                            "      window.ChayaBridge.onMediaDetectedWithType(cap, 'http://127.0.0.1:$port/spoofed.mp4', 'video', 'video/mp4');" +
                            "      window.ChayaBridge.onPageMeta(cap, JSON.stringify({ title: 'Spoofed Title', heading: 'Spoofed Heading' }));" +
                            "    }" +
                            "  }" +
                            "});" +
                            "</script><h1>Untrusted Outgoing</h1></body></html>",
                    )
                    // Delay headers slightly so onPageStarted fires while /evil is still the active JS document.
                    "/trusted" -> html(
                        "<html><head><title>Trusted Video</title></head><body>" +
                            "<h1>Trusted Destination</h1>" +
                            "<video src=\"http://127.0.0.1:$port/trusted-video.mp4\"></video>" +
                            "</body></html>",
                    ).setHeadersDelay(400, TimeUnit.MILLISECONDS)
                    "/reloadable" -> html(
                        "<html><head><title>Reloadable</title></head><body>" +
                            "<video src=\"http://127.0.0.1:$port/reload-clip.mp4\"></video>" +
                            "</body></html>",
                    )
                    "/spa/1" -> html(
                        "<html><head><title>SPA Video 1</title></head><body>" +
                            "<video src=\"http://127.0.0.1:$port/spa-video-1.mp4\"></video>" +
                            "<script>" +
                            "setTimeout(function () {" +
                            "  history.pushState({}, '', '/spa/2');" +
                            "  var v = document.createElement('video');" +
                            "  v.src = 'http://127.0.0.1:$port/spa-video-2.mp4';" +
                            "  document.body.appendChild(v);" +
                            "}, 800);" +
                            "</script></body></html>",
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun html(body: String) = MockResponse().setHeader("Content-Type", "text/html").setBody(body)

    @Test
    fun outgoingPageCannotCaptureDestinationCapabilityOrSpoofMediaAndMeta() {
        assertIsolationDuringNavigation(suppressPageCommitVisible = false)
    }

    @Test
    fun onPageFinishedFallbackIsolatesOutgoingPageAndDetectsDestinationMedia() {
        assertIsolationDuringNavigation(suppressPageCommitVisible = true)
    }

    @Test
    fun reloadMintsFreshCapabilityAndDetectsMediaAgain() {
        val found = CopyOnWriteArrayList<Pair<DetectedMedia, Long>>()
        val firstDetected = CountDownLatch(1)
        val reloadedDetected = CountDownLatch(1)

        val web = createTestWebView(
            onMedia = { media, gen ->
                found += media to gen
                if (media.url.contains("/reload-clip.mp4")) {
                    if (gen == 1L) firstDetected.countDown()
                    if (gen >= 2L) reloadedDetected.countDown()
                }
            },
            onMeta = { _, _ -> },
        )

        try {
            instrumentation.runOnMainSync { web.loadUrl("http://127.0.0.1:${server.port}/reloadable") }
            assertTrue("Initial load never detected media; found=$found", firstDetected.await(30, TimeUnit.SECONDS))

            instrumentation.runOnMainSync { web.reload() }
            assertTrue("Reloaded page never detected media; found=$found", reloadedDetected.await(30, TimeUnit.SECONDS))
        } finally {
            instrumentation.runOnMainSync { web.destroy() }
        }
    }

    @Test
    fun spaHistoryPushStateKeepsCommittedDetectorAndCapabilityActive() {
        val found = CopyOnWriteArrayList<Pair<DetectedMedia, Long>>()
        val secondVideoDetected = CountDownLatch(1)

        val web = createTestWebView(
            onMedia = { media, gen ->
                found += media to gen
                if (media.url.contains("/spa-video-2.mp4")) secondVideoDetected.countDown()
            },
            onMeta = { _, _ -> },
        )

        try {
            instrumentation.runOnMainSync { web.loadUrl("http://127.0.0.1:${server.port}/spa/1") }
            assertTrue(
                "SPA second video was never detected after history.pushState; found=$found",
                secondVideoDetected.await(30, TimeUnit.SECONDS),
            )
            assertTrue(found.any { it.first.url.contains("/spa-video-1.mp4") && it.second == 1L })
            assertTrue(found.any { it.first.url.contains("/spa-video-2.mp4") && it.second == 1L })
        } finally {
            instrumentation.runOnMainSync { web.destroy() }
        }
    }

    private fun assertIsolationDuringNavigation(suppressPageCommitVisible: Boolean) {
        val foundMedia = CopyOnWriteArrayList<Pair<DetectedMedia, Long>>()
        val foundMeta = CopyOnWriteArrayList<Pair<PageMeta, Long>>()
        val evilFinished = CountDownLatch(1)
        val trustedMediaDetected = CountDownLatch(1)
        val trustedMetaDetected = CountDownLatch(1)

        val web = createTestWebView(
            onMedia = { media, gen ->
                foundMedia += media to gen
                if (media.url.contains("/trusted-video.mp4")) trustedMediaDetected.countDown()
            },
            onMeta = { meta, gen ->
                foundMeta += meta to gen
                if (meta.title == "Trusted Video") trustedMetaDetected.countDown()
            },
            onFinished = { url, _, _ ->
                if (url.endsWith("/evil")) evilFinished.countDown()
            },
            suppressPageCommitVisible = suppressPageCommitVisible,
        )

        try {
            instrumentation.runOnMainSync { web.loadUrl("http://127.0.0.1:${server.port}/evil") }
            assertTrue("/evil never finished loading", evilFinished.await(30, TimeUnit.SECONDS))

            instrumentation.runOnMainSync { web.loadUrl("http://127.0.0.1:${server.port}/trusted") }
            assertTrue(
                "Destination media was never detected; found=$foundMedia",
                trustedMediaDetected.await(30, TimeUnit.SECONDS),
            )
            assertTrue(
                "Destination pageMeta was never detected; found=$foundMeta",
                trustedMetaDetected.await(30, TimeUnit.SECONDS),
            )

            assertFalse(
                "Outgoing page must not spoof destination media; found=$foundMedia",
                foundMedia.any { it.first.url.contains("/spoofed.mp4") },
            )
            assertFalse(
                "Outgoing page must not spoof destination pageMeta; found=$foundMeta",
                foundMeta.any { it.first.title == "Spoofed Title" || it.first.heading == "Spoofed Heading" },
            )
        } finally {
            instrumentation.runOnMainSync { web.destroy() }
        }
    }

    private fun createTestWebView(
        onMedia: (DetectedMedia, Long) -> Unit,
        onMeta: (PageMeta, Long) -> Unit,
        onFinished: (String, String, Long) -> Unit = { _, _, _ -> },
        suppressPageCommitVisible: Boolean = false,
    ): WebView {
        val context = instrumentation.targetContext
        val app = context.applicationContext as ChayaApplication
        val detectorJs = context.assets.open("detection/chaya_media_detector.js").bufferedReader().readText()
        val generations = AtomicLong(0L)
        lateinit var web: WebView
        instrumentation.runOnMainSync {
            val interceptor = MediaInterceptor { _, _ -> }
            val bridge = MediaBridge(
                onMediaDetected = onMedia,
                onPageMeta = onMeta,
                wasRequested = interceptor::wasRequested,
            )
            web = createChayaWebView(
                ctx = context,
                bridge = bridge,
                interceptor = interceptor,
                adBlock = app.adBlocker.newSession(),
                detectorJs = detectorJs,
                callbacks = RetainedWebViewCallbacks(
                    RetainedWebViewCallbackState(
                        onNavigationInvalidated = {},
                        onPageStarted = { generations.incrementAndGet() },
                        onPageFinished = onFinished,
                        onProgressChanged = { _, _ -> },
                        onNavigationStateChanged = { _, _ -> },
                        onEnterFullscreen = { _, _ -> },
                        onExitFullscreen = {},
                    ),
                ),
            )
            if (suppressPageCommitVisible) {
                val delegate = web.webViewClient
                web.webViewClient = object : WebViewClient() {
                    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                        delegate.onPageStarted(view, url, favicon)
                    }

                    override fun onPageCommitVisible(view: WebView?, url: String?) {
                        // Intentionally dropped to exercise the onPageFinished fallback path.
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        delegate.onPageFinished(view, url)
                    }

                    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean =
                        delegate.shouldOverrideUrlLoading(view, request)

                    override fun shouldInterceptRequest(
                        view: WebView?,
                        request: WebResourceRequest?,
                    ): WebResourceResponse? = delegate.shouldInterceptRequest(view, request)

                    override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                        delegate.doUpdateVisitedHistory(view, url, isReload)
                    }

                    override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean =
                        delegate.onRenderProcessGone(view, detail)
                }
            }
        }
        return web
    }
}
