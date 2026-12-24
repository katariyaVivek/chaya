package com.chaya.app.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import com.chaya.app.platform.ProfileMatcher
import com.chaya.app.ui.theme.ChayaTheme
import com.chaya.app.ui.theme.ThemeMode
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Verifies every ChayaSheet-backed component sheet scrolls vertically and keeps bottom controls and notes
 * reachable in compact landscape dimensions at 200% font scale (WCAG 2.2 AA SC 1.4.4 & SC 1.4.10).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w640dp-h360dp-land")
class SheetScrollBehaviorTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val profile = ProfileMatcher.match("https://www.instagram.com/someone/")!!

    private fun setAtLargeFontScale(content: @Composable () -> Unit) {
        composeRule.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density = base.density, fontScale = 2f),
            ) {
                ChayaTheme {
                    content()
                }
            }
        }
    }

    @Test
    fun `ProfileSheet signed-in state scrolls to bottom button and note at 200 percent font scale`() {
        val saves = mutableListOf<Boolean>()
        setAtLargeFontScale {
            ProfileSheet(
                profile = profile,
                signedIn = true,
                onSave = { saves += it },
                onSignIn = {},
                onDismiss = {},
            )
        }

        composeRule.onNodeWithText("Try without signing in")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        composeRule.onNodeWithText("Your sign-in lets Instagram show everything", substring = true)
            .performScrollTo()
            .assertIsDisplayed()

        assertEquals(listOf(false), saves)
    }

    @Test
    fun `ProfileSheet visitor state scrolls to sign-in button and visitor note at 200 percent font scale`() {
        val signIns = mutableListOf<Unit>()
        setAtLargeFontScale {
            ProfileSheet(
                profile = profile,
                signedIn = false,
                onSave = {},
                onSignIn = { signIns += Unit },
                onDismiss = {},
            )
        }

        composeRule.onNodeWithText("Sign in to Instagram first")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        composeRule.onNodeWithText("Without a sign-in, Instagram shows a visitor", substring = true)
            .performScrollTo()
            .assertIsDisplayed()

        assertEquals(1, signIns.size)
    }

    @Test
    fun `AdBlockSheet with site scrolls to site switch and lists note at 200 percent font scale`() {
        val onSiteChanges = mutableListOf<Boolean>()
        setAtLargeFontScale {
            AdBlockSheet(
                site = "news.example",
                blocked = 12,
                enabled = true,
                blocksOnSite = true,
                ruleCount = 136_657,
                lastUpdated = null,
                onEnabledChange = {},
                onBlocksOnSiteChange = { onSiteChanges += it },
                onDismiss = {},
            )
        }

        composeRule.onNodeWithText("Block them on news.example")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        composeRule.onNodeWithText("Uses EasyList and EasyPrivacy", substring = true)
            .performScrollTo()
            .assertIsDisplayed()

        assertEquals(listOf(false), onSiteChanges)
    }

    @Test
    fun `AdBlockSheet without site scrolls to global switch and lists note at 200 percent font scale`() {
        val enabledChanges = mutableListOf<Boolean>()
        setAtLargeFontScale {
            AdBlockSheet(
                site = "",
                blocked = 0,
                enabled = true,
                blocksOnSite = true,
                ruleCount = 136_657,
                lastUpdated = null,
                onEnabledChange = { enabledChanges += it },
                onBlocksOnSiteChange = {},
                onDismiss = {},
            )
        }

        composeRule.onNodeWithText("Block ads and trackers")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        composeRule.onNodeWithText("Uses EasyList and EasyPrivacy", substring = true)
            .performScrollTo()
            .assertIsDisplayed()

        assertEquals(listOf(false), enabledChanges)
    }

    @Test
    fun `NotificationRationaleSheet scrolls to Allow and Not now at 200 percent font scale`() {
        val fired = mutableListOf<String>()
        setAtLargeFontScale {
            NotificationRationaleSheet(
                fileName = "very-long-download-example-video-clip-2026.mp4",
                onAllow = { fired += "allow" },
                onNotNow = { fired += "notnow" },
            )
        }

        composeRule.onNodeWithText("Allow")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        composeRule.onNodeWithText("Not now")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()

        assertEquals(listOf("allow", "notnow"), fired)
    }

    @Test
    fun `AppearanceDialog scrolls to every radio option at 200 percent font scale`() {
        val chosen = mutableListOf<ThemeMode>()
        var dismissed = 0
        setAtLargeFontScale {
            AppearanceDialog(
                current = ThemeMode.SYSTEM,
                onSelect = { chosen += it },
                onDismiss = { dismissed++ },
            )
        }

        val lastMode = ThemeMode.entries.last()
        composeRule.onNodeWithText(lastMode.label)
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()

        assertEquals(listOf(lastMode), chosen)
        assertEquals(1, dismissed)
    }
}
