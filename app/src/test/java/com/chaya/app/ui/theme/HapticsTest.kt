package com.chaya.app.ui.theme

import android.view.HapticFeedbackConstants
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import com.chaya.app.download.DownloadState
import com.chaya.app.download.DownloadTask
import com.chaya.app.library.LibraryGrid
import com.chaya.app.library.LibraryItem
import com.chaya.app.library.tileLabel
import com.chaya.app.platform.ProfileMatcher
import com.chaya.app.streaming.StreamTrack
import com.chaya.app.ui.components.ProfileSheet
import com.chaya.app.ui.components.QualityPickerState
import com.chaya.app.ui.components.QualitySelectorSheet
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** A hand feels two things: a save taken, and a long press taking hold. Nothing else in a sheet or a grid is felt. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HapticsTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val none = -1

    /** What was last felt, through the screen or a sheet's own window over it. */
    private fun felt(): Int = composeRule.onAllNodes(isRoot()).fetchSemanticsNodes()
        .maxOf { shadowOf((it.root as ViewRootForTest).view).lastHapticFeedbackPerformed() }

    @Test
    fun `saving a stream is felt, and choosing its quality is not`() {
        val tracks = listOf(1080, 720).map { StreamTrack(rendererType = 2, label = "${it}p", streamKeys = emptyList(), height = it) }
        composeRule.setContent {
            QualitySelectorSheet(QualityPickerState.Ready(tracks, "https://cdn.example/a.m3u8", null), onDismiss = {}, onDownload = {})
        }

        composeRule.onNodeWithText("720p").performClick()
        assertEquals(none, felt())
        composeRule.onNodeWithText("Save 720p").performClick()
        assertEquals(HapticFeedbackConstants.CONFIRM, felt())
    }

    @Test
    fun `saving an account is felt`() {
        composeRule.setContent {
            ProfileSheet(ProfileMatcher.match("https://www.instagram.com/someone/")!!, signedIn = true, onSave = {}, onSignIn = {}, onDismiss = {})
        }

        composeRule.onNodeWithText("Save all posts with my sign-in").performClick()
        assertEquals(HapticFeedbackConstants.CONFIRM, felt())
    }

    @Test
    fun `a card is felt when it is held, and not when it is tapped`() {
        val item = LibraryItem.Single(DownloadTask(id = 1, url = "https://cdn.example/1", pageUrl = null, fileName = "Clip.mp4", mimeType = "video/mp4", state = DownloadState.COMPLETED, title = "Clip"))
        composeRule.setContent {
            LibraryGrid(rememberLazyGridState(), listOf(item), emptySet(), unfinished = 0, files = null, onShowList = {}, onOpen = {}, onToggle = {})
        }
        val card = composeRule.onNodeWithContentDescription(tileLabel(item))

        card.performClick()
        assertEquals(none, felt())
        card.performTouchInput { longClick() }
        assertEquals(HapticFeedbackConstants.LONG_PRESS, felt())
    }
}
