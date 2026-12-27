package com.chaya.app.library

import com.chaya.app.SharedFixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class FileRiskTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val parityFixture = SharedFixtures.load("risk-parity.json")

    private fun expectedRisk(label: String): FileRisk? = when (label) {
        "none" -> null
        "program" -> FileRisk.APP
        "disguised" -> FileRisk.DISGUISED
        else -> error("Unknown expected risk '$label'")
    }

    private fun assertParityFixture() {
        for (ext in parityFixture.strList("programs")) {
            assertEquals("File.$ext", FileRisk.APP, FileRisk.of("File.$ext", null, null))
            assertNull("extensionless $ext", FileRisk.of(ext, null, null))
            assertEquals("Film.mp4.$ext", FileRisk.DISGUISED, FileRisk.of("Film.mp4.$ext", null, null))
        }
        for (case in parityFixture.objList("cases")) {
            val name = case.str("name")
            assertEquals(name, expectedRisk(case.str("expected")), FileRisk.of(name, null, null))
        }
    }

    private fun file(bytes: ByteArray): File = folder.newFile().apply { writeBytes(bytes) }

    private fun zip(entry: String): File = folder.newFile().apply {
        ZipOutputStream(outputStream()).use {
            it.putNextEntry(ZipEntry(entry))
            it.write(1)
        }
    }

    private fun windowsProgram() = ByteArray(128).also {
        "MZ".toByteArray().copyInto(it)
        it[60] = 100
        "PE".toByteArray().copyInto(it, 100)
    }

    @Test
    fun `what people save is no risk`() {
        val text = file("MZ is how this text begins, and it goes on for more than sixty-four letters, as texts do.".toByteArray())
        listOf("Film.mp4", "Song.mp3", "Report v1.2.pdf", "Notes", "Film.apk.mp4", "apk").forEach { assertNull(it, FileRisk.of(it, null, text)) }
        assertNull(FileRisk.of("Pictures.zip", "application/zip", zip("1.jpg")))
        assertNull(FileRisk.of("Broken.zip", null, file("PK and no more".toByteArray())))
        assertNull(FileRisk.of("Empty.mp4", "video/mp4", file(ByteArray(0))))
        assertNull(FileRisk.of("Gone.mp4", "video/mp4", File(folder.root, "gone")))
        assertNull(FileRisk.of("Moved.mp4", "video/mp4", null))
    }

    @Test
    fun `an app is told by its name`() {
        listOf("Chaya.apk", "SETUP.EXE", "Setup v1.2.msi", "Setup.exe. .", "App.xapk").forEach { assertEquals(it, FileRisk.APP, FileRisk.of(it, null, null)) }
    }

    @Test
    fun `an app named as something else is disguised`() {
        listOf("Film.mp4.apk", "Film.MP4      .exe", "Book.pdf.js", "Film\u202e4pm.apk").forEach { assertEquals(it, FileRisk.DISGUISED, FileRisk.of(it, null, null)) }
        listOf(zip("AndroidManifest.xml"), file(windowsProgram()), file("\u007fELF and more".toByteArray())).forEach {
            assertEquals(FileRisk.DISGUISED, FileRisk.of("Film.mp4", "video/mp4", it))
        }
        // What the server called it is what Android would open it as
        assertEquals(FileRisk.DISGUISED, FileRisk.of("Film.mp4", "application/vnd.android.package-archive", null))
    }

    @Test
    fun `shared parity fixture matches`() {
        assertParityFixture()
    }

    @Test
    fun `shared parity fixture matches under Turkish locale`() {
        val previous = Locale.getDefault()
        Locale.setDefault(Locale.forLanguageTag("tr-TR"))
        try {
            assertParityFixture()
        } finally {
            Locale.setDefault(previous)
        }
    }
}
