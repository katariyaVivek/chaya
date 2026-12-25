package com.chaya.app.adblock

import android.content.SharedPreferences
import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import com.chaya.app.adblock.engine.FilterEngine
import com.chaya.app.adblock.engine.RequestType
import com.chaya.app.download.LocalHttpsTestHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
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
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Deterministic lifecycle tests for [AdBlocker.start] and [AdBlocker.watchServiceWorkers]. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AdBlockerLifecycleTest {

    private val server = MockWebServer()
    private val scopes = mutableListOf<CoroutineScope>()
    private lateinit var dir: File
    private lateinit var prefs: SharedPreferences
    private lateinit var settings: AdBlockSettings
    private var now = 1_000_000_000_000L

    @Before
    fun setUp() {
        // HTTPS, as the real lists are: an updater that refuses a plain address must still pass here.
        server.useHttps(LocalHttpsTestHelper.serverSocketFactory, false)
        server.start()
        val context = RuntimeEnvironment.getApplication()
        dir = File(context.cacheDir, "adblock-lifecycle").apply { deleteRecursively() }
        prefs = context.getSharedPreferences("adblock-lifecycle-test", 0).apply { edit().clear().commit() }
        settings = AdBlockSettings(prefs)
    }

    @After
    fun tearDown() {
        scopes.forEach { it.cancel() }
        scopes.clear()
        server.shutdown()
        dir.deleteRecursively()
    }

    private fun controlledScope(uncaught: MutableList<Throwable> = CopyOnWriteArrayList()): Pair<Job, CoroutineScope> {
        val job = SupervisorJob()
        val handler = CoroutineExceptionHandler { _, throwable -> uncaught += throwable }
        val scope = CoroutineScope(job + Dispatchers.Default + handler)
        scopes += scope
        return job to scope
    }

    private suspend fun awaitChildren(job: Job) {
        job.children.forEach { it.join() }
    }

    private fun listText(vararg rules: String) = buildString {
        append("[Adblock Plus 2.0]\n! Title: Test\n")
        rules.forEach { append(it).append('\n') }
        repeat(FilterLists.MIN_RULES) { append("||filler-$it.example^\n") }
    }

    private fun filterLists(
        openBundled: (String) -> InputStream = { listText("||bundled-ads.example^").byteInputStream() },
        clock: () -> Long = { now },
        sources: List<FilterLists.Source> = listOf(
            FilterLists.Source("Ads", "ads.txt", server.url("/ads.txt").toString()),
        ),
    ) = FilterLists(
        dir = dir,
        openBundled = openBundled,
        prefs = prefs,
        client = LocalHttpsTestHelper.clientBuilder().build(),
        clock = clock,
        sources = sources,
    )

    private fun blocks(engine: FilterEngine, url: String): Boolean =
        engine.shouldBlock(url, RequestType.SCRIPT, engine.page("https://news.example/"))

    @Test
    fun `start loads the initial bundled engine when no update is due`() = runBlocking {
        prefs.edit()
            .putLong(FilterLists.KEY_UPDATED, now)
            .putInt(FilterLists.KEY_FORMAT, FilterLists.FORMAT)
            .commit()

        val uncaught = CopyOnWriteArrayList<Throwable>()
        val (job, scope) = controlledScope(uncaught)
        val blocker = AdBlocker(settings, filterLists(), scope = scope)

        assertNull(blocker.engine.value)
        blocker.start()
        awaitChildren(job)

        val engine = blocker.engine.value
        assertNotNull("initial engine should load from bundled lists", engine)
        assertTrue(blocks(engine!!, "https://bundled-ads.example/a.js"))
        assertFalse(blocks(engine, "https://cdn.example/app.js"))
        assertEquals("no network request when update is not due", 0, server.requestCount)
        assertTrue("expected no uncaught exceptions, got $uncaught", uncaught.isEmpty())
    }

    @Test
    fun `start hot-swaps the engine after updateIfDue fetches fresh lists`() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.path == "/ads.txt") {
                    MockResponse().setBody(listText("||fresh-ads.example^"))
                } else {
                    MockResponse().setResponseCode(404)
                }
        }

        val uncaught = CopyOnWriteArrayList<Throwable>()
        val (job, scope) = controlledScope(uncaught)
        val blocker = AdBlocker(settings, filterLists(), scope = scope)
        val session = blocker.newSession()
        session.beginPage("https://news.example/")

        blocker.start()
        awaitChildren(job)

        val engine = blocker.engine.value
        assertNotNull(engine)
        assertTrue("fresh rule should be active after hot-swap", blocks(engine!!, "https://fresh-ads.example/a.js"))
        assertFalse("bundled rule should be replaced after hot-swap", blocks(engine, "https://bundled-ads.example/a.js"))
        assertTrue("existing session picks up hot-swapped engine", session.shouldBlock("https://fresh-ads.example/a.js", RequestType.SCRIPT))
        assertEquals(1, server.requestCount)
        assertTrue("expected no uncaught exceptions, got $uncaught", uncaught.isEmpty())
    }

    @Test
    fun `start is idempotent across repeated calls`() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setBody(listText("||fresh-ads.example^"))
        }

        val bundledReads = AtomicInteger(0)
        val (job, scope) = controlledScope()
        val lists = filterLists(
            openBundled = {
                bundledReads.incrementAndGet()
                listText("||bundled-ads.example^").byteInputStream()
            },
        )
        val blocker = AdBlocker(settings, lists, scope = scope)

        blocker.start()
        blocker.start()
        awaitChildren(job)
        blocker.start()
        awaitChildren(job)

        assertEquals("initial bundled list should only be read once", 1, bundledReads.get())
        assertEquals("refresh should only be requested once", 1, server.requestCount)
    }

    @Test
    fun `start handles initial buildEngine failure and still recovers if update succeeds`() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setBody(listText("||recovered-ads.example^"))
        }

        val uncaught = CopyOnWriteArrayList<Throwable>()
        val (job, scope) = controlledScope(uncaught)
        val lists = filterLists(openBundled = { throw IOException("corrupt bundled asset") })
        val blocker = AdBlocker(settings, lists, scope = scope)

        blocker.start()
        awaitChildren(job)

        val engine = blocker.engine.value
        assertNotNull("rebuilt engine should load after update succeeds", engine)
        assertTrue(blocks(engine!!, "https://recovered-ads.example/a.js"))
        assertTrue("expected no uncaught exceptions, got $uncaught", uncaught.isEmpty())
    }

    @Test
    fun `start leaves engine null without throwing when both initial buildEngine and update fail`() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = MockResponse().setResponseCode(503)
        }

        val uncaught = CopyOnWriteArrayList<Throwable>()
        val (job, scope) = controlledScope(uncaught)
        val lists = filterLists(openBundled = { throw IOException("corrupt bundled asset") })
        val blocker = AdBlocker(settings, lists, scope = scope)

        blocker.start()
        awaitChildren(job)

        assertNull(blocker.engine.value)
        assertTrue("expected no uncaught exceptions, got $uncaught", uncaught.isEmpty())
    }

    @Test
    fun `start keeps initial engine active and swallows unexpected exceptions from updateIfDue`() = runBlocking {
        val uncaught = CopyOnWriteArrayList<Throwable>()
        val (job, scope) = controlledScope(uncaught)
        val lists = filterLists(clock = { throw IllegalStateException("unexpected refresh failure") })
        val blocker = AdBlocker(settings, lists, scope = scope)

        blocker.start()
        awaitChildren(job)

        val engine = blocker.engine.value
        assertNotNull("initial engine should remain active", engine)
        assertTrue(blocks(engine!!, "https://bundled-ads.example/a.js"))
        assertTrue("updateIfDue exception must not escape on scope, got $uncaught", uncaught.isEmpty())
    }

    @Test
    fun `start rethrows CancellationException from updateIfDue instead of swallowing it`() = runBlocking {
        val enteredClock = CountDownLatch(1)
        val releaseClock = CountDownLatch(1)
        val uncaught = CopyOnWriteArrayList<Throwable>()
        val (job, scope) = controlledScope(uncaught)
        val lists = filterLists(
            clock = {
                enteredClock.countDown()
                releaseClock.await(5, TimeUnit.SECONDS)
                throw CancellationException("refresh cancelled")
            },
        )
        val blocker = AdBlocker(settings, lists, scope = scope)

        blocker.start()
        assertTrue("updateIfDue should reach clock", enteredClock.await(5, TimeUnit.SECONDS))
        val child = job.children.single()
        releaseClock.countDown()
        child.join()

        assertTrue("child coroutine should finish cancelled when CancellationException is thrown", child.isCancelled)
        assertNotNull("initial engine loaded before cancellation stays active", blocker.engine.value)
        assertTrue("CancellationException is not treated as an uncaught failure", uncaught.isEmpty())
    }

    @Test
    fun `start cancels in-flight update when scope is cancelled`() = runBlocking {
        val requestArrived = CountDownLatch(1)
        val releaseResponse = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requestArrived.countDown()
                releaseResponse.await(5, TimeUnit.SECONDS)
                return MockResponse().setBody(listText("||fresh-ads.example^"))
            }
        }

        val (job, scope) = controlledScope()
        val blocker = AdBlocker(settings, filterLists(), scope = scope)

        try {
            blocker.start()
            assertTrue("updateIfDue should start fetching", requestArrived.await(5, TimeUnit.SECONDS))
            val child = job.children.single()
            scope.cancel()
            child.join()

            assertTrue(child.isCancelled)
            val engine = blocker.engine.value
            assertNotNull(engine)
            assertTrue(blocks(engine!!, "https://bundled-ads.example/a.js"))
            assertFalse("hot-swap must not occur after cancellation", blocks(engine, "https://fresh-ads.example/a.js"))
        } finally {
            releaseResponse.countDown()
        }
    }

    @Test
    fun `watchServiceWorkers registers once and delegates requests to interceptForWorker`() {
        var registrations = 0
        var registeredHandler: ((WebResourceRequest) -> WebResourceResponse?)? = null
        val blocker = AdBlocker(
            settings = settings,
            lists = filterLists(),
            registerServiceWorker = { handler ->
                registrations++
                registeredHandler = handler
            },
        )
        blocker.useEngine(
            FilterEngine.Builder(PublicSuffixSites).apply { add("||ads.example^") }.build(),
        )

        blocker.watchServiceWorkers()
        blocker.watchServiceWorkers()

        assertEquals("service worker client should only be registered once", 1, registrations)
        val handler = requireNotNull(registeredHandler)

        val blocked = handler(
            request("https://ads.example/push.js", referer = "https://news.example/sw.js"),
        )
        assertNotNull("blocked worker request should return an empty response", blocked)
        assertEquals(204, blocked!!.statusCode)

        val allowed = handler(
            request("https://cdn.example/app.js", referer = "https://news.example/sw.js"),
        )
        assertNull("allowed worker request should pass through", allowed)
    }

    @Test
    fun `watchServiceWorkers swallows registration exceptions and does not retry`() {
        var attempts = 0
        val blocker = AdBlocker(
            settings = settings,
            lists = filterLists(),
            registerServiceWorker = {
                attempts++
                throw IllegalStateException("WebView package updating")
            },
        )

        blocker.watchServiceWorkers()
        blocker.watchServiceWorkers()

        assertEquals("failed WebView startup is attempted once per process", 1, attempts)
    }

    @Test
    fun `watchServiceWorkers swallows exceptions thrown during worker request interception`() {
        var registeredHandler: ((WebResourceRequest) -> WebResourceResponse?)? = null
        val blocker = AdBlocker(
            settings = settings,
            lists = filterLists(),
            registerServiceWorker = { handler -> registeredHandler = handler },
        )
        blocker.useEngine(
            FilterEngine.Builder(PublicSuffixSites).apply { add("||ads.example^") }.build(),
        )

        blocker.watchServiceWorkers()
        assertNotNull(registeredHandler)

        val throwingRequest = object : WebResourceRequest {
            override fun getUrl(): Uri = throw RuntimeException("malformed request")
            override fun isForMainFrame() = false
            override fun isRedirect() = false
            override fun hasGesture() = false
            override fun getMethod() = "GET"
            override fun getRequestHeaders(): Map<String, String> = emptyMap()
        }

        assertNull("interception exception should be swallowed and return null", registeredHandler!!.invoke(throwingRequest))
    }

    private fun request(url: String, referer: String? = null) =
        object : WebResourceRequest {
            override fun getUrl(): Uri = Uri.parse(url)
            override fun isForMainFrame() = false
            override fun isRedirect() = false
            override fun hasGesture() = false
            override fun getMethod() = "GET"
            override fun getRequestHeaders(): Map<String, String> = buildMap {
                put("Accept", "*/*")
                put("Sec-Fetch-Dest", "script")
                if (referer != null) put("Referer", referer)
            }
        }
}
