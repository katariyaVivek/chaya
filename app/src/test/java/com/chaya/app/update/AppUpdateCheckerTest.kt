package com.chaya.app.update

import com.chaya.app.download.LocalHttpsTestHelper
import kotlinx.coroutines.runBlocking
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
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
import org.robolectric.annotation.Config
import org.w3c.dom.Element
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Tests [AppUpdateChecker] against a local [MockWebServer] with an injectable clock.
 * Never hits live sites and uses no fixed sleeps.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AppUpdateCheckerTest {

    private lateinit var server: MockWebServer
    private lateinit var dir: File
    private lateinit var cacheFile: File
    private var now: Long = 1_700_000_000_000L

    private val dayMillis = AppUpdateChecker.CHECK_INTERVAL_MILLIS

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("app-update-checker").toFile()
        cacheFile = File(dir, "app_update.json")
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
        dir.deleteRecursively()
    }

    private fun checker(
        installedVersion: String = "0.6.0",
        client: OkHttpClient = OkHttpClient.Builder().build(),
        releaseUrl: HttpUrl = server.url("/repos/katariyaVivek/chaya/releases/latest"),
        requireHttps: Boolean = false,
    ): AppUpdateChecker = AppUpdateChecker(
        installedVersion = installedVersion,
        cacheFile = cacheFile,
        client = client,
        releaseUrl = releaseUrl,
        clock = { now },
        requireHttps = requireHttps,
    )

    private fun releaseJson(
        tagName: String,
        htmlUrl: String? = "https://github.com/katariyaVivek/chaya/releases/tag/$tagName",
        draft: Boolean = false,
        prerelease: Boolean = false,
    ): String = JSONObject().apply {
        put("tag_name", tagName)
        if (htmlUrl != null) {
            put("html_url", htmlUrl)
        }
        put("draft", draft)
        put("prerelease", prerelease)
    }.toString()

    @Test
    fun `200 newer release returns Available, persists cache, and sends minimal headers with no cookies`() = runBlocking {
        val tag = "v0.10.0"
        val releaseLink = "https://github.com/katariyaVivek/chaya/releases/tag/$tag"
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("ETag", "\"etag-0-10-0\"")
                .setBody(releaseJson(tagName = tag, htmlUrl = releaseLink))
        )

        // Even if a caller passed a client with a CookieJar containing cookies, the checker strips it.
        val hostileCookieJar = object : CookieJar {
            override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) = Unit
            override fun loadForRequest(url: HttpUrl): List<Cookie> = listOf(
                Cookie.Builder()
                    .name("session")
                    .value("secret")
                    .domain(url.host)
                    .build()
            )
        }
        val checker = checker(
            installedVersion = "0.6.0",
            client = OkHttpClient.Builder().cookieJar(hostileCookieJar).build(),
        )

        assertEquals(AppUpdateState.Unknown, checker.cachedState())
        assertTrue(checker.isCheckDue())

        val state = checker.checkIfDue()
        assertEquals(AppUpdateState.Available("0.10.0", releaseLink), state)
        assertTrue(state.isUpdateAvailable)
        assertFalse(checker.isCheckDue())

        val recorded = server.takeRequest()
        assertEquals(AppUpdateChecker.GITHUB_ACCEPT_HEADER, recorded.getHeader("Accept"))
        assertEquals(AppUpdateChecker.MINIMAL_USER_AGENT, recorded.getHeader("User-Agent"))
        assertNull("Checker must not send Cookie header", recorded.getHeader("Cookie"))
        assertNull("First check must not send If-None-Match", recorded.getHeader("If-None-Match"))

        // A second checker instance reading the same app-private file sees the cached update immediately.
        val reopened = checker(installedVersion = "0.6.0")
        assertEquals(AppUpdateState.Available("0.10.0", releaseLink), reopened.cachedState())
        assertEquals(AppUpdateState.Available("0.10.0", releaseLink), reopened.checkIfDue())
        assertEquals("No second network request within 24 hours", 1, server.requestCount)
    }

    @Test
    fun `200 same version returns UpToDate and caches check timestamp`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("ETag", "\"etag-0-6-0\"")
                .setBody(releaseJson(tagName = "v0.6.0"))
        )

        val checker = checker(installedVersion = "0.6.0")
        val state = checker.checkIfDue()
        assertEquals(AppUpdateState.UpToDate, state)
        assertFalse(state.isUpdateAvailable)
        assertFalse(checker.isCheckDue())
        assertEquals(AppUpdateState.UpToDate, checker.cachedState())
    }

    @Test
    fun `200 older version returns UpToDate`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(releaseJson(tagName = "v0.5.9"))
        )

        val checker = checker(installedVersion = "0.6.0")
        assertEquals(AppUpdateState.UpToDate, checker.checkIfDue())
    }

    @Test
    fun `upgrading installedVersion clears a previously cached Available update`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(releaseJson(tagName = "v0.7.0"))
        )

        val oldApp = checker(installedVersion = "0.6.0")
        assertTrue(oldApp.checkIfDue() is AppUpdateState.Available)

        val upgradedApp = checker(installedVersion = "0.7.0")
        assertEquals(AppUpdateState.UpToDate, upgradedApp.cachedState())
        assertEquals(AppUpdateState.UpToDate, upgradedApp.checkIfDue())
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `draft and pre-release responses are ignored`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(releaseJson(tagName = "v0.9.0", draft = true))
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(releaseJson(tagName = "v0.9.1", prerelease = true))
        )

        val checker = checker(installedVersion = "0.6.0")
        assertEquals(AppUpdateState.UpToDate, checker.check())
        assertEquals(AppUpdateState.UpToDate, checker.cachedState())

        assertEquals(AppUpdateState.UpToDate, checker.check())
        assertEquals(AppUpdateState.UpToDate, checker.cachedState())
    }

    @Test
    fun `malformed tag_name in 200 JSON is ignored as UpToDate`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(releaseJson(tagName = "android-preview"))
        )

        val checker = checker(installedVersion = "0.6.0")
        assertEquals(AppUpdateState.UpToDate, checker.checkIfDue())
        assertFalse(checker.isCheckDue())
    }

    @Test
    fun `24 hour cadence and clock rollback behavior`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(releaseJson(tagName = "v0.6.0"))
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(releaseJson(tagName = "v0.6.1"))
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(releaseJson(tagName = "v0.6.2"))
        )

        val checker = checker(installedVersion = "0.6.0")
        assertEquals(AppUpdateState.UpToDate, checker.checkIfDue())
        assertEquals(1, server.requestCount)

        // One millisecond before 24 hours: still not due.
        now += dayMillis - 1L
        assertFalse(checker.isCheckDue())
        assertEquals(AppUpdateState.UpToDate, checker.checkIfDue())
        assertEquals(1, server.requestCount)

        // At 24 hours: due again.
        now += 1L
        assertTrue(checker.isCheckDue())
        val afterDay = checker.checkIfDue()
        assertEquals(
            AppUpdateState.Available("0.6.1", "https://github.com/katariyaVivek/chaya/releases/tag/v0.6.1"),
            afterDay,
        )
        assertEquals(2, server.requestCount)

        // Clock set backwards by 1 second: counts as due immediately.
        now -= 1_000L
        assertTrue("Clock set back must count as due", checker.isCheckDue())
        val afterRollback = checker.checkIfDue()
        assertEquals(
            AppUpdateState.Available("0.6.2", "https://github.com/katariyaVivek/chaya/releases/tag/v0.6.2"),
            afterRollback,
        )
        assertEquals(3, server.requestCount)
    }

    @Test
    fun `304 Not Modified sends If-None-Match, refreshes 24h cache, and preserves Available state`() = runBlocking {
        val url = "https://github.com/katariyaVivek/chaya/releases/tag/v0.8.0"
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("ETag", "\"etag-0-8-0\"")
                .setBody(releaseJson(tagName = "v0.8.0", htmlUrl = url))
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(304)
        )

        val checker = checker(installedVersion = "0.6.0")
        assertEquals(AppUpdateState.Available("0.8.0", url), checker.checkIfDue())
        server.takeRequest()

        now += dayMillis
        assertTrue(checker.isCheckDue())

        val second = checker.checkIfDue()
        assertEquals(AppUpdateState.Available("0.8.0", url), second)
        assertFalse("304 must refresh checkedAt so next check waits 24 hours", checker.isCheckDue())

        val conditionalRequest = server.takeRequest()
        assertEquals("\"etag-0-8-0\"", conditionalRequest.getHeader("If-None-Match"))
    }

    @Test
    fun `304 without prior cache returns Failed and does not record check`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(304))

        val checker = checker(installedVersion = "0.6.0")
        val state = checker.checkIfDue()
        assertTrue(state is AppUpdateState.Failed)
        assertTrue(checker.isCheckDue())
        assertFalse(cacheFile.exists())
    }

    @Test
    fun `403 rate limit fails without recording check so next launch retries`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"message":"API rate limit exceeded"}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody(releaseJson(tagName = "v0.7.0")))

        val checker = checker(installedVersion = "0.6.0")
        val first = checker.checkIfDue()
        assertTrue("Expected Failed on 403, got $first", first is AppUpdateState.Failed)
        assertTrue("Failed check must not be recorded", checker.isCheckDue())
        assertFalse(cacheFile.exists())

        val retry = checker.checkIfDue()
        assertEquals(
            AppUpdateState.Available("0.7.0", "https://github.com/katariyaVivek/chaya/releases/tag/v0.7.0"),
            retry,
        )
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `500 server error fails without recording check so next launch retries`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(500))
        server.enqueue(MockResponse().setResponseCode(200).setBody(releaseJson(tagName = "v0.6.0")))

        val checker = checker(installedVersion = "0.6.0")
        val first = checker.checkIfDue()
        assertTrue("Expected Failed on 500, got $first", first is AppUpdateState.Failed)
        assertTrue(checker.isCheckDue())

        assertEquals(AppUpdateState.UpToDate, checker.checkIfDue())
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `malformed JSON fails without recording check`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody("{not valid json"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"draft":false,"prerelease":false}"""))

        val checker = checker(installedVersion = "0.6.0")

        val badSyntax = checker.checkIfDue()
        assertTrue("Expected Failed on invalid JSON, got $badSyntax", badSyntax is AppUpdateState.Failed)
        assertTrue(checker.isCheckDue())
        assertFalse(cacheFile.exists())

        val missingTag = checker.checkIfDue()
        assertTrue("Expected Failed on missing tag_name, got $missingTag", missingTag is AppUpdateState.Failed)
        assertTrue(checker.isCheckDue())
        assertFalse(cacheFile.exists())
    }

    @Test
    fun `network timeout fails without recording check`() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))

        val fastTimeoutClient = OkHttpClient.Builder()
            .connectTimeout(100, TimeUnit.MILLISECONDS)
            .readTimeout(100, TimeUnit.MILLISECONDS)
            .callTimeout(200, TimeUnit.MILLISECONDS)
            .build()
        val checker = checker(installedVersion = "0.6.0", client = fastTimeoutClient)

        val state = checker.checkIfDue()
        assertTrue("Expected Failed on timeout, got $state", state is AppUpdateState.Failed)
        assertTrue("Timed-out check must not be recorded", checker.isCheckDue())
        assertFalse(cacheFile.exists())
    }

    @Test
    fun `release URL validation allows only HTTPS github_com under katariyaVivek chaya releases`() = runBlocking {
        val valid = "https://github.com/katariyaVivek/chaya/releases/tag/v0.7.0"
        assertEquals(valid, AppUpdateChecker.validateReleaseUrl(valid))

        val invalidUrls = listOf(
            null,
            "",
            "   ",
            "http://github.com/katariyaVivek/chaya/releases/tag/v0.7.0",
            "https://evil.example/katariyaVivek/chaya/releases/tag/v0.7.0",
            "https://github.com.evil.example/katariyaVivek/chaya/releases/tag/v0.7.0",
            "https://api.github.com/katariyaVivek/chaya/releases/tag/v0.7.0",
            "https://github.com:8443/katariyaVivek/chaya/releases/tag/v0.7.0",
            "https://user@github.com/katariyaVivek/chaya/releases/tag/v0.7.0",
            "https://github.com/otherOwner/chaya/releases/tag/v0.7.0",
            "https://github.com/katariyaVivek/chaya/issues/1",
            "https://github.com/katariyaVivek/chaya/releases/../../other/repo",
            "https://github.com/katariyaVivek/chaya/releases/%2e%2e/other",
            "javascript:alert(1)",
        )
        for (bad in invalidUrls) {
            assertEquals(
                "Expected fallback for '$bad'",
                AppUpdateChecker.FALLBACK_RELEASES_URL,
                AppUpdateChecker.validateReleaseUrl(bad),
            )
        }

        // End-to-end check: malicious html_url in API payload falls back to releases page.
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(releaseJson(tagName = "v0.7.0", htmlUrl = "https://evil.example/chaya.apk"))
        )
        val checker = checker(installedVersion = "0.6.0")
        assertEquals(
            AppUpdateState.Available("0.7.0", AppUpdateChecker.FALLBACK_RELEASES_URL),
            checker.checkIfDue(),
        )
    }

    @Test
    fun `requireHttps rejects cleartext API URL and succeeds over local HTTPS`() = runBlocking {
        var rejectedCleartext = false
        try {
            checker(
                releaseUrl = "http://api.github.com/repos/katariyaVivek/chaya/releases/latest".toHttpUrl(),
                requireHttps = true,
            )
        } catch (e: IllegalArgumentException) {
            rejectedCleartext = true
        }
        assertTrue("requireHttps=true must reject cleartext endpoint", rejectedCleartext)

        val httpsServer = MockWebServer()
        httpsServer.useHttps(LocalHttpsTestHelper.serverSocketFactory, false)
        httpsServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(releaseJson(tagName = "v0.7.0"))
        )
        httpsServer.start()
        try {
            val checker = checker(
                installedVersion = "0.6.0",
                client = LocalHttpsTestHelper.clientBuilder().build(),
                releaseUrl = httpsServer.url("/repos/katariyaVivek/chaya/releases/latest"),
                requireHttps = true,
            )
            assertEquals(
                AppUpdateState.Available("0.7.0", "https://github.com/katariyaVivek/chaya/releases/tag/v0.7.0"),
                checker.checkIfDue(),
            )
        } finally {
            httpsServer.shutdown()
        }
    }

    @Test
    fun `blocks cross-host redirects from the API endpoint`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(302)
                .setHeader("Location", "https://evil.example/release.json")
        )

        val checker = checker(installedVersion = "0.6.0")
        val state = checker.checkIfDue()
        assertTrue("Expected Failed on cross-host redirect, got $state", state is AppUpdateState.Failed)
        assertTrue(checker.isCheckDue())
    }

    @Test
    fun `corrupt cache file is treated as unknown and due`() {
        cacheFile.writeText("{corrupt json", Charsets.UTF_8)
        val checker = checker(installedVersion = "0.6.0")
        assertEquals(AppUpdateState.Unknown, checker.cachedState())
        assertTrue(checker.isCheckDue())
    }

    @Test
    fun `network_security_config enforces HTTPS-only for api_github_com`() {
        val file = File("src/main/res/xml/network_security_config.xml")
        assertTrue("Expected ${file.absolutePath} to exist", file.isFile)
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        assertNotNull(doc.documentElement)

        val configs = doc.getElementsByTagName("domain-config")
        var found = false
        for (i in 0 until configs.length) {
            val config = configs.item(i) as Element
            if (config.getAttribute("cleartextTrafficPermitted") != "false") continue
            val domains = config.getElementsByTagName("domain")
            for (j in 0 until domains.length) {
                val domain = domains.item(j) as Element
                if (domain.textContent.trim() == "api.github.com") {
                    found = true
                }
            }
        }
        assertTrue("api.github.com must be pinned to cleartextTrafficPermitted=\"false\"", found)
    }
}
