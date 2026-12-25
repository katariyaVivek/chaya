package com.chaya.app.subtitles

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import com.chaya.app.SharedFixtures
import com.chaya.app.ui.player.ClipEditor
import com.chaya.app.ui.player.ExportKind
import com.chaya.app.ui.player.ExportPanel
import com.chaya.app.ui.player.Exporting
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Shared cases from `desktop/core/tests/fixtures/export.json`, plus Android bitrate and Compose export panel tests. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ClipExportTest {
    @get:Rule
    val composeRule = createComposeRule()

    @get:Rule
    val folder = TemporaryFolder()

    private val fixture = SharedFixtures.load("export.json")

    private val walk = fixture.objList("walk").map {
        SubtitleLine(it.long("start"), it.long("end"), it.str("text"))
    }

    @Test
    fun `shared fit fixture cases match, and Android bitRate floors and caps`() {
        for (case in fixture.objList("fit")) {
            val name = case.str("name")
            val expected = case.optObj("expected")?.let {
                ClipExport.Fit(it.int("width"), it.int("height"), it.int("video"), it.int("audio"))
            }
            assertEquals(
                name,
                expected,
                ClipExport.fit(
                    case.long("bytes"),
                    case.long("duration_ms"),
                    case.int("width"),
                    case.int("height"),
                    case.bool("has_sound"),
                ),
            )
        }
        assertEquals(8_000_000, ClipExport.bitRate(1920, 1080))
        assertEquals(1_500_000, ClipExport.bitRate(320, 180))
    }

    @Test
    fun `shared srt and srt_together fixture cases match`() {
        for (case in fixture.objList("srt")) {
            assertEquals(
                case.str("name"),
                case.str("expected"),
                ClipExport.srt(walk, case.long("start_ms"), case.long("end_ms")),
            )
        }
        for (case in fixture.objList("srt_together")) {
            val secondLines = case.arr("second_lines").map { it as String? }
            assertEquals(
                case.str("name"),
                case.str("expected"),
                ClipExport.srt(walk, case.long("start_ms"), case.long("end_ms"), secondLines),
            )
        }
        assertEquals("a translation that no longer fits is left out", walk, ClipExport.together(walk, listOf("x")))
    }

    @Test
    fun `together and srt trim text, skip blank translations, and omit fully blank blocks`() {
        val lines = listOf(
            SubtitleLine(1_000, 4_000, "  Hello world.  "),
            SubtitleLine(5_000, 8_000, "  Empty translation  "),
            SubtitleLine(9_000, 12_000, "  Whitespace translation  "),
            SubtitleLine(13_000, 16_000, "   "),
            SubtitleLine(17_000, 20_000, "  \t\n  "),
        )
        val translated = listOf(
            "  Bonjour le monde.  ",
            "",
            "   \t  ",
            "  Seulement traduit.  ",
            "   ",
        )

        assertEquals(
            listOf(
                SubtitleLine(1_000, 4_000, "Hello world.\nBonjour le monde."),
                SubtitleLine(5_000, 8_000, "Empty translation"),
                SubtitleLine(9_000, 12_000, "Whitespace translation"),
                SubtitleLine(13_000, 16_000, "Seulement traduit."),
            ),
            ClipExport.together(lines, translated),
        )

        val expectedSrt =
            "1\n00:00:00,000 --> 00:00:03,000\nHello world.\nBonjour le monde.\n\n" +
                "2\n00:00:04,000 --> 00:00:07,000\nEmpty translation\n\n" +
                "3\n00:00:08,000 --> 00:00:11,000\nWhitespace translation\n\n" +
                "4\n00:00:12,000 --> 00:00:15,000\nSeulement traduit.\n\n"
        assertEquals(expectedSrt, ClipExport.srt(lines, 1_000, 20_000, translated))

        // Null or mismatched translation lists return lines unchanged.
        assertEquals(lines, ClipExport.together(lines, null))
        assertEquals(lines, ClipExport.together(lines, listOf("only one")))
    }

    @Test
    fun `shared file_names fixture cases match`() {
        for (case in fixture.objList("file_names")) {
            val dir = folder.newFolder()
            for (existing in case.strList("existing_files")) {
                File(dir, existing).writeText("")
            }
            val file = ClipExport.fileFor(dir, case.str("video"), case.str("clip"), case.str("extension"))
            assertEquals(case.str("name"), case.str("expected_file_name"), file.name)
        }
    }

    @Test
    fun `the panel saves what is chosen, at the size chosen, and offers Share once it is made`() {
        val asked = mutableListOf<Triple<ExportKind, Int?, CaptionLook>>()
        var state by mutableStateOf<Exporting>(Exporting.Idle)
        composeRule.setContent {
            ExportPanel(
                hasSubtitles = true,
                hasWords = true,
                state = state,
                onExport = { k, s, l -> asked += Triple(k, s, l) },
                onStop = {},
                onShare = { _, _ -> },
                onSave = { _, _ -> },
            )
        }
        composeRule.onNodeWithText("Style").assertExists()
        composeRule.onNodeWithText("25 MB").performClick()
        composeRule.onNodeWithText("Save clip").performClick()
        composeRule.onNodeWithText("Highlight").performClick()
        composeRule.onNodeWithText("Save clip").performClick()
        composeRule.onNodeWithText("Subtitles (SRT)").performClick()
        composeRule.onNodeWithText("Style").assertDoesNotExist()
        composeRule.onNodeWithText("Save clip").performClick()
        assertEquals(
            listOf(
                Triple(ExportKind.WITH_SUBTITLES, 25, CaptionLook.BOX),
                Triple(ExportKind.WITH_SUBTITLES, 25, CaptionLook.HIGHLIGHT),
                Triple(ExportKind.SRT, null, CaptionLook.HIGHLIGHT),
            ),
            asked,
        )
        state = Exporting.Done(File("A walk - Clip 1.mp4"), "video/mp4")
        composeRule.onNodeWithText("Share").assertExists()
        composeRule.onNodeWithText("Save to phone").assertExists()
        composeRule.onNodeWithText("Save clip").assertDoesNotExist()
        composeRule.onNodeWithText("A walk - Clip 1.mp4").assertExists()
    }

    @Test
    fun `switching export format, style, or size clears a finished export and restores Save clip`() {
        var state by mutableStateOf<Exporting>(Exporting.Done(File("Clip 1.mp4"), "video/mp4"))
        var invalidations = 0
        composeRule.setContent {
            ExportPanel(
                hasSubtitles = true,
                hasWords = true,
                state = state,
                onExport = { _, _, _ -> },
                onStop = {},
                onShare = { _, _ -> },
                onSave = { _, _ -> },
                onOptionsChanged = {
                    invalidations++
                    state = Exporting.Idle
                },
            )
        }
        // Tapping the already-selected format chip does not invalidate the finished export.
        composeRule.onNodeWithText("Video with subtitles").performClick()
        assertEquals(0, invalidations)
        composeRule.onNodeWithText("Share").assertExists()
        composeRule.onNodeWithText("Save clip").assertDoesNotExist()

        // Switching caption style chip invalidates Done and restores Save clip.
        composeRule.onNodeWithText("Highlight").performClick()
        assertEquals(1, invalidations)
        composeRule.onNodeWithText("Save clip").assertExists()
        composeRule.onNodeWithText("Share").assertDoesNotExist()

        // Switching size chip invalidates Done and restores Save clip.
        state = Exporting.Done(File("Clip 1.mp4"), "video/mp4")
        composeRule.onNodeWithText("Share").assertExists()
        composeRule.onNodeWithText("10 MB").performClick()
        assertEquals(2, invalidations)
        composeRule.onNodeWithText("Save clip").assertExists()
        composeRule.onNodeWithText("Share").assertDoesNotExist()
        composeRule.onNodeWithText("Save to phone").assertDoesNotExist()

        // Switching format chip invalidates Done as well.
        state = Exporting.Done(File("Clip 1.mp4"), "video/mp4")
        composeRule.onNodeWithText("Share").assertExists()
        composeRule.onNodeWithText("Subtitles (SRT)").performClick()
        assertEquals(3, invalidations)
        composeRule.onNodeWithText("Save clip").assertExists()
        composeRule.onNodeWithText("Share").assertDoesNotExist()

        // Failed state shows the error and Save clip as the single ink action.
        state = Exporting.Failed("Couldn't write the clip.")
        composeRule.onNodeWithText("Couldn't write the clip.").assertExists()
        composeRule.onNodeWithText("Save clip").assertExists()
        composeRule.onNodeWithText("Share").assertDoesNotExist()
    }

    @Test
    fun `clip editor omits Save pill, invalidates stale export on name edit, flushes on export, and auto-saves after debounce`() {
        val initial = Clip(id = 1, name = "Clip 1", start = 12_000L, end = 31_000L)
        val persisted = mutableListOf<Clip>()
        val exported = mutableListOf<String>()
        var state by mutableStateOf<Exporting>(Exporting.Done(File("Clip 1.mp4"), "video/mp4"))

        composeRule.setContent {
            ClipEditor(
                clip = initial,
                durationMs = 60_000L,
                atMs = 15_000L,
                edges = emptyList<Long>() to emptyList(),
                videoId = 1L,
                file = null,
                onPlay = {},
                onSeek = {},
                onChange = { persisted += it },
                onEdit = { state = Exporting.Idle },
                onDelete = {},
                onDismiss = {},
                extra = { cut, flush ->
                    ExportPanel(
                        hasSubtitles = true,
                        state = state,
                        onOptionsChanged = { state = Exporting.Idle },
                        onExport = { _, _, _ ->
                            flush()
                            exported += cut.name
                        },
                        onStop = {},
                        onShare = { _, _ -> },
                        onSave = { _, _ -> },
                    )
                },
            )
        }

        // No redundant Save ink pill; Play, Delete, Saved, and Share (while Done) are shown.
        composeRule.onNodeWithText("Save").assertDoesNotExist()
        composeRule.onNodeWithText("Play").assertExists()
        composeRule.onNodeWithText("Delete").assertExists()
        composeRule.onNodeWithText("Saved").assertExists()
        composeRule.onNodeWithText("Share").assertExists()
        composeRule.onNodeWithText("Save clip").assertDoesNotExist()

        // Editing the name immediately invalidates Exporting.Done and restores Save clip.
        composeRule.onNodeWithContentDescription("The clip's name").performTextReplacement("The best bit")
        composeRule.onNodeWithText("Save clip").assertExists()
        composeRule.onNodeWithText("Share").assertDoesNotExist()

        // Exporting immediately flushes the pending name edit before running export.
        composeRule.onNodeWithText("Save clip").performScrollTo().performClick()
        assertEquals(listOf("The best bit"), persisted.map { it.name })
        assertEquals(listOf("The best bit"), exported)

        // Further name edits auto-save after the debounce window without tapping any save button.
        composeRule.onNodeWithContentDescription("The clip's name").performTextReplacement("Final cut")
        composeRule.mainClock.advanceTimeBy(450L)
        composeRule.waitForIdle()
        assertEquals(listOf("The best bit", "Final cut"), persisted.map { it.name })
    }

    @Test
    fun `clip editor invalidates stale export and persists trim changes when a timeline handle drag completes`() {
        val initial = Clip(id = 2, name = "Trim me", start = 10_000L, end = 20_000L)
        val persisted = mutableListOf<Clip>()
        var state by mutableStateOf<Exporting>(Exporting.Done(File("Trim me.mp4"), "video/mp4"))
        val window = Clips.window(initial, 60_000L)
        val startFraction = (initial.start - window.first).toFloat() / (window.last - window.first)

        composeRule.setContent {
            ClipEditor(
                clip = initial,
                durationMs = 60_000L,
                atMs = 12_000L,
                edges = emptyList<Long>() to emptyList(),
                videoId = 1L,
                file = null,
                onPlay = {},
                onSeek = {},
                onChange = { persisted += it },
                onEdit = { state = Exporting.Idle },
                onDelete = {},
                onDismiss = {},
                extra = { _, _ ->
                    ExportPanel(
                        hasSubtitles = false,
                        state = state,
                        onOptionsChanged = { state = Exporting.Idle },
                        onExport = { _, _, _ -> },
                        onStop = {},
                        onShare = { _, _ -> },
                        onSave = { _, _ -> },
                    )
                },
            )
        }

        composeRule.onNodeWithText("Share").assertExists()
        composeRule.onNodeWithContentDescription("Clip timeline").performTouchInput {
            val handleX = width * startFraction
            val targetX = (handleX + width * 0.12f).coerceAtMost(width * 0.9f)
            swipe(start = Offset(handleX, centerY), end = Offset(targetX, centerY), durationMillis = 150L)
        }
        composeRule.waitForIdle()

        // Stale Done state was cleared and the trimmed clip was persisted on drag end.
        composeRule.onNodeWithText("Save clip").assertExists()
        composeRule.onNodeWithText("Share").assertDoesNotExist()
        assertTrue("Expected trim drag to persist updated clip", persisted.isNotEmpty())
        assertNotEquals(initial.start, persisted.last().start)
        assertTrue(persisted.last().start > initial.start)
    }

    @Test
    fun `the panel shows all seven styles with saved words and only static styles with note without words`() {
        var hasWords by mutableStateOf(true)
        composeRule.setContent {
            ExportPanel(
                hasSubtitles = true,
                hasWords = hasWords,
                state = Exporting.Idle,
                onExport = { _, _, _ -> },
                onStop = {},
                onShare = { _, _ -> },
                onSave = { _, _ -> },
            )
        }
        CaptionLook.entries.forEach { look ->
            composeRule.onNodeWithText(look.label).assertExists()
        }
        composeRule.onNodeWithText("Word styles need subtitles made by Chaya.").assertDoesNotExist()

        hasWords = false
        composeRule.waitForIdle()
        CaptionLook.staticLooks.forEach { look ->
            composeRule.onNodeWithText(look.label).assertExists()
        }
        listOf("Highlight", "Karaoke", "Pop", "One at a time").forEach { label ->
            composeRule.onNodeWithText(label).assertDoesNotExist()
        }
        composeRule.onNodeWithText("Word styles need subtitles made by Chaya.").assertExists()
    }

    @Test
    fun `fileFor folds Unicode spaces and truncates video and clip names by code points`() {
        val dir = folder.newFolder()
        val video = "\u00A0${"a".repeat(79)}😀extra\u3000"
        val clip = "\u3000${"b".repeat(79)}🎉more\u00A0"
        val expected = "${"a".repeat(79)}😀 - ${"b".repeat(79)}🎉.mp4"
        assertEquals(expected, ClipExport.fileFor(dir, video, clip, "mp4").name)
        assertEquals("hello world.mp4", ClipExport.fileFor(dir, "\u00A0\u3000", "\u00A0hello\u3000world\u00A0", "mp4").name)
    }

    @Test
    fun `a clip saved bigger than asked is made again for less room, with a smaller picture`() {
        // What the emulator's encoder did: 1,476,290 bytes for 1 MB.
        val room = ClipExport.lessRoom(1_000_000, 1_476_290, 1_000_000)
        assertEquals(609_636L, room)
        val first = ClipExport.fit(1_000_000, 6_000, 1280, 720, sound = false)!!
        val next = ClipExport.fit(room, 6_000, 1280, 720, sound = false)!!
        assertTrue("${next.video} < ${first.video}", next.video < first.video)
        assertTrue("${next.height} < ${first.height}", next.height < first.height)
    }
}
