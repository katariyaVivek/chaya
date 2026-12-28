package com.chaya.app.browser

import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.webkit.WebResourceRequest
import android.webkit.WebView
import com.chaya.app.adblock.AdBlockSession
import com.chaya.app.adblock.AdBlockSettings
import com.chaya.app.adblock.AdBlocker
import com.chaya.app.adblock.FilterLists
import com.chaya.app.adblock.PublicSuffixSites
import com.chaya.app.adblock.ScriptletBridge
import com.chaya.app.adblock.engine.FilterEngine
import com.chaya.app.detection.MediaBridge
import com.chaya.app.detection.MediaInterceptor
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.io.File
import java.time.Duration

/**
 * Verifies that `openOutside` guards `magnet:` links with `adBlock.appLinkAsked` across both main-frame
 * `shouldOverrideUrlLoading` and popup `onCreateWindow`, blocking script-initiated `magnet:` navigations on
 * unrelated page taps while keeping tapped `magnet:` links, server redirects of tapped links, and TalkBack taps
 * working.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MagnetAppLinkGuardTest {

    private lateinit var webView: WebView
    private lateinit var settings: AdBlockSettings
    private lateinit var adBlock: AdBlockSession
    private val openedTabs = mutableListOf<String>()
    private val blockedPages = mutableListOf<BlockedPage>()

    @Before
    fun setUp() {
        openedTabs.clear()
        blockedPages.clear()

        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("magnet-app-link-guard-test", 0).apply { edit().clear().commit() }
        settings = AdBlockSettings(prefs)
        val lists = FilterLists(File(context.cacheDir, "magnet-app-link-guard-lists"), { error("not read here") }, prefs)
        val blocker = AdBlocker(settings, lists)
        blocker.useEngine(FilterEngine.Builder(PublicSuffixSites).build())
        adBlock = blocker.newSession()

        val interceptor = MediaInterceptor { _, _ -> }
        val bridge = MediaBridge(
            onMediaDetected = { _, _ -> },
            onPageMeta = { _, _ -> },
            wasRequested = interceptor::wasRequested,
        )
        webView = createChayaWebView(
            ctx = context,
            bridge = bridge,
            interceptor = interceptor,
            adBlock = adBlock,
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
                    onOpenInNewTab = { openedTabs += it },
                ),
            ),
            onBlocked = { blockedPages += it },
        )
        webView.loadUrl(PAGE_URL)
        adBlock.beginPage(PAGE_URL)
        webView.webViewClient.onPageStarted(webView, PAGE_URL, null)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(20))
    }

    private fun mainFrameRequest(
        url: String,
        hasGesture: Boolean = true,
        isRedirect: Boolean = false,
    ): WebResourceRequest = mockk {
        every { isForMainFrame } returns true
        every { this@mockk.url } returns Uri.parse(url)
        every { hasGesture() } returns hasGesture
        every { this@mockk.isRedirect } returns isRedirect
    }

    private fun createPopupWebView(): WebView {
        val chromeClient = webView.webChromeClient
        assertNotNull("WebChromeClient must be configured", chromeClient)
        val transport = webView.WebViewTransport()
        val msg = Message.obtain(Handler(Looper.getMainLooper())).apply { obj = transport }
        val handled = chromeClient!!.onCreateWindow(webView, false, true, msg)
        assertTrue("User-gesture onCreateWindow should be handled", handled)
        val tempWebView = transport.webView
        assertNotNull("onCreateWindow must attach a temporary WebView to transport", tempWebView)
        return tempWebView!!
    }

    @Test
    fun `shouldOverrideUrlLoading blocks unclicked magnet navigation with gesture and counts it`() {
        adBlock.fingerOnPage()
        adBlock.tapped("", PAGE_URL, top = true)

        val handled = webView.webViewClient.shouldOverrideUrlLoading(
            webView,
            mainFrameRequest(MAGNET_URL, hasGesture = true, isRedirect = false),
        )

        assertTrue("magnet: must never load inside WebView", handled)
        assertTrue("Unclicked magnet: must not route to torrent opening", openedTabs.isEmpty())
        assertEquals("Blocked magnet: navigation must increment blocked count", 1, adBlock.blocked.value)
    }

    @Test
    fun `shouldOverrideUrlLoading blocks unasked magnet redirect even after an unrelated tap`() {
        // An unrelated tap sets lastTapAt via a blocked cross-site navigation, without setting hopAt.
        adBlock.fingerOnPage()
        adBlock.tapped("", PAGE_URL, top = true)
        webView.webViewClient.shouldOverrideUrlLoading(
            webView,
            mainFrameRequest("https://ad.example/landing", hasGesture = true, isRedirect = false),
        )
        val blockedBefore = adBlock.blocked.value

        val handled = webView.webViewClient.shouldOverrideUrlLoading(
            webView,
            mainFrameRequest(MAGNET_URL, hasGesture = false, isRedirect = true),
        )

        assertTrue("magnet: redirect must never load inside WebView", handled)
        assertTrue("Unasked magnet: redirect must not route to torrent opening", openedTabs.isEmpty())
        assertEquals(blockedBefore + 1, adBlock.blocked.value)
    }

    @Test
    fun `onCreateWindow blocks unclicked magnet popup and counts it`() {
        adBlock.fingerOnPage()
        adBlock.tapped("", PAGE_URL, top = true)
        val tempWebView = createPopupWebView()

        val handled = tempWebView.webViewClient.shouldOverrideUrlLoading(
            tempWebView,
            mainFrameRequest(MAGNET_URL, hasGesture = true, isRedirect = false),
        )

        assertTrue("Popup magnet: must be intercepted", handled)
        assertTrue("Unclicked popup magnet: must not route to torrent opening", openedTabs.isEmpty())
        assertEquals("Blocked popup magnet: must increment blocked count", 1, adBlock.blocked.value)
    }

    @Test
    fun `shouldOverrideUrlLoading allows tapped magnet link`() {
        adBlock.fingerOnPage()
        adBlock.tapped(MAGNET_URL, PAGE_URL, top = true)

        val handled = webView.webViewClient.shouldOverrideUrlLoading(
            webView,
            mainFrameRequest(MAGNET_URL, hasGesture = true, isRedirect = false),
        )

        assertTrue(handled)
        assertEquals(listOf(MAGNET_URL), openedTabs)
        assertEquals(0, adBlock.blocked.value)
    }

    @Test
    fun `onCreateWindow allows tapped magnet link`() {
        adBlock.fingerOnPage()
        adBlock.tapped(MAGNET_URL, PAGE_URL, top = true)
        val tempWebView = createPopupWebView()

        val handled = tempWebView.webViewClient.shouldOverrideUrlLoading(
            tempWebView,
            mainFrameRequest(MAGNET_URL, hasGesture = true, isRedirect = false),
        )

        assertTrue(handled)
        assertEquals(listOf(MAGNET_URL), openedTabs)
        assertEquals(0, adBlock.blocked.value)
    }

    @Test
    fun `shouldOverrideUrlLoading allows server redirect to magnet after a tapped link`() {
        val intermediateUrl = "https://site.example/download/42"
        adBlock.fingerOnPage()
        adBlock.tapped(intermediateUrl, PAGE_URL, top = true)

        val initialHandled = webView.webViewClient.shouldOverrideUrlLoading(
            webView,
            mainFrameRequest(intermediateUrl, hasGesture = true, isRedirect = false),
        )
        assertTrue("Initial web navigation should proceed in WebView", !initialHandled)

        val redirectHandled = webView.webViewClient.shouldOverrideUrlLoading(
            webView,
            mainFrameRequest(MAGNET_URL, hasGesture = false, isRedirect = true),
        )

        assertTrue(redirectHandled)
        assertEquals(listOf(MAGNET_URL), openedTabs)
        assertEquals(0, adBlock.blocked.value)
    }

    @Test
    fun `shouldOverrideUrlLoading allows TalkBack tap on magnet link without finger event`() {
        ScriptletBridge(adBlock) { true }.tap(MAGNET_URL, PAGE_URL, top = true)

        val handled = webView.webViewClient.shouldOverrideUrlLoading(
            webView,
            mainFrameRequest(MAGNET_URL, hasGesture = true, isRedirect = false),
        )

        assertTrue(handled)
        assertEquals(listOf(MAGNET_URL), openedTabs)
        assertEquals(0, adBlock.blocked.value)
    }

    @Test
    fun `magnet link opens when ad blocking is disabled or site is allowlisted`() {
        settings.setAllowed("site.example", true)

        val handled = webView.webViewClient.shouldOverrideUrlLoading(
            webView,
            mainFrameRequest(MAGNET_URL, hasGesture = true, isRedirect = false),
        )

        assertTrue(handled)
        assertEquals(listOf(MAGNET_URL), openedTabs)
        assertEquals(0, adBlock.blocked.value)
    }

    private companion object {
        const val PAGE_URL = "https://site.example/films"
        const val MAGNET_URL = "magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567&dn=Film"
    }
}
