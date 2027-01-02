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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * transcribe.cpp on a real Android, with each model the phone uses it for: the model fetched (from CI's local model cache
 * or Hugging Face) and checked against its pinned sum, the JFK sample decoded by the phone, evened out, heard, and cut
 * into lines. How long it took goes to logcat under ChayaDevice.
 */
@RunWith(AndroidJUnit4::class)
class TranscriberOnDeviceTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val assets = InstrumentationRegistry.getInstrumentation().context.assets

    @After
    fun tearDown() {
        Transcriber.release()
        File(context.filesDir, "speech").deleteRecursively()
        File(context.cacheDir, "jfk.m4a").delete()
    }

    @Test
    fun cohereNanoHearsTheJfkSampleInALanguageItDetectsAndOneItIsTold() = runBlocking {
        hears(SpeechModel.NANO, null)
        hears(SpeechModel.NANO, "en")
    }

    @Test
    fun parakeetHearsTheJfkSample() = runBlocking { hears(SpeechModel.PARAKEET, null) }

    private suspend fun hears(model: SpeechModel, language: String?) {
        assertTrue("transcribe.cpp is in this build", Transcriber.available)
        val mirror = InstrumentationRegistry.getArguments().getString("chaya.speechModelBaseUrl")
        val models = SpeechModels(File(context.filesDir, "speech"), mirror = mirror)
        val file = models.fetch(model) { _, _ -> }
        assertTrue(models.isFetched(model))
        val samples = Leveler.even(jfk())
        val threads = CpuChoice.threads()

        val started = System.nanoTime()
        var heard = 0
        val transcript = try {
            assertNull("stopped before it starts", Transcriber.transcribe(file, samples, threads, language, heard = {}, stopped = { true }))
            Transcriber.transcribe(file, samples, threads, language, heard = { heard = it.percent })
        } finally {
            Transcriber.release()
        }
        Log.i("ChayaDevice", "$model heard the JFK sample in ${(System.nanoTime() - started) / 1_000_000} ms")
        assertNotNull(transcript)
        assertEquals("en", transcript!!.language)
        val said = transcript.segments.joinToString(" ") { it.text }
        assertTrue(said, "ask not what your country can do for you" in said.lowercase())
        assertTrue("with its punctuation: $said", said.contains(','))
        val words = transcript.segments.flatMap { it.words }
        assertTrue("$words", words.zipWithNext().all { (a, b) -> a.start <= b.start } && words.last().end in 9_000..11_100)
        val lines = transcript.lines()
        assertTrue("${lines.map { it.text }}", lines.size >= 2 && lines.zipWithNext().all { (a, b) -> a.end <= b.start })
        assertEquals(100, heard)
    }

    /** The sample, decoded by the phone to 16 kHz. */
    private fun jfk(): FloatArray {
        val sample = File(context.cacheDir, "jfk.m4a")
        assets.open("jfk.m4a").use { input -> sample.outputStream().use { input.copyTo(it) } }
        val pieces = mutableListOf<FloatArray>()
        var sound: Sound16k? = null
        val decoded = ClipMedia.decodePcm(context, Uri.fromFile(sample), onFormat = { rate, channels ->
            sound = Sound16k(rate, channels) { samples, _ -> pieces += samples }
        }) { sound?.add(it) }
        sound?.finish()
        assertTrue(decoded)
        return pieces.single().also { assertTrue("about 11 s at 16 kHz: ${it.size}", it.size in 160_000..190_000) }
    }
}
