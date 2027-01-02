package com.chaya.app.ask

import com.chaya.app.ai.AiClient
import com.chaya.app.ai.AiResult
import com.chaya.app.ai.AiService
import com.chaya.app.ai.AiSettings
import com.chaya.app.ai.Endpoint
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AskAnswererTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun sampleMoments(): List<SpokenMoment> = listOf(
        SpokenMoment(
            rank = 1,
            videoId = 1L,
            videoTitle = "Artisan Loaf Proofing Guide",
            language = "en",
            windowStartMs = 32_000L,
            windowEndMs = 75_000L,
            answerStartMs = 49_000L,
            playAtMs = 47_000L,
            excerpt = "If you skip the bench rest, the gluten stays tight and fights back when you shape it.",
            passageText = "Wait twenty minutes before shaping. If you skip the bench rest, the gluten stays tight and fights back when you shape it.",
            score = 8.4,
        ),
        SpokenMoment(
            rank = 2,
            videoId = 2L,
            videoTitle = "Bakery Crust Science",
            language = "en",
            windowStartMs = 148_000L,
            windowEndMs = 183_000L,
            answerStartMs = 166_000L,
            playAtMs = 164_000L,
            excerpt = "Cutting a loaf hot traps moisture inside; letting it rest lets the crumb finish setting.",
            passageText = "Set the hot loaf on a wire rack. Cutting a loaf hot traps moisture inside; letting it rest lets the crumb finish setting.",
            score = 7.1,
        ),
    )

    private fun localEndpoint(): Endpoint {
        val baseUrl = server.url("/v1").toString().trimEnd('/')
        val result = Endpoint.of(
            AiSettings(service = AiService.CUSTOM, address = baseUrl, model = "test-model"),
            key = null,
        )
        return (result as AiResult.Done).value
    }

    @Test
    fun `CitationVerifier discards uncited sentences and out-of-range citations`() {
        val raw = "Resting lets the gluten relax so dough shapes cleanly [1]. " +
            "This fabricated sentence has no citation at all. " +
            "This sentence cites a nonexistent moment [9]. " +
            "Cooling lets the crumb finish setting [2][99]."

        val verified = CitationVerifier.verify(raw, maxMoment = 2)
        assertNotNull(verified)
        assertEquals(2, verified!!.sentences.size)
        assertEquals("Resting lets the gluten relax so dough shapes cleanly.", verified.sentences[0].text)
        assertEquals(listOf(1), verified.sentences[0].citations)
        assertEquals("Cooling lets the crumb finish setting.", verified.sentences[1].text)
        assertEquals(listOf(2), verified.sentences[1].citations)
    }

    @Test
    fun `CitationVerifier returns null when no sentence has a valid citation`() {
        assertNull(CitationVerifier.verify("Bread needs rest to taste better.", maxMoment = 3))
        assertNull(CitationVerifier.verify("Bread needs rest [4].", maxMoment = 3))
        assertNull(CitationVerifier.verify("", maxMoment = 3))
    }

    @Test
    fun `AskAnswerer parses MockWebServer response and strips uncited sentences`() = runBlocking {
        val content = "Bench resting relaxes tight gluten before shaping [1]. " +
            "You should also buy a Dutch oven from France. " +
            "Cooling after baking lets the crumb set [2]."
        val responseBody = JSONObject()
            .put(
                "choices",
                JSONArray().put(
                    JSONObject().put(
                        "message",
                        JSONObject().put("role", "assistant").put("content", content),
                    ),
                ),
            )
            .toString()
        server.enqueue(MockResponse().setResponseCode(200).setBody(responseBody))

        val answerer = AskAnswerer(AiClient())
        val answer = answerer.answer(localEndpoint(), "test-model", "Why does bread need to rest?", sampleMoments())

        assertNotNull(answer)
        assertEquals(2, answer!!.sentences.size)
        assertEquals("Bench resting relaxes tight gluten before shaping.", answer.sentences[0].text)
        assertEquals(listOf(1), answer.sentences[0].citations)
        assertEquals("Cooling after baking lets the crumb set.", answer.sentences[1].text)
        assertEquals(listOf(2), answer.sentences[1].citations)

        val request = server.takeRequest()
        val sentBody = request.body.readUtf8()
        assertTrue("Prompt should include the question", "Why does bread need to rest?" in sentBody)
        assertTrue("Prompt should include moment [1]", "[1] Wait twenty minutes before shaping." in sentBody)
        assertTrue("Prompt should include moment [2]", "[2] Set the hot loaf on a wire rack." in sentBody)
        // What the privacy policy and the button say isn't sent
        for (kept in listOf("Artisan Loaf Proofing Guide", "Bakery Crust Science", "0:47", "2:44")) {
            assertFalse("The prompt must not include $kept", kept in sentBody)
        }
    }

    @Test
    fun `AskAnswerer returns null cleanly on HTTP error without throwing`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(500).setBody("""{"error":"server overloaded"}"""))

        val answerer = AskAnswerer(AiClient())
        val answer = answerer.answer(localEndpoint(), "test-model", "Why does bread need to rest?", sampleMoments())
        assertNull(answer)
    }
}
