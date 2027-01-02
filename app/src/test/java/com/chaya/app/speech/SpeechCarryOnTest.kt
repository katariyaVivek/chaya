package com.chaya.app.speech

import android.content.Context
import com.chaya.app.subtitles.SubtitleLine
import com.chaya.app.subtitles.SubtitleWord
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.RandomAccessFile
import java.util.Collections

/**
 * Android closes the app while it makes subtitles, or stops its background work: what was asked for is carried on with
 * from the last window heard. Each [App] is the app started anew over the same files.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class SpeechCarryOnTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val context: Context get() = RuntimeEnvironment.getApplication()
    private lateinit var models: File

    /** The words last kept beside a video's subtitles, with their times. */
    @Volatile
    private var words = emptyList<SubtitleWord>()
    private lateinit var saved: File
    private val apps = mutableListOf<App>()
    private val nano = Engine.OnPhone(SpeechModel.NANO)
    private val parakeet = Engine.OnPhone(SpeechModel.PARAKEET)

    @Before
    fun setUp() {
        models = folder.newFolder()
        saved = folder.newFolder()
        // As if fetched: only their sizes are looked at
        for (model in listOf(SpeechModel.NANO, SpeechModel.PARAKEET)) {
            model.files.forEach { f -> RandomAccessFile(File(models, f.name), "rw").use { it.setLength(f.size) } }
        }
    }

    @After
    fun tearDown() = apps.forEach { it.close() }

    /** What was listened to: the model's file, and how many samples of the piece. */
    private data class Asked(val model: String, val samples: Int)

    /** A video is one piece of four windows, a second each; [dies] is the window it waits at for ever, as if closed then. */
    private inner class App(private val dies: Int = NEVER) {
        private val scope = CoroutineScope(Job() + Dispatchers.IO)
        val asked: MutableList<Asked> = Collections.synchronizedList(mutableListOf())
        val kept: MutableMap<Long, List<SubtitleLine>> = Collections.synchronizedMap(mutableMapOf())
        val reached = CompletableDeferred<Unit>()
        private val never = CompletableDeferred<Unit>()
        val wanted = SpeechWanted.from(context)
        val jobs = SpeechJobs(
            scope = scope,
            models = SpeechModels(models),
            decode = { _, onPiece -> onPiece(FloatArray(4 * Sound16k.RATE) { 0.1f }, 0); true },
            listen = { model, samples, _, heard, _ ->
                asked += Asked(model.name, samples.size)
                val total = samples.size / Sound16k.RATE
                val first = 4 - total
                val segments = mutableListOf<Segment>()
                var ended = false
                for (i in 0 until total) {
                    if (first + i == dies) {
                        reached.complete(Unit)
                        runCatching { runBlocking { never.await() } }
                        ended = true
                        break
                    }
                    val at = i * 1_000L
                    segments += Segment(at, at + 900, "Window ${first + i}.", listOf(Word("Window", at, at + 400, 1f), Word("${first + i}.", at + 400, at + 900, 1f)))
                    heard(Far((i + 1) * 100 / total, (i + 1) * Sound16k.RATE, segments.toList()))
                }
                if (ended) null else Transcript("en", segments)
            },
            keep = { id, _, lines -> kept[id] = lines; true },
            keepWords = { _, said -> words = said; true },
            stopListening = { never.complete(Unit) },
            progress = SpeechProgress(saved),
            wanted = wanted,
        )

        /** The app ends here, with no chance to tidy up. */
        fun close() = runBlocking {
            scope.coroutineContext.job.cancel()
            never.complete(Unit)
            scope.coroutineContext.job.cancelAndJoin()
        }

        suspend fun made(vararg ids: Long) = withTimeout(10_000) {
            jobs.states.first { states -> ids.all { states[it].let { s -> s != null && !s.isWorking } } }
            while (wanted.all().any { it.id in ids }) kotlinx.coroutines.delay(5)
        }

        init { apps += this }
    }

    private suspend fun App.diesMidway(id: Long = 1, engine: Engine = nano): App = apply {
        jobs.start(id, engine, 4_000)
        withTimeout(10_000) { reached.await() }
        close()
    }

    private fun said(lines: List<SubtitleLine>?) = lines.orEmpty().joinToString(" ") { it.text }

    @Test
    fun `a video Android closed the app in the middle of is carried on with, from the last window heard`() = runBlocking {
        App(dies = 2).diesMidway()
        assertEquals("half is kept, though the piece isn't done", 50, SpeechProgress(saved).load(1)?.percent)

        val again = App()
        again.jobs.resume()
        again.made(1)
        assertEquals("only the rest is listened to", 2 * Sound16k.RATE, again.asked.single().samples)
        assertEquals("Window 0. Window 1. Window 2. Window 3.", said(again.kept[1]))
        assertEquals("what comes after is in its place", listOf(0L, 1_000L, 2_000L, 3_000L), words.map { it.start }.filterIndexed { i, _ -> i % 2 == 0 })
        assertNull(SpeechProgress(saved).load(1))
    }

    @Test
    fun `it carries on with the engine it was asked for, and with the videos that were waiting, in turn`() = runBlocking {
        val first = App(dies = 1)
        first.jobs.start(1, parakeet, 4_000)
        withTimeout(10_000) { first.reached.await() }
        first.jobs.start(2, nano, 4_000)
        first.close()

        val again = App()
        again.jobs.resume()
        again.made(1, 2)
        assertEquals(listOf(Asked("parakeet-ultra-Q4_K_M.gguf", 3 * Sound16k.RATE), Asked("cohere-transcribe-2.0-nano-Q4_K_M.gguf", 4 * Sound16k.RATE)), again.asked.toList())
        assertEquals(setOf(1L, 2L), again.kept.keys.toSet())
    }

    @Test
    fun `one started for a download carries on with the engine it had, not the one it would start with now`() = runBlocking {
        App(dies = 2).diesMidway(engine = parakeet)
        val again = App()
        again.jobs.carryOn(1, nano, 4_000)
        again.made(1)
        assertEquals(Asked("parakeet-ultra-Q4_K_M.gguf", 2 * Sound16k.RATE), again.asked.single())
    }

    @Test
    fun `what the person stopped is not started again, one or all of them`() = runBlocking {
        for (stop in listOf<(SpeechJobs) -> Unit>({ it.stop(1); it.stop(2) }, { it.stopAll() })) {
            val app = App(dies = 1)
            app.jobs.start(1, nano, 4_000)
            withTimeout(10_000) { app.reached.await() }
            app.jobs.start(2, nano, 4_000)
            stop(app.jobs)
            app.close()
            val again = App()
            again.jobs.resume()
            assertTrue(again.jobs.states.value.isEmpty())
            assertEquals(emptyList<Wanted>(), again.wanted.all())
        }
    }

    @Test
    fun `Stop on a notification left from before the app was closed stops what would be carried on with`() = runBlocking {
        App(dies = 1).diesMidway()
        val again = App()
        again.jobs.stopAll()
        again.jobs.resume()
        assertTrue(again.jobs.states.value.none { it.value.isWorking })
    }

    @Test
    fun `Android's limit on background work only pauses it`() = runBlocking {
        val app = App(dies = 2)
        app.jobs.start(1, nano, 4_000)
        withTimeout(10_000) { app.reached.await() }
        app.jobs.pauseAll()
        assertEquals(Making.Idle, app.jobs.states.value[1])
        val again = App()
        again.jobs.resume()
        again.made(1)
        assertEquals(2 * Sound16k.RATE, again.asked.single().samples)
    }

    @Test
    fun `what was made, or whose video is gone, is not made again`() = runBlocking {
        val app = App()
        app.jobs.start(1, nano, 4_000)
        app.made(1)
        App(dies = 1).diesMidway(id = 2)
        val again = App()
        again.jobs.resume { it != 2L }
        assertTrue(again.jobs.states.value.isEmpty())
        assertEquals(emptyList<Wanted>(), again.wanted.all())
    }

    @Test
    fun `a model that closes the app each time is given up, not started for ever`() = runBlocking {
        App(dies = 0).diesMidway()
        repeat(SpeechJobs.MOST_TRIES) {
            val app = App(dies = 0)
            app.jobs.resume()
            withTimeout(10_000) { app.reached.await() }
            app.close()
        }
        val last = App()
        last.jobs.resume()
        last.made(1)
        assertTrue("${last.jobs.states.value[1]}", last.jobs.states.value[1] is Making.Failed)
        assertEquals("it wasn't listened to again", emptyList<Asked>(), last.asked.toList())
        assertEquals(emptyList<Wanted>(), last.wanted.all())
    }

    @Test
    fun `closed again and again, it still gets there as long as a little more is heard each time`() = runBlocking {
        App(dies = 0).diesMidway()
        for (window in listOf(0, 0, 1, 1, 1, 2, 2, 3, 3)) {
            val app = App(dies = window)
            app.jobs.resume()
            withTimeout(10_000) { app.reached.await() }
            app.close()
        }
        val last = App()
        last.jobs.resume()
        last.made(1)
        assertEquals("Window 0. Window 1. Window 2. Window 3.", said(last.kept[1]))
    }

    private companion object { const val NEVER = -1 }
}
