package com.chaya.app.browser

import android.graphics.Bitmap
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.chaya.app.ChayaApplication
import com.chaya.app.detection.MediaBridge
import com.chaya.app.detection.MediaInterceptor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Verifies in a real WebView that [createChayaWebView] uses [WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE]
 * and blocks active HTTP `<script>` loads from an HTTPS page.
 */
@RunWith(AndroidJUnit4::class)
class MixedContentOnDeviceTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun webViewConfiguresMixedContentCompatibilityMode() {
        val mode = AtomicInteger(-1)
        lateinit var web: WebView
        instrumentation.runOnMainSync {
            web = newBrowserWebView(onPageFinished = { _, _, _ -> })
            mode.set(web.settings.mixedContentMode)
        }
        try {
            assertEquals(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE, mode.get())
        } finally {
            instrumentation.runOnMainSync { web.destroy() }
        }
    }

    @Test
    fun httpsPageBlocksHttpScriptSubresource() {
        val scriptUrl = "http://insecure.example/mixed.js"
        val scriptRequested = AtomicBoolean(false)
        val title = AtomicReference<String>()
        val finished = CountDownLatch(1)
        lateinit var web: WebView
        instrumentation.runOnMainSync {
            web = newBrowserWebView(
                onPageFinished = { _, pageTitle, _ ->
                    title.set(pageTitle)
                    finished.countDown()
                },
            )
            val base = web.webViewClient
            web.webViewClient = object : WebViewClient() {
                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    base.onPageStarted(view, url, favicon)
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    base.onPageFinished(view, url)
                }

                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean =
                    base.shouldOverrideUrlLoading(view, request)

                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?,
                ): WebResourceResponse? {
                    if (request?.url?.toString() == scriptUrl) {
                        scriptRequested.set(true)
                        return WebResourceResponse(
                            "application/javascript",
                            "utf-8",
                            "window.__mixed = 'executed';".byteInputStream(),
                        )
                    }
                    return base.shouldInterceptRequest(view, request)
                }

                override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                    base.doUpdateVisitedHistory(view, url, isReload)
                }

                override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean =
                    base.onRenderProcessGone(view, detail)
            }

            val html = "<html><head>" +
                "<script>window.__mixed = 'not-loaded';</script>" +
                "<script src=\"$scriptUrl\" " +
                "onload=\"document.title = 'loaded:' + window.__mixed\" " +
                "onerror=\"document.title = 'blocked:' + window.__mixed\"></script>" +
                "</head><body>Mixed content check</body></html>"
            web.loadDataWithBaseURL("https://secure.example/page", html, "text/html", "utf-8", null)
        }
        try {
            assertTrue("the HTTPS page never finished loading", finished.await(30, TimeUnit.SECONDS))
            assertFalse("HTTP script subresource from HTTPS page should be blocked", scriptRequested.get())
            assertEquals("blocked:not-loaded", title.get())
        } finally {
            instrumentation.runOnMainSync { web.destroy() }
        }
    }

    private fun newBrowserWebView(onPageFinished: (String, String, Long) -> Unit): WebView {
        val context = instrumentation.targetContext
        val app = context.applicationContext as ChayaApplication
        val interceptor = MediaInterceptor { _, _ -> }
        return createChayaWebView(
            ctx = context,
            bridge = MediaBridge(onMediaDetected = { _, _ -> }, wasRequested = interceptor::wasRequested),
            interceptor = interceptor,
            adBlock = app.adBlocker.newSession(),
            detectorJs = "",
            callbacks = RetainedWebViewCallbacks(
                RetainedWebViewCallbackState(
                    onNavigationInvalidated = {},
                    onPageStarted = { 1L },
                    onPageFinished = onPageFinished,
                    onProgressChanged = { _, _ -> },
                    onNavigationStateChanged = { _, _ -> },
                    onEnterFullscreen = { _, _ -> },
                    onExitFullscreen = {},
                ),
            ),
        )
    }
}
