package com.chaya.app.download

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.net.ProtocolException

class SafeRedirectInterceptorTest {

    private lateinit var originServer: MockWebServer
    private lateinit var otherServer: MockWebServer

    @Before
    fun setUp() {
        originServer = MockWebServer()
        otherServer = MockWebServer()
    }

    @After
    fun tearDown() {
        runCatching { originServer.shutdown() }
        runCatching { otherServer.shutdown() }
    }

    @Test
    fun `follows 301 302 303 307 308 same-origin redirects and preserves Cookie and Authorization`() {
        originServer.useHttps(LocalHttpsTestHelper.serverSocketFactory, false)
        originServer.start()
        val client = LocalHttpsTestHelper.clientBuilder().build().withSafeRedirects()

        for (code in intArrayOf(301, 302, 303, 307, 308)) {
            originServer.enqueue(
                MockResponse()
                    .setResponseCode(code)
                    .setHeader("Location", "/final-$code")
            )
            originServer.enqueue(MockResponse().setBody("ok-$code"))

            val request = Request.Builder()
                .url(originServer.url("/start-$code"))
                .header("Cookie", "session=secret")
                .header("Authorization", "Bearer token-123")
                .header("User-Agent", "chaya-test/1.0")
                .header("Range", "bytes=0-10")
                .header("Accept-Encoding", "identity")
                .build()

            client.newCall(request).execute().use { response ->
                assertEquals("HTTP $code should follow to 200", 200, response.code)
                assertEquals("ok-$code", response.body?.string())
            }

            originServer.takeRequest()
            val followed = originServer.takeRequest()
            assertEquals("Cookie must be preserved on same-origin $code", "session=secret", followed.getHeader("Cookie"))
            assertEquals("Authorization must be preserved on same-origin $code", "Bearer token-123", followed.getHeader("Authorization"))
            assertEquals("chaya-test/1.0", followed.getHeader("User-Agent"))
            assertEquals("bytes=0-10", followed.getHeader("Range"))
            assertEquals("identity", followed.getHeader("Accept-Encoding"))
        }
    }

    @Test
    fun `cross-port redirect strips Cookie and Authorization while preserving download headers`() {
        originServer.start()
        otherServer.start()
        val client = OkHttpClient().withSafeRedirects()

        originServer.enqueue(
            MockResponse()
                .setResponseCode(302)
                .setHeader("Location", otherServer.url("/target").toString())
        )
        otherServer.enqueue(MockResponse().setBody("cdn-data"))

        val request = Request.Builder()
            .url(originServer.url("/start"))
            .header("Cookie", "session=secret")
            .header("Authorization", "Bearer token-123")
            .header("User-Agent", "chaya-test/1.0")
            .header("Range", "bytes=100-200")
            .header("Accept-Encoding", "identity")
            .build()

        client.newCall(request).execute().use { response ->
            assertEquals(200, response.code)
            assertEquals("cdn-data", response.body?.string())
        }

        originServer.takeRequest()
        val targetRequest = otherServer.takeRequest()
        assertNull("Cookie must be stripped when port changes", targetRequest.getHeader("Cookie"))
        assertNull("Authorization must be stripped when port changes", targetRequest.getHeader("Authorization"))
        assertEquals("chaya-test/1.0", targetRequest.getHeader("User-Agent"))
        assertEquals("bytes=100-200", targetRequest.getHeader("Range"))
        assertEquals("identity", targetRequest.getHeader("Accept-Encoding"))
    }

    @Test
    fun `cookieLookup supplies fresh cookies only for cross-origin HTTPS targets and never for HTTP`() {
        originServer.useHttps(LocalHttpsTestHelper.serverSocketFactory, false)
        originServer.start()
        otherServer.useHttps(LocalHttpsTestHelper.serverSocketFactory, false)
        otherServer.start()

        val plainHttpServer = MockWebServer().apply { start() }
        try {
            val lookedUp = mutableListOf<String>()
            val client = LocalHttpsTestHelper.clientBuilder().build().withSafeRedirects(
                cookieLookup = { url ->
                    lookedUp += url
                    "cdn_cookie=scoped"
                }
            )

            // 1. Cross-origin HTTPS -> HTTPS: fresh cookie from lookup is attached
            val httpsTarget = otherServer.url("/media").toString().replace("localhost", "127.0.0.1")
            originServer.enqueue(MockResponse().setResponseCode(302).setHeader("Location", httpsTarget))
            otherServer.enqueue(MockResponse().setBody("https-ok"))

            client.newCall(
                Request.Builder().url(originServer.url("/start")).header("Cookie", "origin=secret").build()
            ).execute().use { assertEquals(200, it.code) }

            originServer.takeRequest()
            val httpsReq = otherServer.takeRequest()
            assertEquals("cdn_cookie=scoped", httpsReq.getHeader("Cookie"))
            assertEquals(listOf(httpsTarget), lookedUp)

            // 2. HTTPS -> HTTP downgrade: cookieLookup must NOT be called and Cookie must be absent
            lookedUp.clear()
            val httpTarget = plainHttpServer.url("/cleartext").toString()
            originServer.enqueue(MockResponse().setResponseCode(302).setHeader("Location", httpTarget))
            plainHttpServer.enqueue(MockResponse().setBody("http-ok"))

            client.newCall(
                Request.Builder().url(originServer.url("/downgrade")).header("Cookie", "origin=secret").build()
            ).execute().use { assertEquals(200, it.code) }

            originServer.takeRequest()
            val httpReq = plainHttpServer.takeRequest()
            assertNull("Cookie must never be sent over HTTP downgrade", httpReq.getHeader("Cookie"))
            assertTrue("cookieLookup must not be called for HTTP targets", lookedUp.isEmpty())
        } finally {
            plainHttpServer.shutdown()
        }
    }

    @Test
    fun `rejects redirects to non-HTTP schemes`() {
        originServer.start()
        val client = OkHttpClient().withSafeRedirects()

        for (badLocation in listOf("file:///etc/passwd", "ftp://example.com/file", "javascript:alert(1)")) {
            originServer.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .setHeader("Location", badLocation)
            )
            try {
                client.newCall(Request.Builder().url(originServer.url("/bad")).build()).execute().use {
                    fail("Expected ProtocolException for $badLocation, got HTTP ${it.code}")
                }
            } catch (expected: ProtocolException) {
                assertTrue(expected.message.orEmpty().contains("Blocked redirect"))
            }
        }
    }

    @Test
    fun `allows up to 10 redirect hops and rejects the 11th`() {
        originServer.start()
        val client = OkHttpClient().withSafeRedirects()

        // Exactly 10 hops succeeds
        for (i in 1..10) {
            originServer.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/hop-$i"))
        }
        originServer.enqueue(MockResponse().setBody("done"))

        client.newCall(Request.Builder().url(originServer.url("/hop-0")).build()).execute().use { response ->
            assertEquals(200, response.code)
            assertEquals("done", response.body?.string())
        }

        // 11 hops fails cleanly with ProtocolException
        for (i in 1..11) {
            originServer.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/loop-$i"))
        }
        try {
            client.newCall(Request.Builder().url(originServer.url("/loop-0")).build()).execute().use {
                fail("Expected ProtocolException on 11th redirect")
            }
        } catch (expected: ProtocolException) {
            assertTrue(expected.message.orEmpty().contains("Too many redirects"))
        }
    }
}
