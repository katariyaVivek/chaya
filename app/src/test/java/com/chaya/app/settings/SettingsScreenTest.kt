package com.chaya.app.settings

import android.content.ActivityNotFoundException
import android.content.ContextWrapper
import android.content.Intent
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.chaya.app.ui.theme.ThemeMode
import com.chaya.app.update.AppUpdateState
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Chaya's settings in one place: each row says what it is for and opens it; Back leaves. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SettingsScreenTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `every setting is a row that opens it, and the look says which is chosen`() {
        val events = mutableListOf<String>()
        composeRule.setContent {
            SettingsContent(
                themeMode = ThemeMode.DARK,
                snackbarHostState = SnackbarHostState(),
                onNavigateBack = { events += "back" },
                onAppearance = { events += "appearance" },
                onAiModel = { events += "ai model" },
                onSpeechModels = { events += "speech models" },
                onDiagnostics = { events += "diagnostics" },
            )
        }

        composeRule.onNodeWithText("Dark").assertExists()
        composeRule.onNodeWithText("Appearance").performClick()
        composeRule.onNodeWithText("AI model").performClick()
        composeRule.onNodeWithText("Speech models").performClick()
        composeRule.onNodeWithText("Diagnostics").performClick()
        composeRule.onNodeWithContentDescription("Back").performClick()

        assertEquals(listOf("appearance", "ai model", "speech models", "diagnostics", "back"), events)
    }

    @Test
    fun `update row is hidden for Unknown, UpToDate and Failed and shown for Available`() {
        var state by mutableStateOf<AppUpdateState>(AppUpdateState.Unknown)
        val opened = mutableListOf<String>()
        val releaseUrl = "https://github.com/katariyaVivek/chaya/releases/tag/v0.7.0"

        composeRule.setContent {
            SettingsContent(
                themeMode = ThemeMode.SYSTEM,
                snackbarHostState = SnackbarHostState(),
                onNavigateBack = {},
                onAppearance = {},
                onAiModel = {},
                onSpeechModels = {},
                onDiagnostics = {},
                updateState = state,
                onOpenUpdate = { opened += it },
            )
        }

        for (hiddenState in listOf(
            AppUpdateState.Unknown,
            AppUpdateState.UpToDate,
            AppUpdateState.Failed("HTTP 500"),
        )) {
            state = hiddenState
            composeRule.waitForIdle()
            composeRule.onNodeWithText("is available", substring = true).assertDoesNotExist()
            composeRule.onNodeWithText("Open the release page on GitHub").assertDoesNotExist()
        }

        state = AppUpdateState.Available(version = "0.7.0", releaseUrl = releaseUrl)
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Chaya 0.7.0 is available").assertIsDisplayed()
        composeRule.onNodeWithText("Open the release page on GitHub").assertIsDisplayed()
        composeRule.onNodeWithText("Chaya 0.7.0 is available").performClick()

        assertEquals(listOf(releaseUrl), opened)
    }

    @Test
    fun `openUpdateRelease opens the validated release link with ACTION_VIEW`() {
        val app = RuntimeEnvironment.getApplication()
        val releaseUrl = "https://github.com/katariyaVivek/chaya/releases/tag/v0.7.0"
        var noBrowserCalled = false

        openUpdateRelease(app, releaseUrl) { noBrowserCalled = true }

        assertTrue("No-browser fallback should not run when startActivity succeeds", !noBrowserCalled)
        val started = shadowOf(app).nextStartedActivity
        assertNotNull("Expected an ACTION_VIEW intent to be started", started)
        assertEquals(Intent.ACTION_VIEW, started.action)
        assertEquals(releaseUrl, started.dataString)
    }

    @Test
    fun `tapping the update row shows a snackbar when no browser is on the phone`() {
        val app = RuntimeEnvironment.getApplication()
        val noBrowserContext = object : ContextWrapper(app) {
            override fun startActivity(intent: Intent?) {
                throw ActivityNotFoundException("No browser installed")
            }
        }
        val releaseUrl = "https://github.com/katariyaVivek/chaya/releases/tag/v0.7.0"

        composeRule.setContent {
            val snackbarHostState = remember { SnackbarHostState() }
            val scope = rememberCoroutineScope()
            SettingsContent(
                themeMode = ThemeMode.SYSTEM,
                snackbarHostState = snackbarHostState,
                onNavigateBack = {},
                onAppearance = {},
                onAiModel = {},
                onSpeechModels = {},
                onDiagnostics = {},
                updateState = AppUpdateState.Available(version = "0.7.0", releaseUrl = releaseUrl),
                onOpenUpdate = { url ->
                    openUpdateRelease(noBrowserContext, url) {
                        scope.launch { snackbarHostState.showSnackbar(NO_BROWSER_FOR_UPDATE_MESSAGE) }
                    }
                },
            )
        }

        composeRule.onNodeWithText("Chaya 0.7.0 is available").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithText(NO_BROWSER_FOR_UPDATE_MESSAGE).assertIsDisplayed()
    }
}
