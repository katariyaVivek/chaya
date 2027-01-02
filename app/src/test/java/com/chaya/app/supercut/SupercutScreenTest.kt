package com.chaya.app.supercut

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import com.chaya.app.ui.theme.ChayaTheme
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Compose UI tests for [SupercutReelContent]: word/title/counter display, swipe navigation,
 * play/pause toggle, tap-to-open-full-video, and empty/finished states.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class SupercutScreenTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val sampleMoments = listOf(
        SupercutMoment(
            taskId = 10L,
            title = "How Coffee Changed Morning Routines",
            phrase = "actually",
            lineText = "I actually prefer pour-over coffee.",
            startMs = 4_200L,
            endMs = 5_100L,
            wordTimed = true,
            source = SupercutSource.LocalFile(File("/tmp/coffee.mp4")),
        ),
        SupercutMoment(
            taskId = 20L,
            title = "Building Faster Compilers",
            phrase = "actually",
            lineText = "That actually runs in ten milliseconds.",
            startMs = 12_500L,
            endMs = 13_400L,
            wordTimed = true,
            source = SupercutSource.LocalFile(File("/tmp/compilers.mp4")),
        ),
    )

    @Test
    fun `displays word, title, tabular counter, advances on swipe, toggles play-pause, and opens video on tap`() {
        var currentIndex by mutableIntStateOf(0)
        var isPlaying by mutableStateOf(true)
        var openedTarget: Pair<Long, Long>? = null
        var closed = false

        composeRule.setContent {
            ChayaTheme(darkTheme = true, reducedMotion = true) {
                SupercutReelContent(
                    moments = sampleMoments,
                    currentIndex = currentIndex,
                    isPlaying = isPlaying,
                    isFinished = false,
                    isLoading = false,
                    onClose = { closed = true },
                    onTogglePlayPause = { isPlaying = !isPlaying },
                    onNext = { if (currentIndex < sampleMoments.lastIndex) currentIndex++ },
                    onPrevious = { if (currentIndex > 0) currentIndex-- },
                    onPlayAgain = {},
                    onOpenVideo = { openedTarget = it.taskId to it.startMs },
                )
            }
        }

        composeRule.onNodeWithText("actually").assertIsDisplayed()
        composeRule.onNodeWithText("How Coffee Changed Morning Routines").assertIsDisplayed()
        composeRule.onNodeWithText("1 of 2").assertIsDisplayed()
        composeRule.onNodeWithText("Tap video to open full video").assertIsDisplayed()

        // Toggle play/pause button
        composeRule.onNodeWithContentDescription("Pause").performClick()
        assertFalse(isPlaying)
        composeRule.onNodeWithContentDescription("Play").assertIsDisplayed()

        // Swipe left advances to moment 2
        composeRule.onNodeWithContentDescription("Open full video How Coffee Changed Morning Routines")
            .performTouchInput { swipeLeft() }
        composeRule.waitForIdle()
        assertEquals(1, currentIndex)
        composeRule.onNodeWithText("Building Faster Compilers").assertIsDisplayed()
        composeRule.onNodeWithText("2 of 2").assertIsDisplayed()

        // Swipe right returns to moment 1
        composeRule.onNodeWithContentDescription("Open full video Building Faster Compilers")
            .performTouchInput { swipeRight() }
        composeRule.waitForIdle()
        assertEquals(0, currentIndex)
        composeRule.onNodeWithText("1 of 2").assertIsDisplayed()

        // Tap video surface opens full video at exact moment.startMs
        composeRule.onNodeWithContentDescription("Open full video How Coffee Changed Morning Routines")
            .performClick()
        assertEquals(10L to 4_200L, openedTarget)

        // Close button triggers onClose
        composeRule.onNodeWithContentDescription("Close").performClick()
        assertTrue(closed)
    }

    @Test
    fun `finished state offers Play again and Close actions`() {
        var replayed = false
        var closed = false

        composeRule.setContent {
            ChayaTheme(darkTheme = true, reducedMotion = true) {
                SupercutReelContent(
                    moments = sampleMoments,
                    currentIndex = 1,
                    isPlaying = false,
                    isFinished = true,
                    isLoading = false,
                    onClose = { closed = true },
                    onTogglePlayPause = {},
                    onNext = {},
                    onPrevious = {},
                    onPlayAgain = { replayed = true },
                    onOpenVideo = {},
                )
            }
        }

        composeRule.onNodeWithText("Played all 2 moments").assertIsDisplayed()
        composeRule.onNodeWithText("Play again").performClick()
        assertTrue(replayed)

        composeRule.onNodeWithText("Close").performClick()
        assertTrue(closed)
    }

    @Test
    fun `empty state shows plain message and Close action`() {
        var closed = false

        composeRule.setContent {
            ChayaTheme(darkTheme = true, reducedMotion = true) {
                SupercutReelContent(
                    moments = emptyList(),
                    currentIndex = 0,
                    isPlaying = false,
                    isFinished = false,
                    isLoading = false,
                    onClose = { closed = true },
                    onTogglePlayPause = {},
                    onNext = {},
                    onPrevious = {},
                    onPlayAgain = {},
                    onOpenVideo = {},
                )
            }
        }

        composeRule.onNodeWithText("No playable moments found.").assertIsDisplayed()
        composeRule.onNodeWithText("Close").performClick()
        assertTrue(closed)
    }
}
