package com.chaya.app.home

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import com.chaya.app.download.DownloadState
import com.chaya.app.download.DownloadTask
import com.chaya.app.ui.theme.ChayaTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Chaya's name and Settings float over Home, each on its own, and the page goes by under them. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h640dp")
class HomeFloatsTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val video = DownloadTask(
        id = 1, url = "https://cdn.example/1", pageUrl = "https://www.youtube.com/watch?v=1", fileName = "Zoo.mp4",
        title = "Me at the zoo", mimeType = "video/mp4", filePath = "/tmp/Zoo.mp4", state = DownloadState.COMPLETED,
    )
    private val events = mutableListOf<String>()

    private fun show() = composeRule.setContent {
        ChayaTheme {
            // Short enough that there is something to scroll
            Box(Modifier.height(420.dp)) {
                HomeContent(HomeShelf(video, emptyList(), null), files = null, onPlace = {}, onPlay = { events += "play" }, onOpenSettings = { events += "settings" })
            }
        }
    }

    private fun top(text: String) = composeRule.onNodeWithText(text, useUnmergedTree = true).getUnclippedBoundsInRoot().top

    @Test
    fun `the page starts clear of them, and scrolled goes by under them while they stay`() {
        show()
        val name = composeRule.onNodeWithText("Chaya", useUnmergedTree = true).getUnclippedBoundsInRoot()
        val settings = composeRule.onNodeWithContentDescription("Settings").getUnclippedBoundsInRoot()
        val before = top("Me at the zoo")

        composeRule.onRoot().performTouchInput { swipeUp() }
        composeRule.waitForIdle()

        assertTrue("The page moved", top("Me at the zoo") < before)
        assertEquals(name, composeRule.onNodeWithText("Chaya", useUnmergedTree = true).getUnclippedBoundsInRoot())
        assertEquals(settings, composeRule.onNodeWithContentDescription("Settings").getUnclippedBoundsInRoot())
    }

    @Test
    fun `a tap on the name does not play the picture under it, and Settings still opens`() {
        show()
        composeRule.onRoot().performTouchInput { swipeUp() }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Chaya", useUnmergedTree = true).performTouchInput {
            down(center)
            up()
        }
        composeRule.onNodeWithContentDescription("Settings").performClick()

        assertEquals(listOf("settings"), events)
    }
}
