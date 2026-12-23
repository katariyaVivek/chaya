package com.chaya.app.subtitles

import com.chaya.app.SharedFixtures
import com.chaya.app.ai.AiClient
import com.chaya.app.ai.AiError
import com.chaya.app.ai.AiResult
import com.chaya.app.ai.AiSettings
import com.chaya.app.ai.Endpoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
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
import java.util.Collections

/** `core::translate`'s cases, ported, against a stand-in model; and the versions kept beside the subtitles. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TranslateTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val server = MockWebServer()
    private val sent: MutableList<String> = Collections.synchronizedList(mutableListOf())

    @After
    fun tearDown() = server.shutdown()

    private fun endpoint(): Endpoint =
        (Endpoint.of(AiSettings(service = "openai", address = server.url("/v1").toString(), model = "m"), "k") as AiResult.Done).value

    /** The numbers a request asks for, from its "one item for each of the numbers …" line. */
    private fun asked(user: String): List<Int> =
        user.substringAfter("each of the numbers ").substringBefore(" and no others").split(", ").map { it.toInt() }

    private fun userOf(request: RecordedRequest): String =
        JSONObject(request.body.readUtf8()).getJSONArray("messages").getJSONObject(1).getString("content")

    private fun reply(items: List<Pair<Int, String>>): MockResponse {
        val lines = JSONArray().apply { items.forEach { (n, text) -> put(JSONObject().put("n", n).put("text", text)) } }
        val content = JSONObject().put("lines", lines).toString()
        return MockResponse().setBody(
            JSONObject().put("choices", JSONArray().put(JSONObject().put("message", JSONObject().put("content", content)))).toString(),
        )
    }

    /** A model answering each line asked for with "ES n", except as [leave] (n, asked alone) says. */
    private fun model(leave: (Int, Boolean) -> Boolean = { _, _ -> false }, answer: ((String) -> MockResponse)? = null) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val user = userOf(request)
                sent += user
                answer?.let { return it(user) }
                val asked = asked(user)
                val alone = asked.size == 1
                return reply(asked.filter { !leave(it, alone) }.map { it to "ES $it" })
            }
        }
    }

    private fun lines(count: Int) = (1..count).map { "Line number $it of the talk." }

    private suspend fun run(lines: List<String>, done: MutableList<String?>): TranslateError? =
        Translator(AiClient()).translate(endpoint(), Translator.Job("A walk in the park", lines, "Spanish", "small"), done)

    @Test
    fun `every line goes out numbered in batches and comes back in step`() = runTest {
        model()
        val done = mutableListOf<String?>()
        assertNull(run(lines(100), done))
        assertEquals((1..100).map { "ES $it" }, done)
        assertEquals("100 lines in batches of 40", 3, sent.size)
        assertEquals((1..40).toList(), asked(sent[0]))
        assertEquals((81..100).toList(), asked(sent[2]))
        // Each batch carries the title and the whole transcript.
        assertTrue(sent[2].contains("Video title: A walk in the park"))
        assertTrue(sent[2].contains("1: Line number 1 of the talk.") && sent[2].contains("100: Line number 100 of the talk."))
        assertTrue(sent[2].contains("into Spanish"))
    }

    @Test
    fun `a line the reply leaves out is asked for on its own`() = runTest {
        model(leave = { n, alone -> n == 7 && !alone })
        val done = mutableListOf<String?>()
        assertNull(run(lines(10), done))
        assertEquals("ES 7", done[6])
        assertEquals(2, sent.size)
        assertEquals(listOf(7), asked(sent[1]))
    }

    @Test
    fun `two lines merged into one leave the second to be asked again`() = runTest {
        model(answer = { user ->
            val asked = asked(user)
            if (asked.size == 1) reply(listOf(asked[0] to "ES ${asked[0]}"))
            else reply(asked.filter { it != 5 }.map { it to if (it == 4) "ES 4 y ES 5" else "ES $it" })
        })
        val done = mutableListOf<String?>()
        assertNull(run(lines(8), done))
        assertEquals("every line has its own, in step", "ES 5", done[4])
        assertEquals(8, done.count { it != null })
    }

    @Test
    fun `a line never given leaves the rest kept and says how many, and only it is asked for again`() = runTest {
        model(leave = { n, _ -> n == 3 })
        val done = mutableListOf<String?>()
        assertEquals(TranslateError.Incomplete(1), run(lines(5), done))
        assertEquals(4, done.count { it != null })
        assertEquals("the batch, then the line alone twice", 1 + Translator.ALONE, sent.size)
        sent.clear()
        model()
        assertNull(run(lines(5), done))
        assertEquals("nothing is paid for twice", listOf(listOf(3)), sent.map(::asked))
    }

    @Test
    fun `a rate limit is waited out and a refused key stops it`() = runBlocking {
        var tries = 0
        model(answer = { user ->
            tries++
            if (tries == 1) MockResponse().setResponseCode(429).setHeader("Retry-After", "0").setBody("{}")
            else reply(asked(user).map { it to "ES $it" })
        })
        val done = mutableListOf<String?>()
        assertNull(run(lines(3), done))
        assertEquals(2, tries)
        model(answer = { MockResponse().setResponseCode(401).setBody("""{"error": {"message": "bad key"}}""") })
        assertEquals(TranslateError.Ai(AiError.RefusedKey), run(lines(3), mutableListOf()))
    }

    @Test
    fun `a long transcript goes as the lines around the batch`() {
        val source = (1..3000).map { "A rather long line of the talk, number $it." }
        val question = Translator.question(Translator.Job("Long", source, "Hindi", "m"), (1500 until 1540).toList())
        assertTrue("${question.length}", question.length < Translator.AROUND + 8_000)
        assertTrue(question.contains("1490: ") && question.contains("1550: "))
        assertFalse("not the start of a long video", question.contains("\n1: "))
    }

    @Test
    fun `batches are runs of lines not yet translated`() {
        val done = MutableList<String?>(10) { null }.also { it[2] = "x"; it[3] = "x" }
        assertEquals(listOf(listOf(0, 1), listOf(4, 5, 6, 7, 8, 9)), Translator.batches(lines(10), done))
        val long = List(5) { "x".repeat(1_400) }
        assertEquals("by characters", listOf(listOf(0, 1), listOf(2, 3), listOf(4)), Translator.batches(long, List(5) { null }))
    }

    @Test
    fun `a reply's lines are read by number whatever the number's type`() {
        val reply = JSONObject(
            """{"lines": [{"n": 1, "text": " Hola "}, {"n": "2", "text": "Adiós"}, {"n": 9, "text": "x"}, {"n": 3, "text": ""}]}""",
        )
        assertEquals(listOf(0 to "Hola", 1 to "Adiós"), Translator.read(reply, 3))
    }

    @Test
    fun `a version is kept for each language and model, shown, and goes with the download`() {
        val dir = folder.newFolder()
        val store = TranslationStore(dir)
        assertEquals(VideoTranslations(), store.load(12))
        val groq = Translation("en", "es", "Groq · llama", 1, listOf("Hola", null))
        store.keep(12, groq)
        store.keep(12, Translation("en", "es", "OpenAI · gpt", 2, listOf("Hola", "Adiós")))
        val carried = store.keep(12, groq.copy(lines = listOf("Hola", "Chao")))
        assertEquals(2, carried.versions.size)
        assertEquals("carrying on shows that version", 0, carried.shown)
        assertEquals(listOf("Hola", "Chao"), store.load(12).shown(2)?.lines)
        assertNull("a version that no longer fits the lines is not shown", store.load(12).shown(3))
        assertEquals(null, store.show(12, null).shown)
        assertEquals(null, store.load(12).shown)
        File(dir, "12.en.srt").writeText("1\n00:00:01,000 --> 00:00:02,000\nHello\n")
        SubtitleStore(dir).forget(12)
        assertEquals(VideoTranslations(), store.load(12))
    }

    @Test
    fun `a translation runs in the app's scope, keeps every batch, and says what stopped it`() = runBlocking {
        model(leave = { n, _ -> n == 2 })
        val dir = folder.newFolder()
        val store = TranslationStore(dir)
        val subtitles = SavedSubtitles("en", (1..3).map { SubtitleLine(it * 1000L, it * 1000L + 500, "Line $it") })
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val notSetUpScope = CoroutineScope(Dispatchers.IO)
        try {
            val jobs = TranslationJobs(
                scope = scope,
                store = store,
                subtitles = { subtitles },
                translator = Translator(AiClient()),
                settings = { AiSettings(service = "groq", model = "llama") },
                endpoint = { AiResult.Done(endpoint()) },
            )
            jobs.start(12, "Talk", "es")
            val failed = withTimeout(10_000) { jobs.states.first { it[12] is Translating.Failed }[12] }
            assertEquals(Translating.Failed("The model left out a line. Try again: what's translated is kept."), failed)
            val kept = store.load(12).versions.single()
            assertEquals("Groq · llama", kept.model)
            assertEquals(listOf("ES 1", null, "ES 3"), kept.lines)
            assertTrue("into Spanish, named in English for the model", sent.first().contains("into Spanish"))

            val notSetUp = TranslationJobs(notSetUpScope, store, { subtitles }, Translator(AiClient()), { AiSettings() }, { AiResult.Failed(AiError.NotSetUp) })
            notSetUp.start(12, "Talk", "es")
            val said = withTimeout(10_000) { notSetUp.states.first { it[12] is Translating.Failed }[12] }
            assertTrue((said as Translating.Failed).message.contains("AI model"))
        } finally {
            scope.cancel()
            notSetUpScope.cancel()
        }
    }

    @Test
    fun `keep preserves TranslationPlace INSTEAD on updates, new versions, and reloads from disk`() {
        val dir = folder.newFolder()
        val store = TranslationStore(dir)
        val es = Translation("en", "es", "Groq · llama", 1, listOf("Hola", null))
        store.keep(12, es)
        assertEquals(TranslationPlace.INSTEAD, store.place(12, TranslationPlace.INSTEAD).place)

        // Updating an existing version (e.g. batch progress or resume) keeps INSTEAD.
        val updated = store.keep(12, es.copy(lines = listOf("Hola", "Adiós")))
        assertEquals(TranslationPlace.INSTEAD, updated.place)
        assertEquals(TranslationPlace.INSTEAD, TranslationStore(dir).load(12).place)

        // Saving a new version (different language or model) keeps INSTEAD.
        val added = store.keep(12, Translation("en", "fr", "OpenAI · gpt", 2, listOf("Bonjour", "Au revoir")))
        assertEquals(TranslationPlace.INSTEAD, added.place)
        assertEquals(TranslationPlace.INSTEAD, TranslationStore(dir).load(12).place)
    }

    @Test
    fun `shared translate fixture cases match across endsSentence, sentences, batches, question, and read`() {
        val fixture = SharedFixtures.load("translate.json")

        for (case in fixture.objList("ends_sentence")) {
            val line = case.str("line")
            assertEquals(line, case.bool("expected"), Translator.endsSentence(line))
        }

        for (case in fixture.objList("sentences")) {
            val name = case.str("name")
            val lines = case.strList("lines")
            val asked = case.intList("asked")
            val expected = case.arr("expected").map { pair ->
                val bounds = pair as List<*>
                (bounds[0] as Number).toInt()..(bounds[1] as Number).toInt()
            }
            assertEquals(name, expected, Translator.sentences(lines, asked))
        }

        for (case in fixture.objList("batches")) {
            val name = case.str("name")
            val lines = case.strList("lines")
            val done = case.arr("done").map { it as String? }
            val expected = case.arr("expected").map { batch ->
                (batch as List<*>).map { (it as Number).toInt() }
            }
            assertEquals(name, expected, Translator.batches(lines, done))
        }

        val charLimit = fixture.obj("char_limit_batch")
        val count = charLimit.int("count")
        val text = charLimit.str("repeat_char").repeat(charLimit.int("repeat_count"))
        val expectedCharLimit = charLimit.arr("expected").map { batch ->
            (batch as List<*>).map { (it as Number).toInt() }
        }
        assertEquals(expectedCharLimit, Translator.batches(List(count) { text }, List(count) { null }))

        for (case in fixture.objList("char_limit_batches")) {
            val name = case.str("name")
            val lineCount = case.int("count")
            val line = case.str("repeat_char").repeat(case.int("repeat_count")) + case.str("suffix")
            val expected = case.arr("expected").map { batch ->
                (batch as List<*>).map { (it as Number).toInt() }
            }
            assertEquals(name, expected, Translator.batches(List(lineCount) { line }, List(lineCount) { null }))
        }

        for (case in fixture.objList("read")) {
            val name = case.str("name")
            val reply = JSONObject(case.obj("reply").toJsonString())
            val expected = case.arr("expected").map { entry ->
                val pair = entry as List<*>
                (pair[0] as Number).toInt() to (pair[1] as String)
            }
            assertEquals(name, expected, Translator.read(reply, case.int("count")))
        }

        val qCase = fixture.obj("question_long_transcript")
        val prefix = qCase.str("line_prefix")
        val suffix = qCase.str("line_suffix")
        val longLines = (1..qCase.int("line_count")).map { "$prefix$it$suffix" }
        val longAsked = (qCase.int("asked_start") until qCase.int("asked_end")).toList()
        val longQuestion = Translator.question(
            Translator.Job(qCase.str("title"), longLines, qCase.str("into"), qCase.str("model")),
            longAsked,
        )
        assertTrue(longQuestion.codePointCount(0, longQuestion.length) < Translator.AROUND + qCase.int("max_length_over_around"))
        for (needle in qCase.strList("must_contain")) {
            assertTrue("question missing: $needle", needle in longQuestion)
        }
        for (needle in qCase.strList("must_not_contain")) {
            assertFalse("question unexpectedly contained: $needle", needle in longQuestion)
        }

        for (case in fixture.objList("question_cases")) {
            val name = case.str("name")
            val source = case.optStrList("lines") ?: run {
                val unit = case.str("repeat_line").repeat(case.int("repeat_times"))
                List(case.int("line_count")) { unit }
            }
            val asked = if (case.contains("asked")) {
                case.intList("asked")
            } else {
                (case.int("asked_start") until case.int("asked_end")).toList()
            }
            val q = Translator.question(
                Translator.Job(case.str("title"), source, case.str("into"), case.str("model")),
                asked,
            )
            case.optInt("max_chars_over_around")?.let { over ->
                val chars = q.codePointCount(0, q.length)
                assertTrue("question case $name too long: $chars", chars < Translator.AROUND + over)
            }
            for (needle in case.strList("must_contain")) {
                assertTrue("question case $name missing: $needle", needle in q)
            }
            for (needle in case.strList("must_not_contain")) {
                assertFalse("question case $name unexpectedly contained: $needle", needle in q)
            }
        }
    }
}
