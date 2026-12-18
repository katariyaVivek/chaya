package com.chaya.app.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.LibraryAdd
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Tune
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import com.chaya.app.browser.TabSummary
import com.chaya.app.download.DownloadState
import com.chaya.app.download.DownloadTask
import com.chaya.app.downloads.ActionsRow
import com.chaya.app.ui.theme.ChayaTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h640dp")
class TouchTargetLayoutTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `ScreenHeader Back and HeaderButton measure at least 48dp`() {
        composeRule.setContent {
            ChayaTheme {
                ScreenHeader(title = "Settings", onBack = {}) {
                    HeaderButton(Icons.Default.Search, "Search", onClick = {})
                }
            }
        }
        composeRule.onNodeWithContentDescription("Back")
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
        composeRule.onNodeWithContentDescription("Search")
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
    }

    @Test
    fun `Downloads PrimaryAction measures at least 48dp beside overflow button`() {
        val task = DownloadTask(
            id = 1,
            url = "https://cdn.example.com/a.mp4",
            pageUrl = null,
            fileName = "a.mp4",
            mimeType = "video/mp4",
            filePath = "/tmp/a.mp4",
            state = DownloadState.DOWNLOADING,
        )
        composeRule.setContent {
            ChayaTheme {
                ActionsRow(
                    task = task,
                    onPause = {},
                    onResume = {},
                    onCancel = {},
                    onDelete = {},
                    onOpen = {},
                    onPlay = {},
                )
            }
        }
        composeRule.onNodeWithContentDescription("Pause")
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
    }

    @Test
    fun `TabGrid close and overflow buttons measure at least 48dp`() {
        val tabs = listOf(TabSummary(1, "Launch Event 2026", "https://news.example/launch"))
        composeRule.setContent {
            ChayaTheme {
                TabGrid(
                    tabs = tabs,
                    activeId = 1,
                    onSelect = {},
                    onClose = {},
                    onNewTab = {},
                    onCloseAll = {},
                    onDismiss = {},
                )
            }
        }
        composeRule.onNodeWithContentDescription("Close Launch Event 2026")
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
        composeRule.onNodeWithContentDescription("More tab actions")
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
    }

    @Test
    fun `Library ScreenHeader fits four 48dp actions and title within 360dp without clipping or overlap`() {
        val labels = listOf("Search downloads", "Show as grid", "Import from this phone", "Settings")
        composeRule.setContent {
            ChayaTheme {
                Box(modifier = Modifier.width(360.dp)) {
                    ScreenHeader("Library") {
                        HeaderButton(Icons.Default.Search, labels[0], onClick = {})
                        HeaderButton(Icons.Default.GridView, labels[1], onClick = {})
                        HeaderButton(Icons.Default.LibraryAdd, labels[2], onClick = {})
                        HeaderButton(Icons.Default.Tune, labels[3], onClick = {})
                    }
                }
            }
        }

        val titleNode = composeRule.onNodeWithText("Library").assertIsDisplayed()
        val titleBounds = titleNode.getUnclippedBoundsInRoot()
        assertTrue("Title clipped on left: $titleBounds", titleBounds.left >= 0.dp)
        assertTrue("Title width too narrow: $titleBounds", titleBounds.right - titleBounds.left >= 60.dp)

        val buttonBounds = labels.map { label ->
            val node = composeRule.onNodeWithContentDescription(label)
                .assertIsDisplayed()
                .assertWidthIsAtLeast(48.dp)
                .assertHeightIsAtLeast(48.dp)
            node.getUnclippedBoundsInRoot()
        }

        assertTrue("Title overlaps first button: title=$titleBounds first=${buttonBounds.first()}", titleBounds.right <= buttonBounds.first().left + 0.5.dp)
        buttonBounds.zipWithNext().forEachIndexed { idx, (a, b) ->
            assertTrue("Buttons $idx and ${idx + 1} overlap: $a vs $b", a.right <= b.left + 0.5.dp)
        }
        assertTrue("Last button clips past 360dp: ${buttonBounds.last()}", buttonBounds.last().right <= 360.dp + 0.5.dp)
    }
}
