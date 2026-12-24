package com.chaya.app.library

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** An account's ZIP listed and opened one file at a time, never unpacked whole, never outside its folder. */
class ZipContentsTest {

    private lateinit var dir: File
    private lateinit var zip: File
    private val picture = ByteArray(3000) { (it % 7).toByte() }
    private val video = ByteArray(5000) { (it % 11).toByte() }

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("chaya-zip").toFile()
        zip = File(dir, "someone.zip")
        ZipOutputStream(zip.outputStream()).use { out ->
            fun put(name: String, bytes: ByteArray?) {
                out.putNextEntry(ZipEntry(name))
                bytes?.let(out::write)
                out.closeEntry()
            }
            put("2026-10-01 first.jpg", picture)
            put("clips/", null)
            put("clips/2026-10-02 second.mp4", video)
            put("notes.txt", "hello".toByteArray())
            put("../escape.jpg", picture)
        }
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    @Test
    fun `the listing has every file in packing order, with its kind and size, and no folders`() {
        val items = ZipContents.list(zip)

        assertEquals(listOf("2026-10-01 first.jpg", "2026-10-02 second.mp4", "notes.txt", "escape.jpg"), items.map { it.name })
        assertEquals(listOf(FileKind.PICTURE, FileKind.VIDEO, null, FileKind.PICTURE), items.map { it.kind })
        assertEquals(5000L, items[1].size)
        assertEquals("clips/2026-10-02 second.mp4", items[1].path)
    }

    @Test
    fun `one file is taken out as it was packed, and taken out again only when it is missing`() {
        val out = File(dir, "out")
        val item = ZipContents.list(zip)[1]

        val file = ZipContents.extract(zip, item, out)

        assertArrayEquals(video, file.readBytes())
        assertEquals(File(out, "2026-10-02 second.mp4"), file)
        val sentinel = ByteArray(video.size) { 0x5a }
        file.writeBytes(sentinel)
        assertEquals(file, ZipContents.extract(zip, item, out))
        assertArrayEquals(sentinel, file.readBytes())
        assertTrue(file.delete())
        assertArrayEquals(video, ZipContents.extract(zip, item, out).readBytes())
        assertEquals(listOf("2026-10-02 second.mp4"), out.list()!!.toList())
    }

    @Test
    fun `a name that climbs out of the folder lands inside it`() {
        val out = File(dir, "out")
        val item = ZipContents.list(zip).single { it.path == "../escape.jpg" }

        val file = ZipContents.extract(zip, item, out)

        assertEquals(out.canonicalFile, file.canonicalFile.parentFile)
        assertArrayEquals(picture, file.readBytes())
        assertTrue(!File(dir, "escape.jpg").exists())
    }

    @Test
    fun `names are cut to their last part`() {
        assertEquals("a.jpg", ZipContents.safeName("x/y/a.jpg"))
        assertEquals("a.jpg", ZipContents.safeName("x\\a.jpg"))
        assertNull(ZipContents.safeName("x/.."))
        assertNull(ZipContents.safeName("x/"))
    }

    @Test
    fun `an oversized entry with a spoofed small size header is rejected and leaves no partial file`() {
        val spoofedZip = File(dir, "spoofed.zip")
        val payload = ByteArray(16 * 1024) { 0x41 }
        ZipOutputStream(spoofedZip.outputStream()).use { out ->
            out.putNextEntry(ZipEntry("bomb.jpg"))
            out.write(payload)
            out.closeEntry()
        }
        patchCentralDirectoryUncompressedSize(spoofedZip, claimedSize = 10)

        val item = ZipContents.list(spoofedZip).single()
        assertEquals(10L, item.size)

        val out = File(dir, "out")
        assertThrows(IOException::class.java) {
            ZipContents.extract(spoofedZip, item, out, maxBytes = 1024L)
        }
        assertTrue(out.list().orEmpty().isEmpty())
    }

    @Test
    fun `the default limit grows with a ZIP larger than 512 MiB so long account videos still open`() {
        assertEquals(ZipContents.MAX_ENTRY_BYTES, ZipContents.limitFor(zip))
        val big = File(dir, "big.zip")
        val bigLength = ZipContents.MAX_ENTRY_BYTES + 64L * 1024 * 1024
        java.io.RandomAccessFile(big, "rw").use { it.setLength(bigLength) }
        assertEquals(bigLength, ZipContents.limitFor(big))
    }

