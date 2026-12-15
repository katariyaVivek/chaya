package com.chaya.app.streaming

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

@androidx.annotation.OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OriginScopedHttpDataSourceTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
    }

    private fun readAll(dataSource: OriginScopedHttpDataSource, dataSpec: DataSpec): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        try {
            dataSource.open(dataSpec)
            val buffer = ByteArray(1024)
            while (true) {
                val read = dataSource.read(buffer, 0, buffer.size)
                if (read == C.RESULT_END_OF_INPUT) break
                out.write(buffer, 0, read)
            }
        } finally {
            dataSource.close()
        }
        return out.toByteArray()
    }

    @Test
    fun sameOriginRedirectPreservesCookieAndUpdatesFinalUri() {
        val cookiesByPath = CopyOnWriteArrayList<Pair<String, String?>>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                cookiesByPath += path to request.getHeader("Cookie")
                return when (path) {
                    "/start" -> MockResponse().setResponseCode(302).addHeader("Location", "/final")
                    "/final" -> MockResponse().setResponseCode(200).setBody("ok")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()

        val startUrl = server.url("/start").toString()
        val factory = OriginScopedHttpDataSource.Factory.forOrigin(
            manifestUrl = startUrl,
            headers = StreamHeaders.forRequest(userAgent = "chaya-test", cookies = "sid=same", referer = null),
        )
        val dataSource = factory.createDataSource()

        val body = readAll(dataSource, DataSpec(Uri.parse(startUrl)))

        assertEquals("ok", body.decodeToString())
        assertEquals(
            listOf("/start" to "sid=same", "/final" to "sid=same"),
            cookiesByPath.toList(),
        )
    }

    @Test
    fun httpsToHttpDowngradeRedirectStripsCookieAndNeverReattachesOnReupgrade() {
        val httpCookies = CopyOnWriteArrayList<String?>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                httpCookies += request.getHeader("Cookie")
                return MockResponse()
                    .setResponseCode(302)
                    .addHeader("Location", "https://secure.example/after-downgrade")
            }
        }
        server.start()

        val httpDowngradeUrl = server.url("/downgraded").toString()
        val httpsSeen = CopyOnWriteArrayList<Pair<String, String?>>()

        val interceptor = Interceptor { chain ->
            val req = chain.request()
            if (req.url.host == "secure.example") {
                httpsSeen += req.url.encodedPath to req.header("Cookie")
                when (req.url.encodedPath) {
                    "/start" -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(302)
                        .message("Found")
                        .header("Location", httpDowngradeUrl)
                        .body(ByteArray(0).toResponseBody(null))
                        .build()
                    "/after-downgrade" -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body("done".toResponseBody("text/plain".toMediaType()))
                        .build()
                    else -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(404)
                        .message("Not Found")
                        .body(ByteArray(0).toResponseBody(null))
                        .build()
                }
            } else {
                chain.proceed(req)
            }
        }

        val client = OriginScopedHttpDataSource.Factory.newClient {
            addInterceptor(interceptor)
        }
        val headers = StreamHeaders.forRequest(
            userAgent = "chaya-test",
            cookies = "sid=https-secret",
            referer = "https://secure.example/player",
        )
        val allowedOrigin = StreamHeaders.originOf("https://secure.example/start")
        val dataSource = OriginScopedHttpDataSource(
            client = client,
            resolveHeadersForOrigin = { origin -> if (origin == allowedOrigin) headers else null },
            fallbackNonCookieHeaders = { headers.nonCookieHeaders },
        )

        val body = readAll(dataSource, DataSpec(Uri.parse("https://secure.example/start")))

        assertEquals("done", body.decodeToString())
        assertEquals(listOf<String?>(null), httpCookies.toList())
        assertEquals(
            listOf("/start" to "sid=https-secret", "/after-downgrade" to null),
            httpsSeen.toList(),
        )
    }

    @Test
    fun redirectLoopCappedAtFiveHops() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val hop = request.path.orEmpty().removePrefix("/r").toIntOrNull() ?: 0
                return MockResponse().setResponseCode(302).addHeader("Location", "/r${hop + 1}")
            }
        }
        server.start()

        val startUrl = server.url("/r0").toString()
        val dataSource = OriginScopedHttpDataSource.Factory.forOrigin(
            manifestUrl = startUrl,
            headers = StreamRequestHeaders(),
        ).createDataSource()

        try {
            dataSource.open(DataSpec(Uri.parse(startUrl)))
            fail("Expected HttpDataSourceException for >5 redirects")
        } catch (e: HttpDataSource.HttpDataSourceException) {
            assertTrue("unexpected message: ${e.message}", e.message.orEmpty().contains("Too many redirects"))
        } finally {
            dataSource.close()
        }
    }

    @Test
    fun byteRangeRequestHandles206PartialContentAnd200Fallback() {
        val fullPayload = ByteArray(64) { it.toByte() }
        val seenRanges = CopyOnWriteArrayList<String?>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                seenRanges += request.getHeader("Range")
                return when (request.path) {
                    "/partial" -> {
                        val slice = fullPayload.copyOfRange(10, 26)
                        MockResponse()
                            .setResponseCode(206)
                            .addHeader("Content-Range", "bytes 10-25/64")
                            .setBody(Buffer().write(slice))
                    }
                    "/full" -> MockResponse()
                        .setResponseCode(200)
                        .setBody(Buffer().write(fullPayload))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()

        val factory = OriginScopedHttpDataSource.Factory.forOrigin(
            manifestUrl = server.url("/partial").toString(),
            headers = StreamRequestHeaders(),
        )

        val partialData = readAll(
            factory.createDataSource(),
            DataSpec.Builder()
                .setUri(server.url("/partial").toString())
                .setPosition(10)
                .setLength(16)
                .build(),
        )
        assertArrayEquals(fullPayload.copyOfRange(10, 26), partialData)

        val fallbackData = readAll(
            factory.createDataSource(),
            DataSpec.Builder()
                .setUri(server.url("/full").toString())
                .setPosition(10)
                .setLength(16)
                .build(),
        )
        assertArrayEquals(fullPayload.copyOfRange(10, 26), fallbackData)
        assertEquals(listOf("bytes=10-25", "bytes=10-25"), seenRanges.toList())
        assertNull(factory.createDataSource().uri)
    }
}
