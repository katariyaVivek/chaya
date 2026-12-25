package com.chaya.app.library

import android.app.Application
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class CarefulOpenerTest {
    @get:Rule
    val compose = createComposeRule()

    private var opened = 0

    private fun tapOn(name: String) {
        compose.setContent {
            val open = rememberCarefulOpener()
            TextButton(onClick = { open(FileToOpen(name, null, null)) { opened++ } }) { Text("Tap") }
        }
        compose.onNodeWithText("Tap").performClick()
    }

    private fun waitFor(text: String) = compose.waitUntil(5_000) { compose.onAllNodes(androidx.compose.ui.test.hasText(text)).fetchSemanticsNodes().isNotEmpty() }

    @Test
    fun `a document opens at once`() {
        tapOn("Report.pdf")
        compose.waitUntil(5_000) { opened == 1 }
    }

    @Test
    fun `a disguised app opens only when the person says so`() {
        tapOn("Film.mp4.apk")
        waitFor("This file is not what it says")
        assertEquals(0, opened)
        compose.onNodeWithText("Open anyway").performClick()
        compose.waitUntil(5_000) { opened == 1 }
    }

    @Test
    fun `an app the person leaves is not opened`() {
        tapOn("Setup.apk")
        waitFor("This is an app")
        compose.onNodeWithText("Don't open").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("This is an app").assertDoesNotExist()
        assertEquals(0, opened)
    }
}
