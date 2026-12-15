package com.chaya.app.ui.player

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.core.graphics.createBitmap
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import com.chaya.app.subtitles.CaptionLook
import com.chaya.app.subtitles.CaptionLooks
import com.chaya.app.subtitles.SubtitleLine
import com.chaya.app.subtitles.SubtitleWord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * Robolectric rendering tests for [SubtitleBurn]: verifies all seven caption looks, yellow accent pixels on active
 * words, edited-line static fallback, bilingual layout, and zero per-frame bitmap allocations for Karaoke & Pop.
 */
@androidx.annotation.OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SubtitleBurnTest {

    private val lines = listOf(SubtitleLine(1_000, 4_000, "Hello world today."))
    private val words = listOf(
        SubtitleWord("Hello", 1_200, 1_800),
        SubtitleWord("world", 2_000, 2_800),
        SubtitleWord("today.", 3_000, 3_800),
    )

    private fun countMatchingPixels(bitmap: Bitmap, predicate: (Int) -> Boolean): Int {
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        var count = 0
        for (px in pixels) {
            if (predicate(px)) count++
        }
        return count
    }

    private fun isAccentYellow(px: Int): Boolean {
        if (Color.alpha(px) < 128) return false
        val r = Color.red(px)
        val g = Color.green(px)
        val b = Color.blue(px)
        // Accent yellow is #FFE45C (high red & green, noticeably lower blue)
        return r > 200 && g > 180 && b < 140
    }

    private fun isOpaque(px: Int): Boolean = Color.alpha(px) > 20

    @Test
    fun `all seven styles render visible pixels and word styles light active words in yellow`() {
        for (look in CaptionLook.entries) {
            val cues = CaptionLooks.cues(lines, translated = null, words = words, look = look, start = 1_000, end = 4_000)
            val burn = SubtitleBurn(cues, look).apply { configure(Size(640, 360)) }

            // Before first word starts (clip ms = 100 -> video ms = 1100 < 1200)
            val beforeWord = burn.getBitmap(100_000L)
            assertTrue("${look.label} draws pixels before first word", countMatchingPixels(beforeWord, ::isOpaque) > 0)
            assertEquals(
                "${look.label} has no yellow before first word",
                0,
                countMatchingPixels(beforeWord, ::isAccentYellow),
            )

            // During second word ("world" is clip ms 1000..1800 -> test at 1400ms)
            val duringWord = burn.getBitmap(1_400_000L)
            assertTrue("${look.label} draws pixels during word", countMatchingPixels(duringWord, ::isOpaque) > 0)
            val yellowCount = countMatchingPixels(duringWord, ::isAccentYellow)
            if (look.byWord) {
                assertTrue("${look.label} must show yellow accent on active word (got $yellowCount)", yellowCount > 0)
            } else {
                assertEquals("${look.label} static look should have no yellow", 0, yellowCount)
            }
            burn.release()
        }
    }

    @Test
    fun `karaoke and pop reuse a single bitmap allocation across continuous frames`() {
        for (look in listOf(CaptionLook.KARAOKE, CaptionLook.POP)) {
            val cues = CaptionLooks.cues(lines, translated = null, words = words, look = look, start = 1_000, end = 4_000)
            val burn = SubtitleBurn(cues, look).apply { configure(Size(640, 360)) }

            val frame1 = burn.getBitmap(1_100_000L)
            val frame2 = burn.getBitmap(1_200_000L)
            val frame3 = burn.getBitmap(1_300_000L)

            assertSame("${look.label} must reuse single Bitmap buffer", frame1, frame2)
            assertSame("${look.label} must reuse single Bitmap buffer", frame2, frame3)
            burn.release()
        }
    }

    @Test
    fun `edited line falls back to static rendering without yellow while bilingual draws translation below`() {
        val editedLines = listOf(SubtitleLine(1_000, 4_000, "Changed words today."))
        val editedCues = CaptionLooks.cues(editedLines, translated = null, words = words, look = CaptionLook.HIGHLIGHT, start = 1_000, end = 4_000)
        val editedBurn = SubtitleBurn(editedCues, CaptionLook.HIGHLIGHT).apply { configure(Size(640, 360)) }
        val editedFrame = editedBurn.getBitmap(1_400_000L)
        assertTrue(countMatchingPixels(editedFrame, ::isOpaque) > 0)
        assertEquals("edited line has no yellow animation", 0, countMatchingPixels(editedFrame, ::isAccentYellow))
        editedBurn.release()

        // Bilingual cue: primary animated above, static translation below
        val bilingualCues = CaptionLooks.cues(
            lines,
            translated = listOf("Bonjour le monde aujourd'hui."),
            words = words,
            look = CaptionLook.HIGHLIGHT,
            start = 1_000,
            end = 4_000,
        )
        val bilingualBurn = SubtitleBurn(bilingualCues, CaptionLook.HIGHLIGHT).apply { configure(Size(640, 360)) }
        val bilingualFrame = bilingualBurn.getBitmap(1_400_000L)
        // Find lowest yellow pixel (primary) and lowest opaque pixel (translation)
        var lowestYellowY = -1
        var lowestOpaqueY = -1
        for (y in 0 until bilingualFrame.height) {
            for (x in 0 until bilingualFrame.width) {
                val px = bilingualFrame.getPixel(x, y)
                if (isOpaque(px)) lowestOpaqueY = maxOf(lowestOpaqueY, y)
                if (isAccentYellow(px)) lowestYellowY = maxOf(lowestYellowY, y)
            }
        }
        assertTrue("primary must have yellow pixels", lowestYellowY > 0)
        assertTrue("translation must render below animated primary ($lowestOpaqueY > $lowestYellowY)", lowestOpaqueY > lowestYellowY + 8)

        val dumpPath = System.getProperty("chaya.dumpCaptionsPath")
        if (!dumpPath.isNullOrBlank()) {
            val cols = 2
            val rows = 4
            val w = 640
            val h = 220
            val sheet = createBitmap(w * cols, h * rows)
            val canvas = Canvas(sheet)
            canvas.drawColor(Color.rgb(20, 20, 24))
            val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(180, 180, 185)
                textSize = 20f
            }
            val divider = Paint().apply { color = Color.rgb(48, 48, 54); strokeWidth = 2f }
            val panels: List<Pair<String, Bitmap>> = CaptionLook.entries.map { look ->
                val c = CaptionLooks.cues(lines, null, words, look, 1_000, 4_000)
                val b = SubtitleBurn(c, look).apply { configure(Size(w, h)) }
                val bmp = b.getBitmap(1_400_000L).copy(Bitmap.Config.ARGB_8888, false)
                b.release()
                look.label to bmp
            } + ("Highlight (bilingual)" to run {
                val b = SubtitleBurn(bilingualCues, CaptionLook.HIGHLIGHT).apply { configure(Size(w, h)) }
                val bmp = b.getBitmap(1_400_000L).copy(Bitmap.Config.ARGB_8888, false)
                b.release()
                bmp
            })
            panels.forEachIndexed { idx, (label, bmp) ->
                val gx = (idx % cols) * w
                val gy = (idx / cols) * h
                canvas.drawBitmap(bmp, gx.toFloat(), gy.toFloat(), null)
                canvas.drawText(label, gx + 16f, gy + 30f, labelPaint)
                canvas.drawRect(gx.toFloat(), gy.toFloat(), (gx + w).toFloat(), (gy + h).toFloat(), Paint(divider).apply { style = Paint.Style.STROKE })
                bmp.recycle()
            }
            File(dumpPath).outputStream().use { out -> sheet.compress(Bitmap.CompressFormat.PNG, 100, out) }
            sheet.recycle()
        }
        bilingualBurn.release()
    }
}
