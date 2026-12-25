package com.chaya.app.browser

import android.webkit.WebView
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
 * Chaya's guard in a real WebView: a page that sends itself to another site long after it was opened, with nothing
 * tapped (a redirect ad), is stopped where it is, and the person is offered the address; the other site is never asked.
 */
@RunWith(AndroidJUnit4::class)
class RedirectGuardOnDeviceTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val server = MockWebServer()
    private val asked = CopyOnWriteArrayList<String>()

    @Before
    fun setUp() {
        // Asked for once, here: MockWebServer answers for its port under the lock shutdown() holds while it waits for the
        // answers under way, so a late request (a page's icon) that asked again left both waiting.
        server.start()
        val port = server.port
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                asked += request.path.orEmpty()
                // The page waits past the moments after it was opened in which a page may send itself on.
                val page = "<html><head><title>Watch</title><script>" +
                    "setTimeout(function () { location.href = 'http://localhost:$port/prize'; }, 6500);" +
                    "</script></head><body>Video</body></html>"
                return MockResponse().setHeader("Content-Type", "text/html").setBody(page)
            }
        }
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun aPageSendingItselfToAnotherSiteOnItsOwnIsStoppedAndOffered() {
        val context = instrumentation.targetContext
        val prefs = context.getSharedPreferences("guard-device-test", 0).apply { edit().clear().commit() }
        val blocker = AdBlocker(AdBlockSettings(prefs), FilterLists(File(context.cacheDir, "unused"), { error("unused") }, prefs))
        blocker.useEngine(FilterEngine.Builder(PublicSuffixSites).apply { add("||ads.invalid^") }.build())
        val blocked = CopyOnWriteArrayList<BlockedPage>()
        val offered = CountDownLatch(1)
        lateinit var web: WebView
        instrumentation.runOnMainSync {
            val interceptor = MediaInterceptor { _, _ -> }
            web = createChayaWebView(
                ctx = context,
                bridge = MediaBridge(onMediaDetected = { _, _ -> }, wasRequested = interceptor::wasRequested),
                interceptor = interceptor,
                adBlock = blocker.newSession(),
                detectorJs = "",
                callbacks = RetainedWebViewCallbacks(
                    RetainedWebViewCallbackState(
                        onNavigationInvalidated = {},
                        onPageStarted = { 1L },
                        onPageFinished = { _, _, _ -> },
                        onProgressChanged = { _, _ -> },
                        onNavigationStateChanged = { _, _ -> },
                        onEnterFullscreen = { _, _ -> },
                        onExitFullscreen = {},
                    ),
                ),
                onBlocked = { page ->
                    blocked += page
                    offered.countDown()
                },
            )
            web.loadUrl("http://127.0.0.1:${server.port}/watch")
        }
        try {
            assertTrue("the redirect was never stopped", offered.await(30, TimeUnit.SECONDS))
            assertEquals(listOf(BlockedPage("http://localhost:${server.port}/prize", popup = false)), blocked.toList())
            assertFalse("the other site was asked for", asked.any { it.startsWith("/prize") })
            var shown: String? = null
            instrumentation.runOnMainSync { shown = web.url }
            assertEquals("http://127.0.0.1:${server.port}/watch", shown)
        } finally {
            instrumentation.runOnMainSync { web.destroy() }
        }
    }
}
