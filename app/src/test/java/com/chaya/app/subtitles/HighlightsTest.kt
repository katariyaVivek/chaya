package com.chaya.app.subtitles

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.chaya.app.SharedFixtures
import com.chaya.app.ai.AiClient
import com.chaya.app.ai.AiError
import com.chaya.app.ai.AiResult
import com.chaya.app.ai.AiSettings
import com.chaya.app.ai.Endpoint
import com.chaya.app.ui.player.HighlightsSheet
import com.chaya.app.ui.player.highlightSpans
import kotlinx.coroutines.test.runTest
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

/** Shared cases from `desktop/core/tests/fixtures/highlights.json`, plus Android highlight storage and sheet tests. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HighlightsTest {
    @get:Rule
    val composeRule = createComposeRule()

    @get:Rule
    val folder = TemporaryFolder()

    private val fixture = SharedFixtures.load("highlights.json")

    private val server = MockWebServer()

    @After
    fun tearDown() = server.shutdown()

    private fun endpoint(): Endpoint =
        (Endpoint.of(AiSettings(service = "openai", address = server.url("/v1").toString(), model = "m"), "k") as AiResult.Done).value

    /** [count] lines, each 4 s long with a second between. */
    private fun lines(count: Int) = (0 until count).map { SubtitleLine(it * 5_000L, it * 5_000L + 4_000, "Line ${it + 1} of the talk.") }

    private fun answering(highlights: String) {
        val content = JSONObject().put("highlights", JSONArray(highlights)).toString()
        server.enqueue(
            MockResponse().setBody(JSONObject().put("choices", JSONArray().put(JSONObject().put("message", JSONObject().put("content", content)))).toString()),
        )
    }

    private suspend fun run(title: String, lines: List<SubtitleLine>, language: String, count: Int) =
        HighlightFinder(AiClient()).find(endpoint(), "m", HighlightFinder.Video(title, lines, language), count)

    @Test
    fun `shared find_cases fixture cases match`() = runTest {
        for (case in fixture.objList("find_cases")) {
            val name = case.str("name")
            val replyHighlights = JSONObject(case.toJsonString()).getJSONArray("reply_highlights").toString()
            answering(replyHighlights)
            val found = (run(case.str("title"), lines(case.int("line_count")), case.str("language"), case.int("ask_count")) as AiResult.Done).value
            val expected = case.objList("expected").map {
                Highlight(it.str("title"), it.str("reason"), it.int("first"), it.int("last"), it.long("start"), it.long("end"))
            }
            assertEquals(name, expected, found)
            val user = JSONObject(server.takeRequest().body.readUtf8()).getJSONArray("messages").getJSONObject(1).getString("content")
            for (needle in case.strList("prompt_contains")) {
                assertTrue("$name prompt missing: $needle", user.contains(needle))
            }
        }
    }

    @Test
    fun `shared prose_reply fixture case matches`() = runTest {
        val prose = fixture.obj("prose_reply")
        val expectedRequests = prose.int("expected_requests")
        val body = JSONObject().put(
            "choices",
            JSONArray().put(JSONObject().put("message", JSONObject().put("content", prose.str("prose")))),
        ).toString()
        repeat(expectedRequests) {
            server.enqueue(MockResponse().setBody(body))
        }
        assertEquals(
            AiResult.Failed(AiError.NotJson),
            run(prose.str("title"), lines(prose.int("line_count")), prose.str("language"), prose.int("ask_count")),
        )
        assertEquals(expectedRequests, server.requestCount)
    }

    @Test
    fun `shared long_video_parts fixture case matches`() {
        val longCase = fixture.obj("long_video_parts")
        val stepMs = longCase.long("step_ms")
        val durationMs = longCase.long("duration_ms")
        val lineText = longCase.str("line_text")
        val long = (0 until longCase.int("line_count")).map {
            SubtitleLine(it * stepMs, it * stepMs + durationMs, lineText)
        }
        val parts = HighlightFinder.parts(long)
        assertTrue("$parts", parts.size > 1)
        assertEquals(0, parts.first().first)
        assertEquals(long.size, parts.last().second)
        assertTrue("every line in one part", parts.zipWithNext().all { (a, b) -> a.second == b.first })
        val question = HighlightFinder.question(
            HighlightFinder.Video(longCase.str("title"), long, longCase.str("language")),
            parts[1].first,
            parts[1].second,
            longCase.int("ask_count"),
        )
        assertTrue(question.length < HighlightFinder.PART + longCase.int("max_overhead"))
        assertTrue(question.contains("using only the numbers ${parts[1].first + 1} to ${parts[1].second}"))
    }

    @Test
    fun `highlights are kept beside the subtitles, go with them, and are marked on the seek bar`() {
        val dir = folder.newFolder()
        val store = HighlightStore(dir)
        assertNull(store.load(12))
        val kept = FoundHighlights("en", "Groq · llama", 5, listOf(Highlight("A", "Why.", 2, 5, 10_000, 30_000)))
        store.keep(12, kept)
        assertEquals(kept, store.load(12))
        SubtitleStore(dir).forget(12)
        assertNull(store.load(12))
        assertEquals(listOf(0.1f..0.3f), highlightSpans(kept.items, 100_000))
        assertEquals(emptyList<ClosedFloatingPointRange<Float>>(), highlightSpans(kept.items, 0))
    }

    @Test
    fun `the sheet lists each with its time and why, and a tap plays it`() {
        val played = mutableListOf<Highlight>()
        val found = FoundHighlights("en", "Groq · llama", 5, listOf(Highlight("A clear claim", "With numbers.", 2, 5, 10_000, 29_000)))
        composeRule.setContent {
            HighlightsSheet(found, Finding.Idle, onPlay = { played += it }, onFind = {}, onStop = {}, onSetUp = {}, onDismiss = {})
        }
        composeRule.onNodeWithText("0:10–0:29").assertExists()
        composeRule.onNodeWithText("With numbers.").assertExists()
        composeRule.onNodeWithText("A clear claim").performClick()
        assertEquals(found.items, played)
    }

    @Test
    fun `a highlight not wanted is removed, kept so, and the last one leaves none to find again`() {
        val store = HighlightStore(folder.newFolder())
        val claim = Highlight("A claim", "Numbers.", 2, 5, 10_000, 30_000)
        val joke = Highlight("A joke", "", 8, 9, 40_000, 45_000)
        assertNull("none found yet", store.remove(12, claim))
        val found = FoundHighlights("en", "Groq · llama", 5, listOf(claim, joke))
        store.keep(12, found)

        val left = store.remove(12, claim)
        assertEquals(found.copy(items = listOf(joke)), left)
        assertEquals(left, store.load(12))
        assertEquals("one not there changes nothing", left, store.remove(12, claim))
        assertNull(store.remove(12, joke))
        assertNull("the last one leaves none, so Find is offered again", store.load(12))
    }

    @Test
    fun `each highlight has its remove, and the rest are made clips at once`() {
        val removed = mutableListOf<Highlight>()
        val clipped = mutableListOf<List<Highlight>>()
        val claim = Highlight("A clear claim", "With numbers.", 2, 5, 10_000, 29_000)
        val joke = Highlight("A joke", "", 8, 9, 40_000, 45_000)
        val found = FoundHighlights("en", "Groq · llama", 5, listOf(claim, joke))
        composeRule.setContent {
            HighlightsSheet(
                found, Finding.Idle, onPlay = {}, onFind = {}, onStop = {}, onSetUp = {}, onDismiss = {},
                onClip = {}, onClipAll = { clipped += it }, onRemove = { removed += it },
            )
        }
        composeRule.onNodeWithContentDescription("Remove the highlight A joke").performScrollTo().performClick()
        assertEquals(listOf(joke), removed)
        composeRule.onNodeWithText("Make clips of all 2").performScrollTo().performClick()
        assertEquals(listOf(found.items), clipped)
    }

    @Test
    fun `one highlight has no Make clips of all, as its own Make a clip does that`() {
        val found = FoundHighlights("en", "Groq · llama", 5, listOf(Highlight("A", "", 0, 1, 0, 5_000)))
        composeRule.setContent {
            HighlightsSheet(found, Finding.Idle, onPlay = {}, onFind = {}, onStop = {}, onSetUp = {}, onDismiss = {}, onClip = {}, onClipAll = {})
        }
        composeRule.onNodeWithText("Make a clip").assertExists()
        composeRule.onNodeWithText("Make clips of all 1").assertDoesNotExist()
    }

    @Test
    fun `parts counts Unicode code points and read and find handle Unicode spaces and emoji limits`() = runTest {
        val emojiLines = listOf(
            SubtitleLine(0, 4_000, "😀".repeat(25_000)),
            SubtitleLine(5_000, 9_000, "😀".repeat(25_000)),
        )
        assertEquals(listOf(0 to 2), HighlightFinder.parts(emojiLines))

        val expectedTitle = "${"a".repeat(79)}😀"
        val expectedReason = "${"b".repeat(239)}🎉"
        val replyArray = JSONArray()
            .put(
                JSONObject()
                    .put("from", 1.0)
                    .put("to", "\u00A02\u00A0")
                    .put("title", "\u00A0\"${expectedTitle}tail\"\u3000")
                    .put("reason", "\u3000${expectedReason}tail\u00A0")
                    .put("score", 9),
            )
            .put(JSONObject().put("from", 1.5).put("to", 2).put("title", "Fractional").put("reason", "Invalid"))
            .put(JSONObject().put("from", 1).put("to", 2).put("title", "\u00A0\u3000").put("reason", "Blank"))
        val reply = JSONObject().put("highlights", replyArray)
        val expected = Highlight(expectedTitle, expectedReason, 0, 1, 0, 9_000)

        val read = HighlightFinder.read(reply, emojiLines, 0, 2)
        assertEquals(listOf(9.0 to expected), read)

        answering(replyArray.toString())
        val found = (run("Emoji talk", emojiLines, "English", 5) as AiResult.Done).value
        assertEquals(listOf(expected), found)
    }
}
