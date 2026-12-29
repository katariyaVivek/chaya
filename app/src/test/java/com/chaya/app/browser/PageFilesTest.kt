package com.chaya.app.browser

import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Base64

/** A file a page saves: its name, its kind, and, for one the page made itself, its bytes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PageFilesTest {

    private val files = PageFiles()
    private val names = PageFileNames(
        extensionOf = { mapOf("video/mp4" to "mp4", "application/pdf" to "pdf")[it] },
        mimeTypeOf = { mapOf("mp4" to "video/mp4", "zip" to "application/zip")[it] },
    )

    private fun download(url: String, disposition: String? = null, mimeType: String? = null) =
        PageDownload(url, "https://site.example/", disposition, mimeType, null, asked = true, inEmptyTab = false, files = files)

    private fun nameOf(url: String, disposition: String? = null, mimeType: String? = null, offered: String? = null) =
        names.nameOf(download(url, disposition, mimeType), offered)

    @Test
    fun `the server's name comes before the page's, and that before the address's`() {
        val url = "https://cdn.example/files/My%20clip.mp4?token=1"
        assertEquals("Server.mp4", nameOf(url, "attachment; filename=\"Server.mp4\"", offered = "Page.mp4"))
        assertEquals("Page.mp4", nameOf(url, offered = "Page.mp4"))
        assertEquals("My clip.mp4", nameOf(url))
    }

    @Test
    fun `a name without an extension gets its kind's, and a name is never a path`() {
        assertEquals("get.mp4", nameOf("https://cdn.example/get?id=3", mimeType = "video/mp4; codecs=avc1"))
        assertEquals("v1.2 notes.pdf", nameOf("https://cdn.example/x", mimeType = "application/pdf", offered = "v1.2 notes"))
        assertEquals("passwd", nameOf("https://cdn.example/x", offered = "../../etc/passwd"))
        assertEquals("Download.mp4", nameOf("blob:https://site.example/1b2c", mimeType = "video/mp4"))
        assertEquals("Download", nameOf("https://cdn.example/"))
        assertEquals("100% done.mp4", nameOf("https://cdn.example/100% done.mp4"))
    }

    @Test
    fun `a server that calls everything a stream of bytes leaves it to the name`() {
        val bytes = download("https://cdn.example/a", mimeType = "application/octet-stream")
        assertEquals("video/mp4", names.mimeTypeOf(bytes, "a.MP4"))
        assertEquals("application/octet-stream", names.mimeTypeOf(bytes, "a.xyz"))
        assertEquals("application/pdf", names.mimeTypeOf(download("https://cdn.example/a", mimeType = "application/pdf"), "a.zip"))
    }

    @Test
    fun `the bytes in a data address are read, escaped or in base64`() {
        assertEquals("a b,c", String(PageFiles.bytesIn("data:text/plain,a%20b,c")!!))
        assertArrayEquals(byteArrayOf(-1, 0), PageFiles.bytesIn("data:application/x;base64,%2FwA%3D"))
        assertArrayEquals(byteArrayOf(-1, 65), PageFiles.bytesIn("data:application/x,%FFA"))
        assertNull(PageFiles.bytesIn("data:nothing"))
    }

    private fun offer(url: String, size: Int, say: (String) -> Unit = {}) =
        files.heard(JSONObject().put("t", "offer").put("id", 3).put("url", url).put("name", "Clip.mp4").put("size", size).toString(), say)

    private fun answer(ask: String, bytes: ByteArray) =
        files.heard(JSONObject().put("t", "piece").put("ask", ask).put("data", Base64.getEncoder().encodeToString(bytes)).toString()) {}

    @Test
    fun `the page's word for a file is found whether it came before WebView's or after`() = runTest {
        offer("blob:a", 1)
        assertEquals("Clip.mp4", files.offeredAt("blob:a", 100)?.name)

        val later = async { files.offeredAt("blob:b", 5_000) }
        launch { offer("blob:b", 1) }
        assertEquals(3L, later.await()?.id)
        assertNull("never offered", files.offeredAt("blob:c", 100))
    }

    @Test
    fun `a file is taken whole, a piece at a time, and then let go`() = runTest {
        val whole = ByteArray((PageFiles.PIECE_BYTES * 2 + 5).toInt()) { it.toByte() }
        val asked = mutableListOf<JSONObject>()
        offer("blob:a", whole.size) { text ->
            val ask = JSONObject(text)
            asked += ask
            if (!ask.has("at")) return@offer
            // What nobody asked for is not taken for the piece
            answer(ask.getString("ask") + "0", byteArrayOf(9))
            val at = ask.getInt("at")
            answer(ask.getString("ask"), whole.copyOfRange(at, at + ask.getInt("length")))
        }
        val out = ByteArrayOutputStream()
        files.copy(files.offeredAt("blob:a", 0)!!, out)
        assertArrayEquals(whole, out.toByteArray())
        assertEquals(4, asked.size)
        assertTrue(asked.last().getBoolean("done"))
    }

    @Test
    fun `a piece of another size, or a page that let the file go, ends it`() = runTest {
        offer("blob:a", 10) { text -> JSONObject(text).takeIf { it.has("at") }?.let { answer(it.getString("ask"), byteArrayOf(1)) } }
        assertTrue(runCatching { files.copy(files.offeredAt("blob:a", 0)!!, ByteArrayOutputStream()) }.exceptionOrNull() is IOException)

        offer("blob:b", 10) { text ->
            JSONObject(text).takeIf { it.has("at") }?.let { files.heard("""{"t":"gone","ask":"${it.getString("ask")}"}""") {} }
        }
        assertTrue(runCatching { files.copy(files.offeredAt("blob:b", 0)!!, ByteArrayOutputStream()) }.exceptionOrNull() is IOException)
    }

    @Test
    fun `another frame cannot end a file being saved, or put its own bytes in it`() = runTest {
        val numbers = mutableSetOf<String>()
        offer("blob:a", 4) { text ->
            val ask = JSONObject(text).takeIf { it.has("at") } ?: return@offer
            // An ad's frame, which hears nothing of this, tries every number it can count to
            for (guess in 0..200) {
                answer("$guess", "evil".toByteArray())
                files.heard("""{"t":"gone","ask":$guess}""") {}
            }
            numbers += ask.getString("ask")
            answer(ask.getString("ask"), "good".toByteArray())
        }
        val offer = files.offeredAt("blob:a", 0)!!
        repeat(2) {
            val out = ByteArrayOutputStream()
            files.copy(offer, out)
            assertEquals("good", out.toString())
        }
        assertEquals("a new one each time", 2, numbers.size)
        assertTrue("too long to guess: $numbers", numbers.all { it.length >= 32 })
    }

    @Test
    fun `originOf canonicalizes http and https origins and rejects opaque addresses`() {
        assertEquals("https://site.example", PageFiles.originOf("https://SITE.EXAMPLE:443/watch?v=1"))
        assertEquals("http://site.example", PageFiles.originOf("http://site.example:80/page"))
        assertEquals("https://site.example:8443", PageFiles.originOf("https://site.example:8443/page"))
        assertNull(PageFiles.originOf(null))
        assertNull(PageFiles.originOf(""))
        assertNull(PageFiles.originOf("null"))
        assertNull(PageFiles.originOf("about:blank"))
        assertNull(PageFiles.originOf("data:text/plain,hi"))
        assertNull(PageFiles.originOf("blob:https://site.example/1"))
    }

    @Test
    fun `cross-origin and subframe ChayaFiles messages are ignored and cannot evict main-frame offers`() = runTest {
        files.beginNavigation("https://site.example/watch")
        val mainOffer = JSONObject().put("t", "offer").put("id", 1).put("url", "https://cdn.example/f").put("name", "Real.mp4").put("size", -1).toString()
        files.heardFrom(mainOffer, sourceOrigin = "https://site.example", isMainFrame = true) {}

        // Cross-origin iframe and same-origin iframe both fail the main-frame / origin checks and cannot evict Real.mp4
        for (i in 1..20) {
            val spoof = JSONObject().put("t", "offer").put("id", i + 10).put("url", "https://cdn.example/f").put("name", "Spoof$i.apk").put("size", -1).toString()
            files.heardFrom(spoof, sourceOrigin = "https://evil.example", isMainFrame = false) {}
            files.heardFrom(spoof, sourceOrigin = "https://evil.example", isMainFrame = true) {}
            files.heardFrom(spoof, sourceOrigin = "https://site.example", isMainFrame = false) {}
            files.heardFrom(spoof, sourceOrigin = "https://site.example:8443", isMainFrame = true) {}
            files.heardFrom(spoof, sourceOrigin = "null", isMainFrame = true) {}
        }

        assertEquals("Real.mp4", files.offeredAt("https://cdn.example/f", 0)?.name)
    }

    @Test
    fun `navigating clears offers, resolves pending waiters with null, and rejects stale copies`() = runTest {
        files.beginNavigation("https://site.example/one")
        val offerJson = JSONObject().put("t", "offer").put("id", 1).put("url", "blob:https://site.example/1").put("name", "One.mp4").put("size", 4).toString()
        files.heardFrom(offerJson, sourceOrigin = "https://site.example", isMainFrame = true) {}
        val staleOffer = files.offeredAt("blob:https://site.example/1", 0)!!

        val waiter = async { files.offeredAt("blob:https://site.example/pending", 60_000) }
        testScheduler.runCurrent()

        files.beginNavigation("https://other.example/two")
        assertNull("pending waiter completes with null on navigation", waiter.await())
        assertNull("prior offer is cleared on navigation", files.offeredAt("blob:https://site.example/1", 0))
        assertTrue(
            "stale offer from outgoing document cannot be copied",
            runCatching { files.copy(staleOffer, ByteArrayOutputStream()) }.exceptionOrNull() is IOException,
        )

        // Outgoing origin cannot post into the new page
        files.heardFrom(offerJson, sourceOrigin = "https://site.example", isMainFrame = true) {}
        assertNull(files.offeredAt("blob:https://site.example/1", 0))

        // Navigating to about:blank clears active origin so no messages are accepted
        files.beginNavigation("about:blank")
        val twoJson = JSONObject().put("t", "offer").put("id", 2).put("url", "https://cdn.example/2").put("name", "Two.mp4").put("size", -1).toString()
        files.heardFrom(twoJson, sourceOrigin = "https://other.example", isMainFrame = true) {}
        assertNull(files.offeredAt("https://cdn.example/2", 0))
    }

    @Test
    fun `clear invalidates prior offers and waiters while keeping the page origin active`() = runTest {
        files.beginNavigation("https://site.example/page")
        val first = JSONObject().put("t", "offer").put("id", 1).put("url", "https://cdn.example/a").put("name", "Old.mp4").put("size", -1).toString()
        files.heardFrom(first, sourceOrigin = "https://site.example", isMainFrame = true) {}

        files.clear()
        assertNull(files.offeredAt("https://cdn.example/a", 0))

        val second = JSONObject().put("t", "offer").put("id", 2).put("url", "https://cdn.example/b").put("name", "New.mp4").put("size", -1).toString()
        files.heardFrom(second, sourceOrigin = "https://site.example", isMainFrame = true) {}
        assertEquals("New.mp4", files.offeredAt("https://cdn.example/b", 0)?.name)
    }
}
