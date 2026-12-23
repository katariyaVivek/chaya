package com.chaya.app.library

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** TalkBack zoom state and custom actions on [ZoomablePicture] and [PictureViewer]. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PictureViewerSemanticsTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun invokeCustomAction(contentDescription: String, label: String) {
        val actions = composeRule.onNodeWithContentDescription(contentDescription)
            .fetchSemanticsNode()
            .config[SemanticsActions.CustomActions]
        val action = actions.firstOrNull { it.label == label }
        assertTrue("Missing custom action '$label' in ${actions.map { it.label }}", action != null)
        composeRule.runOnIdle { assertTrue(action!!.action()) }
        composeRule.waitForIdle()
    }

    private fun actionLabels(contentDescription: String): List<String> =
        composeRule.onNodeWithContentDescription(contentDescription)
            .fetchSemanticsNode()
            .config[SemanticsActions.CustomActions]
            .map { it.label }

    @Test
    fun `ZoomablePicture exposes zoom stateDescription and custom actions that update onZoomed`() {
        val zoomedEvents = mutableListOf<Boolean>()

        composeRule.setContent {
            ZoomablePicture(
                page = ViewerPage(key = "p1", title = "Sunset", model = null),
                onZoomed = { zoomedEvents += it },
            )
        }

        val picture = composeRule.onNodeWithContentDescription("Sunset")
        picture.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Not zoomed"))
        assertEquals(listOf("Zoom in"), actionLabels("Sunset"))

        invokeCustomAction("Sunset", "Zoom in")
        picture.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Zoomed 250%"))
        assertEquals(listOf("Zoom in", "Reset zoom"), actionLabels("Sunset"))
        assertEquals(listOf(true), zoomedEvents)

        invokeCustomAction("Sunset", "Zoom in")
        picture.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Zoomed 500%"))
        assertEquals(listOf("Reset zoom"), actionLabels("Sunset"))
        assertEquals(listOf(true, true), zoomedEvents)

        invokeCustomAction("Sunset", "Reset zoom")
        picture.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Not zoomed"))
        assertEquals(listOf("Zoom in"), actionLabels("Sunset"))
        assertEquals(listOf(true, true, false), zoomedEvents)
    }

    @Test
    fun `PictureViewer locks pager scrolling when zoomed via custom action and unlocks on reset`() {
        composeRule.setContent {
            PictureViewer(
                pages = listOf(
                    ViewerPage(key = "p1", title = "Photo 1", model = null),
                    ViewerPage(key = "p2", title = "Photo 2", model = null),
                ),
                start = 0,
                onClose = {},
                onShare = {},
                onPlay = {},
            )
        }

        composeRule.onNodeWithText("1 of 2").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Photo 1")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Not zoomed"))

        invokeCustomAction("Photo 1", "Zoom in")
        composeRule.onNodeWithContentDescription("Photo 1")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Zoomed 250%"))
        composeRule.onNodeWithContentDescription("Photo 1").performTouchInput { swipeLeft() }
        composeRule.onNodeWithText("1 of 2").assertIsDisplayed()

        invokeCustomAction("Photo 1", "Reset zoom")
        composeRule.onNodeWithContentDescription("Photo 1")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Not zoomed"))
        composeRule.onNodeWithContentDescription("Photo 1").performTouchInput { swipeLeft() }
        composeRule.onNodeWithText("2 of 2").assertIsDisplayed()
    }
}