    @Test
    fun `an entry with unknown size is still bounded by inflated bytes and leaves no partial file`() {
        val out = File(dir, "out")
        val item = ZipContents.list(zip).single { it.name == "2026-10-02 second.mp4" }.copy(size = -1L)

        assertThrows(IOException::class.java) {
            ZipContents.extract(zip, item, out, maxBytes = 1024L)
        }
        assertTrue(out.list().orEmpty().isEmpty())
    }

    @Test
    fun `an entry whose decompressed size equals the limit succeeds, and cache hits respect the limit`() {
        val out = File(dir, "out")
        val item = ZipContents.list(zip).single { it.name == "2026-10-02 second.mp4" }

        val extracted = ZipContents.extract(zip, item, out, maxBytes = video.size.toLong())
        assertArrayEquals(video, extracted.readBytes())
        assertEquals(listOf("2026-10-02 second.mp4"), out.list()!!.toList())

        assertThrows(IOException::class.java) {
            ZipContents.extract(zip, item, out, maxBytes = video.size.toLong() - 1L)
        }
        assertFalse(File(out, "${item.name}.part").exists())
    }

    @Test
    fun `a corrupt compressed entry removes its partial file on failure`() {
        val corruptZip = File(dir, "corrupt.zip")
        val payload = ByteArray(128 * 1024) { ((it * 31) xor (it ushr 3)).toByte() }
        ZipOutputStream(corruptZip.outputStream()).use { out ->
            out.putNextEntry(ZipEntry("clip.mp4"))
            out.write(payload)
            out.closeEntry()
        }
        corruptFirstEntryPayload(corruptZip)

        val item = ZipContents.list(corruptZip).single()
        val out = File(dir, "out")
        assertThrows(IOException::class.java) {
            ZipContents.extract(corruptZip, item, out)
        }
        assertTrue(out.list().orEmpty().isEmpty())
    }

    @Test
    fun `a failed rename removes the leftover partial file`() {
        val out = File(dir, "out")
        val item = ZipContents.list(zip).first()
        val blockingDir = File(out, item.name)
        assertTrue(blockingDir.mkdirs())
        File(blockingDir, "occupied").writeText("keep")

        assertThrows(IOException::class.java) {
            ZipContents.extract(zip, item, out)
        }
        assertFalse(File(out, "${item.name}.part").exists())
    }

    @Test
    fun `a normal multi-chunk media file under the default limit extracts cleanly`() {
        val largeZip = File(dir, "large.zip")
        val largeMedia = ByteArray(256 * 1024 + 123) { ((it * 17) and 0xff).toByte() }
        ZipOutputStream(largeZip.outputStream()).use { out ->
            out.putNextEntry(ZipEntry("media/recording.mp4"))
            out.write(largeMedia)
            out.closeEntry()
        }
        val item = ZipContents.list(largeZip).single()
        val out = File(dir, "out")

        val extracted = ZipContents.extract(largeZip, item, out)

        assertEquals(512L * 1024 * 1024, ZipContents.MAX_ENTRY_BYTES)
        assertArrayEquals(largeMedia, extracted.readBytes())
        assertEquals(listOf("recording.mp4"), out.list()!!.toList())
    }

    private fun patchCentralDirectoryUncompressedSize(zipFile: File, claimedSize: Int) {
        val bytes = zipFile.readBytes()
        val cdOffset = findSignature(bytes, 0x50, 0x4b, 0x01, 0x02)
        assertTrue("central directory header not found", cdOffset >= 0)
        ByteBuffer.wrap(bytes, cdOffset + 24, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(claimedSize)
        zipFile.writeBytes(bytes)
    }

    private fun corruptFirstEntryPayload(zipFile: File) {
        val bytes = zipFile.readBytes()
        val lfhOffset = findSignature(bytes, 0x50, 0x4b, 0x03, 0x04)
        assertTrue("local file header not found", lfhOffset >= 0)
        val header = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val nameLen = header.getShort(lfhOffset + 26).toInt() and 0xffff
        val extraLen = header.getShort(lfhOffset + 28).toInt() and 0xffff
        val dataStart = lfhOffset + 30 + nameLen + extraLen
        for (i in 16 until 48) {
            bytes[dataStart + i] = (bytes[dataStart + i].toInt() xor 0xff).toByte()
        }
        zipFile.writeBytes(bytes)
    }

    private fun findSignature(bytes: ByteArray, b0: Int, b1: Int, b2: Int, b3: Int): Int {
        for (i in 0..bytes.size - 4) {
            if (bytes[i] == b0.toByte() &&
                bytes[i + 1] == b1.toByte() &&
                bytes[i + 2] == b2.toByte() &&
                bytes[i + 3] == b3.toByte()
            ) {
                return i
            }
        }
        return -1
    }
}
