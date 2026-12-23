package com.chaya.app.ui.components

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.chaya.app.ui.theme.ChayaTheme
import com.chaya.app.ui.theme.ThemeMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h640dp")
class AppearanceDialogTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `the current choice is marked and tapping another reports it and closes the sheet`() {
        val chosen = mutableListOf<ThemeMode>()
        var dismissed = 0
        composeRule.setContent {
            ChayaTheme {
                AppearanceDialog(
                    current = ThemeMode.SYSTEM,
                    onSelect = { chosen += it },
                    onDismiss = { dismissed++ },
                )
            }
        }

        composeRule.onNodeWithText("Appearance")
            .assertIsDisplayed()
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        composeRule.onNodeWithText("Done").assertDoesNotExist()
        composeRule.onNodeWithText("Same as phone").assertIsSelected()
        composeRule.onNodeWithText("Light").performClick()

        assertEquals(listOf(ThemeMode.LIGHT), chosen)
        assertEquals(1, dismissed)
    }

    @Test
    fun `every appearance radio row measures at least 48dp`() {
        composeRule.setContent {
            ChayaTheme {
                AppearanceDialog(current = ThemeMode.SYSTEM, onSelect = {}, onDismiss = {})
            }
        }

        ThemeMode.entries.forEach { mode ->
            composeRule.onNodeWithText(mode.label)
                .assertIsDisplayed()
                .assertHeightIsAtLeast(48.dp)
        }
    }

    @Test
    fun `back dismisses the appearance sheet without changing selection`() {
        val chosen = mutableListOf<ThemeMode>()
        var dismissed = 0
        composeRule.setContent {
            ChayaTheme {
                AppearanceDialog(
                    current = ThemeMode.DARK,
                    onSelect = { chosen += it },
                    onDismiss = { dismissed++ },
                )
            }
        }
        composeRule.waitForIdle()

        val dialog = ShadowDialog.getLatestDialog()
        assertNotNull("Expected an active bottom sheet dialog window", dialog)
        @Suppress("DEPRECATION")
        dialog.onBackPressed()
        composeRule.waitForIdle()

        assertEquals(emptyList<ThemeMode>(), chosen)
        assertEquals(1, dismissed)
    }
}
