package com.chaya.app.browser

import android.webkit.WebView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.webkit.WebViewFeature
import com.chaya.app.ChayaApplication
import com.chaya.app.detection.MediaBridge
import com.chaya.app.detection.MediaInterceptor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Each way a site's own Download button works, pressed in the phone's real WebView: it tells Chaya that a file is being
 * saved, and the page's script gives the file's name and, for a file the page made, all of its bytes.
 */
@RunWith(AndroidJUnit4::class)
class PageDownloadOnDeviceTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val server = MockWebServer()
    private val downloads = LinkedBlockingQueue<PageDownload>()
    private lateinit var web: WebView

    @Before
    fun setUp() {
        assumeTrue(WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT))
        assumeTrue(WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER))
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/page" -> MockResponse().setHeader("Content-Type", "text/html").setBody(PAGE)
                "/attachment" -> MockResponse().setHeader("Content-Type", "video/mp4")
                    .setHeader("Content-Disposition", "attachment; filename=\"Server.mp4\"").setBody("the file")
                "/f/991" -> MockResponse().setHeader("Content-Type", "video/mp4").setBody("the file")
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()
        val context = instrumentation.targetContext
        val app = context.applicationContext as ChayaApplication
        val script = context.assets.open(PAGE_FILES_ASSET).bufferedReader().readText()
        val loaded = CountDownLatch(1)
        instrumentation.runOnMainSync {
            val interceptor = MediaInterceptor { _, _ -> }
            web = createChayaWebView(
                ctx = context,
                bridge = MediaBridge(onMediaDetected = { _, _ -> }, wasRequested = interceptor::wasRequested),
                interceptor = interceptor,
                adBlock = app.adBlocker.newSession(),
                detectorJs = "",
                pageFilesJs = script,
                callbacks = RetainedWebViewCallbacks(
                    RetainedWebViewCallbackState(
                        onNavigationInvalidated = {},
                        onPageStarted = { 1L },
                        onPageFinished = { _, _, _ -> loaded.countDown() },
                        onProgressChanged = { _, _ -> },
                        onNavigationStateChanged = { _, _ -> },
                        onEnterFullscreen = { _, _ -> },
                        onExitFullscreen = {},
                        onDownload = { downloads += it },
                    ),
                ),
            )
            web.loadUrl("http://127.0.0.1:${server.port}/page")
        }
        assertTrue("the page never finished loading", loaded.await(30, TimeUnit.SECONDS))
    }

    @After
    fun tearDown() {
        if (::web.isInitialized) instrumentation.runOnMainSync { web.destroy() }
        server.shutdown()
    }

    private fun press(id: String): PageDownload {
        instrumentation.runOnMainSync { web.evaluateJavascript("document.getElementById('$id').click()", null) }
        val download = downloads.poll(20, TimeUnit.SECONDS)
        assertNotNull("WebView never said that $id saves a file", download)
        assertEquals("http://127.0.0.1:${server.port}/page", download!!.pageUrl)
        return download
    }

    private fun offered(download: PageDownload) = runBlocking(Dispatchers.Main) { download.files.offeredAt(download.url, 10_000) }

    private fun bytesOf(download: PageDownload): ByteArray {
        val offer = checkNotNull(offered(download)) { "the page never offered ${download.url}" }
        val out = ByteArrayOutputStream()
        runBlocking { withContext(Dispatchers.Main) { download.files.copy(offer, out) } }
        return out.toByteArray()
    }

    @Test
    fun aFileFromTheServerIsNamedByTheServerOrTheLink() {
        val attachment = press("attachment")
        assertTrue(attachment.url.endsWith("/attachment"))
        assertTrue("${attachment.disposition}", attachment.disposition.orEmpty().contains("Server.mp4"))

        val named = press("named")
        assertTrue(named.url.endsWith("/f/991"))
        assertEquals("Named.mp4", offered(named)?.name)
    }

    @Test
    fun aFileThePageMadeArrivesWholeThoughThePageLetsItsAddressGo() {
        val made = press("made")
        assertTrue(made.url, made.isMadeByPage)
        assertEquals("Made.mp4", offered(made)?.name)
        val bytes = bytesOf(made)
        assertEquals(MADE_BYTES, bytes.size)
        assertTrue(bytes.indices.all { bytes[it] == (it % 251).toByte() })
    }

    @Test
    fun aFileMadeInAFrameArrivesToo() {
        assertEquals("from the frame", String(bytesOf(press("frame"))))
    }

    private companion object {
        const val MADE_BYTES = 2_500_000

        const val PAGE = """<!doctype html><html><head><title>Files</title></head><body>
<a id="attachment" href="/attachment">Download</a>
<a id="named" href="/f/991" download="Named.mp4">Download</a>
<button id="made">Make a file</button>
<button id="frame">Make a file in a frame</button>
<iframe id="inner" srcdoc="<button id='b'>b</button>"></iframe>
<script>
function save(w, parts, name) {
  var address = w.URL.createObjectURL(new w.Blob(parts, { type: 'video/mp4' }));
  var link = w.document.createElement('a');
  link.href = address; link.download = name; link.click();
  w.URL.revokeObjectURL(address);
}
document.getElementById('made').onclick = function () {
  var bytes = new Uint8Array($MADE_BYTES);
  for (var i = 0; i < bytes.length; i++) bytes[i] = i % 251;
  save(window, [bytes], 'Made.mp4');
};
document.getElementById('frame').onclick = function () {
  save(document.getElementById('inner').contentWindow, ['from the frame'], 'Frame.mp4');
};
</script></body></html>"""
    }
}
