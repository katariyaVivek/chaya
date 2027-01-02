package com.chaya.app.ui.player

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasParent
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import com.chaya.app.cut.CutPlan
import com.chaya.app.cut.CutSegment
import com.chaya.app.downloads.SaidSheet
import com.chaya.app.speech.Engine
import com.chaya.app.speech.Making
import com.chaya.app.speech.Partial
import com.chaya.app.speech.SpeechModel
import com.chaya.app.subtitles.Chapter
import com.chaya.app.subtitles.Finding
import com.chaya.app.subtitles.FoundHighlights
import com.chaya.app.subtitles.Highlight
import com.chaya.app.subtitles.LineSearch
import com.chaya.app.subtitles.SubtitleLine
import com.chaya.app.subtitles.Translating
import com.chaya.app.subtitles.Translation
import com.chaya.app.subtitles.TranslationPlace
import com.chaya.app.subtitles.VideoTranslations
import com.chaya.app.ui.theme.ChayaTheme
import com.chaya.app.ui.theme.PageMargin
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Verifies that player settings rows, action/chip rows, and timestamp surfaces reflow cleanly without clipping,
 * overlap, or mid-number timestamp wrapping at 1.5x and 2.0x system font scale on a 360dp phone.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h640dp")
class PlayerFontScalingLayoutTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val phoneWidth = 360.dp

    @Before
    fun setUp() {
        RuntimeEnvironment.setFontScale(2.0f)
    }

    @After
    fun tearDown() {
        RuntimeEnvironment.setFontScale(1.0f)
    }

    private fun setScaledContent(content: @Composable () -> Unit) {
        composeRule.setContent {
            ChayaTheme {
                Box(modifier = Modifier.width(phoneWidth)) {
                    content()
                }
            }
        }
    }

    private fun textLayoutOf(node: SemanticsNodeInteraction): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
        return results.single()
    }

    private fun overlaps(a: DpRect, b: DpRect): Boolean =
        a.left < b.right - 0.5.dp && b.left < a.right - 0.5.dp &&
            a.top < b.bottom - 0.5.dp && b.top < a.bottom - 0.5.dp

    private fun assertWithinPhoneWidth(label: String, bounds: DpRect) {
        assertTrue(
            "$label extends outside 360dp viewport: $bounds",
            bounds.left >= -0.5.dp && bounds.right <= phoneWidth + 0.5.dp,
        )
    }

    private fun assertTextNotClipped(label: String, node: SemanticsNodeInteraction): DpRect {
        val layout = textLayoutOf(node)
        val bounds = node.getUnclippedBoundsInRoot()
        val requiredHeight = with(composeRule.density) { layout.multiParagraph.height.toDp() }
        assertTrue("$label has zero width: $bounds", bounds.width > 0.dp)
        assertFalse("$label overflowed height: layout=$requiredHeight bounds=${bounds.height}", layout.didOverflowHeight)
        assertTrue(
            "$label clipped vertically: required $requiredHeight in ${bounds.height}",
            requiredHeight <= bounds.height + 0.5.dp,
        )
        assertWithinPhoneWidth(label, bounds)
        return bounds
    }

    private fun assertSingleLineTimestamp(label: String, text: String): DpRect {
        val node = composeRule.onNodeWithText(text, useUnmergedTree = true).assertIsDisplayed()
        val layout = textLayoutOf(node)
        val bounds = node.getUnclippedBoundsInRoot()
        val (requiredWidth, requiredHeight) = with(composeRule.density) {
            layout.multiParagraph.maxIntrinsicWidth.toDp() to layout.multiParagraph.height.toDp()
        }
        assertEquals("$label wrapped mid-timestamp ($text): lineCount=${layout.lineCount}", 1, layout.lineCount)
        assertFalse("$label overflowed height: $bounds", layout.didOverflowHeight)
        assertTrue(
            "$label clipped horizontally: required $requiredWidth in ${bounds.width}",
            requiredWidth <= bounds.width + 0.5.dp,
        )
        assertTrue(
            "$label clipped vertically: required $requiredHeight in ${bounds.height}",
            requiredHeight <= bounds.height + 0.5.dp,
        )
        assertWithinPhoneWidth(label, bounds)
        return bounds
    }

    private fun assertActionFits(label: String, minHeight: Dp = 48.dp, scrollFirst: Boolean = false): DpRect {
        val button = composeRule.onNode(hasClickAction() and hasText(label))
        if (scrollFirst) button.performScrollTo()
        button.assertIsDisplayed().assertHeightIsAtLeast(minHeight)
        val buttonBounds = button.getUnclippedBoundsInRoot()
        assertWithinPhoneWidth("Button '$label'", buttonBounds)

        val textNode = composeRule.onNode(hasParent(hasClickAction()) and hasText(label), useUnmergedTree = true)
        val textLayout = textLayoutOf(textNode)
        val textBounds = assertTextNotClipped("Button text '$label'", textNode)
        val requiredWidth = with(composeRule.density) { textLayout.multiParagraph.maxIntrinsicWidth.toDp() }
        assertEquals("Button text '$label' was crushed onto multiple lines", 1, textLayout.lineCount)
        assertTrue(
            "Button text '$label' clipped horizontally: required $requiredWidth in ${textBounds.width}",
            requiredWidth <= textBounds.width + 0.5.dp,
        )
        assertTrue(
            "$label text extends above button: text=$textBounds button=$buttonBounds",
            textBounds.top >= buttonBounds.top - 0.5.dp,
        )
        assertTrue(
            "$label text extends below button: text=$textBounds button=$buttonBounds",
            textBounds.bottom <= buttonBounds.bottom + 0.5.dp,
        )
        return buttonBounds
    }

    private fun assertActionPairFits(firstLabel: String, secondLabel: String, scale: Float, scrollFirst: Boolean = false) {
        if (scrollFirst) {
            composeRule.onNode(hasClickAction() and hasText(secondLabel)).performScrollTo()
        }
        val firstBounds = assertActionFits(firstLabel, scrollFirst = false)
        val secondBounds = assertActionFits(secondLabel, scrollFirst = false)
        assertFalse("$firstLabel overlaps $secondLabel at ${scale}x: $firstBounds vs $secondBounds", overlaps(firstBounds, secondBounds))
    }

    private fun verifyPlayerSettingsLockRow(scale: Float) {
        RuntimeEnvironment.setFontScale(scale)
        setScaledContent {
            PlayerSettingsSheet(
                speed = 1.0f,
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
        val lockRow = composeRule.onNode(hasClickAction() and hasText("Lock screen"))
        lockRow.performScrollTo().assertIsDisplayed().assertHeightIsAtLeast(48.dp)
        assertWithinPhoneWidth("Lock screen row at ${scale}x", lockRow.getUnclippedBoundsInRoot())

        val titleNode = composeRule.onNodeWithText("Lock screen", useUnmergedTree = true).assertIsDisplayed()
        val descNode = composeRule.onNodeWithText("Touches do nothing until unlocked", useUnmergedTree = true).assertIsDisplayed()
        val titleBounds = assertTextNotClipped("Lock screen title at ${scale}x", titleNode)
        val descBounds = assertTextNotClipped("Lock screen description at ${scale}x", descNode)

        assertFalse("Lock screen title overlaps description at ${scale}x", overlaps(titleBounds, descBounds))
        assertTrue(
            "Lock screen description should sit below title at ${scale}x: title=$titleBounds desc=$descBounds",
            descBounds.top >= titleBounds.bottom - 0.5.dp,
        )
    }

    @Test
    fun `PlayerSettingsSheet stacks Lock screen description below title at 1_5x font scale`() =
        verifyPlayerSettingsLockRow(1.5f)

    @Test
    fun `PlayerSettingsSheet stacks Lock screen description below title at 2x font scale`() =
        verifyPlayerSettingsLockRow(2.0f)

    // -----------------------------------------------------------------------------------------
    // 2. TranslateSheet: Translate / AI model action row and PlaceChip row
    // -----------------------------------------------------------------------------------------

    private fun verifyTranslateSheetActions(scale: Float, state: Translating) {
        RuntimeEnvironment.setFontScale(scale)
        setScaledContent {
            TranslateSheet(
                from = "en",
                translations = VideoTranslations(),
                state = state,
                onTranslate = {},
                onStop = {},
                onShow = {},
                onSetUp = {},
                onDismiss = {},
            )
        }
        assertActionPairFits("Translate", "AI model", scale, scrollFirst = true)
    }

    @Test
    fun `TranslateSheet wraps Translate and AI model in idle state at 1_5x font scale`() =
        verifyTranslateSheetActions(1.5f, Translating.Idle)

    @Test
    fun `TranslateSheet wraps Translate and AI model in idle state at 2x font scale`() =
        verifyTranslateSheetActions(2.0f, Translating.Idle)

    @Test
    fun `TranslateSheet wraps Translate and AI model in failed state at 2x font scale`() =
        verifyTranslateSheetActions(2.0f, Translating.Failed("No key saved yet."))

    private fun verifyTranslateSheetPlaceChips(scale: Float) {
        RuntimeEnvironment.setFontScale(scale)
        val version = Translation(
            from = "en",
            to = "es",
            model = "Groq · Llama 3.3 70B",
            made = 0L,
            lines = listOf("Hola mundo"),
        )
        setScaledContent {
            TranslateSheet(
                from = "en",
                translations = VideoTranslations(
                    versions = listOf(version),
                    shown = 0,
                    place = TranslationPlace.UNDER,
                ),
                state = Translating.Idle,
                onTranslate = {},
                onStop = {},
                onShow = {},
                onPlace = {},
                onSetUp = {},
                onDismiss = {},
            )
        }
        val bothLabel = "${languageName("en")} and ${languageName("es")}"
        val onlyLabel = "${languageName("es")} only"
        assertActionPairFits(bothLabel, onlyLabel, scale, scrollFirst = true)
    }

    @Test
    fun `TranslateSheet wraps placement chips cleanly at 1_5x font scale`() =
        verifyTranslateSheetPlaceChips(1.5f)

    @Test
    fun `TranslateSheet wraps placement chips cleanly at 2x font scale`() =
        verifyTranslateSheetPlaceChips(2.0f)

    // -----------------------------------------------------------------------------------------
    // 3. HighlightsSheet: Find highlights / Find again and AI model action row
    // -----------------------------------------------------------------------------------------

    private fun verifyHighlightsSheetActionRow(scale: Float, found: FoundHighlights?) {
        RuntimeEnvironment.setFontScale(scale)
        setScaledContent {
            HighlightsSheet(
                found = found,
                state = Finding.Idle,
                onPlay = {},
                onFind = {},
                onStop = {},
                onSetUp = {},
                onDismiss = {},
            )
        }
        val primaryLabel = if (found == null) "Find highlights" else "Find again"
        assertActionPairFits(primaryLabel, "AI model", scale, scrollFirst = true)
    }

    @Test
    fun `HighlightsSheet wraps Find highlights and AI model at 1_5x font scale`() =
        verifyHighlightsSheetActionRow(1.5f, found = null)

    @Test
    fun `HighlightsSheet wraps Find highlights and AI model at 2x font scale`() =
        verifyHighlightsSheetActionRow(2.0f, found = null)

    @Test
    fun `HighlightsSheet wraps Find again and AI model at 2x font scale`() =
        verifyHighlightsSheetActionRow(
            2.0f,
            found = FoundHighlights(
                from = "en",
                model = "Groq · Llama 3.3 70B",
                made = 0L,
                items = listOf(Highlight("Opening", "Sets the stage.", 0, 1, 10_000L, 42_000L)),
            ),
        )

    // -----------------------------------------------------------------------------------------
    // 4. ExportPanel: Done state (Share and Save to phone)
    // -----------------------------------------------------------------------------------------

    private fun verifyExportPanelDoneActions(scale: Float) {
        RuntimeEnvironment.setFontScale(scale)
        setScaledContent {
            Box(Modifier.padding(horizontal = PageMargin)) {
                ExportPanel(
                    hasSubtitles = true,
                    state = Exporting.Done(File("/tmp/clip.mp4"), "video/mp4"),
                    onExport = { _, _, _ -> },
                    onStop = {},
                    onShare = { _, _ -> },
                    onSave = { _, _ -> },
                )
            }
        }
        val shareBounds = assertActionFits("Share")
        val saveBounds = assertActionFits("Save to phone")
        assertFalse("Share overlaps Save to phone at ${scale}x", overlaps(shareBounds, saveBounds))
    }

    @Test
    fun `ExportPanel wraps Share and Save to phone at 1_5x font scale`() =
        verifyExportPanelDoneActions(1.5f)

    @Test
    fun `ExportPanel wraps Share and Save to phone at 2x font scale`() =
        verifyExportPanelDoneActions(2.0f)

    // -----------------------------------------------------------------------------------------
    // 5. MakeSubtitlesCard: Partial resume state (Resume and Start over)
    // -----------------------------------------------------------------------------------------

    private fun verifyMakeSubtitlesCardPartialActions(scale: Float) {
        RuntimeEnvironment.setFontScale(scale)
        setScaledContent {
            MakeSubtitlesCard(
                state = Making.Idle,
                fetched = { true },
                onMake = {},
                onStop = {},
                partial = Partial(
                    engine = Engine.OnPhone(SpeechModel.NANO),
                    piecesDone = 2,
                    pieces = 5,
                    language = "en",
                    segments = emptyList(),
                ),
            )
        }
        val resumeBounds = assertActionFits("Resume · 40%")
        val startOverBounds = assertActionFits("Start over")
        assertFalse("Resume overlaps Start over at ${scale}x", overlaps(resumeBounds, startOverBounds))
    }

    @Test
    fun `MakeSubtitlesCard wraps Resume and Start over at 1_5x font scale`() =
        verifyMakeSubtitlesCardPartialActions(1.5f)

    @Test
    fun `MakeSubtitlesCard wraps Resume and Start over at 2x font scale`() =
        verifyMakeSubtitlesCardPartialActions(2.0f)

    // -----------------------------------------------------------------------------------------
    // 6. PlayerScreen Controls: elapsed and duration timestamps (5-char and 7-char)
    // -----------------------------------------------------------------------------------------

    private fun verifyControlsTimestamps(scale: Float, atMs: Long, lengthMs: Long) {
        RuntimeEnvironment.setFontScale(scale)
        setScaledContent {
            Controls(
                atMsProvider = { atMs },
                lengthMs = lengthMs,
                marks = emptyList(),
                spans = emptyList(),
                playing = false,
                actions = ControlActions(
                    onSeeking = {},
                    onSeekDone = {},
                    onBack = {},
                    onForward = {},
                    onPlayPause = {},
                    onSubtitles = {},
                    onTurn = {},
                ),
            )
        }
        val elapsedText = clockOf(atMs)
        val durationText = clockOf(lengthMs)
        val elapsedBounds = assertSingleLineTimestamp("Controls elapsed at ${scale}x", elapsedText)
        val durationBounds = assertSingleLineTimestamp("Controls duration at ${scale}x", durationText)
        assertFalse("Elapsed overlaps duration at ${scale}x", overlaps(elapsedBounds, durationBounds))

        val backBounds = composeRule.onNode(hasContentDescription("Back 10 seconds")).assertIsDisplayed().assertHeightIsAtLeast(48.dp).getUnclippedBoundsInRoot()
        val playBounds = composeRule.onNode(hasContentDescription("Play")).assertIsDisplayed().assertHeightIsAtLeast(48.dp).getUnclippedBoundsInRoot()
        val forwardBounds = composeRule.onNode(hasContentDescription("Forward 10 seconds")).assertIsDisplayed().assertHeightIsAtLeast(48.dp).getUnclippedBoundsInRoot()

        val all = listOf(
            "elapsed" to elapsedBounds,
            "duration" to durationBounds,
            "back" to backBounds,
            "play" to playBounds,
            "forward" to forwardBounds,
        )
        for ((name, bounds) in all) {
            assertWithinPhoneWidth("Controls $name at ${scale}x", bounds)
        }
        for (i in all.indices) {
            for (j in i + 1 until all.size) {
                assertFalse(
                    "Controls ${all[i].first} overlaps ${all[j].first} at ${scale}x: ${all[i].second} vs ${all[j].second}",
                    overlaps(all[i].second, all[j].second),
                )
            }
        }
        val clocksBottom = maxOf(elapsedBounds.bottom, durationBounds.bottom)
        assertTrue(
            "Transport buttons should sit below timestamps at ${scale}x: play=$playBounds clocksBottom=$clocksBottom",
            playBounds.top >= clocksBottom - 0.5.dp,
        )
    }

    @Test
    fun `Controls renders 5-char timestamps on single line in two-row layout at 1_5x font scale`() =
        verifyControlsTimestamps(1.5f, atMs = 754_000L, lengthMs = 1_534_000L) // 12:34 and 25:34

    @Test
    fun `Controls renders 5-char timestamps on single line in two-row layout at 2x font scale`() =
        verifyControlsTimestamps(2.0f, atMs = 754_000L, lengthMs = 1_534_000L) // 12:34 and 25:34

    @Test
    fun `Controls renders 7-char timestamps on single line in two-row layout at 2x font scale`() =
        verifyControlsTimestamps(2.0f, atMs = 5_025_000L, lengthMs = 8_025_000L) // 1:23:45 and 2:13:45

    // -----------------------------------------------------------------------------------------
    // 7. Transcript: 5-char and 7-char timestamps stacked above text with edit button
    // -----------------------------------------------------------------------------------------

    private fun verifyTranscriptTimestamps(scale: Float) {
        RuntimeEnvironment.setFontScale(scale)
        val lines = listOf(
            SubtitleLine(start = 754_000L, end = 758_000L, text = "First line spoken at twelve thirty four."),
            SubtitleLine(start = 5_025_000L, end = 5_030_000L, text = "Second line spoken past the one hour mark."),
        )
        setScaledContent {
            Transcript(
                lines = lines,
                language = "en",
                current = 0,
                onSeek = {},
                onFix = {},
                translated = listOf("Primera linea.", "Segunda linea."),
            )
        }
        val firstClock = assertSingleLineTimestamp("Transcript 5-char at ${scale}x", "12:34")
        val firstLine = assertTextNotClipped("Transcript first line at ${scale}x", composeRule.onNodeWithText(lines[0].text, useUnmergedTree = true))
        val firstEdit = composeRule.onNode(hasContentDescription("Put the line at 12:34 right")).assertIsDisplayed().assertHeightIsAtLeast(48.dp).getUnclippedBoundsInRoot()
        assertWithinPhoneWidth("Transcript first edit at ${scale}x", firstEdit)
        assertTrue("Transcript 5-char clock should sit above line text at ${scale}x", firstLine.top >= firstClock.bottom - 0.5.dp)
        assertFalse("Transcript 5-char clock overlaps line text at ${scale}x", overlaps(firstClock, firstLine))
        assertFalse("Transcript 5-char clock overlaps edit button at ${scale}x", overlaps(firstClock, firstEdit))
        assertFalse("Transcript first line overlaps edit button at ${scale}x", overlaps(firstLine, firstEdit))

        val secondClock = assertSingleLineTimestamp("Transcript 7-char at ${scale}x", "1:23:45")
        val secondLine = assertTextNotClipped("Transcript second line at ${scale}x", composeRule.onNodeWithText(lines[1].text, useUnmergedTree = true))
        val secondEdit = composeRule.onNode(hasContentDescription("Put the line at 1:23:45 right")).assertIsDisplayed().assertHeightIsAtLeast(48.dp).getUnclippedBoundsInRoot()
        assertWithinPhoneWidth("Transcript second edit at ${scale}x", secondEdit)
        assertTrue("Transcript 7-char clock should sit above line text at ${scale}x", secondLine.top >= secondClock.bottom - 0.5.dp)
        assertFalse("Transcript 7-char clock overlaps line text at ${scale}x", overlaps(secondClock, secondLine))
        assertFalse("Transcript 7-char clock overlaps edit button at ${scale}x", overlaps(secondClock, secondEdit))
        assertFalse("Transcript second line overlaps edit button at ${scale}x", overlaps(secondLine, secondEdit))
    }

    @Test
    fun `Transcript renders single-line timestamps above line text at 1_5x font scale`() =
        verifyTranscriptTimestamps(1.5f)

    @Test
    fun `Transcript renders single-line timestamps above line text at 2x font scale`() =
        verifyTranscriptTimestamps(2.0f)

    // -----------------------------------------------------------------------------------------
    // 8. SaidSheet (SaidInVideos.kt): 5-char and 7-char timestamps stacked above matched text
    // -----------------------------------------------------------------------------------------

    private fun verifySaidSheetTimestamps(scale: Float) {
        RuntimeEnvironment.setFontScale(scale)
        val hit1 = LineSearch.Hit(
            id = 1L,
            title = "Long Lecture",
            language = "en",
            start = 754_000L,
            end = 758_000L,
            text = "Match at twelve thirty four in the talk.",
            marks = listOf(0..4),
        )
        val hit2 = LineSearch.Hit(
            id = 1L,
            title = "Long Lecture",
            language = "en",
            start = 5_025_000L,
            end = 5_030_000L,
            text = "Match past the hour mark in the talk.",
            marks = listOf(0..4),
        )
        setScaledContent {
            SaidSheet(
                results = LineSearch.Results(hits = listOf(hit1, hit2), total = 2),
                onPlay = {},
                onDismiss = {},
            )
        }
        val clock1 = assertSingleLineTimestamp("SaidSheet 5-char at ${scale}x", "12:34")
        val text1 = assertTextNotClipped("SaidSheet hit1 text at ${scale}x", composeRule.onNodeWithText(hit1.text, useUnmergedTree = true))
        assertTrue("SaidSheet 5-char clock should sit above hit text at ${scale}x", text1.top >= clock1.bottom - 0.5.dp)
        assertFalse("SaidSheet 5-char clock overlaps hit text at ${scale}x", overlaps(clock1, text1))

        val clock2 = assertSingleLineTimestamp("SaidSheet 7-char at ${scale}x", "1:23:45")
        val text2 = assertTextNotClipped("SaidSheet hit2 text at ${scale}x", composeRule.onNodeWithText(hit2.text, useUnmergedTree = true))
        assertTrue("SaidSheet 7-char clock should sit above hit text at ${scale}x", text2.top >= clock2.bottom - 0.5.dp)
        assertFalse("SaidSheet 7-char clock overlaps hit text at ${scale}x", overlaps(clock2, text2))
    }

    @Test
    fun `SaidSheet renders single-line timestamps above matched text at 1_5x font scale`() =
        verifySaidSheetTimestamps(1.5f)

    @Test
    fun `SaidSheet renders single-line timestamps above matched text at 2x font scale`() =
        verifySaidSheetTimestamps(2.0f)

    // -----------------------------------------------------------------------------------------
    // 9. ChapterSheet: 5-char and 7-char timestamps stacked above chapter titles
    // -----------------------------------------------------------------------------------------

    private fun verifyChapterSheetTimestamps(scale: Float) {
        RuntimeEnvironment.setFontScale(scale)
        val chapters = listOf(
            Chapter(start = 754_000L, end = 1_500_000L, title = "Design tradeoffs"),
            Chapter(start = 5_025_000L, end = 5_800_000L, title = "Closing remarks"),
        )
        setScaledContent {
            ChapterSheet(
                chapters = chapters,
                current = 0,
                onSeek = {},
                onDismiss = {},
            )
        }
        val clock1 = assertSingleLineTimestamp("ChapterSheet 5-char at ${scale}x", "12:34")
        val title1 = assertTextNotClipped("ChapterSheet title1 at ${scale}x", composeRule.onNodeWithText(chapters[0].title, useUnmergedTree = true))
        assertTrue("ChapterSheet 5-char clock should sit above title at ${scale}x", title1.top >= clock1.bottom - 0.5.dp)
        assertFalse("ChapterSheet 5-char clock overlaps title at ${scale}x", overlaps(clock1, title1))

        val clock2 = assertSingleLineTimestamp("ChapterSheet 7-char at ${scale}x", "1:23:45")
        val title2 = assertTextNotClipped("ChapterSheet title2 at ${scale}x", composeRule.onNodeWithText(chapters[1].title, useUnmergedTree = true))
        assertTrue("ChapterSheet 7-char clock should sit above title at ${scale}x", title2.top >= clock2.bottom - 0.5.dp)
        assertFalse("ChapterSheet 7-char clock overlaps title at ${scale}x", overlaps(clock2, title2))
    }

    @Test
    fun `ChapterSheet renders single-line timestamps above chapter titles at 1_5x font scale`() =
        verifyChapterSheetTimestamps(1.5f)

    @Test
    fun `ChapterSheet renders single-line timestamps above chapter titles at 2x font scale`() =
        verifyChapterSheetTimestamps(2.0f)

    // -----------------------------------------------------------------------------------------
    // 10. CutSheet: what plays + Play short version / Play full video action pair at 1.5x & 2.0x
    // -----------------------------------------------------------------------------------------

    private fun verifyCutSheet(scale: Float) {
        RuntimeEnvironment.setFontScale(scale)
        val plan = CutPlan(
            videoDurationMs = 900_000L,
            targetDurationMs = 300_000L,
            segments = listOf(
                CutSegment(0L, 120_000L, 0, 12, 1.0, kept = true),
                CutSegment(120_000L, 720_000L, 13, 60, 0.2, kept = false),
                CutSegment(720_000L, 900_000L, 61, 75, 0.9, kept = true),
            ),
        )
        setScaledContent {
            CutSheet(
                videoDurationMs = 900_000L,
                longestMs = 840_000L,
                targetMs = 300_000L,
                plan = plan,
                onTargetChange = {},
                onPlayCut = {},
                onFullVideo = {},
                onDismiss = {},
            )
        }
        composeRule.onNodeWithText("Plays 5:00 of 15:00").assertExists()
        assertActionPairFits("Play short version", "Play full video", scale, scrollFirst = true)
    }

    @Test
    fun `CutSheet renders target time and actions cleanly at 1_5x font scale`() =
        verifyCutSheet(1.5f)

    @Test
    fun `CutSheet renders target time and actions cleanly at 2x font scale`() =
        verifyCutSheet(2.0f)

    // -----------------------------------------------------------------------------------------
    // 11. Metadata chip FlowRow: ChapterButton + ClipsButton + CutButton at 1.5x & 2.0x
    // -----------------------------------------------------------------------------------------

    private fun verifyMetadataChipFlowRow(scale: Float) {
        RuntimeEnvironment.setFontScale(scale)
        val chapters = listOf(
            Chapter(start = 0L, end = 300_000L, title = "Introduction"),
            Chapter(start = 300_000L, end = 900_000L, title = "Architecture"),
        )
        val plan = CutPlan(
            videoDurationMs = 900_000L,
            targetDurationMs = 300_000L,
            segments = listOf(
                CutSegment(0L, 120_000L, 0, 12, 1.0, kept = true),
                CutSegment(120_000L, 720_000L, 13, 60, 0.2, kept = false),
                CutSegment(720_000L, 900_000L, 61, 75, 0.9, kept = true),
            ),
        )
        setScaledContent {
            @OptIn(ExperimentalLayoutApi::class)
            FlowRow(
                modifier = Modifier.padding(horizontal = PageMargin),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ChapterButton(chapters = chapters, current = 0, onClick = {})
                ClipsButton(count = 2, onClick = {})
                CutButton(activePlan = plan, onClick = {})
            }
        }
        val chapterBounds = composeRule.onNode(hasContentDescription("Chapters")).assertIsDisplayed().getUnclippedBoundsInRoot()
        assertWithinPhoneWidth("ChapterButton at ${scale}x", chapterBounds)
        val clipsBounds = assertActionFits("2 clips", minHeight = 32.dp)
        val cutBounds = assertActionFits("Short version · 5:00")
        assertFalse("Chapter and Clips pills overlap at ${scale}x", overlaps(chapterBounds, clipsBounds))
        assertFalse("Chapter and Cut pills overlap at ${scale}x", overlaps(chapterBounds, cutBounds))
        assertFalse("Clips and Cut pills overlap at ${scale}x", overlaps(clipsBounds, cutBounds))
    }

    @Test
    fun `Metadata chip FlowRow with CutButton reflows cleanly at 1_5x font scale`() =
        verifyMetadataChipFlowRow(1.5f)

    @Test
    fun `Metadata chip FlowRow with CutButton reflows cleanly at 2x font scale`() =
        verifyMetadataChipFlowRow(2.0f)
}
