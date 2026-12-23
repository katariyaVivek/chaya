package com.chaya.app.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.chaya.app.TestMedia
import com.chaya.app.subtitles.ClipExport
import com.chaya.app.subtitles.SubtitleLine
import com.chaya.app.ui.player.ClipExporter
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs

/** A clip saved by Media3 Transformer on the phone's own encoder, its subtitles drawn on, and its length read back. */
@RunWith(AndroidJUnit4::class)
class ClipExporterTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var workDir: File

    @Before
    fun setUp() {
        workDir = File(context.cacheDir, "clip-exporter-test").apply {
            deleteRecursively()
            mkdirs()
        }
    }

    @After
    fun tearDown() {
        if (::workDir.isInitialized) workDir.deleteRecursively()
    }

    @Test
    fun aShortClipIsSavedWithItsSubtitlesDrawnOnAndLastsAsLongAsTheClip() = runBlocking {
        val video = File(workDir, "clip-source.mp4").also { TestMedia.pictureOnly(it, frames = 45) }
        val plainOut = File(workDir, "clips/clip-plain.mp4")
        val out = File(workDir, "clips/clip-out.mp4")
        val lines = listOf(SubtitleLine(0, 1_200, "Hello there."), SubtitleLine(1_200, 3_000, "A second line,\nand its translation."))
        val progress = CopyOnWriteArrayList<Float>()
        ClipExporter.export(context, ClipExporter.Job(Uri.fromFile(video), 500, 2_000, emptyList(), sizeMb = null, out = plainOut)) {}
        ClipExporter.export(context, ClipExporter.Job(Uri.fromFile(video), 500, 2_000, lines, sizeMb = null, out = out)) { progress += it }
        val saved = TestMedia.inspect(out)
        assertTrue("a picture: ${saved.mimeTypes}", saved.trackOf("video/") >= 0)
        val length = saved.durationMs ?: 0
        assertTrue("1.5 s asked, $length ms saved", abs(length - 1_500) <= 250)
        assertTrue(progress.isNotEmpty() && progress.last() == 1f)

        var plainFrame: Bitmap? = null
        var subtitledFrame: Bitmap? = null
        try {
            plainFrame = frameAt(plainOut, 1_000_000L)
            subtitledFrame = frameAt(out, 1_000_000L)
            val meanDiff = lowerBandMeanChannelDiff(plainFrame, subtitledFrame)
            assertTrue("expected burned subtitles in lower band, mean channel diff was $meanDiff", meanDiff > 5.0)
        } finally {
            plainFrame?.recycle()
            subtitledFrame?.recycle()
        }
    }

    @Test
    fun aSizeToFitMakesTheFileNoBiggerThanAsked() = runBlocking {
        val video = File(workDir, "clip-source-fit.mp4").also {
            TestMedia.pictureOnly(it, frames = 65, fps = 10, width = 1280, height = 720)
        }
        val expectedFit = ClipExport.fit(1_000_000L, 6_000L, 1280, 720, sound = false)
        assertNotNull(expectedFit)
        assertEquals(960, expectedFit!!.width)
        assertEquals(540, expectedFit.height)
        assertTrue(
            "expected throttled bitrate ${expectedFit.video} < ${ClipExport.bitRate(1280, 720)}",
            expectedFit.video < ClipExport.bitRate(1280, 720),
        )

        val out = File(workDir, "clips/clip-fit.mp4")
        ClipExporter.export(context, ClipExporter.Job(Uri.fromFile(video), 0, 6_000, emptyList(), sizeMb = 1, out = out)) {}
        // 960 by 540 at most: smaller still where the phone's encoder overshoots and the clip is made again.
        val (width, height) = dimensionsOf(out)
        assertTrue("$width by $height", width <= 960 && height <= 540)
        assertTrue("${out.length()} bytes", out.length() in 1..1_000_000)
    }

    private fun frameAt(file: File, timeUs: Long): Bitmap {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            requireNotNull(
                retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST)
                    ?: retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC),
            ) { "could not decode frame at $timeUs us from ${file.name}" }
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun lowerBandMeanChannelDiff(first: Bitmap, second: Bitmap): Double {
        assertEquals(first.width, second.width)
        assertEquals(first.height, second.height)
        val width = first.width
        val bandTop = first.height * 2 / 3
        val bandHeight = first.height - bandTop
        val firstPixels = IntArray(width * bandHeight)
        val secondPixels = IntArray(width * bandHeight)
        first.getPixels(firstPixels, 0, width, 0, bandTop, width, bandHeight)
        second.getPixels(secondPixels, 0, width, 0, bandTop, width, bandHeight)
        var diffSum = 0L
        for (i in firstPixels.indices) {
            val a = firstPixels[i]
            val b = secondPixels[i]
            diffSum += abs(Color.red(a) - Color.red(b)) +
                abs(Color.green(a) - Color.green(b)) +
                abs(Color.blue(a) - Color.blue(b))
        }
        return diffSum.toDouble() / (firstPixels.size * 3)
    }

    private fun dimensionsOf(file: File): Pair<Int, Int> {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            val width = requireNotNull(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull())
            val height = requireNotNull(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull())
            val rotated = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull()?.let { it % 180 != 0 } == true
            if (rotated) height to width else width to height
        } finally {
            runCatching { retriever.release() }
        }
    }
}
