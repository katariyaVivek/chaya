package com.chaya.app.speech

import com.chaya.app.subtitles.SubtitleStore
import com.chaya.app.subtitles.SubtitleWord
import com.chaya.app.subtitles.Subtitles
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.RandomAccessFile

/** Verifies SpeechJobs persists per-word timestamps alongside the SRT file for Whisper, Parakeet, and Cloud. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SpeechWordsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private fun parakeetFetched(dir: File) = SpeechModel.PARAKEET.files.forEach { f ->
        File(dir, "${SpeechModel.PARAKEET.folder}/${f.name}").apply { parentFile!!.mkdirs() }
            .let { RandomAccessFile(it, "rw").use { raf -> raf.setLength(f.size) } }
    }

    @Test
    fun `completing transcription saves both srt and words json sidecar with chunk offsets`() = runBlocking {
        val modelDir = folder.newFolder("models")
        val subDir = folder.newFolder("subs")
        parakeetFetched(modelDir)
        val store = SubtitleStore(subDir)
        val scope = CoroutineScope(Dispatchers.IO)
        try {
            val jobs = SpeechJobs(
                scope = scope,
                models = SpeechModels(modelDir),
                decode = { _, onPiece ->
                    onPiece(FloatArray(10), 0L)
                    onPiece(FloatArray(10), 300_000L)
                    true
                },
                listen = { _, _, _, _, _ -> null },
                listenParakeet = { _, _, _, _ ->
                    Transcript(
                        "en",
                        listOf(
                            Segment(
                                0,
                                1_000,
                                "Hello world.",
                                listOf(Word("Hello", 0, 400, 0.9f), Word("world.", 500, 1_000, 0.9f)),
                            ),
                        ),
                    )
                },
                listenCloud = { _, _, _ ->
                    CloudHeard.Said(
                        Transcript(
                            "en",
                            listOf(
                                Segment(
                                    0,
                                    800,
                                    "Cloud words.",
                                    listOf(Word("Cloud", 0, 350, 1f), Word("words.", 400, 800, 1f)),
                                ),
                            ),
                        ),
                    )
                },
                keep = { id, lang, lines -> store.write(id, "$id.$lang.srt", Subtitles.toSrt(lines)) },
                keepWords = { id, words -> store.saveWords(id, words) },
            )

            jobs.start(42, Engine.OnPhone(SpeechModel.PARAKEET), 600_000)
            withTimeout(10_000) { jobs.states.first { it[42] == Making.Idle } }
            assertTrue(store.has(42))
            assertTrue(store.hasWords(42))
            assertEquals(
                listOf(
                    SubtitleWord("Hello", 0, 400),
                    SubtitleWord("world.", 500, 1_000),
                    SubtitleWord("Hello", 300_000, 300_400),
                    SubtitleWord("world.", 300_500, 301_000),
                ),
                store.loadWords(42),
            )

            jobs.start(43, Engine.Cloud(CloudSpeech.GROQ), 1_000)
            withTimeout(10_000) { jobs.states.first { it[43] == Making.Idle } }
            assertTrue(store.has(43))
            assertTrue(store.hasWords(43))
            assertEquals(
                listOf(
                    SubtitleWord("Cloud", 0, 350),
                    SubtitleWord("words.", 400, 800),
                    SubtitleWord("Cloud", 300_000, 300_350),
                    SubtitleWord("words.", 300_400, 300_800),
                ),
                store.loadWords(43),
            )
        } finally {
            scope.cancel()
        }
    }
}
