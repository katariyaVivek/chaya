package com.chaya.app.home

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Home with nothing saved yet: the first step is named in words, not left to an icon in the bar. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WelcomeTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `with nothing saved, Home says to paste a link and has a button that does`() {
        val events = mutableListOf<String>()
        composeRule.setContent { Welcome(onOpenSettings = { events += "settings" }, onPaste = { events += "paste" }) }

        composeRule.onNodeWithText("Save what you watch").assertIsDisplayed()
        composeRule.onNodeWithText("Tap +", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("Paste a link").assertIsDisplayed().performClick()

        assertEquals(listOf("paste"), events)
    }
}
