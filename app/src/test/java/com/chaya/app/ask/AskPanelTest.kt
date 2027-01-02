package com.chaya.app.ask

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.Density
import com.chaya.app.ai.AiClient
import com.chaya.app.ai.AiResult
import com.chaya.app.ai.AiService
import com.chaya.app.ai.AiSettings
import com.chaya.app.ai.Endpoint
import com.chaya.app.download.DownloadState
import com.chaya.app.download.DownloadTask
import com.chaya.app.downloads.DownloadActions
import com.chaya.app.downloads.DownloadsContent
import com.chaya.app.downloads.DownloadsMenu
import com.chaya.app.downloads.displayTitle
import com.chaya.app.library.LibraryFiles
import com.chaya.app.library.ZipItem
import com.chaya.app.subtitles.LineSearch
import com.chaya.app.ui.theme.ChayaTheme
import kotlinx.coroutines.CompletableDeferred
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

/**
 * UI tests for the inline Library answer panel inside [DownloadsContent]:
 * offline moments, Search-only AI synthesis via [MockWebServer], citation stripping,
 * stale-answer dropping, AI failure fallback, honest empty state, active Library filter scoping,
 * timestamp playback, and large-text layout.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp")
class AskPanelTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val dir: File = Files.createTempDirectory("chaya-ask-panel").toFile()
    private val subtitlesDir: File = File(dir, "subtitles").apply { mkdirs() }
    private val events = mutableListOf<String>()

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun task(
        id: Long,
        title: String,
        page: String = "https://www.youtube.com/watch?v=$id",
        mimeType: String = "video/mp4",
        state: DownloadState = DownloadState.COMPLETED,
    ) = DownloadTask(
        id = id,
        url = "https://cdn.example/$id",
        pageUrl = page,
        fileName = "$title.mp4",
        mimeType = mimeType,
        state = state,
        filePath = File(dir, "$title.mp4").path,
        createdAt = 10_000L + id,
        updatedAt = 10_000L + id,
        title = title,
    )

    private val sourdough = task(1L, "Artisan Loaf Proofing Guide", "https://www.youtube.com/watch?v=1")
    private val bike = task(2L, "Road Bike Drivetrain Care", "https://x.com/bike/status/2")
    private val photo = task(3L, "Kitchen Counter", "https://www.instagram.com/p/3/", mimeType = "image/jpeg")

    private fun writeTranscripts() {
        File(subtitlesDir, "1.en.srt").writeText(
            """
            1
            00:00:05,000 --> 00:00:12,000
            Now let us move over to the wooden board for the next stage.

            2
            00:00:13,000 --> 00:00:21,000
            Wait twenty minutes before you try to pull the boule tight.

            3
            00:00:22,000 --> 00:00:30,000
            If you skip the bench rest, the gluten stays tight and fights back when you shape it.

            4
            00:00:31,000 --> 00:00:39,000
            Giving the dough a short pause lets those protein strands relax without tearing.
            """.trimIndent(),
        )
        File(subtitlesDir, "2.en.srt").writeText(
            """
            1
            00:00:04,000 --> 00:00:11,000
            Let us put the bike on the repair stand and inspect the back wheel.

            2
            00:00:12,000 --> 00:00:20,000
            Pedal slowly with your left hand while clicking the lever once.

            3
            00:00:21,000 --> 00:00:29,000
            If the chain refuses to climb to a larger cog, turn the barrel adjuster counterclockwise.

            4
            00:00:30,000 --> 00:00:38,000
            Adding a quarter turn of cable tension pulls the rear derailleur inward cleanly.
            """.trimIndent(),
        )
    }

    private val fakeFiles = object : LibraryFiles {
        override suspend fun frameFor(task: DownloadTask): File? = null
        override suspend fun zipItems(task: DownloadTask): Result<List<ZipItem>> = Result.success(emptyList())
        override suspend fun zipFile(task: DownloadTask, item: ZipItem): File = File(dir, item.name)
        override fun forget(task: DownloadTask) = Unit
    }

    private val actions = DownloadActions(
        open = { events += "open ${it.id}" },
        play = { events += "play $it" },
        playAt = { id, at -> events += "play $id at $at" },
        viewPictures = { id, post -> events += "pictures $id post=$post" },
        openZip = { id -> events += "zip $id" },
        delete = { chosen -> events += "delete ${chosen.map { it.id }}" },
        share = { chosen -> events += "share ${chosen.map { it.id }}" },
    )

    private fun show(
        tasks: List<DownloadTask> = listOf(sourdough, bike, photo),
        askMoments: (suspend (String, List<DownloadTask>, Set<Long>) -> List<SpokenMoment>)? = null,
        answerQuestion: (suspend (String, List<SpokenMoment>) -> GroundedAnswer?)? = null,
        answerService: String? = "OpenAI".takeIf { answerQuestion != null },
        searchLines: (suspend (String, List<DownloadTask>, Set<Long>, LineSearch.Reach) -> LineSearch.Results)? = null,
        fontScale: Float = 1f,
    ) {
        val index = PassageIndex(subtitlesDir)
        val effectiveAsk: suspend (String, List<DownloadTask>, Set<Long>) -> List<SpokenMoment> =
            askMoments ?: { question, finished, among ->
                index.refresh(finished.map { AskVideo(it.id, displayTitle(it)) })
                index.search(question, among)
            }
        composeRule.setContent {
            ChayaTheme {
                val base = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale)) {
                    var grid by remember { mutableStateOf(false) }
                    DownloadsContent(
                        tasks = tasks,
                        grid = grid,
                        onGridChange = { grid = it },
                        files = fakeFiles,
                        actions = actions,
                        menu = DownloadsMenu(),
                        searchLines = searchLines,
                        askMoments = effectiveAsk,
                        answerQuestion = answerQuestion,
                        answerService = { answerService },
                    )
                }
            }
        }
    }

    @Test
    fun `offline question shows ranked spoken moments inline and plays from lead-in timestamp`() {
        writeTranscripts()
        show(answerQuestion = { _, _ -> null })

        composeRule.onNodeWithContentDescription("Search downloads").performClick()
        composeRule.onNode(hasSetTextAction()).performTextInput("why does dough resist shaping without bench rest")

        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithText("1 moment").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Artisan Loaf Proofing Guide", substring = true).assertIsDisplayed()
        composeRule.onNode(hasText("gluten stays tight", substring = true)).assertIsDisplayed()

        // Tapping the moment plays from 2s before the answering cue (22_000 - 2_000 = 20_000ms)
        composeRule.onNode(hasText("gluten stays tight", substring = true)).performClick()
        assertEquals(listOf("play 1 at 20000"), events)
    }

    @Test
    fun `nothing is sent while typing or on Search, only by Answer with AI`() {
        writeTranscripts()
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "choices": [
                        {
                          "message": {
                            "content": "Skipping the bench rest leaves gluten tight so the dough resists shaping [1]. This uncited claim must be dropped."
                          }
                        }
                      ]
                    }
                    """.trimIndent(),
                ),
        )
        server.start()
        try {
            val endpoint = (
                Endpoint.of(
                    AiSettings(
                        service = AiService.CUSTOM,
                        address = server.url("/v1").toString().trimEnd('/'),
                        model = "test-model",
                    ),
                    key = null,
                ) as AiResult.Done
                ).value
            val answerer = AskAnswerer(AiClient())
            show(
                answerQuestion = { question, moments ->
                    answerer.answer(endpoint, "test-model", question, moments)
                },
            )

            composeRule.onNodeWithContentDescription("Search downloads").performClick()
            composeRule.onNode(hasSetTextAction()).performTextInput("why does dough fight back during shaping")

            composeRule.waitUntil(5_000) {
                composeRule.onAllNodesWithText("1 moment").fetchSemanticsNodes().isNotEmpty()
            }
            // Critical invariant: AI must NOT be called while typing
            assertEquals(0, server.requestCount)

            // Nor by the keyboard's Search, which an ordinary search ends with too
            composeRule.onNode(hasSetTextAction()).performImeAction()
            composeRule.waitForIdle()
            assertEquals(0, server.requestCount)
            composeRule.onNodeWithText("Answering", substring = true).assertDoesNotExist()

            // The button says what it sends, and to whom
            composeRule.onNodeWithText("up to a minute of speech around each moment to OpenAI", substring = true).assertExists()
            composeRule.onNodeWithText("Answer with AI").performClick()
            composeRule.waitUntil(5_000) {
                composeRule.onAllNodesWithText("Answer · 1 moment").fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals(1, server.requestCount)
            composeRule.onNode(hasText("leaves gluten tight", substring = true)).assertIsDisplayed()
            composeRule.onNode(hasText("uncited claim", substring = true)).assertDoesNotExist()
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `changing the query drops a stale in-flight AI answer`() {
        writeTranscripts()
        val gate = CompletableDeferred<GroundedAnswer?>()
        val calls = AtomicInteger(0)
        show(
            answerQuestion = { _, _ ->
                calls.incrementAndGet()
                gate.await()
            },
        )

        composeRule.onNodeWithContentDescription("Search downloads").performClick()
        composeRule.onNode(hasSetTextAction()).performTextInput("why does dough fight back during shaping")
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithText("1 moment").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Answer with AI").performClick()
        composeRule.waitUntil(5_000) { calls.get() == 1 }

        // User changes query to a different question before the first answer resolves
        composeRule.onNode(hasSetTextAction()).performTextReplacement("which way to turn barrel adjuster for larger cog")
        gate.complete(
            GroundedAnswer(
                sentences = listOf(CitedSentence("Stale sourdough answer that must not appear.", listOf(1))),
            ),
        )

        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithText("barrel adjuster", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNode(hasText("Stale sourdough answer", substring = true)).assertDoesNotExist()
    }

    @Test
    fun `a failed answer says so, offers another try and keeps the moments`() {
        writeTranscripts()
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(500).setBody("server error"))
        server.start()
        try {
            val endpoint = (
                Endpoint.of(
                    AiSettings(
                        service = AiService.CUSTOM,
                        address = server.url("/v1").toString().trimEnd('/'),
                        model = "test-model",
                    ),
                    key = null,
                ) as AiResult.Done
                ).value
            val answerer = AskAnswerer(AiClient())
            show(
                answerQuestion = { question, moments ->
                    answerer.answer(endpoint, "test-model", question, moments)
                },
            )

            composeRule.onNodeWithContentDescription("Search downloads").performClick()
            composeRule.onNode(hasSetTextAction()).performTextInput("which way to turn barrel adjuster for larger cog")
            composeRule.waitUntil(5_000) {
                composeRule.onAllNodesWithText("1 moment").fetchSemanticsNodes().isNotEmpty()
            }

            composeRule.onNodeWithText("Answer with AI").performClick()
            composeRule.waitUntil(5_000) {
                composeRule.onAllNodesWithText("No answer came back that these moments support.").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithText("Try again").assertExists()

            // No Answer card, and the moments remain visible and playable
            composeRule.onNodeWithText("Answer ·", substring = true).assertDoesNotExist()
            composeRule.onNode(hasText("turn the barrel adjuster counterclockwise", substring = true)).assertIsDisplayed()
            composeRule.onNode(hasText("turn the barrel adjuster counterclockwise", substring = true)).performClick()
            assertEquals(listOf("play 2 at 19000"), events)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `unrelated question shows honest empty state and does not call AI on Search`() {
        writeTranscripts()
        val aiCalls = AtomicInteger(0)
        show(
            answerQuestion = { _, _ ->
                aiCalls.incrementAndGet()
                null
            },
        )

        composeRule.onNodeWithContentDescription("Search downloads").performClick()
        composeRule.onNode(hasSetTextAction()).performTextInput("how do volcanoes erupt under the ocean")

        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithText("No saved video answers this question").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("1 moment").assertDoesNotExist()

        composeRule.onNode(hasSetTextAction()).performImeAction()
        composeRule.waitForIdle()
        assertEquals(0, aiCalls.get())
    }

    @Test
    fun `active Library site filter restricts which videos are searched for moments`() {
        writeTranscripts()
        show()

        // Filter to X only (bike video id=2, excluding YouTube sourdough video id=1)
        composeRule.onNode(hasText("X") and isSelectable()).performClick()
        composeRule.onNodeWithContentDescription("Search downloads").performClick()
        composeRule.onNode(hasSetTextAction()).performTextInput("why does dough fight back without bench rest")

        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithText("No saved video answers this question").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Artisan Loaf Proofing Guide", substring = true).assertDoesNotExist()
    }

    @Test
    fun `short keyword lookup stays on SaidRow and does not open AskPanel`() {
        writeTranscripts()
        val lines = LineSearch(subtitlesDir)
        show(
            searchLines = { query, finished, among, reach ->
                lines.refresh(finished.map { LineSearch.Video(it.id, displayTitle(it)) })
                lines.search(query, among, reach)
            },
        )

        composeRule.onNodeWithContentDescription("Search downloads").performClick()
        composeRule.onNode(hasSetTextAction()).performTextInput("gluten")

        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithText("Said once in 1 video").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("1 moment").assertDoesNotExist()
    }

    @Test
    fun `another download's progress keeps the moments and the answer on its way`() {
        writeTranscripts()
        val gate = CompletableDeferred<GroundedAnswer?>()
        val ranked = AtomicInteger(0)
        val index = PassageIndex(subtitlesDir)
        val going = task(4L, "Still coming", state = DownloadState.DOWNLOADING)
        var tasks by mutableStateOf(listOf(sourdough, bike, photo, going))
        composeRule.setContent {
            ChayaTheme {
                DownloadsContent(
                    tasks = tasks,
                    grid = false,
                    onGridChange = {},
                    files = fakeFiles,
                    actions = actions,
                    menu = DownloadsMenu(),
                    askMoments = { question, finished, among ->
                        ranked.incrementAndGet()
                        index.refresh(finished.map { AskVideo(it.id, displayTitle(it)) })
                        index.search(question, among)
                    },
                    answerQuestion = { _, _ -> gate.await() },
                    answerService = { "OpenAI" },
                )
            }
        }
        composeRule.onNodeWithContentDescription("Search downloads").performClick()
        composeRule.onNode(hasSetTextAction()).performTextInput("why does dough fight back during shaping")
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithText("1 moment").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Answer with AI").performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithText("Answering… · 1 moment").fetchSemanticsNodes().isNotEmpty()
        }

        for (bytes in 1L..3L) {
            tasks = listOf(sourdough, bike, photo, going.copy(downloadedBytes = bytes, updatedAt = 20_000L + bytes))
            composeRule.waitForIdle()
        }
        gate.complete(GroundedAnswer(listOf(CitedSentence("Gluten stays tight without a rest.", listOf(1)))))

        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithText("Answer · 1 moment").fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(1, ranked.get())
    }

    @Test
    fun `without an AI model the moments come with nothing to send`() {
        writeTranscripts()
        show(answerQuestion = { _, _ -> error("nothing may be asked") }, answerService = null)

        composeRule.onNodeWithContentDescription("Search downloads").performClick()
        composeRule.onNode(hasSetTextAction()).performTextInput("why does dough fight back during shaping")
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithText("1 moment").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Answer with AI").assertDoesNotExist()
    }

    @Test
    fun `several words that ask nothing stay an ordinary search, lines said and all`() {
        writeTranscripts()
        val lines = LineSearch(subtitlesDir)
        show(
            askMoments = { _, _, _ -> error("not a question") },
            searchLines = { query, finished, among, reach ->
                lines.refresh(finished.map { LineSearch.Video(it.id, displayTitle(it)) })
                lines.search(query, among, reach)
            },
        )

        composeRule.onNodeWithContentDescription("Search downloads").performClick()
        composeRule.onNode(hasSetTextAction()).performTextInput("skip the bench rest")
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithText("Said once in 1 video").fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test
    fun `a question whose words are a video's title isn't told that nothing answers it`() {
        val titled = task(7L, "How to Fold a Fitted Sheet")
        show(tasks = listOf(titled))

        composeRule.onNodeWithContentDescription("Search downloads").performClick()
        composeRule.onNode(hasSetTextAction()).performTextInput("how to fold a fitted sheet")
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithText("Saved in Library").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.mainClock.advanceTimeBy(2_000)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("No saved video answers this question").assertDoesNotExist()
        composeRule.onNodeWithText("How to Fold a Fitted Sheet", substring = true).assertExists()
    }

    @Test
    fun `large text scale renders AskPanel without losing moment content`() {
        writeTranscripts()
        show(fontScale = 1.6f)

        composeRule.onNodeWithContentDescription("Search downloads").performClick()
        composeRule.onNode(hasSetTextAction()).performTextInput("why does dough fight back without bench rest")

        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithText("1 moment").fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue(composeRule.onAllNodesWithText("bench rest", substring = true).fetchSemanticsNodes().isNotEmpty())
    }
}
