package com.chaya.app.speech

import com.chaya.app.JsonObj
import com.chaya.app.SharedFixtures
import com.chaya.app.ai.AiError
import com.chaya.app.ai.AiResult
import com.chaya.app.ai.AiSettings
import com.chaya.app.ai.Endpoint
import com.chaya.app.subtitles.SubtitleLine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** Subtitles made by Groq or OpenAI with the person's key: what is sent, what is read back, and what stops it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CloudSpeechTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val server = MockWebServer()

    @After
    fun tearDown() = server.shutdown()

    private fun endpoint(): Endpoint =
        (Endpoint.of(AiSettings(service = "groq", address = server.url("/openai/v1").toString()), "gsk_test") as AiResult.Done).value

    /** What Groq answers with verbose_json and both granularities, for "Ask not what your country can do for you." */
    private val groq = JSONObject()
        .put("task", "transcribe").put("language", "English").put("duration", 4.2)
        .put("text", " Ask not what your country can do for you.")
        .put("segments", JSONArray().put(JSONObject().put("id", 0).put("start", 0.0).put("end", 4.2).put("text", " Ask not what your country can do for you.")))
        .put(
            "words",
            JSONArray().apply {
                "Ask not what your country can do for you.".split(' ').forEachIndexed { i, w ->
                    put(JSONObject().put("word", w).put("start", i * 0.4).put("end", i * 0.4 + 0.35))
                }
            },
        ).toString()

    @Test
    fun `the sound goes as a WAV with the model and word timings asked for, and the key only as a bearer`() {
        server.enqueue(MockResponse().setBody(groq))
        val heard = CloudListener().transcribe(endpoint(), CloudSpeech.GROQ, FloatArray(16_000) { 0.1f }, "en")
        val transcript = (heard as AiResult.Done).value
        assertEquals("en", transcript.language)
        assertEquals("Ask not what your country can do for you.", transcript.lines().single().text)
        assertEquals(1_200L to 1_550L, transcript.segments[0].words[3].let { it.start to it.end })

        val sent = server.takeRequest()
        assertEquals("/openai/v1/audio/transcriptions", sent.path)
        assertEquals("Bearer gsk_test", sent.getHeader("Authorization"))
        val body = sent.body.readByteArray()
        val text = String(body, Charsets.ISO_8859_1)
        for (part in listOf("name=\"model\"", "whisper-large-v3", "name=\"response_format\"", "verbose_json", "name=\"language\"")) {
            assertTrue(part, part in text)
        }
        assertEquals("both timings", 2, Regex("timestamp_granularities\\[]").findAll(text).count())
        assertTrue("a WAV file", "filename=\"sound.wav\"" in text && "RIFF" in text && "WAVEfmt " in text)
    }

    @Test
    fun `a WAV is 16 kHz mono 16-bit, its samples as they were`() {
        val wav = CloudListener.wav(floatArrayOf(0f, 0.5f, -1f, 2f))
        val b = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(44 + 8, wav.size)
        assertEquals(16_000, b.getInt(24))
        assertEquals(1, b.getShort(22).toInt())
        assertEquals(16, b.getShort(34).toInt())
        assertEquals(8, b.getInt(40))
        assertEquals(listOf(0, 16_384, -32_767, 32_767), (0 until 4).map { b.getShort(44 + it * 2).toInt() })
    }

    @Test
    fun `segments without words have them spread over their time, and the language is named either way`() {
        val json = """{"language": "russian", "text": "Привет мир", "segments": [{"start": 1.0, "end": 3.0, "text": " Привет мир"}]}"""
        val transcript = CloudListener.fromVerbose(json)!!
        assertEquals("ru", transcript.language)
        assertEquals(listOf(Word("Привет", 1_000, 2_000, 1f), Word("мир", 2_000, 3_000, 1f)), transcript.segments[0].words)
        assertEquals("fr", CloudListener.languageCode("fr"))
        assertEquals("", CloudListener.languageCode("Klingon"))
        assertNull(CloudListener.fromVerbose("not json"))
    }

    @Test
    fun `a refused key or a service not there is said in words`() {
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error": {"message": "Invalid API Key"}}"""))
        assertEquals(AiResult.Failed(AiError.RefusedKey), CloudListener().transcribe(endpoint(), CloudSpeech.GROQ, FloatArray(10), null))
        val gone = (Endpoint.of(AiSettings(service = "custom", address = "http://127.0.0.1:9/v1"), "k") as AiResult.Done).value
        assertEquals(AiResult.Failed(AiError.Unreachable), CloudListener().transcribe(gone, CloudSpeech.GROQ, FloatArray(10), null))
    }

    @Test
    fun `a cloud job sends each piece evened out, keeps its times in place, and stops in words when refused`() = runBlocking {
        val sent = mutableListOf<Pair<Float, String?>>()
        val kept = mutableListOf<Pair<String, List<SubtitleLine>>>()
        var refuse = false
        val scope = CoroutineScope(Dispatchers.IO)
        try {
            val jobs = SpeechJobs(
                scope = scope,
                models = SpeechModels(folder.newFolder()),
                decode = { _, onPiece ->
                    onPiece(FloatArray(16_000) { 0.01f * kotlin.math.sin(it * 0.1f) }, 0)
                    onPiece(FloatArray(16_000) { 0.01f * kotlin.math.sin(it * 0.1f) }, 300_000)
                    true
                },
                listen = { _, _, _, _, _ -> error("not on the phone") },
                listenCloud = { _, samples, language ->
                    sent += (samples.maxOf { kotlin.math.abs(it) }) to language
                    if (refuse) CloudHeard.Failed("Groq refused the key. Check it, or make a new one.")
                    else CloudHeard.Said(CloudListener.fromVerbose(groq)!!)
                },
                keep = { _, language, lines -> kept += language to lines; true },
            )
            jobs.start(7, Engine.Cloud(CloudSpeech.GROQ), 600_000)
            withTimeout(10_000) { jobs.states.first { it[7] == Making.Idle && kept.isNotEmpty() } }
            assertTrue("soft sound lifted before it is sent: ${sent[0].first}", sent[0].first > 0.05f)
            assertEquals("the language heard first is asked for after", listOf(null, "en"), sent.map { it.second })
            val (language, lines) = kept.single()
            assertEquals("en", language)
            assertEquals(300_000L - SpeechLines.EARLY, lines[1].start)

            refuse = true
            jobs.start(8, Engine.Cloud(CloudSpeech.GROQ), 600_000)
            val failed = withTimeout(10_000) { jobs.states.first { it[8] is Making.Failed }[8] }
            assertEquals(Making.Failed("Groq refused the key. Check it, or make a new one."), failed)
        } finally {
            scope.cancel()
        }
    }

    private fun gemini(): Endpoint =
        (Endpoint.of(AiSettings(service = "gemini", address = server.url("/v1beta/openai").toString()), "AIza_test") as AiResult.Done).value

    /**
     * What Gemini Transcribe answers through the Interactions API with word timings: the text, and a `word_info` for each
     * word, its text without the punctuation after it, where it starts in the text (in bytes) and when it was said.
     */
    private fun geminiAnswer(text: String, language: String = "en-US", seconds: Double = 0.4): String {
        val infos = JSONArray()
        Regex("[^\\s.,!?。？、]+").findAll(text).forEachIndexed { i, match ->
            val at = text.substring(0, match.range.first).toByteArray(Charsets.UTF_8).size
            infos.put(
                JSONObject().put("type", "word_info").put("text", match.value).put("start_index", at)
                    .put("end_index", at + match.value.toByteArray(Charsets.UTF_8).size)
                    .put("start_offset", "%.3fs".format(java.util.Locale.ROOT, i * seconds))
                    .put("end_offset", "%.3fs".format(java.util.Locale.ROOT, i * seconds + seconds - 0.05))
                    .put("language_code", language),
            )
        }
        val content = JSONObject().put("type", "text").put("text", text).put("annotations", infos)
        return JSONObject().put("id", "v1_abc").put("status", "completed").put("model", "gemini-transcribe-1")
            .put("steps", JSONArray().put(JSONObject().put("type", "model_output").put("content", JSONArray().put(content))))
            .toString()
    }

    @Test
    fun `Gemini Transcribe is sent the sound in the request, with the key only as Google's header, and not kept`() {
        server.enqueue(MockResponse().setBody(geminiAnswer("Ask not what your country can do for you. And so, my fellow Americans.")))
        val samples = FloatArray(16_000) { 0.1f }
        val heard = CloudListener().transcribe(gemini(), CloudSpeech.GEMINI, samples, "en")
        val transcript = (heard as AiResult.Done).value
        assertEquals("en", transcript.language)

        val sent = server.takeRequest()
        assertEquals("/v1beta/interactions", sent.path)
        assertEquals("AIza_test", sent.getHeader("x-goog-api-key"))
        assertNull("the key goes nowhere else", sent.getHeader("Authorization"))
        assertEquals(CloudListener.GEMINI_REVISION, sent.getHeader("Api-Revision"))
        val body = JSONObject(sent.body.readUtf8())
        assertEquals("gemini-transcribe-1", body.getString("model"))
        assertEquals("not stored by Google for later", false, body.getBoolean("store"))
        val config = body.getJSONObject("generation_config").getJSONObject("transcription_config")
        assertEquals("verbatim", config.getJSONObject("mode").getString("type"))
        assertEquals("word", config.getJSONObject("mode").getJSONArray("timestamp_granularities").getString(0))
        assertEquals("en", config.getJSONArray("language_codes").getString(0))
        val audio = body.getJSONArray("input").getJSONObject(0)
        assertEquals("audio" to "audio/wav", audio.getString("type") to audio.getString("mime_type"))
        val wav = java.util.Base64.getDecoder().decode(audio.getString("data"))
        assertTrue("a WAV file", wav.copyOfRange(0, 4).contentEquals("RIFF".toByteArray()))
        assertEquals(CloudListener.wav(samples).size, wav.size)
    }

    @Test
    fun `Gemini's words keep the punctuation after them, at their times, and each sentence is a segment`() {
        server.enqueue(MockResponse().setBody(geminiAnswer("Ask not what your country can do for you. And so, my fellow Americans.")))
        val transcript = (CloudListener().transcribe(gemini(), CloudSpeech.GEMINI, FloatArray(10), null) as AiResult.Done).value
        assertEquals(
            listOf("Ask not what your country can do for you.", "And so, my fellow Americans."),
            transcript.segments.map { it.text },
        )
        val words = transcript.segments.flatMap { it.words }
        assertEquals(listOf("you.", "And", "so,"), words.subList(8, 11).map { it.text })
        assertEquals(1_200L to 1_550L, words[3].let { it.start to it.end })
        assertEquals(words[0].start to words[8].end, transcript.segments[0].start to transcript.segments[0].end)
        assertEquals("Ask not what your country can do for you.", transcript.lines().first().text)
        assertTrue("no language was asked for", "language_codes" !in server.takeRequest().body.readUtf8())
    }

    @Test
    fun `a language written without spaces is cut into sentences by the bytes Gemini counts, and named without its region`() {
        val transcript = CloudListener.fromGemini(geminiAnswer("こんにちは。元気ですか？", language = "ja-JP"), 10_000)!!
        assertEquals("ja", transcript.language)
        assertEquals(listOf("こんにちは。", "元気ですか？"), transcript.segments.map { it.text })
        assertEquals(400L, transcript.segments[1].start)
    }

    @Test
    fun `Gemini's text without times is spread over the piece, and an answer that failed or refused the key says so`() {
        val untimed = JSONObject().put("status", "completed").put(
            "steps",
            JSONArray().put(
                JSONObject().put("type", "model_output")
                    .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", "Hello there"))),
            ),
        ).toString()
        val spread = CloudListener.fromGemini(untimed, 4_000)!!
        assertEquals(listOf(Word("Hello", 0, 2_000, 1f), Word("there", 2_000, 4_000, 1f)), spread.segments.single().words)
        assertNull(CloudListener.fromGemini("""{"status": "completed", "steps": []}""", 4_000))

        server.enqueue(MockResponse().setBody("""{"status": "failed", "errors": [{"code": 3, "message": "The audio could not be read."}]}"""))
        assertEquals(
            AiResult.Failed(AiError.Said("The audio could not be read.")),
            CloudListener().transcribe(gemini(), CloudSpeech.GEMINI, FloatArray(10), null),
        )
        server.enqueue(
            MockResponse().setResponseCode(400)
                .setBody("""{"error": {"code": 400, "message": "API key not valid. Please pass a valid API key.", "status": "INVALID_ARGUMENT"}}"""),
        )
        assertEquals(AiResult.Failed(AiError.RefusedKey), CloudListener().transcribe(gemini(), CloudSpeech.GEMINI, FloatArray(10), null))
    }

    @Test
    fun `the person's own service is asked for their model at their address, with no key when it takes none`() {
        server.enqueue(MockResponse().setBody(groq))
        val own = (Endpoint.of(AiSettings(service = "custom", address = server.url("/v1").toString()), null) as AiResult.Done).value
        val heard = CloudListener().transcribe(own, CloudSpeech.OWN, FloatArray(16_000) { 0.1f }, null, "Systran/faster-whisper-large-v3")
        assertEquals("Ask not what your country can do for you.", (heard as AiResult.Done).value.lines().single().text)
        val sent = server.takeRequest()
        assertEquals("/v1/audio/transcriptions", sent.path)
        assertNull(sent.getHeader("Authorization"))
        assertTrue("its model", "Systran/faster-whisper-large-v3" in String(sent.body.readByteArray(), Charsets.ISO_8859_1))
        // Silence is heard as nothing; words without any times are not subtitles, and it says it answered wrongly
        server.enqueue(MockResponse().setBody("""{"text": "", "segments": []}"""))
        assertEquals(0, (CloudListener().transcribe(own, CloudSpeech.OWN, FloatArray(10), null, "m") as AiResult.Done).value.segments.size)
        server.enqueue(MockResponse().setBody("""{"text": "Ask not what your country can do for you."}"""))
        assertEquals(AiResult.Failed(AiError.NotJson), CloudListener().transcribe(own, CloudSpeech.OWN, FloatArray(10), null, "m"))
        // A making with it is kept by name, to carry on after a restart
        assertEquals(Engine.Cloud(CloudSpeech.OWN), Engine.of(Engine.Cloud(CloudSpeech.OWN).key))
        assertEquals(Engine.Cloud(CloudSpeech.GEMINI), Engine.of(Engine.Cloud(CloudSpeech.GEMINI).key))
    }

    @Test
    fun `redirects are not followed and never forward API keys`() {
        val target = MockWebServer()
        try {
            val location = target.url("/stolen").toString()
            val listener = CloudListener()
            for (code in listOf(307, 302)) {
                target.enqueue(MockResponse().setBody("{}"))
                server.enqueue(MockResponse().setResponseCode(code).setHeader("Location", location))
                assertEquals(
                    "gemini transcribe $code",
                    AiResult.Failed(AiError.Status(code)),
                    listener.transcribe(gemini(), CloudSpeech.GEMINI, FloatArray(10), null),
                )

                target.enqueue(MockResponse().setBody("{}"))
                server.enqueue(MockResponse().setResponseCode(code).setHeader("Location", location))
                assertEquals(
                    "groq transcribe $code",
                    AiResult.Failed(AiError.Status(code)),
                    listener.transcribe(endpoint(), CloudSpeech.GROQ, FloatArray(10), null),
                )
            }
            assertEquals("redirect target must receive zero requests", 0, target.requestCount)
        } finally {
            target.shutdown()
        }
    }

    @Test
    fun `HTTP 429 retries up to four attempts on Whisper and Gemini and stops on non-429 errors`() {
        // Whisper: 3 rate limits then success on 4th attempt
        repeat(3) {
            server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "0").setBody("{}"))
        }
        server.enqueue(MockResponse().setBody(groq))
        val whisperHeard = CloudListener().transcribe(endpoint(), CloudSpeech.GROQ, FloatArray(16_000) { 0.1f }, "en")
        assertTrue("Whisper succeeds on 4th attempt: $whisperHeard", whisperHeard is AiResult.Done)
        assertEquals(4, server.requestCount)

        // Gemini: 1 rate limit then success on 2nd attempt
        val beforeGemini = server.requestCount
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "0").setBody("{}"))
        server.enqueue(MockResponse().setBody(geminiAnswer("Hello world.")))
        val geminiHeard = CloudListener().transcribe(gemini(), CloudSpeech.GEMINI, FloatArray(16_000) { 0.1f }, "en")
        assertTrue("Gemini succeeds on 2nd attempt: $geminiHeard", geminiHeard is AiResult.Done)
        assertEquals(2, server.requestCount - beforeGemini)

        // Exhaustion after 4 attempts returns RateLimited
        val beforeExhaust = server.requestCount
        repeat(4) {
            server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "0").setBody("{}"))
        }
        val exhausted = CloudListener().transcribe(endpoint(), CloudSpeech.GROQ, FloatArray(10), null)
        assertEquals(AiResult.Failed(AiError.RateLimited(0)), exhausted)
        assertEquals(4, server.requestCount - beforeExhaust)

        // Non-429 error is never retried
        val before401 = server.requestCount
        server.enqueue(MockResponse().setResponseCode(401).setBody("{}"))
        assertEquals(AiResult.Failed(AiError.RefusedKey), CloudListener().transcribe(endpoint(), CloudSpeech.GROQ, FloatArray(10), null))
        assertEquals(1, server.requestCount - before401)
    }

    @Test
    fun `Retry-After defaults to 20 seconds and clamps negative and large values to 0 through 90 seconds`() {
        val waits = mutableListOf<Long>()
        val listener = CloudListener { millis, _ ->
            waits += millis
            false
        }
        server.enqueue(MockResponse().setResponseCode(429).setBody("{}")) // absent -> 20s
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "300").setBody("{}")) // capped -> 90s
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "-5").setBody("{}")) // clamped -> 0s
        server.enqueue(MockResponse().setBody(groq))
        val heard = listener.transcribe(endpoint(), CloudSpeech.GROQ, FloatArray(10), "en")
        assertTrue("succeeds after 3 rate-limit retries: $heard", heard is AiResult.Done)
        assertEquals(listOf(20_000L, 90_000L, 0L), waits)
    }

    @Test
    fun `cancel during Retry-After backoff stops immediately and does not block later calls`() {
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "60").setBody("{}"))
        val backoffStarted = CountDownLatch(1)
        val observedWaitMs = AtomicReference<Long>()
        val listener = CloudListener { millis, latch ->
            observedWaitMs.set(millis)
            backoffStarted.countDown()
            latch.await(millis, TimeUnit.MILLISECONDS)
        }
        val result = AtomicReference<AiResult<Transcript>>()
        val done = CountDownLatch(1)
        val worker = thread {
            result.set(listener.transcribe(endpoint(), CloudSpeech.GROQ, FloatArray(10), null))
            done.countDown()
        }
        // Wait until the worker enters Retry-After backoff, then cancel deterministically
        server.takeRequest(5, TimeUnit.SECONDS)
        assertTrue("worker must enter Retry-After backoff", backoffStarted.await(5, TimeUnit.SECONDS))
        assertEquals(60_000L, observedWaitMs.get())
        listener.cancel()
        assertTrue("cancel must wake retry wait immediately", done.await(5, TimeUnit.SECONDS))
        worker.join(2_000)
        assertEquals(AiResult.Failed(AiError.Unreachable), result.get())

        // Subsequent transcribe on the same listener resets cancellation state and succeeds
        server.enqueue(MockResponse().setBody(groq))
        val later = listener.transcribe(endpoint(), CloudSpeech.GROQ, FloatArray(10), "en")
        assertTrue("later transcribe succeeds after prior cancel: $later", later is AiResult.Done)
    }

    @Test
    fun `verbose_json handles missing and negative timestamps without throwing and Gemini ignores non-finite offsets`() {
        // Missing word times default to 0, negative word/segment times clamp to 0, segments with missing start/end are skipped
        val json = """
            {
              "language": "en",
              "text": "hello world",
              "words": [
                {"word": "hello"},
                {"word": "world", "start": -1.5, "end": -0.2}
              ],
              "segments": [
                {"text": "missing times"},
                {"start": 1.0, "text": "missing end"},
                {"end": 2.0, "text": "missing start"},
                {"start": -2.0, "end": -0.5, "text": "clamped"}
              ]
            }
        """.trimIndent()
        val transcript = CloudListener.fromVerbose(json)!!
        assertEquals(1, transcript.segments.size)
        val seg = transcript.segments.single()
        assertEquals(0L to 0L, seg.start to seg.end)
        assertEquals(listOf(Word("hello", 0L, 0L, 1f), Word("world", 0L, 0L, 1f)), seg.words)

        // Gemini non-finite offsets ("NaNs", "Infinitys") do not throw and fall back cleanly
        val badGemini = JSONObject().put("status", "completed").put(
            "steps",
            JSONArray().put(
                JSONObject().put("type", "model_output").put(
                    "content",
                    JSONArray().put(
                        JSONObject().put("type", "text").put("text", "Hello world").put(
                            "annotations",
                            JSONArray()
                                .put(JSONObject().put("type", "word_info").put("text", "Hello").put("start_offset", "Infinitys").put("end_offset", "NaNs"))
                                .put(JSONObject().put("type", "word_info").put("text", "world").put("start_offset", "NaNs").put("end_offset", "Infinitys")),
                        ),
                    ),
                ),
            ),
        ).toString()
        val geminiTranscript = CloudListener.fromGemini(badGemini, 2_000)!!
        assertEquals(listOf("Hello", "world"), geminiTranscript.segments.single().words.map { it.text })
    }

    @Test
    fun `languageCode requires ASCII letters for short codes and uses the fixed language table`() {
        assertEquals("en", CloudListener.languageCode("EN"))
        assertEquals("yue", CloudListener.languageCode("yue"))
        assertEquals("ht", CloudListener.languageCode("haitian creole"))
        assertEquals("yue", CloudListener.languageCode("Cantonese"))
        assertEquals("jw", CloudListener.languageCode("Javanese"))
        assertEquals("", CloudListener.languageCode("12"))
        assertEquals("", CloudListener.languageCode("日本"))
        assertEquals("", CloudListener.languageCode("éé"))
        assertEquals("", CloudListener.languageCode("e-"))
    }

    @Test
    fun `spread splits on Unicode whitespace and clamps inverted timestamps`() {
        val json = """{"language": "en", "text": "a\tb\nc\u00A0d\u3000e", "segments": [{"start": 5.0, "end": 2.0, "text": "a\tb\nc\u00A0d\u3000e"}]}"""
        val transcript = CloudListener.fromVerbose(json)!!
        val words = transcript.segments.single().words
        assertEquals(listOf("a", "b", "c", "d", "e"), words.map { it.text })
        assertTrue("non-negative durations even when end < start", words.all { it.end > it.start })
        assertEquals(5_000L to 5_001L, words[0].start to words[0].end)
    }

    private fun assertTranscriptMatches(name: String, actual: Transcript?, expected: JsonObj?) {
        if (expected == null) {
            assertNull("$name: expected null", actual)
            return
        }
        val transcript = actual ?: error("$name: expected Transcript, got null")
        assertEquals("$name: language", expected.str("language"), transcript.language)
        val expectedSegments = expected.objList("segments")
        assertEquals("$name: segment count", expectedSegments.size, transcript.segments.size)
        for ((seg, expSeg) in transcript.segments.zip(expectedSegments)) {
            assertEquals("$name: seg.start", expSeg.long("start"), seg.start)
            assertEquals("$name: seg.end", expSeg.long("end"), seg.end)
            assertEquals("$name: seg.text", expSeg.str("text"), seg.text)
            val expWords = expSeg.objList("words")
            assertEquals("$name: word count", expWords.size, seg.words.size)
            for ((w, expW) in seg.words.zip(expWords)) {
                assertEquals("$name: word.text", expW.str("text"), w.text)
                assertEquals("$name: word.start", expW.long("start"), w.start)
                assertEquals("$name: word.end", expW.long("end"), w.end)
            }
        }
        assertEquals("$name: lines", expected.strList("lines"), transcript.lines().map { it.text })
    }

    @Test
    fun `shared cloud speech parity fixture matches direct parsers and transcribe paths`() {
        val parity = SharedFixtures.load("cloud-speech-parity.json")

        for (case in parity.objList("verbose_cases")) {
            val name = case.str("name")
            val raw = case.obj("json").toJsonString()
            val expected = case.optObj("expected")
            assertTranscriptMatches(name, CloudListener.fromVerbose(raw), expected)

            server.enqueue(MockResponse().setBody(raw))
            val result = CloudListener().transcribe(endpoint(), CloudSpeech.GROQ, FloatArray(Sound16k.RATE), null)
            if (expected == null) {
                assertEquals("$name: transcribe expected NotJson", AiResult.Failed(AiError.NotJson), result)
            } else {
                assertTranscriptMatches(name, (result as AiResult.Done).value, expected)
            }
        }

        for (case in parity.objList("gemini_cases")) {
            val name = case.str("name")
            val lengthMs = case.long("length_ms")
            val raw = case.obj("json").toJsonString()
            val expected = case.optObj("expected")
            assertTranscriptMatches(name, CloudListener.fromGemini(raw, lengthMs), expected)

            server.enqueue(MockResponse().setBody(raw))
            val samples = FloatArray((lengthMs * Sound16k.RATE / 1000L).toInt())
            val result = CloudListener().transcribe(gemini(), CloudSpeech.GEMINI, samples, null)
            assertTranscriptMatches(name, (result as AiResult.Done).value, expected)
        }

        for (case in parity.objList("error_cases")) {
            val name = case.str("name")
            val wire = case.str("wire")
            val raw = case.obj("json").toJsonString()
            val expectedError: AiError = when (val kind = case.str("expected_error")) {
                "not_json" -> AiError.NotJson
                "said" -> AiError.Said(case.str("expected_message"))
                else -> error("$name: unexpected expected_error '$kind'")
            }
            server.enqueue(MockResponse().setBody(raw))
            val result = when (wire) {
                "gemini" -> CloudListener().transcribe(gemini(), CloudSpeech.GEMINI, FloatArray(Sound16k.RATE), null)
                "whisper" -> CloudListener().transcribe(endpoint(), CloudSpeech.GROQ, FloatArray(Sound16k.RATE), null)
                else -> error("$name: unexpected wire '$wire'")
            }
            assertEquals("$name: transcribe error", AiResult.Failed(expectedError), result)
        }
    }
}
