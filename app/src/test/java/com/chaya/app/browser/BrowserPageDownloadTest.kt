package com.chaya.app.browser

import android.Manifest
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModelProvider
import androidx.navigation.NavHostController
import androidx.navigation.compose.rememberNavController
import androidx.room.Room
import com.chaya.app.ChayaApplication
import com.chaya.app.database.ChayaDatabase
import com.chaya.app.download.DownloadManager
import com.chaya.app.download.DownloadState
import com.chaya.app.download.DownloadTask
import com.chaya.app.history.PagesToOpen
import com.chaya.app.home.Place
import com.chaya.app.ui.navigation.ChayaNavHost
import com.chaya.app.ui.navigation.goTo
import com.chaya.app.ui.theme.ChayaTheme
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.time.Duration

/** A site's own Download button, from WebView's word that a file is being saved to the file in the Library. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BrowserPageDownloadTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val server = MockWebServer()
    private lateinit var nav: NavHostController
    private lateinit var database: ChayaDatabase
    private lateinit var downloads: DownloadManager

    @Before
    fun start() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setBody("the file at ${request.path}")
        }
        server.start()
        allowNotifications(true)
        val context = RuntimeEnvironment.getApplication()
        database = Room.inMemoryDatabaseBuilder(context, ChayaDatabase::class.java).allowMainThreadQueries().build()
        downloads = DownloadManager(context, database.downloadDao())
        runBlocking { downloads.restore() }
        // AndroidX gives every view model the first application it was given, which here is the first test's
        val app = ViewModelProvider(rule.activity)[BrowserViewModel::class.java].getApplication<ChayaApplication>()
        ChayaApplication::class.java.getDeclaredField("downloadManager").apply { isAccessible = true }.set(app, downloads)
        rule.setContent {
            nav = rememberNavController()
            ChayaTheme { ChayaNavHost(nav) }
        }
        rule.runOnIdle { nav.goTo(Place.BROWSE) }
        rule.onNode(hasContentDescription("Tabs (", substring = true)).performClick()
        rule.onNodeWithContentDescription("More tab actions").performClick()
        rule.onNodeWithText("Close all tabs").performClick()
        rule.onNodeWithText("Close all").performClick()
        rule.waitForIdle()
    }

    @After
    fun tearDown() {
        PagesToOpen.pending.value?.let(PagesToOpen::consume)
        runBlocking { downloads.drainBackgroundWork() }
        database.close()
        server.shutdown()
    }

    private fun allowNotifications(allow: Boolean) = shadowOf(RuntimeEnvironment.getApplication()).run {
        if (allow) grantPermissions(Manifest.permission.POST_NOTIFICATIONS) else denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun webViews(view: View): List<WebView> = when (view) {
        is WebView -> listOf(view)
        is ViewGroup -> (0 until view.childCount).flatMap { webViews(view.getChildAt(it)) }
        else -> emptyList()
    }

    private fun shownWebView(): WebView = webViews(rule.activity.window.decorView).single()

    /** A page in the tab shown, which its WebView really shows. */
    private fun load(url: String) {
        rule.runOnIdle { PagesToOpen.open(url) }
        rule.waitForIdle()
        rule.runOnIdle {
            val web = shownWebView()
            web.webViewClient.onPageStarted(web, url, null)
            web.webViewClient.doUpdateVisitedHistory(web, url, false)
        }
        rule.waitForIdle()
    }

    /** WebView says that the page shown is saving the file at [url]. */
    private fun saves(url: String, disposition: String? = null, mimeType: String? = "video/mp4", web: WebView = shownWebView()) {
        rule.runOnUiThread { shadowOf(web).downloadListener.onDownloadStart(url, "agent", disposition, mimeType, 0) }
        rule.waitForIdle()
        // The page's word on the file is waited for a moment
        rule.mainClock.advanceTimeBy(500)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
        rule.waitForIdle()
    }

    private fun finished(count: Int): List<DownloadTask> {
        fun done() = downloads.downloads.value.filter { it.state == DownloadState.COMPLETED }
        rule.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
            done().size == count
        }
        return done()
    }

    @Test
    fun `a site's Download button saves the file, named by the server and asked for from its page`() {
        load("https://site.example/watch")
        saves(server.url("/get?id=7").toString(), "attachment; filename=\"Holiday.mp4\"")
        val task = finished(1).single()
        assertEquals("Holiday.mp4", task.fileName)
        assertEquals("https://site.example/watch", task.pageUrl)
        assertEquals("the file at /get?id=7", File(task.filePath!!).readText())
        assertEquals("https://site.example/watch", server.takeRequest().getHeader("Referer"))
    }

    @Test
    fun `every file is saved when a page saves several at once`() {
        load("https://site.example/album")
        rule.runOnUiThread {
            val web = shadowOf(shownWebView()).downloadListener
            for (i in 1..3) web.onDownloadStart(server.url("/$i.mp4").toString(), "agent", null, "video/mp4", 0)
        }
        assertEquals(setOf("1.mp4", "2.mp4", "3.mp4"), finished(3).map { it.fileName }.toSet())
    }

    @Test
    fun `none is lost while the notification question is open`() {
        allowNotifications(false)
        load("https://site.example/album")
        saves(server.url("/1.mp4").toString())
        rule.onNodeWithText("Not now").assertExists()
        saves(server.url("/2.mp4").toString())
        rule.onNodeWithText("Not now").performClick()
        assertEquals(setOf("1.mp4", "2.mp4"), finished(2).map { it.fileName }.toSet())
    }

    @Test
    fun `a file a page saves by itself is only offered`() {
        load("https://site.example/watch")
        android.os.SystemClock.sleep(60_000) // Robolectric's clock: long after the person last did anything
        saves(server.url("/surprise.mp4").toString())
        rule.mainClock.advanceTimeBy(500)
        rule.onNodeWithText("site.example wants to save a file").assertExists()
        assertTrue(downloads.downloads.value.isEmpty())
        rule.onNodeWithText("Save").performClick()
        assertEquals("surprise.mp4", finished(1).single().fileName)
    }

    @Test
    fun `a tab opened only for the file closes, back to the page it came from`() {
        load("https://site.example/watch")
        rule.runOnIdle { PagesToOpen.openInNewTab(server.url("/clip.mp4").toString()) }
        rule.waitForIdle()
        rule.onNodeWithContentDescription("Tabs (2)").assertExists()
        saves(server.url("/clip.mp4").toString())
        assertEquals("clip.mp4", finished(1).single().fileName)
        assertEquals("asked for from the page with the link", "https://site.example/watch", server.takeRequest().getHeader("Referer"))
        rule.onNodeWithContentDescription("Tabs (1)").assertExists()
        assertEquals("https://site.example/watch", rule.runOnIdle { shownWebView().url })
    }

    @Test
    fun `an address typed that is a file leaves the start page, not an empty tab`() {
        rule.runOnIdle { PagesToOpen.open(server.url("/clip.mp4").toString()) }
        rule.waitForIdle()
        saves(server.url("/clip.mp4").toString())
        finished(1)
        assertEquals(null, server.takeRequest().getHeader("Referer"))
        rule.onNodeWithText("History").assertExists()
        rule.onNodeWithContentDescription("Tabs (1)").assertExists()
    }

    @Test
    fun `a file the page made itself is saved out of its address`() {
        load("https://site.example/make")
        saves("data:text/plain,made%20here", mimeType = "text/plain")
        val task = finished(1).single()
        assertEquals("Download.txt", task.fileName)
        assertEquals("made here", File(task.filePath!!).readText())
    }

    @Test
    fun `a server that says only that it is a file leaves the name to the page's link`() {
        val url = server.url("/download?id=12").toString()
        val files = PageFiles().apply { heard("""{"t":"offer","id":1,"url":"$url","name":"Invoice.pdf","size":-1}""") {} }
        val browser = ViewModelProvider(rule.activity)[BrowserViewModel::class.java]
        fun named(disposition: String?) = runBlocking {
            browser.fileOf(PageDownload(url, "https://site.example/", disposition, "application/pdf", null, asked = true, inEmptyTab = false, files)).fileName
        }
        assertEquals("Invoice.pdf", named("attachment"))
        assertEquals("Invoice.pdf", named(null))
        assertEquals("Server.pdf", named("attachment; filename=\"Server.pdf\""))
    }
}
