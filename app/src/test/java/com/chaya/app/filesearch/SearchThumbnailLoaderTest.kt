package com.chaya.app.filesearch

import com.chaya.app.download.LocalHttpsTestHelper
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.Inet6Address
import java.net.InetAddress
import java.net.ProtocolException
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicInteger

/** Unit and local-server tests for [SearchThumbnailLoader], [PublicOnlyDns], and [HttpsOnlyRedirectInterceptor]. */
class SearchThumbnailLoaderTest {

    private val servers = mutableListOf<MockWebServer>()

    @After
    fun tearDown() {
        servers.forEach { runCatching { it.shutdown() } }
        servers.clear()
    }

    private fun startHttpsServer(): MockWebServer = MockWebServer().apply {
        useHttps(LocalHttpsTestHelper.serverSocketFactory, false)
        start()
        servers += this
    }

    private fun startHttpServer(): MockWebServer = MockWebServer().apply {
        start()
        servers += this
    }

    private fun dnsOf(block: (String) -> List<InetAddress>): Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> = block(hostname)
    }

    private fun testClient(
        dns: Dns = Dns.SYSTEM,
        isPublic: (InetAddress) -> Boolean = ::isPublicAddress,
        maxRedirects: Int = HttpsOnlyRedirectInterceptor.MAX_REDIRECTS,
    ) = SearchThumbnailLoader.createOkHttpClient(
        dns = dns,
        isPublic = isPublic,
        maxRedirects = maxRedirects,
    ) {
        val tls = LocalHttpsTestHelper.clientBuilder().build()
        sslSocketFactory(
            tls.sslSocketFactory,
            tls.x509TrustManager!!,
        )
        // LocalHttpsTestHelper cert has SAN dns:localhost, ip:127.0.0.1; allow .example test hostnames.
        hostnameVerifier { hostname, _ ->
            hostname == "localhost" || hostname == "127.0.0.1" || hostname.endsWith(".example")
        }
    }

    // --------------------------------------------------------------------- //
    // isPublicAddress: IPv4 and IPv6 classification
    // --------------------------------------------------------------------- //

    @Test
    fun `isPublicAddress allows globally routable IPv4 and IPv6 addresses`() {
        listOf(
            "1.1.1.1",
            "8.8.8.8",
            "93.184.216.34",
            "100.63.255.255",
            "100.128.0.0",
            "172.15.255.255",
            "172.32.0.0",
            "192.167.1.1",
            "198.17.255.255",
            "198.20.0.0",
            "2606:4700:4700::1111",
            "2001:4860:4860::8888",
        ).forEach { ip ->
            assertTrue("Expected $ip to be public", isPublicAddress(InetAddress.getByName(ip)))
        }
    }

    @Test
    fun `isPublicAddress rejects loopback, private, link-local, CGNAT, multicast, unspecified, ULA, and IPv4-mapped local addresses`() {
        listOf(
            "0.0.0.0",
            "0.1.2.3",
            "10.0.0.1",
            "100.64.0.1",
            "100.127.255.254",
            "127.0.0.1",
            "127.255.255.254",
            "169.254.0.1",
            "169.254.169.254",
            "172.16.0.1",
            "172.31.255.254",
            "192.0.0.1",
            "192.0.2.1",
            "192.168.1.1",
            "198.18.0.1",
            "198.51.100.1",
            "203.0.113.1",
            "224.0.0.1",
            "240.0.0.1",
            "255.255.255.255",
            "::",
            "::1",
            "fc00::1",
            "fd12:3456:789a::1",
            "fe80::1",
            "fec0::1",
            "ff02::1",
            "2001:db8::1",
            "2002:7f00:0001::1",
            "2002:0a00:0001::1",
            "64:ff9b::127.0.0.1",
            "64:ff9b::192.168.1.1",
            "64:ff9b:1::1",
            "::ffff:127.0.0.1",
            "::ffff:192.168.1.1",
            "::ffff:100.64.0.1",
        ).forEach { ip ->
            assertFalse("Expected $ip to be rejected", isPublicAddress(InetAddress.getByName(ip)))
        }

        // Raw 16-byte IPv4-mapped IPv6 addresses (Java's getByName converts ::ffff:x.x.x.x to Inet4Address)
        listOf(
            byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, -1, -1, 127, 0, 0, 1),
            byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, -1, -1, -64, -88, 1, 1),
            byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, -1, -1, 100, 64, 0, 1),
            byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, -1, -1, -87, -2, -87, -2),
        ).forEach { raw ->
            val mapped = Inet6Address.getByAddress("mapped.example", raw, -1)
            assertFalse("Expected raw IPv4-mapped ${mapped.hostAddress} to be rejected", isPublicAddress(mapped))
        }
    }

    // --------------------------------------------------------------------- //
    // PublicOnlyDns
    // --------------------------------------------------------------------- //

    @Test
    fun `PublicOnlyDns rejects empty, local, and mixed public-plus-private DNS answers`() {
        val publicAddr = InetAddress.getByName("93.184.216.34")
        val privateAddr = InetAddress.getByName("192.168.1.1")

        listOf(
            emptyList(),
            listOf(privateAddr),
            listOf(publicAddr, privateAddr),
            listOf(InetAddress.getByName("100.64.0.1")),
            listOf(InetAddress.getByName("fd00::1")),
        ).forEach { answer ->
            val dns = PublicOnlyDns(delegate = dnsOf { answer })
            try {
                dns.lookup("bad.example")
                fail("Expected UnknownHostException for $answer")
            } catch (_: UnknownHostException) {
                // expected
            }
        }

        val okDns = PublicOnlyDns(delegate = dnsOf { listOf(publicAddr) })
        assertEquals(listOf(publicAddr), okDns.lookup("good.example"))
    }

    // --------------------------------------------------------------------- //
    // OkHttpClient: loopback/private blocking, HTTPS-only redirects, pinning, cookies
    // --------------------------------------------------------------------- //

    @Test
    fun `client uses CookieJar NO_COOKIES and disables automatic redirects`() {
        val client = SearchThumbnailLoader.createOkHttpClient()
        assertEquals(CookieJar.NO_COOKIES, client.cookieJar)
        assertFalse(client.followRedirects)
        assertFalse(client.followSslRedirects)
    }

    @Test
    fun `blocks loopback and private IP targets without contacting the server`() {
        val server = startHttpsServer()
        server.enqueue(MockResponse().setBody("should-never-be-read"))

        val client = testClient()

        // Direct loopback URL
        try {
            client.newCall(Request.Builder().url(server.url("/thumb.png")).build()).execute().close()
            fail("Expected loopback thumbnail request to be blocked")
        } catch (_: UnknownHostException) {
            // expected
        }

        // Hostname resolving to RFC1918 private IP
        val privateClient = testClient(dns = dnsOf { listOf(InetAddress.getByName("192.168.1.1")) })
        try {
            privateClient.newCall(Request.Builder().url("https://router.example:${server.port}/thumb.png").build()).execute().close()
            fail("Expected private IP thumbnail request to be blocked")
        } catch (_: UnknownHostException) {
            // expected
        }

        assertEquals(0, server.requestCount)
    }

    @Test
    fun `blocks cleartext HTTP initial URLs without contacting the server`() {
        val httpServer = startHttpServer()
        httpServer.enqueue(MockResponse().setBody("cleartext"))

        val client = testClient(isPublic = { true })
        try {
            client.newCall(Request.Builder().url(httpServer.url("/thumb.png")).build()).execute().close()
            fail("Expected cleartext HTTP thumbnail request to be blocked")
        } catch (_: ProtocolException) {
            // expected
        }
        assertEquals(0, httpServer.requestCount)
    }

    @Test
    fun `blocks HTTPS to HTTP downgrade redirect without contacting the HTTP server`() {
        val httpsServer = startHttpsServer()
        val httpServer = startHttpServer()
        httpServer.enqueue(MockResponse().setBody("downgraded"))
        httpsServer.enqueue(
            MockResponse()
                .setResponseCode(302)
                .addHeader("Location", httpServer.url("/downgraded.png").toString()),
        )

        val loopback = InetAddress.getByName("127.0.0.1")
        val client = testClient(dns = dnsOf { listOf(loopback) }, isPublic = { true })

        try {
            client.newCall(Request.Builder().url("https://public.example:${httpsServer.port}/start.png").build()).execute().close()
            fail("Expected HTTPS-to-HTTP redirect to be blocked")
        } catch (_: ProtocolException) {
            // expected
        }

        assertEquals(1, httpsServer.requestCount)
        assertEquals(0, httpServer.requestCount)
    }

    @Test
    fun `blocks HTTPS redirect onto a host resolving to a local IP on the second hop`() {
        val publicServer = startHttpsServer()
        val localServer = startHttpsServer()
        localServer.enqueue(MockResponse().setBody("router-secret"))
        publicServer.enqueue(
            MockResponse()
                .setResponseCode(302)
                .addHeader("Location", "https://local.example:${localServer.port}/admin.png"),
        )

        val loopback = InetAddress.getByName("127.0.0.1")
        val privateIp = InetAddress.getByName("192.168.1.1")
        val dns = dnsOf { host ->
            when (host) {
                "public.example" -> listOf(loopback)
                "local.example" -> listOf(privateIp)
                else -> throw UnknownHostException(host)
            }
        }
        // Treat only the first hop's stand-in address as public; real isPublicAddress rejects privateIp.
        val client = testClient(dns = dns, isPublic = { it == loopback || isPublicAddress(it) })

        try {
            client.newCall(Request.Builder().url("https://public.example:${publicServer.port}/start.png").build()).execute().close()
            fail("Expected redirect to local host to be blocked")
        } catch (_: UnknownHostException) {
            // expected
        }

        assertEquals(1, publicServer.requestCount)
        assertEquals(0, localServer.requestCount)
    }

    @Test
    fun `blocks local addresses written as numbers, asked for or redirected to`() {
        // OkHttp never asks its Dns about a host that is already an address. 127.0.0.1 stands in for a public server.
        val loopback = InetAddress.getByName("127.0.0.1")
        val client = testClient(dns = dnsOf { listOf(loopback) }, isPublic = { it == loopback || isPublicAddress(it) })
        // 2130706434 is 127.0.0.2 written as one number
        for (host in listOf("127.0.0.2", "2130706434", "[::1]")) {
            val server = startHttpsServer()
            val local = "https://$host:${server.port}/admin.png"
            server.enqueue(MockResponse().setResponseCode(302).addHeader("Location", local))
            for ((url, reached) in listOf(local to 0, "https://public.example:${server.port}/start.png" to 1)) {
                try {
                    client.newCall(Request.Builder().url(url).build()).execute().close()
                    fail("Expected $host to be blocked, from $url")
                } catch (_: UnknownHostException) {
                    // expected: refused before connecting, which would fail differently
                }
                assertEquals("requests after $url", reached, server.requestCount)
            }
        }
    }

    @Test
    fun `allows up to three HTTPS redirects and rejects a fourth redirect`() {
        val server = startHttpsServer()
        val loopback = InetAddress.getByName("127.0.0.1")
        val client = testClient(dns = dnsOf { listOf(loopback) }, isPublic = { true })

        // Exactly 3 redirects -> succeeds
        server.enqueue(MockResponse().setResponseCode(302).addHeader("Location", "/hop1"))
        server.enqueue(MockResponse().setResponseCode(301).addHeader("Location", "/hop2"))
        server.enqueue(MockResponse().setResponseCode(307).addHeader("Location", "/hop3"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("ok-image"))

        client.newCall(Request.Builder().url("https://public.example:${server.port}/start").build()).execute().use { response ->
            assertEquals(200, response.code)
            assertEquals("ok-image", response.body?.string())
        }
        assertEquals(4, server.requestCount)

        // 4 redirects -> rejected
        repeat(4) { hop ->
            server.enqueue(MockResponse().setResponseCode(302).addHeader("Location", "/over-${hop + 1}"))
        }
        server.enqueue(MockResponse().setResponseCode(200).setBody("too-far"))

        try {
            client.newCall(Request.Builder().url("https://public.example:${server.port}/over-start").build()).execute().close()
            fail("Expected 4th redirect to be rejected")
        } catch (_: ProtocolException) {
            // expected
        }
        // Only the initial request + 3 followed hops (4 total) should have been sent; hop 4 target is never fetched.
        assertEquals(8, server.requestCount)
    }

    @Test
    fun `pins the verified DNS address at connect time without re-resolving`() {
        val server = startHttpsServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody("pinned-ok"))

        val loopback = InetAddress.getByName("127.0.0.1")
        val lookups = AtomicInteger(0)
        val dns = dnsOf { host ->
            if (host == "pinned.example") {
                if (lookups.incrementAndGet() == 1) listOf(loopback) else listOf(InetAddress.getByName("192.168.1.1"))
            } else {
                throw UnknownHostException(host)
            }
        }
        val client = testClient(dns = dns, isPublic = { it == loopback })

        client.newCall(Request.Builder().url("https://pinned.example:${server.port}/img.png").build()).execute().use { response ->
            assertEquals(200, response.code)
            assertEquals("pinned-ok", response.body?.string())
        }
        assertEquals("DNS should be resolved once and pinned for the connection", 1, lookups.get())
    }

    @Test
    fun `sends no Cookie header across redirects or subsequent requests`() {
        val server = startHttpsServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(302)
                .addHeader("Set-Cookie", "session=secret; Path=/; Secure")
                .addHeader("Location", "/final.png"),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Set-Cookie", "tracker=1; Path=/; Secure")
                .setBody("image-bytes"),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("second-image"))

        val loopback = InetAddress.getByName("127.0.0.1")
        val client = testClient(dns = dnsOf { listOf(loopback) }, isPublic = { true })

        val requestWithCookie = Request.Builder()
            .url("https://public.example:${server.port}/first.png")
            .header("Cookie", "injected=should-be-stripped")
            .build()
        client.newCall(requestWithCookie).execute().use { response ->
            assertEquals(200, response.code)
        }
        client.newCall(Request.Builder().url("https://public.example:${server.port}/again.png").build()).execute().use { response ->
            assertEquals(200, response.code)
        }

        val first = server.takeRequest()
        val redirected = server.takeRequest()
        val second = server.takeRequest()
        assertNull("Initial request must not carry Cookie header", first.getHeader("Cookie"))
        assertNull("Redirected hop must not carry Cookie header", redirected.getHeader("Cookie"))
        assertNull("Subsequent request must not carry stored Cookie header", second.getHeader("Cookie"))
    }
}
