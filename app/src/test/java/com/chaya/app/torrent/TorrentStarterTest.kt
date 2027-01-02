package com.chaya.app.torrent

import android.Manifest
import android.content.Context
import android.content.Intent
import androidx.compose.material3.Button
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.remember
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import com.chaya.app.ui.theme.ChayaTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TorrentStarterTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val context: Context
        get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    @Test
    fun `sheet shows heading semantics, Save and Cancel 48dp buttons, and never Download`() {
        var saved = 0
        var dismissed = 0
        composeRule.setContent {
            ChayaTheme {
                TorrentsExplained(onDownload = { saved++ }, onDismiss = { dismissed++ })
            }
        }

        composeRule.onNodeWithText("Before your first torrent")
            .assertIsDisplayed()
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))

        composeRule.onNodeWithText("A torrent comes from other people", substring = true)
            .assertIsDisplayed()

        composeRule.onNodeWithText("about 6 MB", substring = true)
            .assertIsDisplayed()

        composeRule.onNodeWithText("Download").assertDoesNotExist()

        composeRule.onNodeWithText("Save")
            .assertIsDisplayed()
            .assertHeightIsAtLeast(48.dp)
            .assertWidthIsAtLeast(48.dp)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .performClick()

        assertEquals(1, saved)
        assertEquals(0, dismissed)

        composeRule.onNodeWithText("Cancel")
            .assertIsDisplayed()
            .assertHeightIsAtLeast(48.dp)
            .assertWidthIsAtLeast(48.dp)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .performClick()

        assertEquals(1, saved)
        assertEquals(1, dismissed)
    }

    @Test
    fun `back dismisses the sheet without invoking Save`() {
        var saved = 0
        var dismissed = 0
        composeRule.setContent {
            ChayaTheme {
                TorrentsExplained(onDownload = { saved++ }, onDismiss = { dismissed++ })
            }
        }
        composeRule.waitForIdle()

        val dialog = ShadowDialog.getLatestDialog()
        assertNotNull("Expected an active bottom sheet dialog window", dialog)
        @Suppress("DEPRECATION")
        dialog.onBackPressed()
        composeRule.waitForIdle()

        assertEquals(0, saved)
        assertEquals(1, dismissed)
    }

    @Test
    fun `cancelling or dismissing back neither starts the torrent nor marks it explained`() {
        val started = mutableListOf<Pair<String, String?>>()
        composeRule.setContent {
            ChayaTheme {
                val snackbar = remember { SnackbarHostState() }
                val startTorrent = rememberTorrentStarter(
                    snackbarHostState = snackbar,
                    onStart = { magnet, name -> started += magnet to name },
                    runsHere = true,
                )
                SnackbarHost(snackbar)
                Button(onClick = { startTorrent(MAGNET, "A Film") }) {
                    Text("Trigger")
                }
            }
        }

        // First tap opens the sheet; Cancel dismisses without starting or persisting
        composeRule.onNodeWithText("Trigger").performClick()
        composeRule.onNodeWithText("Before your first torrent").assertIsDisplayed()
        composeRule.onNodeWithText("Cancel").performClick()
        composeRule.waitForIdle()

        assertTrue(started.isEmpty())
        assertFalse(isExplained())
        composeRule.onNodeWithText("Before your first torrent").assertDoesNotExist()

        // Second tap opens the sheet again; Back press dismisses without starting or persisting
        composeRule.onNodeWithText("Trigger").performClick()
        composeRule.onNodeWithText("Before your first torrent").assertIsDisplayed()
        val dialog = ShadowDialog.getLatestDialog()
        assertNotNull("Expected an active bottom sheet dialog window", dialog)
        @Suppress("DEPRECATION")
        dialog.onBackPressed()
        composeRule.waitForIdle()

        assertTrue(started.isEmpty())
        assertFalse(isExplained())
        composeRule.onNodeWithText("Before your first torrent").assertDoesNotExist()

        // Third tap opens the sheet again; Save starts the torrent and persists explained
        composeRule.onNodeWithText("Trigger").performClick()
        composeRule.onNodeWithText("Save").performClick()
        composeRule.waitForIdle()

        assertEquals(listOf(MAGNET to "A Film"), started)
        assertTrue(isExplained())
        composeRule.onNodeWithText("Before your first torrent").assertDoesNotExist()

        // Subsequent tap starts directly without showing the sheet again
        composeRule.onNodeWithText("Trigger").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Before your first torrent").assertDoesNotExist()
        assertEquals(2, started.size)
    }

    @Test
    fun `when torrents do not run here, hands over to another app without showing the sheet`() {
        val started = mutableListOf<Pair<String, String?>>()
        composeRule.setContent {
            ChayaTheme {
                val snackbar = remember { SnackbarHostState() }
                val startTorrent = rememberTorrentStarter(
                    snackbarHostState = snackbar,
                    onStart = { magnet, name -> started += magnet to name },
                    runsHere = false,
                )
                Button(onClick = { startTorrent(MAGNET, "A Film") }) {
                    Text("Trigger")
                }
            }
        }

        composeRule.onNodeWithText("Trigger").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Before your first torrent").assertDoesNotExist()
        assertTrue(started.isEmpty())
        assertFalse(isExplained())

        val launched = shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity
        assertNotNull("Expected ACTION_VIEW handover intent", launched)
        assertEquals(Intent.ACTION_VIEW, launched.action)
        assertEquals(MAGNET, launched.dataString)
    }

    private fun isExplained(): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean(EXPLAINED_KEY, false)

    private companion object {
        const val PREFS_NAME = "chaya_prefs"
        const val EXPLAINED_KEY = "torrents_explained"
        val MAGNET = "magnet:?xt=urn:btih:${"ab".repeat(20)}&dn=A+Film"
    }
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w640dp-h360dp-land")
class TorrentsExplainedScrollTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Before
    fun setUp() {
        RuntimeEnvironment.setFontScale(2f)
    }

    @After
    fun tearDown() {
        RuntimeEnvironment.setFontScale(1f)
    }

    @Test
    fun `Save and Cancel remain scrollable and reachable at 200 percent font scale in compact landscape`() {
        var saved = 0
        var dismissed = 0
        composeRule.setContent {
            ChayaTheme {
                TorrentsExplained(onDownload = { saved++ }, onDismiss = { dismissed++ })
            }
        }

        composeRule.onNodeWithText("Save")
            .performScrollTo()
            .assertIsDisplayed()
            .assertHeightIsAtLeast(48.dp)
            .performClick()

        composeRule.onNodeWithText("Cancel")
            .performScrollTo()
            .assertIsDisplayed()
            .assertHeightIsAtLeast(48.dp)
            .performClick()

        assertEquals(1, saved)
        assertEquals(1, dismissed)
    }
}
