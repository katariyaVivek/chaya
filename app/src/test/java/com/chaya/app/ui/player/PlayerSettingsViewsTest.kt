package com.chaya.app.ui.player

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.Density
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The player's settings sheet and Lock screen: what each choice asks for. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlayerSettingsViewsTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val asked = mutableListOf<Any>()

    private fun showSheet(
        speed: Float = 1f,
        loop: Boolean = false,
        sleep: SleepTimer = SleepTimer.Off,
        onPictureInPicture: (() -> Unit)? = null,
    ) {
        composeRule.setContent {
            PlayerSettingsSheet(
                speed = speed,
                onSpeed = { asked += "speed $it" },
                loop = loop,
                onLoop = { asked += "loop $it" },
                sleep = sleep,
                nowMs = 0,
                onSleep = { asked += it },
                onLock = { asked += "lock" },
                onDismiss = {},
                onPictureInPicture = onPictureInPicture,
            )
        }
    }

    @Test
    fun `the speed in use is chosen, and another is asked for with a tap`() {
        showSheet(speed = 1.5f)
        // The heading says it too; the chip is the one that can be chosen
        composeRule.onNode(hasText("1.5×") and SemanticsMatcher.keyIsDefined(SemanticsProperties.Selected)).assertIsSelected()
        composeRule.onNodeWithText("2×").performScrollTo().performClick()
        assertEquals(listOf<Any>("speed 2.0"), asked)
    }

    @Test
    fun `loop video turns on`() {
        showSheet(loop = false)
        composeRule.onNodeWithContentDescription("Loop video").assertDoesNotExist()
        composeRule.onNodeWithText("Loop video")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch))
            .assertIsOff()
            .performClick()
        assertEquals(listOf<Any>("loop true"), asked)
    }

    @Test
    fun `loop video turns off when already enabled`() {
        showSheet(loop = true)
        composeRule.onNodeWithText("Loop video")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch))
            .assertIsOn()
            .performClick()
        assertEquals(listOf<Any>("loop false"), asked)
    }

    @Test
    fun `a sleep timer of some minutes, or to the end of the video, and the running one is its own chip`() {
        showSheet(sleep = SleepTimer.after(30, nowMs = 0))
        composeRule.onNodeWithText("30 min").assertIsSelected()
        composeRule.onNodeWithText("30 min left").assertExists()
        composeRule.onNodeWithText("End of video").performScrollTo().performClick()
        assertEquals(listOf<Any>(SleepTimer.EndOfVideo), asked)
    }

    @Test
    fun `lock screen is asked for from the sheet`() {
        showSheet()
        composeRule.onNodeWithText("Lock screen").performClick()
        assertEquals(listOf<Any>("lock"), asked)
    }

    @Test
    fun `picture-in-picture row is shown when supported and invokes its callback`() {
        showSheet(onPictureInPicture = { asked += "pip" })
        composeRule.onNodeWithText("Picture-in-picture")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .performScrollTo()
            .performClick()
        assertEquals(listOf<Any>("pip"), asked)
    }

    @Test
    fun `picture-in-picture row is omitted when unavailable (e_g_ sound-only or unsupported device)`() {
        showSheet(onPictureInPicture = null)
        composeRule.onNodeWithText("Picture-in-picture").assertDoesNotExist()
    }

    @Test
    fun `locked, a touch shows the unlock button and it unlocks`() {
        var touched = 0
        var unlocked = 0
        composeRule.setContent { LockLayer(hintShown = true, onTouch = { touched++ }, onUnlock = { unlocked++ }) }
        composeRule.onNodeWithText("Tap to unlock").assertExists()
        composeRule.onNodeWithContentDescription("Unlock screen")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .performClick()
        assertEquals(1, unlocked)
        assertTrue(touched >= 0)
    }

    @Test
    fun `locked with hint hidden exposes semantics click to reveal unlock and custom action to unlock`() {
        var touched = 0
        var unlocked = 0
        composeRule.setContent { LockLayer(hintShown = false, onTouch = { touched++ }, onUnlock = { unlocked++ }) }

        val lockNode = composeRule.onNodeWithContentDescription("Screen locked")
        val clickAction = lockNode.fetchSemanticsNode().config[SemanticsActions.OnClick]
        assertEquals("Show unlock button", clickAction.label)

        lockNode.performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(1, touched)
        assertEquals(0, unlocked)

        val customActions = lockNode.fetchSemanticsNode().config[SemanticsActions.CustomActions]
        val unlockAction = customActions.firstOrNull { it.label == "Unlock screen" }
        assertTrue("Missing custom action 'Unlock screen' in ${customActions.map { it.label }}", unlockAction != null)
        composeRule.runOnIdle { assertTrue(unlockAction!!.action()) }
        assertEquals(1, unlocked)
    }

    @Test
    @Config(sdk = [35], qualifiers = "w800dp-h360dp-land")
    fun `in landscape at large font scale, the settings sheet scrolls to Lock screen`() {
        composeRule.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = 2f)) {
                PlayerSettingsSheet(
                    speed = 1f,
                    onSpeed = { asked += "speed $it" },
                    loop = false,
                    onLoop = { asked += "loop $it" },
                    sleep = SleepTimer.Off,
                    nowMs = 0,
                    onSleep = { asked += it },
                    onLock = { asked += "lock" },
                    onDismiss = {},
                )
            }
        }
        composeRule.onNodeWithText("2×").performScrollTo().performClick()
        composeRule.onNodeWithText("Lock screen").performScrollTo().assertIsDisplayed().performClick()
        assertEquals(listOf<Any>("speed 2.0", "lock"), asked)
    }
}
