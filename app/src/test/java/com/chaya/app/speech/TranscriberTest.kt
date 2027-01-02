package com.chaya.app.speech

import com.chaya.app.subtitles.SubtitleLine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest

/**
 * What surrounds transcribe.cpp: windows cut at quiet moments, one the model is stuck on heard in halves, its words with
 * their spaces put back, the language told from them, and the models' files.
 */
@RunWith(RobolectricTestRunner::class) // Android's own JSON, which what was heard so far is kept in
@Config(sdk = [35])
class TranscriberTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val server = MockWebServer()

    @After
    fun tearDown() = server.shutdown()

    @Test
    fun `long sound is cut at its quietest moment between 20 and 30 seconds, every sample in one window`() {
        val rate = Sound16k.RATE
        // 70 s of speech-loud sound, quiet from 23.0 to 23.4 s and from 47.0 to 47.4 s
        val samples = FloatArray(70 * rate) { i ->
            val s = i.toDouble() / rate
            if ((s in 23.0..23.4) || (s in 47.0..47.4)) 0f else 0.3f * kotlin.math.sin(i * 0.05f)
        }
        val cuts = Transcriber.windows(samples)
        assertEquals(0, cuts.first().first)
        assertEquals(samples.size - 1, cuts.last().last)
        assertTrue("every sample in one window", cuts.zipWithNext().all { (a, b) -> a.last + 1 == b.first })
        val ends = cuts.dropLast(1).map { (it.last + 1).toDouble() / rate }
        assertTrue("cut in the quiet: $ends", ends.size == 2 && ends[0] in 23.0..23.4 && ends[1] in 47.0..47.4)
        assertTrue(cuts.all { it.last - it.first + 1 <= Transcriber.LONGEST })
        assertEquals("short sound is one window", listOf(0 until 16_000), Transcriber.windows(FloatArray(16_000)))
    }

    private fun words(vararg said: String) = said.mapIndexed { i, text -> Word(text, i * 500L, i * 500L + 400, 1f) }

    @Test
    fun `each window's words are timed from the start of the sound, and how far is said`() {
        val rate = Sound16k.RATE
        val windows = mutableListOf<IntRange>()
        val far = mutableListOf<Int>()
        val transcript = Transcriber.listen(FloatArray(50 * rate) { 0.1f }, null, { far += it.percent }, { false }) { range ->
            windows += range
            val said = if (windows.size == 1) "And so my friends," else "this is the end."
            Transcriber.Heard(said, words(*said.split(' ').toTypedArray()), stuck = false)
        }!!
        assertEquals(Transcriber.windows(FloatArray(50 * rate) { 0.1f }), windows)
        val second = windows[1].first * 1000L / rate
        assertEquals(listOf(0L, second), transcript.segments.map { it.start })
        assertEquals(listOf(second, second + 500, second + 1_000, second + 1_500), transcript.segments[1].words.map { it.start })
        assertEquals("en", transcript.language)
        assertEquals(listOf(50, 100), far)
    }

    @Test
    fun `sound the model is stuck on is heard again in halves, and left out when even little of it gets through`() {
        val rate = Sound16k.RATE
        val asked = mutableListOf<IntRange>()
        // Stuck on anything that holds second 3
        val transcript = Transcriber.listen(FloatArray(24 * rate) { 0.1f }, "en", {}, { false }) { range ->
            asked += range
            val stuck = 3 * rate in range
            Transcriber.Heard("Word ${range.first}.", words(if (stuck) "la la la" else "Word", "${range.first}."), stuck)
        }!!
        assertTrue("the repeats aren't kept", transcript.segments.none { "la la la" in it.words.first().text })
        val kept = asked.filter { 3 * rate !in it }
        assertEquals("every other part is", kept.size, transcript.segments.size)
        val left = asked.filter { 3 * rate in it }.minOf { it.last - it.first + 1 }
        assertTrue("only a few seconds are left out: ${left / rate} s", left < 8 * rate)
        assertEquals(24 * rate, kept.sumOf { it.last - it.first + 1 } + left)
    }

    @Test
    fun `a stop or a failure ends it without a transcript`() {
        val sound = FloatArray(50 * Sound16k.RATE) { 0.1f }
        var asked = 0
        assertEquals(null, Transcriber.listen(sound, null, {}, { asked == 1 }) { asked++; Transcriber.Heard("Hi.", words("Hi."), false) })
        assertEquals("nothing more is heard after a stop", 1, asked)
        assertEquals(null, Transcriber.listen(sound, null, {}, { false }) { null })
    }

    @Test
    fun `words take the spaces of the text they came from`() {
        val english = Transcriber.read("ok\nDon't ask, please .\n0\t300\tDon't\n300\t600\task\n600\t650\t,\n700\t900\tplease\n900\t950\t.", null)
        assertEquals(listOf("Don't", "ask,", "please", "."), english.words.map { it.text })
        assertEquals(650L, english.words[1].end)
        assertFalse(english.stuck)
        val japanese = Transcriber.read("ok\nインターネットを使う。\n0\t100\tイン\n100\t200\tター\n200\t300\tネット\n300\t400\tを\n400\t500\t使う\n500\t510\t。", "ja")
        assertEquals("no spaces where the language has none", "インターネットを使う。", japanese.words.joinToString("") { it.text })
        assertEquals("punctuation stays with its word", "使う。", japanese.words.last().text)
        val korean = Transcriber.read("ok\n나는 학교에 간다.\n0\t100\t나는\n100\t200\t학교에\n200\t300\t간다.", null)
        assertEquals(listOf("나는", "학교에", "간다."), korean.words.map { it.text })
        assertTrue(Transcriber.read("stuck\nla la\n0\t1\tla", null).stuck)
        assertEquals("silence", emptyList<Word>(), Transcriber.read("ok\n", null).words)
    }

    @Test
    fun `every language Parakeet and Cohere know is told from a sentence or two of it`() {
        val said = mapOf(
            "bg" to "Не знам какво е това, но ние ще отидем там. Къщата е близо до града.",
            "cs" to "Nevím, co to je, ale dům je blízko a já se nebojím. Řekl mi to včera.",
            "da" to "Jeg ved ikke, hvad det er, men huset ligger tæt på byen, og vi går nu.",
            "de" to "Ich weiß nicht, was das ist, und wir sind auf dem Weg.",
            "el" to "Δεν ξέρω τι είναι αυτό, αλλά το σπίτι είναι κοντά.",
            "en" to "I don't know what this is, and we are on the way to the house.",
            "es" to "No sé lo que es, pero los niños están en la casa con una amiga.",
            "et" to "Ma ei tea, mis see on, aga maja on linna lähedal ja me läheme nüüd õue.",
            "fi" to "En tiedä, mitä se on, mutta talo on lähellä ja me menemme nyt.",
            "fr" to "Je ne sais pas ce que vous voulez, mais nous avons une idée.",
            "hr" to "Ne znam što je to, ali kuća je blizu i ja se ne bojim.",
            "hu" to "Nem tudom, hogy mi ez, de a ház közel van, és már megyünk.",
            "it" to "Non so che cosa vuoi, ma la casa è vicina e sono con una amica.",
            "lt" to "Aš nežinau, kas tai yra, bet namas yra netoli ir jis buvo čia.",
            "lv" to "Es nezinu, kas tas ir, bet māja ir tuvu un viņš bija šeit.",
            "mt" to "Ma nafx x'inhu dan, iżda d-dar hija viċin u jien se mmur għal hemm.",
            "nl" to "Ik weet niet wat je wilt, maar het huis is dichtbij en we zijn op tijd.",
            "pl" to "Nie wiem, co to jest, ale dom jest blisko i ja się nie boję.",
            "pt" to "Eu não sei o que você quer, mas a casa é perto e vou com uma amiga.",
            "ro" to "Nu știu ce este, dar casa este aproape și noi mergem acum în oraș.",
            "ru" to "Я не знаю, что это такое, но мы уже идём домой.",
            "sk" to "Neviem, čo to je, ale dom je blízko a ja som tu, keď ma potrebuješ.",
            "sl" to "Ne vem, kaj je to, ali hiša je blizu in jaz sem tukaj za vas.",
            "sv" to "Jag vet inte vad det är, men huset ligger nära staden och vi går nu.",
            "uk" to "Я не знаю, що це таке, але ми вже йдемо додому.",
            "ar" to "لا أعرف ماذا تريد، لكن البيت قريب.",
            "ja" to "これが何なのか分かりませんが、家は近いです。",
            "ko" to "그게 뭔지 모르겠지만 집은 가까워요.",
            "vi" to "Tôi không biết đó là gì, nhưng ngôi nhà ở gần đây.",
            "zh" to "我不知道这是什么，但是房子很近。",
        )
        assertEquals(said.keys.associateWith { it }, said.mapValues { LanguageGuess.of(it.value) })
        val known = SpeechModel.withoutLanguage.flatMap { it.knows.split(' ') }.toSet()
        assertEquals("each language the models know is tried here", known, said.keys)
    }

    @Test
    fun `the language is guessed from letters and little words`() {
        assertEquals("en", LanguageGuess.of("And so my fellow Americans, ask not what your country can do for you."))
        assertEquals("ru", LanguageGuess.of("Я не знаю, что это было, но мы так и не поняли."))
        assertEquals("uk", LanguageGuess.of("Я не знаю, що це було, але ми так і не зрозуміли."))
        assertEquals("de", LanguageGuess.of("Ich weiß nicht, was das ist, und wir sind auf dem Weg."))
        assertEquals("fr", LanguageGuess.of("Je ne sais pas ce que vous voulez, mais nous allons le faire."))
        assertEquals("es", LanguageGuess.of("No sé por qué la gente dice que es un problema para los niños."))
        assertEquals("el", LanguageGuess.of("Δεν ξέρω τι είναι αυτό."))
        assertEquals("ar", LanguageGuess.of("لا أعرف ما هذا."))
        assertEquals("ko", LanguageGuess.of("그게 뭔지 모르겠어요."))
        assertEquals("ja", LanguageGuess.of("東京大学で日本語を勉強しています。"))
        assertEquals("a Japanese name in Chinese", "zh", LanguageGuess.of("我昨天在网上看了一部叫の的电影，非常好看。"))
        assertEquals("vi", LanguageGuess.of("Tôi không biết đó là gì, nhưng chúng tôi đã đi."))
        assertEquals("und", LanguageGuess.of("1234 ..."))
    }

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun `the models are pinned to a commit, and a model of several files is fetched into its own folder`() = runTest {
        for (model in SpeechModel.withoutLanguage) {
            assertEquals(64, model.files.single().sha256.length)
            assertTrue("$model is pinned to a commit, not a branch", Regex("/resolve/[0-9a-f]{40}$").containsMatchIn(model.source))
        }
        assertEquals(listOf("335 MB", "486 MB"), SpeechModel.withoutLanguage.map { it.megabytes })

        val a = ByteArray(3_000) { 1 }
        val b = ByteArray(2_000) { 2 }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = when (request.path) {
                "/m/a.bin" -> MockResponse().setBody(Buffer().write(a))
                "/m/b.bin" -> MockResponse().setBody(Buffer().write(b))
                else -> MockResponse().setResponseCode(404)
            }
        }
        val dir = folder.newFolder()
        val models = SpeechModels(dir)
        val progress = mutableListOf<Long>()
        val pins = listOf(
            SpeechModels.Pin("Test", "two/a.bin", a.size.toLong(), sha(a), server.url("/m/a.bin").toString()),
            SpeechModels.Pin("Test", "two/b.bin", b.size.toLong(), sha(b), server.url("/m/b.bin").toString()),
        )
        pins.forEach { pin -> models.fetchPinned(pin) { done, _ -> progress += done } }
        assertTrue(File(dir, "two/a.bin").readBytes().contentEquals(a))
        assertTrue(File(dir, "two/b.bin").readBytes().contentEquals(b))
        assertFalse(models.isFetched(SpeechModel.PARAKEET))
    }

    @Test
    fun `a local mirror overrides Hugging Face for a model of one file and of several`() {
        val dir = folder.newFolder()
        val mirrored = SpeechModels(dir, mirror = "http://127.0.0.1:18080/")
        val nano = SpeechModel.NANO
        val hindi = SpeechModel.TINYASR_HI_MR_UR
        assertEquals("http://127.0.0.1:18080/${nano.files.single().name}", mirrored.urlFor(nano, nano.files.single()))
        assertEquals("http://127.0.0.1:18080/tinyasr-hi-mr-ur/hi-mr-ur.tzf.gz", mirrored.urlFor(hindi, hindi.files.first()))
        assertEquals("${nano.source}/${nano.files.single().name}", SpeechModels(dir).urlFor(nano, nano.files.single()))
    }

    @Test
    fun `models earlier versions fetched are deleted, and the ones in use kept`() {
        val dir = folder.newFolder()
        listOf("ggml-tiny.bin", "ggml-base.bin.part", "parakeet-tdt-0.6b-v3/encoder.int8.onnx").forEach {
            File(dir, it).apply { parentFile!!.mkdirs() }.writeText("old")
        }
        val kept = listOf(SpeechModel.NANO, SpeechModel.PARAKEET).map { File(dir, it.files.single().name) } +
            File(dir, "tinyasr-hi-mr-ur/hi-mr-ur.tzf.gz")
        kept.forEach { it.apply { parentFile!!.mkdirs() }.writeText("new") }
        SpeechModels(dir).deleteRetired()
        assertEquals(kept.toSet(), dir.walkTopDown().filter { it.isFile }.toSet())
    }

    @Test
    fun `a Parakeet job hears each piece with the model's file and keeps its lines in the language guessed`() = runBlocking {
        val dir = folder.newFolder()
        // Parakeet's file, as if fetched: only its size is looked at
        val file = File(dir, SpeechModel.PARAKEET.files.single().name)
        RandomAccessFile(file, "rw").use { it.setLength(SpeechModel.PARAKEET.size) }
        val models = SpeechModels(dir)
        assertTrue(models.isFetched(SpeechModel.PARAKEET))
        val files = mutableListOf<File>()
        val kept = mutableListOf<Pair<String, List<SubtitleLine>>>()
        // The model is let go after the job says it is done, so the test waits for that rather than looking at once
        val released = kotlinx.coroutines.CompletableDeferred<Unit>()
        val scope = CoroutineScope(Dispatchers.IO)
        try {
            val jobs = SpeechJobs(
                scope = scope,
                models = models,
                decode = { _, onPiece -> onPiece(FloatArray(16_000), 0); true },
                listen = { model, _, _, heard, _ ->
                    files += model
                    heard(Far(100))
                    val words = words("Я", "не", "знаю,", "что", "это", "было.")
                    Transcript(LanguageGuess.of(words.joinToString(" ") { it.text }), listOf(Segment(0, 2_200, "Я не знаю, что это было.", words)))
                },
                keep = { _, language, lines -> kept += language to lines; true },
                done = { released.complete(Unit) },
            )
            jobs.start(3, Engine.OnPhone(SpeechModel.PARAKEET), 60_000)
            withTimeout(10_000) { jobs.states.first { it[3] == Making.Idle && kept.isNotEmpty() } }
            assertEquals(listOf(file), files)
            assertEquals("ru", kept.single().first)
            assertEquals("Я не знаю, что это было.", kept.single().second.single().text)
            withTimeout(10_000) { released.await() }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `another video can start the moment one is done, while its model is still being let go`() = runBlocking {
        val letGo = kotlinx.coroutines.CompletableDeferred<Unit>()
        val kept = java.util.Collections.synchronizedList(mutableListOf<Long>())
        val scope = CoroutineScope(Dispatchers.IO)
        try {
            val jobs = SpeechJobs(
                scope = scope,
                models = SpeechModels(folder.newFolder()),
                decode = { _, onPiece -> onPiece(FloatArray(10), 0); true },
                listenCloud = { _, _, _ -> CloudHeard.Said(Transcript("en", listOf(Segment(0, 1_000, "Hello there.", words("Hello", "there."))))) },
                keep = { id, _, _ -> kept += id; true },
                // The first job lingers here after saying it is done, as releasing a 490 MB model can
                done = { if (kept.size == 1) runBlocking { letGo.await() } },
            )
            jobs.start(1, Engine.Cloud(CloudSpeech.GROQ), 1_000)
            withTimeout(10_000) { jobs.states.first { it[1] == Making.Idle && kept.isNotEmpty() } }
            jobs.start(2, Engine.Cloud(CloudSpeech.GROQ), 1_000)
            letGo.complete(Unit)
            val second = withTimeout(10_000) { jobs.states.first { it[2] == Making.Idle || it[2] is Making.Failed }[2] }
            assertEquals(Making.Idle, second)
            assertEquals(listOf(1L, 2L), kept.toList())
        } finally {
            letGo.complete(Unit)
            scope.cancel()
        }
    }

    @Test
    fun `a model is told only a language it can be told, so Parakeet isn't told the one heard first`() = runBlocking {
        val dir = folder.newFolder()
        SpeechModel.withoutLanguage.forEach { model ->
            RandomAccessFile(File(dir, model.files.single().name), "rw").use { it.setLength(model.size) }
        }
        val told = java.util.Collections.synchronizedList(mutableListOf<String?>())
        val scope = CoroutineScope(Dispatchers.IO)
        try {
            val jobs = SpeechJobs(
                scope = scope,
                models = SpeechModels(dir),
                decode = { _, onPiece -> onPiece(FloatArray(10), 0); onPiece(FloatArray(10), 300_000); true },
                listen = { model, _, language, _, _ ->
                    told += language
                    val heard = if ("nano" in model.name) "fr" else "uk"
                    Transcript(heard, listOf(Segment(0, 1_000, "Hello there.", words("Hello", "there."))))
                },
                keep = { _, _, _ -> true },
            )
            jobs.start(1, Engine.OnPhone(SpeechModel.NANO), 600_000)
            withTimeout(10_000) { jobs.states.first { told.size == 2 && it[1] == Making.Idle } }
            jobs.start(2, Engine.OnPhone(SpeechModel.PARAKEET), 600_000)
            withTimeout(10_000) { jobs.states.first { told.size == 4 && it[2] == Making.Idle } }
            assertEquals(listOf(null, "fr", null, null), told.toList())
        } finally {
            scope.cancel()
        }
    }

    /** Two pieces of three heard by Parakeet, the first a silence or, [resumed], one an earlier making heard nothing to tell by in. */
    private fun languageKeptAfterAnUnsureStart(resumed: Boolean): Pair<String, Partial?> = runBlocking {
        val dir = folder.newFolder()
        val model = SpeechModel.PARAKEET
        RandomAccessFile(File(dir, model.files.single().name), "rw").use { it.setLength(model.size) }
        val progress = SpeechProgress(folder.newFolder())
        if (resumed) progress.keep(1, Partial(Engine.OnPhone(model), 1, 3, "und", emptyList())).also { check(progress.load(1)?.language == "und") }
        val kept = kotlinx.coroutines.CompletableDeferred<String>()
        var second: Partial? = null
        val scope = CoroutineScope(Dispatchers.IO)
        try {
            val jobs = SpeechJobs(
                scope = scope,
                models = SpeechModels(dir),
                decode = { _, onPiece ->
                    onPiece(FloatArray(10) { 0f }, 0)
                    onPiece(FloatArray(10) { 0.5f }, 300_000)
                    second = progress.load(1)
                    true
                },
                listen = { _, samples, _, _, _ ->
                    if (samples.all { it == 0f }) {
                        Transcript(LanguageGuess.of(""), emptyList())
                    } else {
                        val said = "Det är inte långt och vi går nu."
                        Transcript(LanguageGuess.of(said), listOf(Segment(0, 4_000, said, words(*said.split(' ').toTypedArray()))))
                    }
                },
                keep = { _, language, _ -> kept.complete(language) },
                progress = progress,
            )
            jobs.start(1, Engine.OnPhone(model), 900_000)
            withTimeout(10_000) { kept.await() } to second
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `a start with nothing to tell the language by doesn't settle it for the rest`() {
        val (language, partial) = languageKeptAfterAnUnsureStart(resumed = false)
        assertEquals("sv", language)
        assertEquals("what a resume would read", "sv", partial?.language)
    }

    @Test
    fun `a making resumed after such a start tells the language from what comes next`() {
        assertEquals("sv", languageKeptAfterAnUnsureStart(resumed = true).first)
    }
}
