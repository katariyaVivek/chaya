package com.chaya.app.browser

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.webkit.WebResourceRequest
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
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
import com.chaya.app.SharedLinks
import com.chaya.app.adblock.ScriptletBridge
import com.chaya.app.database.ChayaDatabase
import com.chaya.app.download.DownloadManager
import com.chaya.app.download.DownloadState
import com.chaya.app.download.DownloadTask
import com.chaya.app.history.PagesToOpen
import com.chaya.app.home.Place
import com.chaya.app.torrent.FakeTorrents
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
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
    private var database: ChayaDatabase? = null
    private lateinit var downloads: DownloadManager
    private var activeDownloads: DownloadManager? = null
    private var patchedApp: ChayaApplication? = null
    private var originalDownloadManager: DownloadManager? = null
    private val torrents = FakeTorrents()

    @Before
    fun start() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setBody("the file at ${request.path}")
        }
        server.start()
        allowNotifications(true)
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("chaya_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        // AndroidX gives every view model the first application it was given, which here is the first test's
        val app = ViewModelProvider(rule.activity)[BrowserViewModel::class.java].getApplication<ChayaApplication>()
        attachTestDownloads(context, app)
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

    private fun attachTestDownloads(context: Context, app: ChayaApplication) {
        val db = Room.inMemoryDatabaseBuilder(context, ChayaDatabase::class.java).allowMainThreadQueries().build()
        database = db
        val manager = DownloadManager(context, db.downloadDao(), torrents = torrents)
        downloads = manager
        activeDownloads = manager
        runBlocking { manager.restore() }
        val field = ChayaApplication::class.java.getDeclaredField("downloadManager").apply { isAccessible = true }
        originalDownloadManager = field.get(app) as? DownloadManager
        patchedApp = app
        field.set(app, manager)
    }

    @After
    fun tearDown() = runTearDown()

    private fun runTearDown(beforeRestore: () -> Unit = {}) {
        var firstFailure: Throwable? = null
        fun step(action: () -> Unit) {
            try {
                action()
            } catch (t: Throwable) {
                val existing = firstFailure
                if (existing == null) firstFailure = t else existing.addSuppressed(t)
            }
        }
        step { SharedLinks.pending.value?.let(SharedLinks::consume) }
        step { PagesToOpen.pending.value?.let(PagesToOpen::consume) }
        step {
            val manager = activeDownloads
            activeDownloads = null
            if (manager != null) runBlocking { manager.drainBackgroundWork() }
        }
        step { beforeRestore() }
        step {
            val app = patchedApp
            val original = originalDownloadManager
            patchedApp = null
            originalDownloadManager = null
            if (app != null && original != null) {
                ChayaApplication::class.java.getDeclaredField("downloadManager")
                    .apply { isAccessible = true }
                    .set(app, original)
            }
        }
        step {
            val db = database
            database = null
            db?.close()
        }
        step { server.shutdown() }
        firstFailure?.let { throw it }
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

    /** A non-scroll tap on the WebView, as when the person taps a Download button. */
    private fun tapPage(web: WebView = shownWebView()) {
        rule.runOnUiThread {
            val now = SystemClock.uptimeMillis()
            val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 10f, 10f, 0)
            val up = MotionEvent.obtain(now, now + 40, MotionEvent.ACTION_UP, 10f, 10f, 0)
            try {
                web.onTouchEvent(down)
                web.onTouchEvent(up)
            } finally {
                down.recycle()
                up.recycle()
            }
        }
        rule.waitForIdle()
    }

    /** A vertical scroll gesture on the WebView, moving well past touch slop. */
    private fun scrollPage(web: WebView = shownWebView()) {
        rule.runOnUiThread {
            val now = SystemClock.uptimeMillis()
            val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 100f, 500f, 0)
            val move = MotionEvent.obtain(now, now + 40, MotionEvent.ACTION_MOVE, 100f, 200f, 0)
            val up = MotionEvent.obtain(now, now + 80, MotionEvent.ACTION_UP, 100f, 200f, 0)
            try {
                web.onTouchEvent(down)
                web.onTouchEvent(move)
                web.onTouchEvent(up)
            } finally {
                down.recycle()
                move.recycle()
                up.recycle()
            }
        }
        rule.waitForIdle()
    }

    /** Presses and releases a key on the WebView. */
    private fun pressKey(keyCode: Int, web: WebView = shownWebView()) {
        rule.runOnUiThread {
            web.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
            web.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        }
        rule.waitForIdle()
    }

    @Test
    fun `a site's Download button saves the file, named by the server and asked for from its page`() {
        load("https://site.example/watch")
        tapPage()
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
        tapPage()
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
        tapPage()
        saves(server.url("/1.mp4").toString())
        rule.onNodeWithText("Not now").assertExists()
        tapPage()
        saves(server.url("/2.mp4").toString())
        rule.onNodeWithText("Not now").performClick()
        assertEquals(setOf("1.mp4", "2.mp4"), finished(2).map { it.fileName }.toSet())
    }

    @Test
    fun `a file a page saves by itself is only offered`() {
        load("https://site.example/watch")
        saves(server.url("/surprise.mp4").toString())
        rule.mainClock.advanceTimeBy(500)
        rule.onNodeWithText("site.example wants to save a file").assertExists()
        assertTrue(downloads.downloads.value.isEmpty())
        rule.onNodeWithText("Save").performClick()
        assertEquals("surprise.mp4", finished(1).single().fileName)
    }

    @Test
    fun `scrolling the page never skips the download confirmation`() {
        load("https://site.example/watch")
        scrollPage()
        saves(server.url("/after-scroll.mp4").toString())
        rule.mainClock.advanceTimeBy(500)
        rule.onNodeWithText("site.example wants to save a file").assertExists()
        assertTrue(downloads.downloads.value.isEmpty())
        rule.onNodeWithText("Save").performClick()
        assertEquals("after-scroll.mp4", finished(1).single().fileName)
    }

    @Test
    fun `a download after a redirect from a tapped link saves without confirmation`() {
        load("https://site.example/watch")
        val target = server.url("/redirected/clip.mp4").toString()
        tapPage()
        rule.runOnUiThread {
            val web = shownWebView()
            val redirectRequest = object : WebResourceRequest {
                override fun getUrl(): Uri = Uri.parse(target)
                override fun isForMainFrame() = true
                override fun isRedirect() = true
                override fun hasGesture() = false
                override fun getMethod() = "GET"
                override fun getRequestHeaders() = emptyMap<String, String>()
            }
            web.webViewClient.shouldOverrideUrlLoading(web, redirectRequest)
        }
        rule.waitForIdle()
        saves(target)
        assertEquals("clip.mp4", finished(1).single().fileName)
    }

    @Test
    fun `keyboard activation saves without confirmation, while scrolling keys still prompt`() {
        load("https://site.example/watch")
        pressKey(KeyEvent.KEYCODE_DPAD_DOWN)
        saves(server.url("/key-scroll.mp4").toString())
        rule.mainClock.advanceTimeBy(500)
        rule.onNodeWithText("site.example wants to save a file").assertExists()
        assertTrue(downloads.downloads.value.isEmpty())

        pressKey(KeyEvent.KEYCODE_ENTER)
        saves(server.url("/key-enter.mp4").toString())
        assertEquals("key-enter.mp4", finished(1).single().fileName)
    }

    @Test
    fun `TalkBack activation saves without confirmation`() {
        val am = RuntimeEnvironment.getApplication().getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
        shadowOf(am).setEnabled(true)
        shadowOf(am).setTouchExplorationEnabled(true)
        try {
            load("https://site.example/watch")
            val url = server.url("/talkback.mp4").toString()
            rule.runOnUiThread {
                val web = shownWebView()
                (shadowOf(web).getJavascriptInterface("ChayaScriptlets") as? ScriptletBridge)
                    ?.tap(url, "https://site.example/watch", top = true)
            }
            rule.waitForIdle()
            saves(url)
            assertEquals("talkback.mp4", finished(1).single().fileName)
        } finally {
            shadowOf(am).setTouchExplorationEnabled(false)
            shadowOf(am).setEnabled(false)
        }
    }

    @Test
    fun `accessibility ACTION_CLICK saves without confirmation`() {
        load("https://site.example/watch")
        rule.runOnUiThread { shownWebView().performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null) }
        rule.waitForIdle()
        saves(server.url("/a11y-click.mp4").toString())
        assertEquals("a11y-click.mp4", finished(1).single().fileName)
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
        tapPage()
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

    @Test
    fun `a page-made blob file saves with its offered name, and cross-origin iframe offers cannot spoof a download`() {
        val blobUrl = "blob:https://site.example/video-1"
        val content = "blob video bytes".toByteArray()
        val files = PageFiles().apply {
            beginNavigation("https://site.example/make")
            heardFrom(
                """{"t":"offer","id":7,"url":"$blobUrl","name":"Clip.mp4","size":${content.size}}""",
                sourceOrigin = "https://site.example",
                isMainFrame = true,
            ) { askText ->
                val ask = org.json.JSONObject(askText)
                if (ask.has("at")) {
                    val piece = java.util.Base64.getEncoder().encodeToString(content)
                    heardFrom(
                        """{"t":"piece","ask":"${ask.getString("ask")}","data":"$piece"}""",
                        sourceOrigin = "https://site.example",
                        isMainFrame = true,
                    ) {}
                }
            }
            heardFrom(
                """{"t":"offer","id":8,"url":"${server.url("/get/report.pdf")}","name":"Spoof.apk","size":-1}""",
                sourceOrigin = "https://evil.example",
                isMainFrame = false,
            ) {}
        }
        val browser = ViewModelProvider(rule.activity)[BrowserViewModel::class.java]
        val messages = mutableListOf<String>()
        rule.runOnUiThread {
            browser.savePageFile(
                PageDownload(blobUrl, "https://site.example/make", null, "video/mp4", null, asked = true, inEmptyTab = false, files),
                messages::add,
            )
        }
        val saved = finished(1).single()
        assertEquals("Clip.mp4", saved.fileName)
        assertEquals("blob video bytes", File(saved.filePath!!).readText())

        val fallback = runBlocking {
            browser.fileOf(
                PageDownload(server.url("/get/report.pdf").toString(), "https://site.example/make", null, "application/pdf", null, asked = true, inEmptyTab = false, files),
            )
        }
        assertEquals("report.pdf", fallback.fileName)
    }

    /** A link to [url] on the page shown, tapped, or followed by the page alone. */
    private fun follows(url: String, tapped: Boolean): Boolean {
        val request = object : WebResourceRequest {
            override fun getUrl(): Uri = Uri.parse(url)
            override fun isForMainFrame() = true
            override fun isRedirect() = false
            override fun hasGesture() = tapped
            override fun getMethod() = "GET"
            override fun getRequestHeaders() = emptyMap<String, String>()
        }
        return rule.runOnUiThread<Boolean> {
            shownWebView().let { web ->
                if (tapped) {
                    val now = SystemClock.uptimeMillis()
                    val touch = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 1f, 1f, 0)
                    try {
                        web.onTouchEvent(touch)
                    } finally {
                        touch.recycle()
                    }
                    (shadowOf(web).getJavascriptInterface("ChayaScriptlets") as? ScriptletBridge)
                        ?.tap(url, web.url.orEmpty(), top = true)
                }
                web.webViewClient.shouldOverrideUrlLoading(web, request)
            }
        }.also { rule.waitForIdle() }
    }

    private fun torrentsStarted(count: Int) = rule.waitUntil(10_000) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
        torrents.runs.size == count
    }

    @Test
    fun `a page's torrent link is explained once, and then downloaded`() {
        load("https://site.example/films")
        assertTrue(follows(TORRENT, tapped = true))
        rule.onNodeWithText("Before your first torrent").assertExists()
        rule.onNodeWithText("Cancel").performClick()
        runBlocking { downloads.drainBackgroundWork() }
        assertTrue("not before the person agreed", torrents.runs.isEmpty())

        follows(TORRENT, tapped = true)
        rule.onNodeWithText("Save").performClick()
        torrentsStarted(1)
        assertEquals(TORRENT, torrents.runs.single().magnet)

        follows(TORRENT.replace("ab", "cd"), tapped = true)
        rule.onNodeWithText("Before your first torrent").assertDoesNotExist()
        torrentsStarted(2)
        rule.onNodeWithContentDescription("Tabs (1)").assertExists()
        assertEquals("https://site.example/films", rule.runOnIdle { shownWebView().url })
    }

    @Test
    fun `a page cannot start a torrent by itself`() {
        load("https://site.example/films")
        assertTrue(follows(TORRENT, tapped = false))
        rule.onNodeWithText("Before your first torrent").assertDoesNotExist()
    }

    @Test
    fun `a torrent link typed or shared to Chaya is downloaded, not searched for`() {
        rule.runOnIdle { PagesToOpen.open(TORRENT) }
        rule.waitForIdle()
        rule.onNodeWithText("Save").performClick()
        torrentsStarted(1)
        rule.runOnIdle { SharedLinks.offer("See this: ${TORRENT.replace("ab", "cd")}") }
        rule.waitForIdle()
        torrentsStarted(2)
        rule.onNodeWithText("History").assertExists()
    }

    @Test
    fun `a torrent waits for the notification question, whatever its answer`() {
        allowNotifications(false)
        rule.runOnIdle { PagesToOpen.open(TORRENT) }
        rule.waitForIdle()
        rule.onNodeWithText("Save").performClick()
        rule.waitForIdle()
        val asked = shadowOf(rule.activity).lastRequestedPermission
        assertEquals(listOf(Manifest.permission.POST_NOTIFICATIONS), asked.requestedPermissions.toList())
        rule.runOnUiThread {
            val answer = Intent()
                .putExtra(RequestMultiplePermissions.EXTRA_PERMISSIONS, asked.requestedPermissions)
                .putExtra(RequestMultiplePermissions.EXTRA_PERMISSION_GRANT_RESULTS, intArrayOf(PackageManager.PERMISSION_DENIED))
            rule.activity.activityResultRegistry.dispatchResult(asked.requestCode, Activity.RESULT_OK, answer)
        }
        torrentsStarted(1)
    }

    @Test
    fun `tearDown restores downloadManager and clears SharedLinks and PagesToOpen`() {
        val app = ViewModelProvider(rule.activity)[BrowserViewModel::class.java].getApplication<ChayaApplication>()
        val original = requireNotNull(originalDownloadManager)
        val db = requireNotNull(database)
        assertSame(downloads, app.downloadManager)
        assertNotSame(original, app.downloadManager)

        SharedLinks.offer("https://site.example/shared-unconsumed")
        PagesToOpen.open("https://site.example/page-unconsumed")
        assertEquals("https://site.example/shared-unconsumed", SharedLinks.pending.value)
        assertEquals("https://site.example/page-unconsumed", PagesToOpen.pending.value?.text)

        tearDown()

        assertSame(original, app.downloadManager)
        assertNull(SharedLinks.pending.value)
        assertNull(PagesToOpen.pending.value)
        assertFalse(db.isOpen)
    }

    @Test
    fun `tearDown handles setup failing before or after downloadManager is patched`() {
        val context = RuntimeEnvironment.getApplication()
        val app = ViewModelProvider(rule.activity)[BrowserViewModel::class.java].getApplication<ChayaApplication>()
        val original = requireNotNull(originalDownloadManager)
        // Restore first so app.downloadManager holds the original manager
        tearDown()
        assertSame(original, app.downloadManager)

        // Setup fails before database, downloads, or downloadManager are initialized
        val beforePatch = BrowserPageDownloadTest()
        SharedLinks.offer("https://site.example/before-patch")
        PagesToOpen.open("https://site.example/page-before-patch")
        beforePatch.tearDown()
        assertSame(original, app.downloadManager)
        assertNull(SharedLinks.pending.value)
        assertNull(PagesToOpen.pending.value)

        // Setup fails after downloadManager is patched, before Compose/UI setup finishes
        val afterPatch = BrowserPageDownloadTest()
        var partialDb: ChayaDatabase? = null
        try {
            afterPatch.attachTestDownloads(context, app)
            partialDb = afterPatch.database
            assertNotSame(original, app.downloadManager)
            SharedLinks.offer("https://site.example/after-patch")
            error("simulated mid-setup failure")
        } catch (_: IllegalStateException) {
            afterPatch.tearDown()
        }
        assertSame(original, app.downloadManager)
        assertNull(SharedLinks.pending.value)
        assertFalse(requireNotNull(partialDb).isOpen)
    }

    @Test
    fun `tearDown still restores downloadManager and closes database when an earlier cleanup step fails`() {
        val app = ViewModelProvider(rule.activity)[BrowserViewModel::class.java].getApplication<ChayaApplication>()
        val original = requireNotNull(originalDownloadManager)
        val db = requireNotNull(database)
        SharedLinks.offer("https://site.example/cleanup-failure")

        val failure = runCatching {
            runTearDown(beforeRestore = { throw IllegalStateException("simulated cleanup failure") })
        }.exceptionOrNull()

        assertTrue(failure is IllegalStateException)
        assertEquals("simulated cleanup failure", failure?.message)
        assertSame(original, app.downloadManager)
        assertNull(SharedLinks.pending.value)
        assertFalse(db.isOpen)
    }

    private companion object {
        val TORRENT = "magnet:?xt=urn:btih:${"ab".repeat(20)}&dn=A+Film"
    }
}
