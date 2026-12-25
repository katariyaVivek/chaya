package com.chaya.app.adblock

import android.content.SharedPreferences
import com.chaya.app.adblock.engine.RequestType
import com.chaya.app.download.LocalHttpsTestHelper
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** The lists shipped in the app, and the weekly fetch of fresh ones, against a local server. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FilterListsTest {

    private val server = MockWebServer()
    private lateinit var dir: File
    private lateinit var prefs: SharedPreferences
    private var now = 1_000_000_000_000L
    private val day = 24L * 60 * 60 * 1000

    @Before
    fun setUp() {
        server.start()
        val context = RuntimeEnvironment.getApplication()
        dir = File(context.cacheDir, "adblock-lists").apply { deleteRecursively() }
        prefs = context.getSharedPreferences("lists-test", 0).apply { edit().clear().commit() }
    }

    @After
    fun tearDown() {
        server.shutdown()
        dir.deleteRecursively()
    }

    private fun lists(requireHttps: Boolean = false) = FilterLists(
        dir = dir,
        openBundled = { name -> (if (name == "ads.txt") list("||bundled-ads.example^") else list("||bundled-trackers.example^")).byteInputStream() },
        prefs = prefs,
        clock = { now },
        sources = listOf(
            FilterLists.Source("Ads", "ads.txt", server.url("/ads.txt").toString()),
            FilterLists.Source("Trackers", "trackers.txt", server.url("/trackers.txt").toString()),
        ),
        requireHttps = requireHttps,
    )

    /** A list as the sites serve it: the header, then enough rules to be believed. */
    private fun list(vararg rules: String) = buildString {
        append("[Adblock Plus 2.0]\n! Title: Test\n")
        rules.forEach { append(it).append('\n') }
        repeat(FilterLists.MIN_RULES) { append("||filler-$it.example^\n") }
    }

    private fun blocks(lists: FilterLists, url: String): Boolean {
        val engine = lists.buildEngine(PublicSuffixSites)
        return engine.shouldBlock(url, RequestType.SCRIPT, engine.page("https://news.example/"))
    }

    /** Lists as Chaya has them: two shipped in the app, and one (uBlock Origin's) that is only ever fetched. */
    private fun listsWithFetchedOnly() = FilterLists(
        dir = dir,
        openBundled = { name -> (if (name == "ads.txt") list("||bundled-ads.example^") else list("||bundled-trackers.example^")).byteInputStream() },
        prefs = prefs,
        clock = { now },
        sources = listOf(
            FilterLists.Source("Ads", "ads.txt", server.url("/ads.txt").toString()),
            FilterLists.Source("Trackers", "trackers.txt", server.url("/trackers.txt").toString()),
            FilterLists.Source("uBlock", "ublock.txt", server.url("/ublock.txt").toString(), bundled = false, minRules = 2),
        ),
        requireHttps = false,
    )

    /** Routes MockWebServer responses by request path so concurrent fetches stay deterministic. */
    private fun route(
        concurrencyBarrier: CountDownLatch? = null,
        inFlight: AtomicInteger? = null,
        maxInFlight: AtomicInteger? = null,
        handler: (String) -> MockResponse,
    ) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val active = inFlight?.incrementAndGet()
                if (active != null && maxInFlight != null) {
                    maxInFlight.accumulateAndGet(active, ::maxOf)
                }
                try {
                    if (concurrencyBarrier != null) {
                        concurrencyBarrier.countDown()
                        concurrencyBarrier.await(5, TimeUnit.SECONDS)
                    }
                    return handler(request.path.orEmpty())
                } finally {
                    inFlight?.decrementAndGet()
                }
            }
        }
    }

    private fun serveFiles(
        files: Map<String, MockResponse>,
        concurrencyBarrier: CountDownLatch? = null,
        inFlight: AtomicInteger? = null,
        maxInFlight: AtomicInteger? = null,
    ) {
        route(concurrencyBarrier = concurrencyBarrier, inFlight = inFlight, maxInFlight = maxInFlight) { path ->
            files[path] ?: MockResponse().setResponseCode(404)
        }
    }

    @Test
    fun `a list not shipped in the app is fetched the first time, not a week later, and used once it is`() = runBlocking {
        val lists = listsWithFetchedOnly()
        // Before: the shipped lists work, and the missing one makes a fetch due at once
        assertTrue(blocks(lists, "https://bundled-ads.example/a.js"))
        assertFalse(blocks(lists, "https://popunder.example/p.js"))
        assertTrue(lists.isUpdateDue())

        serveFiles(
            mapOf(
                "/ads.txt" to MockResponse().setBody(list("||bundled-ads.example^")),
                "/trackers.txt" to MockResponse().setBody(list("||bundled-trackers.example^")),
                // uBlock Origin's lists start with their title, not an Adblock Plus header, and can be short
                "/ublock.txt" to MockResponse().setBody("! Title: uBlock filters\n||popunder.example^\n||more.example^\n"),
            ),
        )
        assertTrue(lists.updateIfDue())

        assertTrue(blocks(lists, "https://popunder.example/p.js"))
        assertFalse("nothing is due again for a week", lists.isUpdateDue())
    }

    @Test
    fun `a failed first fetch of a list not shipped is tried again hours later, not on every page`() = runBlocking {
        val lists = listsWithFetchedOnly()
        route { MockResponse().setResponseCode(503) }
        assertFalse(lists.updateIfDue())
        assertFalse(lists.isUpdateDue())
        now += FilterLists.RETRY_AFTER_MILLIS
        assertTrue(lists.isUpdateDue())
    }

    @Test
    fun `a uBlock Origin list is believed by its title, but not a page that only looks like one`() {
        val good = File(dir.apply { mkdirs() }, "good.txt").apply { writeText("! Title: uBlock filters – Quick fixes\n||a.example^\n||b.example^\n||c.example^\n") }
        assertTrue(FilterLists.looksLikeList(good, minRules = 2))
        assertFalse("too short for what it claims", FilterLists.looksLikeList(good, minRules = 10))
        val html = File(dir, "html.txt").apply { writeText("<!DOCTYPE html>\n<p>Not found</p>\n".repeat(600)) }
        assertFalse(FilterLists.looksLikeList(html, minRules = 2))
    }

    @Test
    fun `looksLikeList ignores blank and whitespace-only lines on both LF and CRLF`() {
        dir.mkdirs()
        val lfBlanksOnly = File(dir, "lf-blanks.txt").apply {
            writeText("[Adblock Plus 2.0]\n\n   \n\t\n||a.example^\n\n")
        }
        assertFalse("blank LF lines do not count toward minRules", FilterLists.looksLikeList(lfBlanksOnly, minRules = 2))
        assertTrue("one non-blank LF rule meets minRules = 1", FilterLists.looksLikeList(lfBlanksOnly, minRules = 1))

        val crlfBlanksOnly = File(dir, "crlf-blanks.txt").apply {
            writeText("[Adblock Plus 2.0]\r\n\r\n   \r\n\t\r\n||a.example^\r\n\r\n")
        }
        assertFalse("blank CRLF lines do not count toward minRules", FilterLists.looksLikeList(crlfBlanksOnly, minRules = 2))
        assertTrue("one non-blank CRLF rule meets minRules = 1", FilterLists.looksLikeList(crlfBlanksOnly, minRules = 1))

        val crlfEnough = File(dir, "crlf-enough.txt").apply {
            writeText("! Title: Test\r\n\r\n||a.example^\r\n  \r\n||b.example^\r\n")
        }
        assertTrue("two non-blank CRLF rules meet minRules = 2", FilterLists.looksLikeList(crlfEnough, minRules = 2))
    }

    /** Lists with one of uBlock Origin's own, which includes sub-lists from beside it. */
    private fun listsWithUblock() = FilterLists(
        dir = dir,
        openBundled = { name -> (if (name == "ads.txt") list("||bundled-ads.example^") else list("||bundled-trackers.example^")).byteInputStream() },
        prefs = prefs,
        clock = { now },
        sources = listOf(
            FilterLists.Source("Ads", "ads.txt", server.url("/ads.txt").toString()),
            FilterLists.Source("Trackers", "trackers.txt", server.url("/trackers.txt").toString()),
            FilterLists.Source("uBlock", "ublock.txt", server.url("/filters/filters.txt").toString(), bundled = false, minRules = 2, trusted = true),
        ),
        requireHttps = false,
    )

    @Test
    fun `a uBlock Origin list comes with the sub-lists it includes, fetched from beside it`() = runBlocking {
        val lists = listsWithUblock()
        serveFiles(
            mapOf(
                "/ads.txt" to MockResponse().setBody(list("||bundled-ads.example^")),
                "/trackers.txt" to MockResponse().setBody(list("||bundled-trackers.example^")),
                "/filters/filters.txt" to MockResponse().setBody(
                    "! Title: uBlock filters\n||main.example^\n!#include filters-2024.txt\n!#include ../elsewhere.txt\n||after.example^\n",
                ),
                "/filters/filters-2024.txt" to MockResponse().setBody(
                    "! Title: 2024\n||from-sublist.example^\n!#include deeper.txt\nnews.example##+js(trusted-set-constant, ads, false)\n",
                ),
            ),
        )
        assertTrue(lists.updateIfDue())

        val asked = List(4) { server.takeRequest() }
        assertEquals(
            setOf("/ads.txt", "/trackers.txt", "/filters/filters.txt", "/filters/filters-2024.txt"),
            asked.map { it.path }.toSet(),
        )
        assertEquals("only the one sub-list, one level deep", 4, server.requestCount)
        assertTrue(blocks(lists, "https://main.example/a.js"))
        assertTrue(blocks(lists, "https://from-sublist.example/a.js"))
        assertTrue(blocks(lists, "https://after.example/a.js"))
        val engine = lists.buildEngine(PublicSuffixSites)
        assertEquals(
            "a sub-list may use what uBlock keeps for its own lists",
            listOf(listOf("trusted-set-constant", "ads", "false")),
            engine.scriptlets(engine.page("https://news.example/")),
        )
    }

    @Test
    fun `a sub-list that cannot be fetched keeps the lists in use`() = runBlocking {
        val lists = listsWithUblock()
        serveFiles(
            mapOf(
                "/ads.txt" to MockResponse().setBody(list("||fresh-ads.example^")),
                "/trackers.txt" to MockResponse().setBody(list("||bundled-trackers.example^")),
                "/filters/filters.txt" to MockResponse().setBody(
                    "! Title: uBlock filters\n||main.example^\n!#include filters-2024.txt\n||x.example^\n",
                ),
                "/filters/filters-2024.txt" to MockResponse().setResponseCode(404),
            ),
        )
        assertFalse(lists.updateIfDue())

        assertFalse(blocks(lists, "https://main.example/a.js"))
        assertFalse(blocks(lists, "https://fresh-ads.example/a.js"))
        assertTrue(blocks(lists, "https://bundled-ads.example/a.js"))
        assertNull(lists.lastUpdated())
        assertEquals("nothing half-fetched is left behind", emptyList<String>(), dir.list()?.toList().orEmpty())
    }

    @Test
    fun `copies fetched by an earlier Chaya, without the sub-lists, are fetched again at once`() = runBlocking {
        val lists = listsWithUblock()
        dir.mkdirs()
        listOf("ads.txt", "trackers.txt", "ublock.txt").forEach { File(dir, it).writeText(list()) }
        prefs.edit().putLong(FilterLists.KEY_UPDATED, now).commit()
        assertTrue(lists.isUpdateDue())

        serveFiles(
            mapOf(
                "/ads.txt" to MockResponse().setBody(list()),
                "/trackers.txt" to MockResponse().setBody(list()),
                "/filters/filters.txt" to MockResponse().setBody("! Title: uBlock filters\n||a.example^\n||b.example^\n||c.example^\n"),
            ),
        )
        assertTrue(lists.updateIfDue())
        assertFalse(lists.isUpdateDue())
    }

    @Test
    fun `only a plain name beside the list is included`() {
        assertEquals("filters-2024.txt", FilterLists.includeOf("!#include filters-2024.txt"))
        assertEquals("ubo-link-shorteners.txt", FilterLists.includeOf("  !#include ubo-link-shorteners.txt  "))
        assertNull(FilterLists.includeOf("!#include ../badware.txt"))
        assertNull(FilterLists.includeOf("!#include https://evil.example/list.txt"))
        assertNull(FilterLists.includeOf("!#include sub/list.txt"))
        assertNull(FilterLists.includeOf("! #include filters.txt"))
    }

    @Test
    fun `lists from Peter Lowe and AdGuard are believed by their headers`() {
        dir.mkdirs()
        val rules = (1..5).joinToString("\n") { "||host$it.example^" }
        val pgl = File(dir, "pgl.txt").apply { writeText("[Adblock Plus 1.1]\n!Blocklist\n$rules\n") }
        val adguard = File(dir, "adg.txt").apply { writeText("\uFEFF![Adblock Plus 2.0]\n! Title: AdGuard Mobile Ads\n$rules\n") }
        assertTrue(FilterLists.looksLikeList(pgl, minRules = 5))
        assertTrue(FilterLists.looksLikeList(adguard, minRules = 5))
    }

    @Test
    fun `the copies in the app are used until fresh ones are fetched`() {
        val lists = lists()
        assertTrue(blocks(lists, "https://bundled-ads.example/a.js"))
        assertTrue(blocks(lists, "https://bundled-trackers.example/t.js"))
        assertNull(lists.lastUpdated())
    }

    @Test
    fun `when a week has passed every list is fetched, and the fresh copies replace the shipped ones`() = runBlocking {
        serveFiles(
            mapOf(
                "/ads.txt" to MockResponse().setBody(list("||fresh-ads.example^")),
                "/trackers.txt" to MockResponse().setBody(list("||fresh-trackers.example^")),
            ),
        )
        val lists = lists()

        assertTrue(lists.updateIfDue())

        assertEquals(2, server.requestCount)
        val asked = listOf(server.takeRequest(), server.takeRequest())
        assertEquals(setOf("/ads.txt", "/trackers.txt"), asked.map { it.path }.toSet())
        assertTrue("nothing about the person is sent", asked.all { it.getHeader("Cookie") == null })
        assertTrue("fresh copies bypass caches", asked.all { it.getHeader("Cache-Control") == "no-cache" })
        assertTrue(blocks(lists, "https://fresh-ads.example/a.js"))
        assertFalse(blocks(lists, "https://bundled-ads.example/a.js"))
        assertEquals(now, lists.lastUpdated())
        assertTrue(dir.listFiles()!!.none { it.name.endsWith(".download") || it.name.endsWith(".joined") })
    }

    @Test
    fun `within the week nothing is fetched`() = runBlocking {
        serveFiles(
            mapOf(
                "/ads.txt" to MockResponse().setBody(list("||fresh-ads.example^")),
                "/trackers.txt" to MockResponse().setBody(list("||fresh-trackers.example^")),
            ),
        )
        val lists = lists()
        assertTrue(lists.updateIfDue())

        now += 6 * day
        assertFalse(lists.updateIfDue())
        assertEquals(2, server.requestCount)

        now += day
        assertTrue(lists.isUpdateDue())
    }

    @Test
    fun `something that is not a list is thrown away, the lists in use stay, and the next try waits hours`() = runBlocking {
        serveFiles(
            mapOf(
                "/ads.txt" to MockResponse().setBody(list("||fresh-ads.example^")),
                "/trackers.txt" to MockResponse().setBody("<html>Captive portal: please log in</html>"),
            ),
        )
        val lists = lists()

        assertFalse(lists.updateIfDue())

        assertTrue("neither list is replaced when one fails", blocks(lists, "https://bundled-ads.example/a.js"))
        assertFalse(blocks(lists, "https://fresh-ads.example/a.js"))
        assertNull(lists.lastUpdated())
        assertTrue(dir.listFiles().orEmpty().none { it.name.endsWith(".download") || it.name.endsWith(".joined") })

        now += 2 * 60 * 60 * 1000
        assertFalse("not again within six hours", lists.isUpdateDue())
        now += 5 * 60 * 60 * 1000
        assertTrue(lists.isUpdateDue())
    }

    @Test
    fun `a server error or a cut-off list keeps the lists in use`() = runBlocking {
        route { MockResponse().setResponseCode(503) }
        val lists = lists()
        assertFalse(lists.updateIfDue())
        assertNull(lists.lastUpdated())
        assertTrue(dir.listFiles().orEmpty().none { it.name.endsWith(".download") || it.name.endsWith(".joined") })

        now += 7 * 60 * 60 * 1000
        route { MockResponse().setBody("[Adblock Plus 2.0]\n||fresh-ads.example^\n") }
        assertFalse(lists.updateIfDue())
        assertNull(lists.lastUpdated())
        assertTrue(dir.listFiles().orEmpty().none { it.name.endsWith(".download") || it.name.endsWith(".joined") })

        assertTrue(blocks(lists, "https://bundled-ads.example/a.js"))
    }

    @Test
    fun `ten sources and their sub-lists are fetched concurrently within the concurrency cap`() = runBlocking {
        val files = LinkedHashMap<String, MockResponse>()
        val sources = (0 until 10).map { i ->
            val path = "/lists/source-$i.txt"
            val body = if (i < 6) {
                "! Title: Source $i\n||source-$i.example^\n!#include sub-$i.txt\n||after-$i.example^\n"
            } else {
                "! Title: Source $i\n||source-$i.example^\n||extra-$i.example^\n"
            }
            files[path] = MockResponse().setBody(body)
            if (i < 6) {
                files["/lists/sub-$i.txt"] = MockResponse().setBody(
                    "! Title: Sub $i\n||sub-$i.example^\n!#include nested-$i.txt\n",
                )
            }
            FilterLists.Source(
                title = "Source $i",
                fileName = "source-$i.txt",
                url = server.url(path).toString(),
                bundled = false,
                minRules = 2,
            )
        }
        val inFlight = AtomicInteger(0)
        val maxInFlight = AtomicInteger(0)
        val concurrencyBarrier = CountDownLatch(2)
        serveFiles(files, concurrencyBarrier = concurrencyBarrier, inFlight = inFlight, maxInFlight = maxInFlight)

        val lists = FilterLists(
            dir = dir,
            openBundled = { error("no bundled lists") },
            prefs = prefs,
            clock = { now },
            sources = sources,
            requireHttps = false,
        )

        assertTrue(lists.updateIfDue())

        // Concurrency is read from the server, which holds the first two requests at a barrier until both are
        // in flight: a wall-clock limit on the whole update failed on slow CI runners while proving nothing more.
        assertTrue("expected concurrent in-flight requests, saw max ${maxInFlight.get()}", maxInFlight.get() > 1)
        assertTrue(
            "in-flight requests (${maxInFlight.get()}) must not exceed MAX_CONCURRENCY (${FilterLists.MAX_CONCURRENCY})",
            maxInFlight.get() <= FilterLists.MAX_CONCURRENCY,
        )
        assertEquals(16, server.requestCount)
        val asked = List(16) { server.takeRequest() }
        assertTrue("no Cookie header sent", asked.all { it.getHeader("Cookie") == null })
        assertTrue("Cache-Control: no-cache preserved", asked.all { it.getHeader("Cache-Control") == "no-cache" })

        val engine = lists.buildEngine(PublicSuffixSites)
        val page = engine.page("https://news.example/")
        for (i in 0 until 10) {
            assertTrue("blocks source-$i", engine.shouldBlock("https://source-$i.example/a.js", RequestType.SCRIPT, page))
            if (i < 6) {
                assertTrue("blocks sub-$i", engine.shouldBlock("https://sub-$i.example/a.js", RequestType.SCRIPT, page))
                assertTrue("blocks after-$i", engine.shouldBlock("https://after-$i.example/a.js", RequestType.SCRIPT, page))
            }
        }
        assertTrue(dir.listFiles().orEmpty().none { it.name.endsWith(".download") || it.name.endsWith(".joined") })
    }

    private fun startHttpsServer(handler: (RecordedRequest) -> MockResponse): MockWebServer =
        MockWebServer().apply {
            useHttps(LocalHttpsTestHelper.serverSocketFactory, false)
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = handler(request)
            }
            start()
        }

    private fun httpsClient(followRedirects: Boolean = true): OkHttpClient =
        LocalHttpsTestHelper.clientBuilder()
            .followRedirects(followRedirects)
            .followSslRedirects(followRedirects)
            .build()

    @Test
    fun `cleartext http URLs are refused when requireHttps is true and keep active lists`() = runBlocking {
        serveFiles(
            mapOf(
                "/ads.txt" to MockResponse().setBody(list("||fresh-ads.example^")),
                "/trackers.txt" to MockResponse().setBody(list("||fresh-trackers.example^")),
            ),
        )
        val lists = lists(requireHttps = true)

        assertFalse(lists.updateIfDue())
        assertEquals("cleartext URLs must be rejected before connecting", 0, server.requestCount)
        assertTrue(blocks(lists, "https://bundled-ads.example/a.js"))
        assertFalse(blocks(lists, "https://fresh-ads.example/a.js"))
        assertNull(lists.lastUpdated())
        assertTrue(dir.listFiles().orEmpty().none { it.name.endsWith(".download") || it.name.endsWith(".joined") })
    }

    @Test
    fun `https to http downgrade redirect is refused on primary list and sub-list`() = runBlocking {
        serveFiles(
            mapOf(
                "/ads.txt" to MockResponse().setBody(list("||downgraded-ads.example^")),
                "/sub.txt" to MockResponse().setBody("! Title: Sub\n||downgraded-sub.example^\n"),
            ),
        )
        val httpsServer = startHttpsServer { request ->
            when (request.path) {
                "/ads.txt" -> MockResponse().setResponseCode(302).setHeader("Location", server.url("/ads.txt").toString())
                "/trackers.txt" -> MockResponse().setBody(list("||fresh-trackers.example^"))
                "/filters/filters.txt" -> MockResponse().setBody(
                    "! Title: uBlock\n||main.example^\n!#include sub.txt\n||after.example^\n",
                )
                "/filters/sub.txt" -> MockResponse().setResponseCode(302).setHeader("Location", server.url("/sub.txt").toString())
                else -> MockResponse().setResponseCode(404)
            }
        }
        try {
            // Even when an injected OkHttpClient has redirects enabled, FilterLists must refuse the downgrade.
            val primaryLists = FilterLists(
                dir = dir,
                openBundled = { name -> (if (name == "ads.txt") list("||bundled-ads.example^") else list("||bundled-trackers.example^")).byteInputStream() },
                prefs = prefs,
                client = httpsClient(followRedirects = true),
                clock = { now },
                sources = listOf(
                    FilterLists.Source("Ads", "ads.txt", httpsServer.url("/ads.txt").toString()),
                    FilterLists.Source("Trackers", "trackers.txt", httpsServer.url("/trackers.txt").toString()),
                ),
            )
            assertFalse(primaryLists.updateIfDue())
            assertEquals("cleartext redirect target must never be contacted", 0, server.requestCount)
            assertTrue(blocks(primaryLists, "https://bundled-ads.example/a.js"))
            assertFalse(blocks(primaryLists, "https://downgraded-ads.example/a.js"))
            assertNull(primaryLists.lastUpdated())
            assertTrue(dir.listFiles().orEmpty().none { it.name.endsWith(".download") || it.name.endsWith(".joined") })

            now += FilterLists.RETRY_AFTER_MILLIS
            val subLists = FilterLists(
                dir = dir,
                openBundled = { list("||bundled-ads.example^").byteInputStream() },
                prefs = prefs,
                client = httpsClient(followRedirects = true),
                clock = { now },
                sources = listOf(
                    FilterLists.Source("uBlock", "ublock.txt", httpsServer.url("/filters/filters.txt").toString(), bundled = false, minRules = 2, trusted = true),
                ),
            )
            assertFalse(subLists.updateIfDue())
            assertEquals("cleartext sub-list redirect target must never be contacted", 0, server.requestCount)
            assertFalse(blocks(subLists, "https://downgraded-sub.example/a.js"))
            assertNull(subLists.lastUpdated())
            assertTrue(dir.listFiles().orEmpty().none { it.name.endsWith(".download") || it.name.endsWith(".joined") })
        } finally {
            httpsServer.shutdown()
        }
    }

    @Test
    fun `https redirects within five hops succeed across servers`() = runBlocking {
        val cdnServer = startHttpsServer { request ->
            when (request.path) {
                "/cdn/ads.txt" -> MockResponse().setBody(list("||cdn-ads.example^"))
                "/cdn/trackers.txt" -> MockResponse().setBody(list("||cdn-trackers.example^"))
                else -> MockResponse().setResponseCode(404)
            }
        }
        val originServer = startHttpsServer { request ->
            when (request.path) {
                "/ads.txt" -> MockResponse().setResponseCode(301).setHeader("Location", "/hop-1")
                "/hop-1" -> MockResponse().setResponseCode(302).setHeader("Location", "/hop-2")
                "/hop-2" -> MockResponse().setResponseCode(303).setHeader("Location", "/hop-3")
                "/hop-3" -> MockResponse().setResponseCode(307).setHeader("Location", "/hop-4")
                "/hop-4" -> MockResponse().setResponseCode(308).setHeader("Location", cdnServer.url("/cdn/ads.txt").toString())
                "/trackers.txt" -> MockResponse().setResponseCode(302).setHeader("Location", cdnServer.url("/cdn/trackers.txt").toString())
                else -> MockResponse().setResponseCode(404)
            }
        }
        try {
            val lists = FilterLists(
                dir = dir,
                openBundled = { name -> (if (name == "ads.txt") list("||bundled-ads.example^") else list("||bundled-trackers.example^")).byteInputStream() },
                prefs = prefs,
                client = httpsClient(followRedirects = true),
                clock = { now },
                sources = listOf(
                    FilterLists.Source("Ads", "ads.txt", originServer.url("/ads.txt").toString()),
                    FilterLists.Source("Trackers", "trackers.txt", originServer.url("/trackers.txt").toString()),
                ),
            )
            assertTrue(lists.updateIfDue())
            assertTrue(blocks(lists, "https://cdn-ads.example/a.js"))
            assertTrue(blocks(lists, "https://cdn-trackers.example/t.js"))
            assertFalse(blocks(lists, "https://bundled-ads.example/a.js"))
            assertEquals(now, lists.lastUpdated())
            assertTrue(dir.listFiles().orEmpty().none { it.name.endsWith(".download") || it.name.endsWith(".joined") })
        } finally {
            originServer.shutdown()
            cdnServer.shutdown()
        }
    }

    @Test
    fun `redirect chains over five hops fail cleanly on primary list and sub-list`() = runBlocking {
        val httpsServer = startHttpsServer { request ->
            when (request.path) {
                "/ads.txt" -> MockResponse().setResponseCode(302).setHeader("Location", "/hop-1")
                "/hop-1" -> MockResponse().setResponseCode(302).setHeader("Location", "/hop-2")
                "/hop-2" -> MockResponse().setResponseCode(302).setHeader("Location", "/hop-3")
                "/hop-3" -> MockResponse().setResponseCode(302).setHeader("Location", "/hop-4")
                "/hop-4" -> MockResponse().setResponseCode(302).setHeader("Location", "/hop-5")
                "/hop-5" -> MockResponse().setResponseCode(302).setHeader("Location", "/hop-6")
                "/hop-6" -> MockResponse().setBody(list("||too-many-hops.example^"))
                "/filters/filters.txt" -> MockResponse().setBody(
                    "! Title: uBlock\n||main.example^\n!#include sub.txt\n||after.example^\n",
                )
                "/filters/sub.txt" -> MockResponse().setResponseCode(302).setHeader("Location", "/hop-1")
                else -> MockResponse().setResponseCode(404)
            }
        }
        try {
            val primaryLists = FilterLists(
                dir = dir,
                openBundled = { list("||bundled-ads.example^").byteInputStream() },
                prefs = prefs,
                client = httpsClient(followRedirects = true),
                clock = { now },
                sources = listOf(
                    FilterLists.Source("Ads", "ads.txt", httpsServer.url("/ads.txt").toString()),
                ),
            )
            assertFalse(primaryLists.updateIfDue())
            assertTrue(blocks(primaryLists, "https://bundled-ads.example/a.js"))
            assertFalse(blocks(primaryLists, "https://too-many-hops.example/a.js"))
            assertNull(primaryLists.lastUpdated())
            assertTrue(dir.listFiles().orEmpty().none { it.name.endsWith(".download") || it.name.endsWith(".joined") })

            now += FilterLists.RETRY_AFTER_MILLIS
            val subLists = FilterLists(
                dir = dir,
                openBundled = { list("||bundled-ads.example^").byteInputStream() },
                prefs = prefs,
                client = httpsClient(followRedirects = true),
                clock = { now },
                sources = listOf(
                    FilterLists.Source("uBlock", "ublock.txt", httpsServer.url("/filters/filters.txt").toString(), bundled = false, minRules = 2, trusted = true),
                ),
            )
            assertFalse(subLists.updateIfDue())
            assertFalse(blocks(subLists, "https://main.example/a.js"))
            assertNull(subLists.lastUpdated())
            assertTrue(dir.listFiles().orEmpty().none { it.name.endsWith(".download") || it.name.endsWith(".joined") })
        } finally {
            httpsServer.shutdown()
        }
    }

    @Test
    fun `responses over 32 MiB fail cleanly during streaming, delete temp files, and retain active lists`() = runBlocking {
        fun oversizedBuffer(): Buffer {
            val buffer = Buffer()
            val header = "[Adblock Plus 2.0]\n".toByteArray()
            buffer.write(header)
            val chunk = ByteArray(64 * 1024) { 'a'.code.toByte() }
            var remaining = FilterLists.MAX_BYTES + 1 - header.size
            while (remaining > 0) {
                val writeNow = minOf(remaining, chunk.size.toLong()).toInt()
                buffer.write(chunk, 0, writeNow)
                remaining -= writeNow
            }
            return buffer
        }

        // Chunked body omits Content-Length so the streaming byte cap in download() is exercised.
        serveFiles(
            mapOf(
                "/ads.txt" to MockResponse().setChunkedBody(oversizedBuffer(), 64 * 1024),
                "/trackers.txt" to MockResponse().setBody(list("||fresh-trackers.example^")),
            ),
        )
        val primaryLists = lists(requireHttps = false)
        assertFalse(primaryLists.updateIfDue())
        assertTrue(blocks(primaryLists, "https://bundled-ads.example/a.js"))
        assertFalse(blocks(primaryLists, "https://fresh-trackers.example/t.js"))
        assertNull(primaryLists.lastUpdated())
        assertTrue(dir.listFiles().orEmpty().none { it.name.endsWith(".download") || it.name.endsWith(".joined") })

        // Oversized sub-list also fails cleanly and leaves no temp files behind.
        now += FilterLists.RETRY_AFTER_MILLIS
        serveFiles(
            mapOf(
                "/ads.txt" to MockResponse().setBody(list("||fresh-ads.example^")),
                "/trackers.txt" to MockResponse().setBody(list("||fresh-trackers.example^")),
                "/filters/filters.txt" to MockResponse().setBody(
                    "! Title: uBlock\n||main.example^\n!#include big.txt\n||after.example^\n",
                ),
                "/filters/big.txt" to MockResponse().setChunkedBody(oversizedBuffer(), 64 * 1024),
            ),
        )
        val subLists = listsWithUblock()
        assertFalse(subLists.updateIfDue())
        assertTrue(blocks(subLists, "https://bundled-ads.example/a.js"))
        assertFalse(blocks(subLists, "https://fresh-ads.example/a.js"))
        assertNull(subLists.lastUpdated())
        assertTrue(dir.listFiles().orEmpty().none { it.name.endsWith(".download") || it.name.endsWith(".joined") })
    }
}
