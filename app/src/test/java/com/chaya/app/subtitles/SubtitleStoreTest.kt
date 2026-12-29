package com.chaya.app.subtitles

import com.chaya.app.download.LocalHttpsTestHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** A site's subtitles fetched for a download, kept as SRT by download, read back, and deleted with it. */
class SubtitleStoreTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var store: SubtitleStore

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
        store = SubtitleStore(folder.newFolder("subtitles"))
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private val vtt = "WEBVTT\n\n00:00:01.000 --> 00:00:02.500\nHello there.\n\n00:00:03.000 --> 00:00:04.000\nGoodbye.\n"

    @Test
    fun `a site's subtitles are kept as SRT and read back by the download they belong to`() = runBlocking {
        server.enqueue(MockResponse().setBody(vtt))
        val source = SubtitleSource("en", server.url("/timedtext?lang=en").toString(), mapOf("Referer" to "https://www.youtube.com/"))

        assertTrue(store.save(12, source))

        val sent = server.takeRequest()
        assertEquals("https://www.youtube.com/", sent.getHeader("Referer"))
        val saved = store.load(12)!!
        assertEquals("en", saved.language)
        assertEquals(listOf("Hello there.", "Goodbye."), saved.lines.map { it.text })
        assertEquals(0, saved.lineAt(1500))
        assertNull(saved.lineAt(2700))
        assertTrue(store.has(12))
        assertNull(store.load(13))
    }

    @Test
    fun `nothing is kept when the site fails, answers no subtitles, or answers far too much`() = runBlocking {
        val url = server.url("/subs").toString()
        server.enqueue(MockResponse().setResponseCode(404))
        assertFalse(store.save(1, SubtitleSource("en", url)))
        server.enqueue(MockResponse().setBody("<html>Sign in</html>"))
        assertFalse(store.save(2, SubtitleSource("en", url)))
        server.enqueue(MockResponse().setBody(Buffer().write(ByteArray((SubtitleStore.MAX_BYTES + 10).toInt()) { 'a'.code.toByte() })))
        assertFalse(store.save(3, SubtitleSource("en", url)))
        // An address that is not one, and a language that would name another file
        assertFalse(store.save(4, SubtitleSource("en", "not an address")))
        server.enqueue(MockResponse().setBody(vtt))
        assertFalse(store.save(5, SubtitleSource("../en", url)))
        listOf(1L, 2, 3, 4, 5).forEach { assertNull(store.load(it)) }
    }

    @Test
    fun `a deleted download's subtitles go with it, and no other's`() = runBlocking {
        server.enqueue(MockResponse().setBody(vtt))
        server.enqueue(MockResponse().setBody(vtt))
        store.save(7, SubtitleSource("en", server.url("/a").toString()))
        store.save(70, SubtitleSource("fr", server.url("/b").toString()))

        store.forget(7)

        assertNull(store.load(7))
        assertEquals("fr", store.load(70)?.language)
    }

    @Test
    fun `a sign-in cookie goes only to the video's own site`() {
        val headers = mapOf("Cookie" to "SID=1", "User-Agent" to "Chaya")
        assertEquals(headers, SubtitleStore.headersFor("https://www.youtube.com/api/timedtext", "https://www.youtube.com/v", headers))
        assertEquals(
            mapOf("User-Agent" to "Chaya"),
            SubtitleStore.headersFor("https://subs.example/en.vtt", "https://rr1.googlevideo.com/v", headers),
        )
    }

    @Test
    fun `an authorization goes only to the video's own origin, as on Windows`() {
        val headers = mapOf(
            "Cookie" to "SID=1",
            "authorization" to "Bearer token",
            "Proxy-Authorization" to "Basic abc",
            "User-Agent" to "Chaya",
        )
        val file = "https://media.example/v.mp4"
        assertEquals(headers, SubtitleStore.headersFor("https://media.example/en.vtt", file, headers))
        val withoutSignIn = mapOf("User-Agent" to "Chaya")
        // Another host, the same host over plain HTTP, the same host on another port
        assertEquals(withoutSignIn, SubtitleStore.headersFor("https://subs.example/en.vtt", file, headers))
        assertEquals(withoutSignIn, SubtitleStore.headersFor("http://media.example/en.vtt", file, headers))
        assertEquals(withoutSignIn, SubtitleStore.headersFor("https://media.example:8443/en.vtt", file, headers))
        assertEquals(withoutSignIn, SubtitleStore.headersFor("not a url", file, headers))
    }

    @Test
    fun `credential headers are still stripped cross-origin under Turkish locale`() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr"))
            val headers = mapOf(
                "COOKIE" to "SID=1",
                "AUTHORIZATION" to "Bearer token",
                "PROXY-AUTHORIZATION" to "Basic abc",
                "User-Agent" to "Chaya",
            )
            val file = "https://media.example/v.mp4"
            assertEquals(headers, SubtitleStore.headersFor("https://media.example/en.vtt", file, headers))
            assertEquals(
                mapOf("User-Agent" to "Chaya"),
                SubtitleStore.headersFor("https://subs.example/en.vtt", file, headers),
            )
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test
    fun `chapters are kept beside the subtitles, need two to be kept, and go when the download does`() {
        val chapters = listOf(Chapter(0, 30_000, "Intro"), Chapter(30_000, 90_000, "The answer"))

        assertTrue(store.saveChapters(7, chapters))
        assertEquals(chapters, store.loadChapters(7))
        // Chapters are not subtitles
        assertFalse(store.has(7))
        assertNull(store.load(7))
        assertFalse(store.saveChapters(8, chapters.take(1)))
        assertTrue(store.loadChapters(8).isEmpty())

        store.forget(7)

        assertTrue(store.loadChapters(7).isEmpty())
    }

    @Test
    fun `word timestamps are saved atomically in sidecar json and deleted with subtitles or download`() {
        val words = listOf(SubtitleWord("Hello", 100, 500), SubtitleWord("there.", 600, 1_100))
        assertTrue(store.saveWords(12, words))
        assertTrue(store.hasWords(12))
        assertEquals(words, store.loadWords(12))
        assertFalse("empty list removes sidecar", store.saveWords(13, emptyList()))
        assertFalse(store.hasWords(13))

        store.write(12, "12.en.srt", Subtitles.toSrt(listOf(SubtitleLine(100, 1_100, "Hello there."))))
        assertTrue(store.forgetSubtitles(12))
        assertFalse(store.hasWords(12))
        assertTrue(store.loadWords(12).isEmpty())

        assertTrue(store.saveWords(14, words))
        store.forget(14)
        assertFalse(store.hasWords(14))
    }

    @Test
    fun `same-origin HTTPS redirect preserves Cookie and saves subtitles`() = runBlocking {
        val httpsServer = MockWebServer().apply {
            useHttps(LocalHttpsTestHelper.serverSocketFactory, false)
            start()
        }
        val tlsStore = SubtitleStore(folder.newFolder("subtitles-https"), LocalHttpsTestHelper.clientBuilder().build())
        try {
            httpsServer.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/final.vtt"))
            httpsServer.enqueue(MockResponse().setBody(vtt))

            val source = SubtitleSource(
                "en",
                httpsServer.url("/start.vtt").toString(),
                mapOf("Cookie" to "SID=secret", "User-Agent" to "Chaya"),
            )
            assertTrue(tlsStore.save(30, source))
            assertEquals(listOf("Hello there.", "Goodbye."), tlsStore.load(30)?.lines?.map { it.text })

            httpsServer.takeRequest()
            val followed = httpsServer.takeRequest()
            assertEquals("SID=secret", followed.getHeader("Cookie"))
            assertEquals("Chaya", followed.getHeader("User-Agent"))
        } finally {
            httpsServer.shutdown()
        }
    }

    @Test
    fun `cross-host redirect strips Cookie while still saving subtitles`() = runBlocking {
        val otherServer = MockWebServer().apply { start() }
        try {
            val otherUrl = otherServer.url("/cdn.vtt").toString().replace("localhost", "127.0.0.1")
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", otherUrl))
            otherServer.enqueue(MockResponse().setBody(vtt))

            val source = SubtitleSource(
                "en",
                server.url("/subs.vtt").toString(),
                mapOf("Cookie" to "SID=secret", "User-Agent" to "Chaya"),
            )
            assertTrue(store.save(31, source))
            assertEquals(listOf("Hello there.", "Goodbye."), store.load(31)?.lines?.map { it.text })

            assertEquals("SID=secret", server.takeRequest().getHeader("Cookie"))
            val cdnRequest = otherServer.takeRequest()
            assertNull("Cookie must be stripped on cross-host redirect", cdnRequest.getHeader("Cookie"))
            assertEquals("Chaya", cdnRequest.getHeader("User-Agent"))
        } finally {
            otherServer.shutdown()
        }
    }

    @Test
    fun `HTTPS-to-HTTP downgrade redirect strips Cookie while saving subtitles`() = runBlocking {
        val httpsServer = MockWebServer().apply {
            useHttps(LocalHttpsTestHelper.serverSocketFactory, false)
            start()
        }
        val tlsStore = SubtitleStore(folder.newFolder("subtitles-downgrade"), LocalHttpsTestHelper.clientBuilder().build())
        try {
            httpsServer.enqueue(MockResponse().setResponseCode(302).setHeader("Location", server.url("/plain.vtt").toString()))
            server.enqueue(MockResponse().setBody(vtt))

            val source = SubtitleSource(
                "en",
                httpsServer.url("/secure.vtt").toString(),
                mapOf("Cookie" to "SID=secret", "User-Agent" to "Chaya"),
            )
            assertTrue(tlsStore.save(32, source))
            assertEquals(listOf("Hello there.", "Goodbye."), tlsStore.load(32)?.lines?.map { it.text })

            assertEquals("SID=secret", httpsServer.takeRequest().getHeader("Cookie"))
            val plainRequest = server.takeRequest()
            assertNull("Cookie must never be sent over HTTP downgrade", plainRequest.getHeader("Cookie"))
            assertEquals("Chaya", plainRequest.getHeader("User-Agent"))
        } finally {
            httpsServer.shutdown()
        }
    }

    @Test
    fun `redirect loop exceeding hop limit or non-HTTP scheme saves nothing`() = runBlocking {
        for (i in 1..12) {
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/loop-$i"))
        }
        assertFalse(store.save(33, SubtitleSource("en", server.url("/loop-0").toString())))
        assertNull(store.load(33))

        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "file:///etc/passwd"))
        assertFalse(store.save(34, SubtitleSource("en", server.url("/bad-scheme").toString())))
        assertNull(store.load(34))
    }

    @Test
    fun `writeTextAtomically creates missing parent directories and writes UTF-8 text`() {
        val target = File(folder.root, "nested/sub/12.en.srt")
        val content = "1\n00:00:01,000 --> 00:00:02,000\nCafé — 日本語\n"

        assertTrue(writeTextAtomically(target, content))
        assertTrue(target.isFile)
        assertEquals(content, target.readText(Charsets.UTF_8))
        assertFalse(File(target.parentFile, "${target.name}.part").exists())
    }

    @Test
    fun `writeTextAtomically replaces an existing target without leaving a part file`() {
        val target = File(folder.newFolder("replace"), "12.clips.json")
        assertTrue(writeTextAtomically(target, """{"clips":[1]}"""))
        assertTrue(writeTextAtomically(target, """{"clips":[2]}"""))

        assertEquals("""{"clips":[2]}""", target.readText(Charsets.UTF_8))
        assertFalse(File(target.parentFile, "${target.name}.part").exists())
    }

    @Test
    fun `writeTextAtomically deletes the part file and returns false when rename fails`() {
        val dir = folder.newFolder("rename-fail")
        val targetAsDirectory = File(dir, "12.chapters").apply { mkdir() }
        val part = File(dir, "${targetAsDirectory.name}.part")

        assertFalse(writeTextAtomically(targetAsDirectory, "00:00 Intro"))
        assertTrue(targetAsDirectory.isDirectory)
        assertFalse("part file must be deleted when renameTo fails", part.exists())
    }

    @Test
    fun `writeTextAtomically returns false on IO errors`() {
        val fileAsParent = folder.newFile("not-a-directory")
        val target = File(fileAsParent, "12.partial.json")

        assertFalse(writeTextAtomically(target, "{}"))
        assertFalse(target.exists())
    }

    @Test
    fun `cancelling save aborts the in-flight HTTP call and writes no file`() = runBlocking {
        val requestArrived = CountDownLatch(1)
        val releaseResponse = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requestArrived.countDown()
                releaseResponse.await(10, TimeUnit.SECONDS)
                return MockResponse().setBody(vtt)
            }
        }
        try {
            val job = launch(Dispatchers.IO) {
                store.save(40, SubtitleSource("en", server.url("/slow.vtt").toString()))
            }
            assertTrue("request arrived at server", requestArrived.await(5, TimeUnit.SECONDS))

            job.cancel()
            withTimeout(5_000) { job.join() }

            releaseResponse.countDown()
            assertFalse(store.has(40))
            assertNull(store.load(40))
        } finally {
            releaseResponse.countDown()
        }
    }

    @Test
    fun `save does not write when shouldWrite returns false`() = runBlocking {
        server.enqueue(MockResponse().setBody(vtt))

        assertFalse(store.save(41, SubtitleSource("en", server.url("/ok.vtt").toString()), shouldWrite = { false }))
        assertFalse(store.has(41))
        assertNull(store.load(41))
    }
}
