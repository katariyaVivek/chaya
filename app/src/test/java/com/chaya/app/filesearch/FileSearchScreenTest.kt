package com.chaya.app.filesearch

import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextInput
import com.chaya.app.browser.AddressBar
import com.chaya.app.browser.isWords
import com.chaya.app.ui.theme.ChayaTheme
import com.chaya.app.ui.theme.PageMargin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The Find files screen, and the way to it from the address bar. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
class FileSearchScreenTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val events = mutableListOf<String>()

    private val film = FoundFile(
        name = "Big.Buck.Bunny.mkv", url = "http://example.org/v/Big.Buck.Bunny.mkv", source = FileSource.ODCRAWLER,
        kind = SearchKind.VIDEO, score = 90, host = "example.org", sizeBytes = 892862006, folder = "http://example.org/v/",
    )
    private val video = FoundFile(
        name = "Big Buck Bunny on YouTube", url = "https://www.youtube.com/watch?v=1", source = FileSource.SITES,
        kind = SearchKind.VIDEO, score = 80, isLink = true, host = "youtube.com", title = "Blender",
    )

    private fun run(vararg answers: Pair<FileSource, SourceAnswer>, kind: SearchKind? = null) =
        FileSearchRun(1, "big buck buny", kind, FileSource.entries.associateWith { SourceAnswer.Found(emptyList()) } + answers)

    private fun show(run: FileSearchRun?, saved: Set<String> = emptySet()) = composeRule.setContent {
        ChayaTheme {
            FileSearchContent(
                initialWords = run?.words.orEmpty(),
                initialKind = run?.kind,
                run = run,
                saved = saved,
                onSearch = { words, kind -> events += "search $words ${kind?.id}" },
                onTryAgain = { events += "again" },
                onSave = { events += "save ${it.name}" },
                onOpenPage = { events += "page $it" },
                onOpenLink = { events += "link $it" },
                onNavigateBack = {},
            )
        }
    }

    @Test
    fun `words typed are searched for, of the kind chosen`() {
        show(null)
        composeRule.onNodeWithText("Documents").performClick()
        composeRule.onNode(hasSetTextAction()).performTextInput("moby dick")
        composeRule.onNode(hasSetTextAction()).performImeAction()
        assertEquals(listOf("search moby dick document"), events)
    }

    @Test
    fun `another kind searches again at once, and tapped twice every kind`() {
        show(run())
        composeRule.onNodeWithText("Audio").performClick()
        composeRule.onNodeWithText("Audio").performClick()
        assertEquals(listOf("search big buck buny audio", "search big buck buny null"), events)
    }

    @Test
    fun `words from the address bar are looked for among every kind, whatever the last search was for`() {
        val viewModel = FileSearchViewModel(RuntimeEnvironment.getApplication())
        viewModel.search("moonlight sonata", SearchKind.AUDIO)
        composeRule.setContent {
            ChayaTheme {
                FileSearchScreen("big buck bunny", onNavigateBack = {}, onOpenPage = {}, onOpenLink = {}, viewModel = viewModel)
            }
        }
        composeRule.waitForIdle()

        assertEquals("big buck bunny" to null, viewModel.run.value?.let { it.words to it.kind })
        composeRule.onNodeWithText("Audio").assertIsNotSelected()
    }

    @Test
    fun `the last search is shown again with its kind`() {
        val viewModel = FileSearchViewModel(RuntimeEnvironment.getApplication())
        viewModel.search("moonlight sonata", SearchKind.AUDIO)
        composeRule.setContent {
            ChayaTheme { FileSearchScreen("", onNavigateBack = {}, onOpenPage = {}, onOpenLink = {}, viewModel = viewModel) }
        }

        composeRule.onNodeWithText("Audio").assertIsSelected()
        composeRule.onNode(hasSetTextAction()).assertTextContains("moonlight sonata")
    }

    @Test
    fun `a file is saved or its folder opened, a video's link is looked up`() {
        show(run(FileSource.ODCRAWLER to SourceAnswer.Found(listOf(film)), FileSource.SITES to SourceAnswer.Found(listOf(video))))
        composeRule.onNodeWithContentDescription("Save Big.Buck.Bunny.mkv").performClick()
        composeRule.onNodeWithText("Big.Buck.Bunny.mkv").performClick()
        composeRule.onNodeWithContentDescription("Save Big Buck Bunny on YouTube").performClick()
        assertEquals(
            listOf("save Big.Buck.Bunny.mkv", "page http://example.org/v/", "link https://www.youtube.com/watch?v=1"),
            events,
        )
    }

    @Test
    fun `a file already in the Library is not saved twice`() {
        show(run(FileSource.ODCRAWLER to SourceAnswer.Found(listOf(film))), saved = setOf(film.url))
        composeRule.onNodeWithContentDescription("Big.Buck.Bunny.mkv is in the Library").assertIsNotEnabled()
    }

    @Test
    fun `which sources are still looked in is said, and which failed, with another try`() {
        show(run(FileSource.ARCHIVE to SourceAnswer.Looking, FileSource.EYEDEX to SourceAnswer.Failed(SearchProblem.NETWORK)))
        composeRule.onNodeWithText("Looking in Internet Archive…").assertExists()
        composeRule.onNodeWithText("Eyedex could not be reached.").assertExists()
        composeRule.onNodeWithText("Try again").performClick()
        assertEquals(listOf("again"), events)
    }

    @Test
    fun `nothing found says so and what may help`() {
        show(run())
        composeRule.onNodeWithText("No file named like “big buck buny” was found. Try fewer words.").assertExists()
    }

    @Test
    fun `the screen has one left edge`() {
        show(run(FileSource.EYEDEX to SourceAnswer.Failed(SearchProblem.NETWORK), kind = null))
        listOf("Videos", "No file named like “big buck buny” was found. Try fewer words.", "Eyedex could not be reached.").forEach {
            assertEquals(it, PageMargin.value, composeRule.onNodeWithText(it).getUnclippedBoundsInRoot().left.value, 0.6f)
        }
    }

    @Test
    fun `the address bar offers to find files named like words, not like an address`() {
        assertTrue(isWords("big buck bunny") && isWords("bunny") && isWords("bunny.mp4 full"))
        assertFalse(isWords("") || isWords("example.org") || isWords("https://example.org/a b"))

        composeRule.setContent {
            ChayaTheme {
                AddressBar(
                    url = "", homeVisible = true, input = "big buck bunny", onInputChange = {}, onGo = {}, onPaste = {}, onReload = {},
                    onFindFiles = { events += "find $it" }, focusNow = true,
                )
            }
        }
        composeRule.onNodeWithText("Find files named “big buck bunny”").performClick()
        assertEquals(listOf("find big buck bunny"), events)
    }
}
