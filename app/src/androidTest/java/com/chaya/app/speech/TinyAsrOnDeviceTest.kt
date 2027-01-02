package com.chaya.app.speech

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.chaya.app.ui.player.ClipMedia
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * TinyASR on a real Android: its Hindi model fetched (from CI's local model cache or Hugging Face) and checked against
 * its pinned sums, unpacked, and a sentence read in Hindi (assets/hindi.m4a, from FLEURS, CC BY 4.0) decoded by the
 * phone, heard and cut into lines. How long it took goes to logcat under ChayaDevice.
 */
@RunWith(AndroidJUnit4::class)
class TinyAsrOnDeviceTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val assets = InstrumentationRegistry.getInstrumentation().context.assets

    @After
    fun tearDown() {
        TinyAsr.release()
        File(context.filesDir, "speech").deleteRecursively()
        File(context.cacheDir, "hindi.m4a").delete()
    }

    private fun sound(name: String): FloatArray {
        val sample = File(context.cacheDir, name)
        assets.open(name).use { input -> sample.outputStream().use { input.copyTo(it) } }
        val pieces = mutableListOf<FloatArray>()
        var sound: Sound16k? = null
        ClipMedia.decodePcm(context, Uri.fromFile(sample), onFormat = { rate, channels ->
            sound = Sound16k(rate, channels) { samples, _ -> pieces += samples }
        }) { sound?.add(it) }
        sound?.finish()
        return Leveler.even(pieces.single())
    }

    @Test
    fun aHindiSentenceIsHeardInHindiAndCutIntoLines() = runBlocking {
        assertTrue("TinyASR is in this build", TinyAsr.available)
        val mirror = InstrumentationRegistry.getArguments().getString("chaya.speechModelBaseUrl")
        val models = SpeechModels(File(context.filesDir, "speech"), mirror = mirror)
        val folder = models.fetch(SpeechModel.TINYASR_HI_MR_UR) { _, _ -> }
        assertTrue(models.isFetched(SpeechModel.TINYASR_HI_MR_UR))
        val samples = sound("hindi.m4a")

        val started = System.nanoTime()
        var heard = 0
        val transcript = TinyAsr.transcribe(folder, "hi", samples, CpuChoice.threads(), heard = { heard = it })
        Log.i("ChayaDevice", "TinyASR heard ${samples.size / Sound16k.RATE} s of Hindi in ${(System.nanoTime() - started) / 1_000_000} ms")
        assertNotNull(transcript)
        assertEquals("hi", transcript!!.language)
        val said = transcript.segments.joinToString(" ") { it.text }
        EXPECTED.forEach { assertTrue("$it in: $said", it in said) }
        val lines = transcript.lines()
        assertTrue("${lines.map { it.text }}", lines.size >= 2 && lines.zipWithNext().all { (a, b) -> a.end <= b.start })
        assertEquals(100, heard)
        assertEquals("nothing unpacked is left behind", setOf("hi-mr-ur.tzf.gz", "silero_vad.onnx.gz"), folder.list()!!.toSet())

        // Stopped, it says nothing; a language the model lacks, or no model, is no transcript rather than a crash
        assertNull(TinyAsr.transcribe(folder, "hi", samples, CpuChoice.threads(), heard = {}, stopped = { true }))
        assertNull(TinyAsr.transcribe(folder, "fr", samples, CpuChoice.threads(), heard = {}))
        assertNull(TinyAsr.transcribe(File(context.filesDir, "nothing"), "hi", samples, CpuChoice.threads(), heard = {}))

        // A file that isn't the model is refused, and the app goes on
        TinyAsr.release()
        models.delete(SpeechModel.TINYASR_HI_MR_UR)
        assertFalse(folder.exists())
        folder.mkdirs()
        listOf("hi-mr-ur.tzf.gz", "silero_vad.onnx.gz").forEach { name ->
            java.util.zip.GZIPOutputStream(File(folder, name).outputStream()).use { it.write(ByteArray(10_000) { b -> b.toByte() }) }
        }
        assertNull(TinyAsr.transcribe(folder, "hi", samples, CpuChoice.threads(), heard = {}))
    }

    private companion object {
        val EXPECTED = listOf("chemical", "गोभी", "जूस", "संकेतक")
    }
}
