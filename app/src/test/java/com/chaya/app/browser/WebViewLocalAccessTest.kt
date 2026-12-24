package com.chaya.app.browser

import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.webkit.WebResourceRequest
import android.webkit.WebView
import com.chaya.app.adblock.AdBlockSettings
import com.chaya.app.adblock.AdBlocker
import com.chaya.app.adblock.FilterLists
import com.chaya.app.detection.MediaBridge
import com.chaya.app.detection.MediaInterceptor
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

/**
 * Verifies that every Chaya WebView (main browser WebView and throwaway popup WebView) disables file and content
 * provider access and unconditionally blocks `file:` and `content:` navigations and popups on both API 28 and API 35.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 35])
class WebViewLocalAccessTest {

    private lateinit var webView: WebView
    private val openedTabs = mutableListOf<String>()
    private val blockedPages = mutableListOf<BlockedPage>()

    @Before
    fun setUp() {
        openedTabs.clear()
        blockedPages.clear()

        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("webview-local-access-test", 0).apply { edit().clear().commit() }
        val settings = AdBlockSettings(prefs)
        val lists = FilterLists(File(context.cacheDir, "webview-local-access-lists"), { error("not read here") }, prefs)
        val blocker = AdBlocker(settings, lists)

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
                    onOpenInNewTab = { openedTabs += it },
                ),
            ),
            onBlocked = { blockedPages += it },
        )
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
    fun `createChayaWebView disables file and content access`() {
        assertFalse("allowFileAccess must be disabled", webView.settings.allowFileAccess)
        assertFalse("allowContentAccess must be disabled", webView.settings.allowContentAccess)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            @Suppress("DEPRECATION")
            assertFalse("allowFileAccessFromFileURLs must be disabled on API < 30", webView.settings.allowFileAccessFromFileURLs)
            @Suppress("DEPRECATION")
            assertFalse("allowUniversalAccessFromFileURLs must be disabled on API < 30", webView.settings.allowUniversalAccessFromFileURLs)
        }
    }

    @Test
    fun `shouldOverrideUrlLoading blocks file and content navigations without launching external intents`() {
        val client = webView.webViewClient
        val shadowApp = Shadows.shadowOf(RuntimeEnvironment.getApplication())
        val blockedUrls = listOf(
            "file:///data/user/0/com.chaya.app/shared_prefs/prefs.xml",
            "FILE:///etc/hosts",
            "content://com.chaya.app.fileprovider/downloads/video.mp4",
            "CONTENT://media/external/video/media/1",
        )

        for (url in blockedUrls) {
            assertTrue(
                "$url with gesture must be blocked",
                client.shouldOverrideUrlLoading(webView, mainFrameRequest(url, hasGesture = true, isRedirect = false)),
            )
            assertTrue(
                "$url without gesture must be blocked",
                client.shouldOverrideUrlLoading(webView, mainFrameRequest(url, hasGesture = false, isRedirect = false)),
            )
            assertTrue(
                "$url redirect must be blocked",
                client.shouldOverrideUrlLoading(webView, mainFrameRequest(url, hasGesture = false, isRedirect = true)),
            )
        }

        assertNull("Blocked local schemes must not fire external activities", shadowApp.nextStartedActivity)
        assertTrue("Blocked local schemes must not offer an unblock prompt", blockedPages.isEmpty())
    }

    @Test
    fun `onCreateWindow restricts tempWebView settings and drops file and content popups`() {
        val shadowApp = Shadows.shadowOf(RuntimeEnvironment.getApplication())
        val blockedUrls = listOf(
            "file:///data/user/0/com.chaya.app/shared_prefs/prefs.xml",
            "FILE:///etc/hosts",
            "content://com.chaya.app.fileprovider/downloads/video.mp4",
            "CONTENT://media/external/video/media/1",
        )

        for (url in blockedUrls) {
            val tempWebView = createPopupWebView()
            assertFalse("tempWebView allowFileAccess must be disabled", tempWebView.settings.allowFileAccess)
            assertFalse("tempWebView allowContentAccess must be disabled", tempWebView.settings.allowContentAccess)
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                @Suppress("DEPRECATION")
                assertFalse("tempWebView allowFileAccessFromFileURLs must be disabled on API < 30", tempWebView.settings.allowFileAccessFromFileURLs)
                @Suppress("DEPRECATION")
                assertFalse("tempWebView allowUniversalAccessFromFileURLs must be disabled on API < 30", tempWebView.settings.allowUniversalAccessFromFileURLs)
            }

            val overrideResult = tempWebView.webViewClient.shouldOverrideUrlLoading(
                tempWebView,
                mainFrameRequest(url, hasGesture = true, isRedirect = false),
            )
            assertTrue("Popup navigation to $url must be intercepted", overrideResult)
        }

        assertTrue("Blocked local popups must not open a new tab", openedTabs.isEmpty())
        assertTrue("Blocked local popups must not offer an unblock prompt", blockedPages.isEmpty())
        assertNull("Blocked local popups must not fire external activities", shadowApp.nextStartedActivity)
    }

    @Test
    fun `onCreateWindow still opens standard web popups in a new tab`() {
        val tempWebView = createPopupWebView()
        val url = "https://example.com/article"
        val overrideResult = tempWebView.webViewClient.shouldOverrideUrlLoading(
            tempWebView,
            mainFrameRequest(url, hasGesture = true, isRedirect = false),
        )
        assertTrue(overrideResult)
        assertEquals(listOf(url), openedTabs)
    }
}
