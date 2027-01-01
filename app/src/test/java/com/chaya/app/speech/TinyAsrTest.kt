package com.chaya.app.speech

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.chaya.app.speech.TinyAsr.Heard
import com.chaya.app.subtitles.SubtitleLine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.RandomAccessFile
import java.util.Collections
import java.util.Locale
import java.util.zip.GZIPOutputStream

/** TinyASR: a model for each few languages, one language chosen, and the second look at stretches it said nothing of. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TinyAsrTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val rate = Sound16k.RATE
    private val hindi = Engine.OnPhone(SpeechModel.TINYASR_HI_MR_UR, "hi")

    /** [seconds] of speech-loud sound, silent within [silent] (seconds). */
    private fun sound(seconds: Int, vararg silent: ClosedFloatingPointRange<Double>) = FloatArray(seconds * rate) { i ->
        if (silent.any { i.toDouble() / rate in it }) 0f else 0.2f
    }

    // ---- The models and their languages ---- //

    @Test
    fun `every TinyASR model is pinned in a folder of its own, and every language is in one of them`() {
        val models = SpeechModel.entries.filter { it.engine == SpeechEngine.TINYASR }
        assertEquals(37, models.size)
        models.forEach { model ->
            assertEquals(2, model.files.size)
            assertTrue(model.name, model.files.all { it.sha256.length == 64 && it.size > 1_000_000 })
            assertTrue("pinned to a commit, not a branch", model.source!!.contains("/resolve/688bb321efd4609a4ff1378647faba0a6ce4e48e/"))
        }
        assertEquals(models.size, models.map { it.folder }.toSet().size)
        assertEquals(models.size, models.map { it.files.first().sha256 }.toSet().size)
        assertEquals("a language has one model", TinyAsr.languages.size, TinyAsr.languages.toSet().size)
        assertTrue(TinyAsr.languages.containsAll(listOf("hi", "es", "ru", "de", "en", "fr", "pt", "ar", "ja", "ko", "zh", "ta", "ur")))
        assertEquals(listOf(SpeechModel.TINY, SpeechModel.BASE, SpeechModel.PARAKEET), SpeechModel.withoutLanguage)
        assertEquals("34 MB", SpeechModel.TINYASR_HI_MR_UR.megabytes)
    }

    @Test
    fun `an engine's key keeps its language, and one without a language it knows is no engine`() {
        assertEquals("phone:TINYASR_HI_MR_UR:hi", hindi.key)
        TinyAsr.languages.forEach { language ->
            val engine = TinyAsr.engineFor(language)!!
            assertEquals(language, engine.language)
            assertEquals(engine, Engine.of(engine.key))
        }
        assertNull(Engine.of("phone:TINYASR_HI_MR_UR"))
        assertNull(Engine.of("phone:TINYASR_HI_MR_UR:fr"))
        assertNull(Engine.of("phone:PARAKEET:hi"))
        assertEquals("what was kept before TinyASR still reads", Engine.OnPhone(SpeechModel.PARAKEET), Engine.of("phone:PARAKEET"))
        assertNull(TinyAsr.engineFor("sw"))
    }

    @Test
    fun `the language offered first is the last one chosen, else the phone's, else English`() {
        fun first(last: String?, vararg phone: String) = TinyAsr.firstLanguage(last, phone.map(Locale::forLanguageTag))
        assertEquals("hi", first("hi", "en-IN"))
        assertEquals("hi", first(null, "hi-IN", "en-IN"))
        assertEquals("the first of the phone's that it hears", "ta", first(null, "sw-KE", "ta-IN"))
        assertEquals("one it no longer has", "de", first("xx", "de-AT"))
        assertEquals("en", first(null, "sw-KE"))
        assertEquals("zh-Hant", first(null, "zh-TW"))
        assertEquals("zh", first(null, "zh-Hans-CN"))
        assertEquals("no", first(null, "nb-NO"))
        assertEquals("sr-Latn", first(null, "sr-Latn-RS"))
        assertEquals("he", first(null, "he-IL"))

        val prefs = ApplicationProvider.getApplicationContext<Context>().getSharedPreferences("test", Context.MODE_PRIVATE)
        val spoken = SpokenLanguage(prefs) { listOf(Locale.forLanguageTag("en-IN")) }
        assertEquals("en", spoken.first())
        spoken.choose("hi")
        assertEquals("hi", SpokenLanguage(prefs) { listOf(Locale.forLanguageTag("en-IN")) }.first())
    }

    @Test
    fun `deleting a model takes what was left unpacked beside it too`() {
        val dir = folder.newFolder()
        fetched(dir, SpeechModel.TINYASR_HI_MR_UR)
        val models = SpeechModels(dir)
        assertTrue(models.isFetched(SpeechModel.TINYASR_HI_MR_UR))
        // The app ended while it was being unpacked
        File(models.path(SpeechModel.TINYASR_HI_MR_UR), "hi-mr-ur.tzf").writeText("half")
        models.delete(SpeechModel.TINYASR_HI_MR_UR)
        assertFalse(models.path(SpeechModel.TINYASR_HI_MR_UR).exists())
        assertFalse(models.isFetched(SpeechModel.TINYASR_HI_MR_UR))
    }

    @Test
    fun `a gzipped model is unpacked as it was`() {
        val bytes = ByteArray(300_000) { (it * 7).toByte() }
        val packed = folder.newFile("model.gz")
        GZIPOutputStream(packed.outputStream()).use { it.write(bytes) }
        val out = File(folder.root, "model")
        TinyAsr.unpack(packed, out)
        assertTrue(out.readBytes().contentEquals(bytes))
    }

    // ---- The second look ---- //

    @Test
    fun `a stretch with sound but no words is heard again, and its words put in their place`() {
        val samples = sound(30)
        val first = listOf(Heard("आज", 0.5, 1.0), Heard("हम", 1.0, 2.0), Heard("हैं।", 20.0, 29.0))
        val heard = mutableListOf<Int>()
        var far = 0f
        // Each window says one word, a second in
        val all = SecondLook.fill(first, samples, { far = it }) { window ->
            heard += window.size
            listOf(Heard("word${heard.size}", 1.0, 1.5))
        }!!
        assertEquals("only the 18 s without words, every sample once", 18 * rate, heard.sum())
        assertTrue("in windows of 4 to 8 s: $heard", heard.dropLast(1).all { it in SecondLook.SHORTEST..SecondLook.LONGEST } && heard.last() <= SecondLook.LONGEST)
        assertEquals(listOf("आज", "हम", "word1"), all.take(3).map { it.text })
        assertEquals("timed from the start of the sound", 3.0, all[2].start, 0.001)
        assertEquals("हैं।", all.last().text)
        assertTrue("in order", all.zipWithNext().all { (a, b) -> a.start <= b.start })
        assertEquals(1f, far)
    }

    @Test
    fun `silence and short pauses are not heard again`() {
        val samples = sound(30, 2.0..20.0)
        val words = listOf(Heard("एक", 0.0, 2.0), Heard("दो", 20.0, 25.0), Heard("तीन", 27.4, 30.0))
        val all = SecondLook.fill(words, samples) { error("heard again") }
        assertEquals(words, all)
    }

    @Test
    fun `sound no word was heard in at all is heard again, from its very first word`() {
        val all = SecondLook.fill(emptyList(), sound(6)) { listOf(Heard("नमस्ते", 0.1, 0.6)) }
        assertEquals(listOf(Heard("नमस्ते", 0.1, 0.6)), all)
    }

    @Test
    fun `a neighbour heard a second time, or cut in half at the edge, is not said twice`() {
        val first = listOf(Heard("Machine,", 0.0, 2.0), Heard("model", 8.0, 9.0))
        fun again(vararg words: Heard) = SecondLook.fill(first, sound(9)) { words.toList() }!!.map { it.text }
        // The tail of the word before, then that word again; and the word after
        assertEquals(
            listOf("Machine,", "learning", "का", "model"),
            again(Heard("ine", 0.05, 0.2), Heard("machine", 0.4, 0.9), Heard("learning", 1.0, 2.0), Heard("का", 2.0, 2.5), Heard("Model.", 5.0, 5.5)),
        )
        assertEquals("cut off by the end", listOf("Machine,", "learning", "model"), again(Heard("learning", 1.0, 2.0), Heard("mo", 5.7, 5.98)))
    }

    @Test
    fun `stopping while a stretch is heard again ends it`() {
        assertNull(SecondLook.fill(emptyList(), sound(6)) { null })
    }

    @Test
    fun `quiet moments are where a stretch is cut`() {
        val sizes = mutableListOf<Int>()
        SecondLook.fill(emptyList(), sound(12, 5.0..5.6)) { sizes += it.size; emptyList() }
        val cut = sizes.first().toDouble() / rate
        assertTrue("cut at $cut s", cut in 5.0..5.6)
    }

    // ---- Its words as lines ---- //

    @Test
    fun `its JSON is read, joined parts of a word put together, and Hindi with English in it made lines`() {
        val heard = TinyAsr.parse(
            """[{"text":"आज","start":0.52,"end":0.9},{"text":"हम","start":0.9,"end":1.1},{"text":"machine","start":1.1,"end":1.6},""" +
                """{"text":"-learning","start":1.6,"end":2.0,"join":true},{"text":"सीखेंगे।","start":2.0,"end":2.6}]""",
        )
        assertEquals(Heard("-learning", 1.6, 2.0, join = true), heard[3])
        val transcript = TinyAsr.transcript("hi", heard)
        assertEquals("hi", transcript.language)
        assertEquals(listOf("आज", "हम", "machine-learning", "सीखेंगे।"), transcript.segments.single().words.map { it.text })
        assertEquals(Word("machine-learning", 1_100, 2_000, 1f), transcript.segments.single().words[2])
        assertEquals("आज हम machine-learning सीखेंगे।", transcript.lines().single().text)
        assertEquals(emptyList<Segment>(), TinyAsr.transcript("hi", emptyList()).segments)
        assertEquals(emptyList<Heard>(), TinyAsr.parse("not json"))
    }

    @Test
    fun `Chinese is written without spaces, in either script, and cut by its own length`() {
        for (language in listOf("zh", "zh-Hant")) {
            val text = "今天我們一起來學習如何使用這個新的工具然後看看它能夠幫助我們做什麼事情"
            val heard = text.mapIndexed { i, c -> Heard(c.toString(), i * 0.2, (i + 1) * 0.2, join = i > 0) }
            val lines = TinyAsr.transcript(language, heard).lines()
            assertEquals(text, lines.joinToString("") { it.text })
            assertTrue("${lines.map { it.text }}", lines.size >= 2 && lines.all { it.text.length <= SpeechLines.MOST_CHARS_CJK })
        }
        val mixed = listOf(Heard("用", 0.0, 0.2), Heard("Android", 0.2, 0.6), Heard("手機", 0.6, 1.0))
        assertEquals("用 Android 手機", TinyAsr.transcript("zh-Hant", mixed).lines().single().text)
    }

    @Test
    fun `a Thai phrase is cut between words, never inside one`() {
        // "...you can make an indicator using red cabbage water", said in one go: by length alone, ตัวระบุ broke in two
        val phrase = "ของสารเคมีคุณสามารถสร้างตัวระบุได้โดยใช้น้ำกะหล่ำปลีแดง"
        val transcript = TinyAsr.transcript("th", listOf(Heard("PH", 1.8, 2.0), Heard(phrase, 2.28, 6.68)))
        val words = transcript.segments.single().words
        assertTrue("${words.map { it.text }}", words.size > 5)
        assertEquals(2_280L, words[1].start)
        assertEquals(6_680L, words.last().end)
        assertTrue(words.zipWithNext().all { (a, b) -> a.end <= b.start })
        val lines = transcript.lines().map { it.text }
        assertTrue("$lines", lines.size >= 2)
        assertEquals("PH $phrase", lines.joinToString(""))
        assertFalse("$lines", lines.any { it.startsWith("ะ") || it.endsWith("ตัวร") })
    }

    @Test
    fun `Uzbek is spelled as it is written now`() {
        val heard = listOf(Heard("Şuningdek", 0.0, 1.0), Heard("özingiz", 1.0, 2.0), Heard("ölçami", 2.0, 3.0))
        assertEquals("Shuningdek oʻzingiz oʻlchami", TinyAsr.transcript("uz", heard).segments.single().text)
        assertEquals("only Uzbek", "Schön", TinyAsr.transcript("de", listOf(Heard("Schön", 0.0, 1.0))).segments.single().text)
    }

    // ---- Making subtitles with it ---- //

    /** [model]'s files, as if fetched: only their sizes are looked at. */
    private fun fetched(dir: File, model: SpeechModel) = model.files.forEach { f ->
        File(dir, "${model.folder}/${f.name}").apply { parentFile!!.mkdirs() }
            .let { RandomAccessFile(it, "rw").use { raf -> raf.setLength(f.size) } }
    }

    private fun said(text: String, language: String = "hi") = TinyAsr.transcript(language, listOf(Heard(text, 0.0, 1.0)))

    private class Kept {
        val subtitles: MutableList<Pair<String, List<SubtitleLine>>> = Collections.synchronizedList(mutableListOf())
    }

    private fun jobs(
        scope: CoroutineScope,
        dir: File,
        kept: Kept,
        progress: SpeechProgress?,
        pieces: Int = 1,
        listen: (File, String, () -> Boolean) -> Transcript?,
    ) = SpeechJobs(
        scope = scope,
        models = SpeechModels(dir),
        decode = { _, onPiece -> repeat(pieces) { onPiece(FloatArray(100), it * 300_000L) }; true },
        listen = { _, _, _, _, _ -> error("not whisper.cpp") },
        listenParakeet = { _, _, _, _ -> error("not Parakeet") },
        listenTinyAsr = { model, language, _, _, stopped -> listen(model, language, stopped) },
        keep = { _, language, lines -> kept.subtitles += language to lines; true },
        progress = progress,
    )

    @Test
    fun `it listens in the language chosen with that language's model, and the subtitles are kept in it`() = runBlocking {
        val dir = folder.newFolder()
        fetched(dir, SpeechModel.TINYASR_HI_MR_UR)
        val kept = Kept()
        val asked = mutableListOf<Pair<File, String>>()
        val scope = CoroutineScope(Dispatchers.IO)
        try {
            val jobs = jobs(scope, dir, kept, null) { model, language, _ -> asked += model to language; said("नमस्ते।") }
            jobs.start(1, hindi, 1_000)
            withTimeout(10_000) { jobs.states.first { it[1] == Making.Idle && kept.subtitles.isNotEmpty() } }
            assertEquals(listOf(File(dir, "tinyasr-hi-mr-ur") to "hi"), asked)
            assertEquals("hi", kept.subtitles.single().first)
            assertEquals("नमस्ते।", kept.subtitles.single().second.single().text)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `stopped, it carries on after a restart in the same language, and starts again in another`() = runBlocking {
        val dir = folder.newFolder()
        fetched(dir, SpeechModel.TINYASR_HI_MR_UR)
        val saved = folder.newFolder()
        val kept = Kept()
        val scope = CoroutineScope(Dispatchers.IO)
        try {
            val second = CompletableDeferred<Unit>()
            var calls = 0
            val before = jobs(scope, dir, kept, SpeechProgress(saved), pieces = 2) { _, _, stopped ->
                calls++
                if (calls == 2) {
                    second.complete(Unit)
                    while (!stopped()) Thread.sleep(5)
                    null
                } else {
                    said("पहला।")
                }
            }
            before.start(7, hindi, 600_000)
            withTimeout(10_000) { second.await() }
            before.stop(7)
            assertEquals(Making.Idle, before.states.value[7])
            val partial = withTimeout(10_000) {
                var p: Partial? = null
                while (p == null) { p = SpeechProgress(saved).load(7); yield() }
                p
            }
            assertEquals("the language is kept with it", hindi, partial.engine)
            assertEquals(1, partial.piecesDone)

            // The app starts again: only the piece not heard yet is
            var resumed = 0
            val after = jobs(scope, dir, kept, SpeechProgress(saved), pieces = 2) { _, _, _ -> resumed++; said("दूसरा।") }
            after.start(7, partial.engine, 600_000)
            withTimeout(10_000) { after.states.first { it[7] == Making.Idle && kept.subtitles.isNotEmpty() } }
            assertEquals(1, resumed)
            assertEquals(listOf("पहला।", "दूसरा।"), kept.subtitles.single().second.map { it.text })

            // Chosen in another language of the same model, nothing heard as Hindi is kept
            SpeechProgress(saved).keep(8, partial)
            val languages = mutableListOf<String>()
            val marathi = jobs(scope, dir, kept, SpeechProgress(saved), pieces = 2) { _, language, _ -> languages += language; said("एक।", language) }
            marathi.start(8, TinyAsr.engineFor("mr")!!, 600_000)
            withTimeout(10_000) { marathi.states.first { it[8] == Making.Idle && kept.subtitles.size == 2 } }
            assertEquals(listOf("mr", "mr"), languages)
            assertEquals("mr", kept.subtitles.last().first)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `when it can't listen the card says so, and Try again makes them`() = runBlocking {
        val dir = folder.newFolder()
        fetched(dir, SpeechModel.TINYASR_HI_MR_UR)
        val kept = Kept()
        var works = false
        val scope = CoroutineScope(Dispatchers.IO)
        try {
            val jobs = jobs(scope, dir, kept, null) { _, _, _ -> if (works) said("नमस्ते।") else null }
            jobs.start(1, hindi, 1_000)
            withTimeout(10_000) { jobs.states.first { it[1] is Making.Failed } }
            works = true
            jobs.start(1, hindi, 1_000)
            withTimeout(10_000) { jobs.states.first { it[1] == Making.Idle && kept.subtitles.isNotEmpty() } }
            assertEquals("hi", kept.subtitles.single().first)
        } finally {
            scope.cancel()
        }
    }
}
