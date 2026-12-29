package com.chaya.app.browser

import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebView
import com.chaya.app.adblock.AdBlocker
import com.chaya.app.adblock.AdBlockSettings
import com.chaya.app.adblock.FilterLists
import com.chaya.app.detection.MediaBridge
import com.chaya.app.detection.MediaInterceptor
import com.chaya.app.detection.PageMeta
import com.chaya.app.model.DetectedMedia
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/**
 * Verifies post-commit capability minting, closure-scoped detector injection, and navigation state transitions
 * across onPageStarted, onPageCommitVisible, onPageFinished fallback, superseded loads, reloads, about:blank,
 * and SPA doUpdateVisitedHistory updates.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DetectorNavigationSessionTest {

    private lateinit var webView: WebView
    private lateinit var bridge: MediaBridge
    private val generations = AtomicLong(0L)
    private val detectedMedia = mutableListOf<Pair<DetectedMedia, Long>>()
    private val detectedMeta = mutableListOf<Pair<PageMeta, Long>>()
    private val finishedEvents = mutableListOf<Pair<String, Long>>()
    private val visitedUrls = mutableListOf<String>()
    private val addressChanges = mutableListOf<String>()
    private val pageDownloads = mutableListOf<PageDownload>()
    private var rendererGoneCount = 0

    private val stubDetectorJs = "(function (capability) { /* stub */ })"

    @Before
    fun setUp() {
        detectedMedia.clear()
        detectedMeta.clear()
        finishedEvents.clear()
        visitedUrls.clear()
        addressChanges.clear()
        pageDownloads.clear()
        rendererGoneCount = 0
        generations.set(0L)

        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("detector-nav-test", 0).apply { edit().clear().commit() }
        val settings = AdBlockSettings(prefs)
        val lists = FilterLists(File(context.cacheDir, "detector-nav-lists"), { error("not read here") }, prefs)
        val blocker = AdBlocker(settings, lists)

        val interceptor = MediaInterceptor { _, _ -> }
        bridge = MediaBridge(
            onMediaDetected = { media, gen -> detectedMedia += media to gen },
            onPageMeta = { meta, gen -> detectedMeta += meta to gen },
            wasRequested = interceptor::wasRequested,
        )
        webView = createChayaWebView(
            ctx = context,
            bridge = bridge,
            interceptor = interceptor,
            adBlock = blocker.newSession(),
            detectorJs = stubDetectorJs,
            callbacks = RetainedWebViewCallbacks(
                RetainedWebViewCallbackState(
                    onNavigationInvalidated = {},
                    onPageStarted = { generations.incrementAndGet() },
                    onPageFinished = { url, _, gen -> finishedEvents += url to gen },
                    onProgressChanged = { _, _ -> },
                    onNavigationStateChanged = { _, _ -> },
                    onEnterFullscreen = { _, _ -> },
                    onExitFullscreen = {},
                    onAddressChanged = { addressChanges += it },
                    onDownload = { pageDownloads += it },
                ),
            ),
            onVisited = { url, _ -> visitedUrls += url },
            onRendererGone = { rendererGoneCount++ },
        )
    }

    private fun takeLastEvaluatedScript(): String? {
        val shadow = Shadows.shadowOf(webView)
        val script = shadow.lastEvaluatedJavascript
        // Reset by reading? ShadowWebView retains lastEvaluatedJavascript; clear via a sentinel check helper.
        return script
    }

    private fun extractClosureCapability(script: String): String {
        assertFalse(
            "Detector script must never assign window.__chayaBridgeCapability: $script",
            script.contains("__chayaBridgeCapability"),
        )
        val match = Regex("""\)\('([A-Za-z0-9_-]+)'\);?\s*$""").find(script)
        assertNotNull("Expected closure-scoped capability invocation in: $script", match)
        return match!!.groupValues[1]
    }

    private fun clearShadowScript() {
        webView.evaluateJavascript("", null)
    }

    @Test
    fun `onPageStarted revokes old capability and defers minting until onPageCommitVisible`() {
        val client = webView.webViewClient
        val outgoingUrl = "https://untrusted.example/leave"
        val destUrl = "https://trusted.example/watch"

        // Commit outgoing page first.
        client.onPageStarted(webView, outgoingUrl, null)
        assertNull("onPageStarted must not evaluate detector before commit", takeLastEvaluatedScript())
        assertFalse(bridge.enableThoroughScan(outgoingUrl, 1L))

        client.onPageCommitVisible(webView, outgoingUrl)
        val outgoingScript = takeLastEvaluatedScript()
        assertNotNull("onPageCommitVisible must inject detector", outgoingScript)
        val outgoingCap = extractClosureCapability(outgoingScript!!)
        assertTrue(bridge.enableThoroughScan(outgoingUrl, 1L))

        // Start navigating to destination: outgoing capability must be revoked and no new script evaluated.
        clearShadowScript()
        client.onPageStarted(webView, destUrl, null)
        assertEquals("", takeLastEvaluatedScript())
        assertFalse("Destination capability must not exist before commit", bridge.enableThoroughScan(destUrl, 2L))

        // Outgoing page attempts to report using its old capability during navigation.
        bridge.onMediaDetectedWithType(outgoingCap, "https://untrusted.example/fake.mp4", "video", "video/mp4")
        bridge.onPageMeta(outgoingCap, """{"title":"Fake"}""")
        assertTrue("Revoked outgoing capability must be rejected", detectedMedia.isEmpty())
        assertTrue("Revoked outgoing pageMeta must be rejected", detectedMeta.isEmpty())

        // Destination document commits: fresh capability minted and injected via closure.
        client.onPageCommitVisible(webView, destUrl)
        val destScript = takeLastEvaluatedScript()!!
        val destCap = extractClosureCapability(destScript)
        assertNotEquals(outgoingCap, destCap)

        // onPageFinished after commit must NOT re-mint the capability.
        client.onPageFinished(webView, destUrl)
        val finishedScript = takeLastEvaluatedScript()!!
        assertEquals(destCap, extractClosureCapability(finishedScript))

        bridge.onMediaDetectedWithType(destCap, "https://trusted.example/real.mp4", "video", "video/mp4")
        assertEquals(1, detectedMedia.size)
        assertEquals(destUrl, detectedMedia[0].first.pageUrl)
        assertEquals(2L, detectedMedia[0].second)
    }

    @Test
    fun `onPageFinished commits and injects when onPageCommitVisible does not fire`() {
        val client = webView.webViewClient
        val url = "https://cached.example/video"

        client.onPageStarted(webView, url, null)
        assertNull(takeLastEvaluatedScript())
        assertFalse(bridge.enableThoroughScan(url, 1L))

        // Skip onPageCommitVisible and go straight to onPageFinished.
        client.onPageFinished(webView, url)
        val script = takeLastEvaluatedScript()
        assertNotNull("onPageFinished fallback must inject detector", script)
        val cap = extractClosureCapability(script!!)

        bridge.onMediaDetectedWithType(cap, "https://cached.example/clip.mp4", "video", "video/mp4")
        assertEquals(1, detectedMedia.size)
        assertEquals(url, detectedMedia[0].first.pageUrl)
        assertEquals(1L, detectedMedia[0].second)
        assertEquals(listOf(url to 1L), finishedEvents)
    }

    @Test
    fun `superseded navigation never mints a capability for the aborted page`() {
        val client = webView.webViewClient
        val firstUrl = "https://first.example/aborted"
        val secondUrl = "https://second.example/winner"

        client.onPageStarted(webView, firstUrl, null)
        client.onPageStarted(webView, secondUrl, null)

        // Stale commit and finish for the superseded first navigation must be ignored.
        client.onPageCommitVisible(webView, firstUrl)
        client.onPageFinished(webView, firstUrl)
        assertNull("Superseded navigation must not inject detector", takeLastEvaluatedScript())
        assertFalse(bridge.enableThoroughScan(firstUrl, 1L))
        assertTrue(finishedEvents.isEmpty())

        // The active second navigation commits normally.
        client.onPageCommitVisible(webView, secondUrl)
        val secondCap = extractClosureCapability(takeLastEvaluatedScript()!!)
        bridge.onMediaDetectedWithType(secondCap, "https://second.example/video.mp4", "video", "video/mp4")
        assertEquals(1, detectedMedia.size)
        assertEquals(secondUrl, detectedMedia[0].first.pageUrl)
        assertEquals(2L, detectedMedia[0].second)
    }

    @Test
    fun `reload revokes previous capability and starts a fresh pending to committed lifecycle`() {
        val client = webView.webViewClient
        val url = "https://site.example/watch"

        // Initial load.
        client.onPageStarted(webView, url, null)
        client.onPageCommitVisible(webView, url)
        val firstCap = extractClosureCapability(takeLastEvaluatedScript()!!)
        client.onPageFinished(webView, url)
        assertEquals(listOf(url), visitedUrls)

        // Reload: onPageStarted revokes old capability, doUpdateVisitedHistory(isReload=true) keeps pending intact.
        clearShadowScript()
        client.onPageStarted(webView, url, null)
        assertEquals("", takeLastEvaluatedScript())
        bridge.onMediaDetectedWithType(firstCap, "https://site.example/stale.mp4", "video", "video/mp4")
        assertTrue("Old capability must be revoked on reload start", detectedMedia.isEmpty())

        client.doUpdateVisitedHistory(webView, url, true)
        client.onPageCommitVisible(webView, url)
        val reloadedCap = extractClosureCapability(takeLastEvaluatedScript()!!)
        assertNotEquals("Reload must mint a fresh capability", firstCap, reloadedCap)

        client.onPageFinished(webView, url)
        bridge.onMediaDetectedWithType(reloadedCap, "https://site.example/fresh.mp4", "video", "video/mp4")
        assertEquals(1, detectedMedia.size)
        assertEquals(2L, detectedMedia[0].second)
        assertEquals(listOf(url), visitedUrls)
    }

    @Test
    fun `about blank clears pending and committed states`() {
        val client = webView.webViewClient
        val url = "https://site.example/video"

        // Committed -> about:blank.
        client.onPageStarted(webView, url, null)
        client.onPageCommitVisible(webView, url)
        val committedCap = extractClosureCapability(takeLastEvaluatedScript()!!)

        clearShadowScript()
        client.onPageStarted(webView, "about:blank", null)
        client.onPageCommitVisible(webView, "about:blank")
        client.onPageFinished(webView, "about:blank")
        assertEquals("", takeLastEvaluatedScript())

        bridge.onMediaDetectedWithType(committedCap, "https://site.example/late.mp4", "video", "video/mp4")
        assertTrue("about:blank must revoke committed capability", detectedMedia.isEmpty())
        assertTrue(finishedEvents.isEmpty())

        // Pending -> about:blank -> stale commit for prior URL is ignored.
        client.onPageStarted(webView, url, null)
        client.onPageStarted(webView, "about:blank", null)
        client.onPageCommitVisible(webView, url)
        client.onPageFinished(webView, url)
        assertEquals("", takeLastEvaluatedScript())
        assertTrue(finishedEvents.isEmpty())
    }

    @Test
    fun `SPA doUpdateVisitedHistory preserves committed capability and records route visit`() {
        val client = webView.webViewClient
        val initialUrl = "https://spa.example/video/1"
        val nextRoute = "https://spa.example/video/2"

        client.onPageStarted(webView, initialUrl, null)
        client.onPageCommitVisible(webView, initialUrl)
        val cap = extractClosureCapability(takeLastEvaluatedScript()!!)
        client.onPageFinished(webView, initialUrl)

        // Same-document SPA route update via history.pushState.
        client.doUpdateVisitedHistory(webView, nextRoute, false)
        assertEquals(listOf(nextRoute), addressChanges)
        assertEquals(listOf(initialUrl, nextRoute), visitedUrls)

        // Existing committed capability must remain active.
        bridge.onMediaDetectedWithType(cap, "https://spa.example/v2.mp4", "video", "video/mp4")
        assertEquals(1, detectedMedia.size)
        assertEquals(initialUrl, detectedMedia[0].first.pageUrl)
        assertEquals(1L, detectedMedia[0].second)
    }

    @Test
    fun `shouldOverrideUrlLoading and onRenderProcessGone clear active navigation state`() {
        val client = webView.webViewClient
        val url = "https://site.example/page"

        client.onPageStarted(webView, url, null)
        val request = mockk<WebResourceRequest>(relaxed = true) {
            every { isForMainFrame } returns true
            every { this@mockk.url } returns Uri.parse("https://other.example/next")
            every { hasGesture() } returns true
            every { isRedirect } returns false
        }
        assertFalse(client.shouldOverrideUrlLoading(webView, request))

        // Pending navigation cleared by shouldOverrideUrlLoading must not commit.
        client.onPageCommitVisible(webView, url)
        client.onPageFinished(webView, url)
        assertNull(takeLastEvaluatedScript())

        // Committed navigation cleared by onRenderProcessGone must revoke capability.
        client.onPageStarted(webView, url, null)
        client.onPageCommitVisible(webView, url)
        val cap = extractClosureCapability(takeLastEvaluatedScript()!!)
        assertTrue(client.onRenderProcessGone(webView, null))
        assertEquals(1, rendererGoneCount)

        bridge.onMediaDetectedWithType(cap, "https://site.example/after-crash.mp4", "video", "video/mp4")
        assertTrue(detectedMedia.isEmpty())
    }

    @Test
    fun `a file's name survives the navigation that turns out to be its download, not one to another page`() {
        val client = webView.webViewClient
        val page = "https://site.example/page"
        val file = "https://cdn.example/get?id=7"
        client.onPageStarted(webView, page, null)
        client.onPageCommitVisible(webView, page)
        val listener = Shadows.shadowOf(webView).downloadListener
        listener.onDownloadStart(file, "agent", null, "video/mp4", 0)
        val files = pageDownloads.single().files

        // A <a download="Clip.mp4"> link to another site: WebView navigates to it, then finds that it is a file.
        files.heardFrom("""{"t":"offer","id":1,"url":"$file","name":"Clip.mp4","size":-1}""", page, isMainFrame = true) {}
        val request = mockk<WebResourceRequest>(relaxed = true) {
            every { isForMainFrame } returns true
            every { this@mockk.url } returns Uri.parse(file)
            every { hasGesture() } returns true
            every { isRedirect } returns false
        }
        assertFalse(client.shouldOverrideUrlLoading(webView, request))
        assertEquals("Clip.mp4", runBlocking { files.offeredAt(file, 1L) }?.name)

        // Another page really starting ends what this one offered.
        client.onPageStarted(webView, "https://other.example/next", null)
        assertNull(runBlocking { files.offeredAt(file, 1L) })
    }
}
