package com.chaya.app.diagnostics

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.Density
import com.chaya.app.platform.EngineSets
import com.chaya.app.ui.theme.ChayaTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Verifies DiagnosticsContent renders crash reports, EngineSection, expanded InsightsSection,
 * and event log entries in one unified scrollable LazyColumn at compact landscape height and 200% font scale.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w640dp-h360dp-land")
class DiagnosticsScreenScrollTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val engineStatus = EngineSets.EngineStatus(
        versions = mapOf("yt-dlp" to "2026.12.12", "yt-dlp-ejs" to "0.9.0", "gallery-dl" to "1.32.23"),
        fromApp = true,
        started = true,
        waiting = null,
        checkedAt = null,
        updatesOn = true,
        note = null,
    )

    private fun sampleCrash(index: Int) = CrashReport(
        fileName = "crash-$index.log",
        timestamp = 1_760_000_000_000L + index,
        threadName = "main",
        exceptionName = "java.lang.IllegalStateException#$index",
        stackTrace = "at com.chaya.app.Sample.run(Sample.kt:10)",
        appVersion = "1.0",
        apiLevel = 35,
        deviceModel = "Pixel Test",
        recentEvents = emptyList(),
    )

    @Test
    fun `crashes, engine section, expanded insights, and trailing event log lines are all reachable in one scroll list`() {
        val crashes = listOf(sampleCrash(1), sampleCrash(2))
        val insights = Insights(
            detectedPerDomain = listOf("example.com" to 5, "video.test" to 3),
            completed = 4,
            failed = 1,
            failuresByKind = listOf("NETWORK" to 1),
        )
        val logLines = (1..20).map { "task $it: QUEUED -> COMPLETE" }
        val sharedCrashes = mutableListOf<String>()
        val updatesChanged = mutableListOf<Boolean>()
        var toggledInsights = 0

        composeRule.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density = base.density, fontScale = 2f),
            ) {
                ChayaTheme {
                    DiagnosticsContent(
                        crashes = crashes,
                        engineStatus = engineStatus,
                        showInsights = true,
                        insights = insights,
                        lines = logLines,
                        onShareCrash = { sharedCrashes += it.fileName },
                        onDeleteCrash = {},
                        onUpdatesChange = { updatesChanged += it },
                        onToggleInsights = { toggledInsights++ },
                    )
                }
            }
        }

        val list = composeRule.onNode(hasScrollAction())

        // Top section: crash report and its share action
        list.performScrollToNode(hasText("java.lang.IllegalStateException#1 · Pixel Test"))
        composeRule.onNodeWithText("java.lang.IllegalStateException#1 · Pixel Test").assertIsDisplayed()
        composeRule.onAllNodesWithContentDescription("Share crash report")[0].performClick()

        // Middle section: EngineSection toggle
        list.performScrollToNode(hasText("Keep it up to date"))
        composeRule.onNodeWithText("Keep it up to date").assertIsDisplayed().performClick()

        // Expanded InsightsSection
        list.performScrollToNode(hasText("Insights (hide)"))
        composeRule.onNodeWithText("Insights (hide)").assertIsDisplayed().performClick()
        list.performScrollToNode(hasText("Success rate: 80% (4 of 5)"))
        composeRule.onNodeWithText("Success rate: 80% (4 of 5)").assertIsDisplayed()
        list.performScrollToNode(hasText("NETWORK failures: 1"))
        composeRule.onNodeWithText("NETWORK failures: 1").assertIsDisplayed()

        // Bottom section: last event log entry
        list.performScrollToNode(hasText("task 20: QUEUED -> COMPLETE"))
        composeRule.onNodeWithText("task 20: QUEUED -> COMPLETE").assertIsDisplayed()

        assertEquals(listOf("crash-1.log"), sharedCrashes)
        assertEquals(listOf(false), updatesChanged)
        assertEquals(1, toggledInsights)
    }
}
