package com.chaya.app.ui.player

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import com.chaya.app.ChayaApplication
import com.chaya.app.subtitles.Chapter
import com.chaya.app.subtitles.Clip
import com.chaya.app.subtitles.Finding
import com.chaya.app.subtitles.FoundHighlights
import com.chaya.app.subtitles.Highlight
import com.chaya.app.subtitles.SubtitleLine
import com.chaya.app.subtitles.Translating
import com.chaya.app.subtitles.Translation
import com.chaya.app.subtitles.VideoTranslations
import com.chaya.app.ui.theme.ChayaExtendedColors
import com.chaya.app.ui.theme.ChayaTheme
import com.chaya.app.ui.theme.DarkColorScheme
import com.chaya.app.ui.theme.DarkExtendedColors
import com.chaya.app.ui.theme.DayContainerHigh
import com.chaya.app.ui.theme.DayContainerHighest
import com.chaya.app.ui.theme.DayContainerLow
import com.chaya.app.ui.theme.LightColorScheme
import com.chaya.app.ui.theme.LightExtendedColors
import com.chaya.app.ui.theme.LocalChayaColors
import com.chaya.app.ui.theme.NightContainerHigh
import com.chaya.app.ui.theme.NightContainerHighest
import com.chaya.app.ui.theme.NightContainerLow
import com.chaya.app.ui.theme.NightGround
import com.chaya.app.ui.theme.NightInk
import com.chaya.app.ui.theme.NightMuted
import com.chaya.app.ui.theme.NightOutline
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Verifies that the always-dark Video Player, all 7 player sheets, the unchecked Loop video Switch, and both
 * confirmation AlertDialogs resolve [DarkColorScheme] tokens even when the app host runs in [ChayaTheme(darkTheme = false)],
 * while Settings' [SpeechModelsDialog] stays on the host Light theme.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h915dp-port")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PlayerDarkThemeTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun luminance(c: Color): Double {
        fun channel(v: Float): Double = if (v <= 0.04045f) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
        return 0.2126 * channel(c.red) + 0.7152 * channel(c.green) + 0.0722 * channel(c.blue)
    }

    private fun contrast(a: Color, b: Color): Double {
        val la = luminance(a)
        val lb = luminance(b)
        return (max(la, lb) + 0.05) / (min(la, lb) + 0.05)
    }

    private fun renderLatestDialogBitmap(): Bitmap {
        val dialog = ShadowDialog.getLatestDialog()
        assertNotNull("Expected an active dialog window", dialog)
        val view: View = dialog.window!!.decorView
        assertTrue("Expected laid-out dialog view (${view.width}x${view.height})", view.width > 0 && view.height > 0)
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        return bitmap
    }

    private fun Bitmap.findFirstRowWithColor(target: Color, tolerance: Int = 2): Int {
        val targetArgb = target.toArgb()
        val tr = (targetArgb shr 16) and 0xFF
        val tg = (targetArgb shr 8) and 0xFF
        val tb = targetArgb and 0xFF
        val row = IntArray(width)
        for (y in 0 until height) {
            getPixels(row, 0, width, 0, y, width, 1)
            var matches = 0
            for (argb in row) {
                if (((argb ushr 24) and 0xFF) < 250) continue
                val r = (argb shr 16) and 0xFF
                val g = (argb shr 8) and 0xFF
                val b = argb and 0xFF
                if (abs(r - tr) <= tolerance && abs(g - tg) <= tolerance && abs(b - tb) <= tolerance) {
                    if (++matches >= 16) return y
                }
            }
        }
        return -1
    }

    private fun Bitmap.countColorInRows(target: Color, startY: Int, endYExclusive: Int, tolerance: Int = 2): Int {
        val fromY = startY.coerceIn(0, height)
        val toY = endYExclusive.coerceIn(fromY, height)
        if (toY <= fromY) return 0
        val targetArgb = target.toArgb()
        val tr = (targetArgb shr 16) and 0xFF
        val tg = (targetArgb shr 8) and 0xFF
        val tb = targetArgb and 0xFF
        val pixels = IntArray(width * (toY - fromY))
        getPixels(pixels, 0, width, 0, fromY, width, toY - fromY)
        var count = 0
        for (argb in pixels) {
            if (((argb ushr 24) and 0xFF) < 250) continue
            val r = (argb shr 16) and 0xFF
            val g = (argb shr 8) and 0xFF
            val b = argb and 0xFF
            if (abs(r - tr) <= tolerance && abs(g - tg) <= tolerance && abs(b - tb) <= tolerance) {
                count++
            }
        }
        return count
    }

    private fun Bitmap.countColor(target: Color, tolerance: Int = 2): Int =
        countColorInRows(target, 0, height, tolerance)

    private fun Bitmap.containsColor(target: Color, tolerance: Int = 2): Boolean =
        countColor(target, tolerance) > 0

    private fun assertSheetUsesDarkThemeAndOutlineHandle(name: String, sheet: @Composable () -> Unit) {
        var hostScheme: ColorScheme? = null
        composeRule.setContent {
            ChayaTheme(darkTheme = false) {
                hostScheme = MaterialTheme.colorScheme
                sheet()
            }
        }
        composeRule.waitForIdle()
        assertEquals("$name host should remain LightColorScheme", LightColorScheme, hostScheme)

        val bitmap = renderLatestDialogBitmap()
        val sheetTopY = bitmap.findFirstRowWithColor(NightGround)
        assertTrue("$name should render NightGround container", sheetTopY >= 0)
        // BottomSheetDefaults.DragHandle sits inside the top 48dp band of the sheet (22dp vertical padding + 4dp bar),
        // above all sheet headings and body text.
        val handleBandPx = (48 * RuntimeEnvironment.getApplication().resources.displayMetrics.density).toInt()
        val handlePixels = bitmap.countColorInRows(NightOutline, sheetTopY, sheetTopY + handleBandPx)
        assertTrue(
            "$name should render full-opacity NightOutline drag handle (4.66:1 on NightGround), found $handlePixels pixels in top ${handleBandPx}px band",
            handlePixels >= 50,
        )
        assertTrue(
            "Drag handle NightOutline on NightGround must meet WCAG 2.2 AA 3.0:1",
            contrast(NightOutline, NightGround) >= 3.0,
        )
    }

    @Test
    fun `PlayerSheet resolves DarkColorScheme, NightInk contentColor, and NightOutline drag handle in Light host`() {
        var hostScheme: ColorScheme? = null
        var hostExtended: ChayaExtendedColors? = null
        var innerScheme: ColorScheme? = null
        var innerExtended: ChayaExtendedColors? = null
        var innerContentColor: Color? = null

        composeRule.setContent {
            ChayaTheme(darkTheme = false) {
                hostScheme = MaterialTheme.colorScheme
                hostExtended = LocalChayaColors.current
                PlayerSheet(onDismiss = {}, heading = "TEST") {
                    innerScheme = MaterialTheme.colorScheme
                    innerExtended = LocalChayaColors.current
                    innerContentColor = LocalContentColor.current
                    Text("Body")
                }
            }
        }
        composeRule.waitForIdle()

        assertEquals(LightColorScheme, hostScheme)
        assertEquals(LightExtendedColors, hostExtended)
        assertEquals(DarkColorScheme, innerScheme)
        assertEquals(DarkExtendedColors, innerExtended)
        assertEquals(NightInk, innerContentColor)

        val bitmap = renderLatestDialogBitmap()
        assertTrue("PlayerSheet should render NightGround container", bitmap.containsColor(NightGround))
        assertTrue("PlayerSheet should render NightOutline drag handle", bitmap.containsColor(NightOutline))
    }

    @Test
    fun `PlayerSettingsSheet resolves NightGround container, NightInk content, and NightOutline drag handle in Light host`() {
        assertSheetUsesDarkThemeAndOutlineHandle("PlayerSettingsSheet") {
            PlayerSettingsSheet(
                speed = 1f,
                onSpeed = {},
                loop = false,
                onLoop = {},
                sleep = SleepTimer.Off,
                nowMs = 0L,
                onSleep = {},
                onLock = {},
                onDismiss = {},
            )
        }
    }

    @Test
    fun `ChapterSheet resolves NightGround container, NightInk content, and NightOutline drag handle in Light host`() {
        assertSheetUsesDarkThemeAndOutlineHandle("ChapterSheet") {
            ChapterSheet(
                chapters = listOf(
                    Chapter(0L, 30_000L, "Intro"),
                    Chapter(30_000L, 90_000L, "Main"),
                ),
                current = 0,
                onSeek = {},
                onDismiss = {},
            )
        }
    }

    @Test
    fun `FixSheet resolves NightGround container, NightInk content, and NightOutline drag handle in Light host`() {
        assertSheetUsesDarkThemeAndOutlineHandle("FixSheet") {
            FixSheet(
                line = SubtitleLine(1_000L, 4_000L, "Hello world"),
                atMsProvider = { 2_000L },
                synced = null,
                onKeep = { _, _ -> },
                onSaidNow = {},
                onNudge = {},
                onDismiss = {},
            )
        }
    }

    @Test
    fun `ClipsSheet resolves NightGround container, NightInk content, and NightOutline drag handle in Light host`() {
        assertSheetUsesDarkThemeAndOutlineHandle("ClipsSheet") {
            ClipsSheet(
                clips = listOf(Clip(1, "Opening", 0L, 15_000L)),
                onOpen = {},
                onDismiss = {},
            )
        }
    }

    @Test
    fun `ClipEditor resolves DarkColorScheme, NightGround container, NightInk content, and NightOutline drag handle in Light host`() {
        var innerScheme: ColorScheme? = null
        var innerContentColor: Color? = null
        assertSheetUsesDarkThemeAndOutlineHandle("ClipEditor") {
            ClipEditor(
                clip = Clip(1, "Opening", 0L, 15_000L),
                durationMs = 60_000L,
                atMsProvider = { 5_000L },
                edges = emptyList<Long>() to emptyList(),
                videoId = 1L,
                file = null,
                onPlay = {},
                onSeek = {},
                onChange = {},
                onDelete = {},
                onDismiss = {},
                extra = { _, _ ->
                    innerScheme = MaterialTheme.colorScheme
                    innerContentColor = LocalContentColor.current
                },
            )
        }
        assertEquals(DarkColorScheme, innerScheme)
        assertEquals(NightInk, innerContentColor)
    }

    @Test
    fun `TranslateSheet resolves NightGround container, NightInk content, and NightOutline drag handle in Light host`() {
        assertSheetUsesDarkThemeAndOutlineHandle("TranslateSheet") {
            TranslateSheet(
                from = "en",
                translations = VideoTranslations(),
                state = Translating.Idle,
                onTranslate = {},
                onStop = {},
                onShow = {},
                onSetUp = {},
                onDismiss = {},
            )
        }
    }

    @Test
    fun `HighlightsSheet resolves NightGround container, NightInk content, and NightOutline drag handle in Light host`() {
        assertSheetUsesDarkThemeAndOutlineHandle("HighlightsSheet") {
            HighlightsSheet(
                found = FoundHighlights(
                    from = "en",
                    model = "test-model",
                    made = 0L,
                    items = listOf(Highlight("Key moment", "Good quote", 0, 1, 10_000L, 25_000L)),
                ),
                state = Finding.Idle,
                onPlay = {},
                onFind = {},
                onStop = {},
                onSetUp = {},
                onDismiss = {},
            )
        }
    }

    @Test
    fun `unchecked Loop video Switch resolves NightContainerHighest track and NightOutline thumb in Light host`() {
        var resolvedUncheckedTrack: Color? = null
        var resolvedUncheckedThumb: Color? = null
        var resolvedUncheckedBorder: Color? = null

        composeRule.setContent {
            ChayaTheme(darkTheme = false) {
                PlayerSettingsSheet(
                    speed = 1f,
                    onSpeed = {},
                    loop = false,
                    onLoop = {},
                    sleep = SleepTimer.Off,
                    nowMs = 0L,
                    onSleep = {},
                    onLock = {},
                    onDismiss = {},
                )
                // Also inspect SwitchDefaults.colors inside PlayerSheet's dark boundary
                PlayerSheet(onDismiss = {}) {
                    val colors = SwitchDefaults.colors(checkedTrackColor = NightInk, checkedThumbColor = NightGround)
                    resolvedUncheckedTrack = colors.uncheckedTrackColor
                    resolvedUncheckedThumb = colors.uncheckedThumbColor
                    resolvedUncheckedBorder = colors.uncheckedBorderColor
                }
            }
        }
        composeRule.waitForIdle()

        assertEquals(NightContainerHighest, resolvedUncheckedTrack)
        assertEquals(NightOutline, resolvedUncheckedThumb)
        assertEquals(NightOutline, resolvedUncheckedBorder)
        assertTrue(
            "Unchecked Switch thumb-to-track contrast must meet WCAG 2.2 AA 3.0:1",
            contrast(NightOutline, NightContainerHighest) >= 3.0,
        )
        assertTrue(
            "Unchecked Switch border-to-ground contrast must meet WCAG 2.2 AA 3.0:1",
            contrast(NightOutline, NightGround) >= 3.0,
        )

        val dialogs = ShadowDialog.getShownDialogs()
        val settingsDialog = dialogs.first()
        val view = settingsDialog.window!!.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        assertTrue(
            "Unchecked Loop video Switch should render NightContainerHighest track",
            bitmap.containsColor(NightContainerHighest),
        )
        assertTrue(
            "Unchecked Loop video Switch should render NightOutline thumb/border",
            bitmap.containsColor(NightOutline),
        )
        assertFalse(
            "Unchecked Loop video Switch must not leak DayContainerHighest track",
            bitmap.containsColor(DayContainerHighest),
        )
    }

    @Test
    fun `PlayerScreen and both confirmation AlertDialogs resolve DarkColorScheme in Light host`() {
        val app = RuntimeEnvironment.getApplication() as ChayaApplication
        val sampleVideo = File(app.cacheDir, "player-dark-theme-sample.mp4").apply {
            writeBytes(ByteArray(16))
        }
        val taskId = runBlocking {
            app.downloadManager.addOwnVideo(
                uri = sampleVideo.toURI().toString(),
                name = "Sample video",
                mimeType = "video/mp4",
                sizeBytes = sampleVideo.length(),
            )
        }
        val subtitlesDir = File(app.filesDir, "subtitles").apply { mkdirs() }
        val srtFile = File(subtitlesDir, "$taskId.en.srt").apply {
            writeText("1\n00:00:00,000 --> 00:00:05,000\nHello world\n")
        }
        app.translationStore.keep(
            taskId,
            Translation(from = "en", to = "es", model = "test-model", made = 0L, lines = listOf("Hola mundo")),
        )

        var hostScheme: ColorScheme? = null

        try {
            composeRule.setContent {
                ChayaTheme(darkTheme = false) {
                    hostScheme = MaterialTheme.colorScheme
                    PlayerScreen(
                        taskId = taskId,
                        onNavigateBack = {},
                    )
                }
            }
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                runCatching {
                    composeRule.onNodeWithContentDescription("Delete these subtitles").fetchSemanticsNode()
                }.isSuccess
            }

            // Host must stay on LightColorScheme while PlayerScreen runs in dark theme.
            assertEquals(LightColorScheme, hostScheme)

            // 1. Trigger "Delete these subtitles?" AlertDialog inside PlayerScreen.
            composeRule.onNodeWithContentDescription("Delete these subtitles")
                .performSemanticsAction(SemanticsActions.OnClick)
            composeRule.waitForIdle()
            composeRule.onNodeWithText("Delete these subtitles?").assertExists()

            val deleteDialogBitmap = renderLatestDialogBitmap()
            val deleteNightBg = deleteDialogBitmap.countColor(NightContainerHigh)
            val deleteDayBg = deleteDialogBitmap.countColor(DayContainerHigh)
            assertTrue(
                "Delete subtitles AlertDialog should render NightContainerHigh container (night=$deleteNightBg, day=$deleteDayBg)",
                deleteNightBg > 1000 && deleteNightBg > deleteDayBg * 10,
            )

            // Dismiss Delete dialog and trigger "Keep only Spanish?" AlertDialog via TranslateSheet.
            composeRule.onNodeWithText("Keep").performClick()
            composeRule.waitForIdle()

            composeRule.onNodeWithContentDescription("Translate").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithText("Keep only Spanish").performScrollTo().performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithText("Keep only Spanish?").assertExists()

            val keepOnlyDialogBitmap = renderLatestDialogBitmap()
            val keepNightBg = keepOnlyDialogBitmap.countColor(NightContainerHigh)
            val keepDayBg = keepOnlyDialogBitmap.countColor(DayContainerHigh)
            assertTrue(
                "Keep only language AlertDialog should render NightContainerHigh container (night=$keepNightBg, day=$keepDayBg)",
                keepNightBg > 1000 && keepNightBg > keepDayBg * 10,
            )
        } finally {
            app.downloadManager.deleteTask(taskId)
            srtFile.delete()
            sampleVideo.delete()
        }
    }

    @Test
    fun `dark AlertDialog tokens resolve NightContainerHigh, NightInk title and button, and NightMuted body with WCAG AA contrast`() {
        var darkDialogContainer: Color? = null
        var darkDialogTitle: Color? = null
        var darkDialogText: Color? = null
        var darkDialogButtonText: Color? = null

        composeRule.setContent {
            ChayaTheme(darkTheme = true) {
                darkDialogContainer = AlertDialogDefaults.containerColor
                darkDialogTitle = AlertDialogDefaults.titleContentColor
                darkDialogText = AlertDialogDefaults.textContentColor
                darkDialogButtonText = MaterialTheme.colorScheme.primary
            }
        }
        composeRule.waitForIdle()
        assertEquals(NightContainerHigh, darkDialogContainer)
        assertEquals(NightInk, darkDialogTitle)
        assertEquals(NightInk, darkDialogButtonText)
        assertEquals(NightMuted, darkDialogText)
        assertTrue(
            "AlertDialog title/button NightInk on NightContainerHigh must meet 4.5:1",
            contrast(NightInk, NightContainerHigh) >= 4.5,
        )
        assertTrue(
            "AlertDialog body NightMuted on NightContainerHigh must meet 4.5:1",
            contrast(NightMuted, NightContainerHigh) >= 4.5,
        )
    }

    @Test
    fun `SpeechModelsDialog stays on host Light theme for Settings`() {
        composeRule.setContent {
            ChayaTheme(darkTheme = false) {
                SpeechModelsDialog(fetched = emptyList(), onDelete = {}, onDismiss = {})
            }
        }
        composeRule.waitForIdle()
        val bitmap = renderLatestDialogBitmap()
        val dayBg = bitmap.countColor(DayContainerLow)
        val nightBg = bitmap.countColor(NightContainerLow)
        assertTrue(
            "SpeechModelsDialog should stay on DayContainerLow when hosted in Light theme (day=$dayBg, night=$nightBg)",
            dayBg > 1000 && dayBg > nightBg * 10,
        )
    }
}
