package com.chaya.app.ui

import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import com.chaya.app.database.HistoryEntity
import com.chaya.app.download.DownloadState
import com.chaya.app.download.DownloadTask
import com.chaya.app.downloads.DownloadActions
import com.chaya.app.downloads.DownloadsContent
import com.chaya.app.history.HistoryContent
import com.chaya.app.home.HomeContent
import com.chaya.app.home.HomeShelf
import com.chaya.app.settings.SettingsContent
import com.chaya.app.ui.theme.ChayaTheme
import com.chaya.app.ui.theme.PageMargin
import com.chaya.app.ui.theme.ThemeMode
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * One left edge to a screen: its name, its choices, what heads a run of cards, and the cards. The Library's stood at
 * 20, 16, 24 and 16dp. On a narrow phone, where a wrong edge shows most.
 */
@RunWith(RobolectricTestRunner::class)
// Real letter widths: without them a chip is narrower than a finger, and stands in the middle of its touch target
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
class PageMarginTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val now = System.currentTimeMillis()

    private fun task(id: Long, title: String, mimeType: String, page: String, state: DownloadState = DownloadState.COMPLETED) = DownloadTask(
        id = id, url = "https://cdn.example/$id", pageUrl = page, fileName = title, mimeType = mimeType, state = state,
        createdAt = now - id, updatedAt = now - id, title = title, filePath = "/nowhere/$id",
    )

    private val tasks = listOf(
        task(1, "Me at the zoo", "video/mp4", "https://www.youtube.com/watch?v=1"),
        task(2, "Cat", "image/webp", "https://x.com/a/status/2"),
    )

    private fun show(content: @Composable () -> Unit) = composeRule.setContent { ChayaTheme { content() } }

    private fun assertOnMargin(name: String, node: SemanticsNodeInteraction) =
        assertEquals("$name's left edge", PageMargin.value, node.getUnclippedBoundsInRoot().left.value, 0.6f)

    private fun library(grid: Boolean, tasks: List<DownloadTask>) = show {
        DownloadsContent(tasks = tasks, grid = grid, onGridChange = {}, files = null, actions = DownloadActions(), onPlace = {})
    }

    @Test
    fun `the Library's grid has one left edge`() {
        library(grid = true, tasks)
        assertOnMargin("The name", composeRule.onNode(hasText("Library") and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)))
        assertOnMargin("The first choice", composeRule.onNodeWithText("Videos", useUnmergedTree = false))
        assertOnMargin("The day", composeRule.onNodeWithText("Today"))
        assertOnMargin("The first card", composeRule.onNodeWithContentDescription("Me at the zoo"))
    }

    @Test
    fun `the Library's list has one left edge`() {
        library(grid = false, tasks + task(3, "Still going", "video/mp4", "https://example.com/3", DownloadState.DOWNLOADING))
        assertOnMargin("The name", composeRule.onNode(hasText("Library") and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)))
        assertOnMargin("Which downloads", composeRule.onNodeWithContentDescription("Showing all"))
        assertOnMargin("The section", composeRule.onNodeWithText("In progress"))
    }

    @Test
    fun `Home has one left edge, and Chaya's name in the middle of the screen`() {
        show { HomeContent(HomeShelf.of(tasks), files = null, onPlace = {}, onPlay = {}) }
        assertOnMargin("The video's name", composeRule.onNodeWithText("Me at the zoo"))
        assertOnMargin("Play", composeRule.onNodeWithText("Play"))
        assertOnMargin("Recently saved", composeRule.onNodeWithText("Recently saved"))
        assertOnMargin("The first card", composeRule.onNodeWithContentDescription("Cat"))

        val name = composeRule.onNodeWithText("Chaya", useUnmergedTree = true).getUnclippedBoundsInRoot()
        // The mark is 28dp and 8dp from the word: the two together are centred
        assertEquals(180f, ((name.left - 36.dp + name.right) / 2).value, 1f)
    }

    @Test
    fun `History and Settings start their rows where the others do`() {
        show {
            HistoryContent(
                rows = listOf(HistoryEntity("https://en.wikipedia.org/wiki/Shadow", "Shadow", now, 1)), recording = true,
                onRecordingChange = {}, onOpen = {}, onDelete = {}, onClear = {}, onNavigateBack = {}, now = now,
            )
        }
        assertOnMargin("The day", composeRule.onNodeWithText("Today"))
        assertOnMargin("Save history", composeRule.onNodeWithText("Save history", useUnmergedTree = true))
    }

    @Test
    fun `Settings closes with Chaya's name on the margin`() {
        show { SettingsContent(ThemeMode.DARK, SnackbarHostState(), {}, {}, {}, {}, {}) }
        assertOnMargin("The version", composeRule.onNodeWithText("Version", substring = true))
    }
}
