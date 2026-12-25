package com.chaya.app.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.media3.common.util.UnstableApi
import com.chaya.app.ai.AiModelActions
import com.chaya.app.ai.AiModelContent
import com.chaya.app.ai.AiSettings
import com.chaya.app.ai.Checking
import com.chaya.app.browser.AddressBar
import com.chaya.app.browser.NewTabPage
import com.chaya.app.browser.TabSummary
import com.chaya.app.diagnostics.EngineSection
import com.chaya.app.diagnostics.InsightsSection
import com.chaya.app.download.DownloadState
import com.chaya.app.download.DownloadTask
import com.chaya.app.downloads.ActionsRow
import com.chaya.app.downloads.SaidSheet
import com.chaya.app.history.ClearDialog
import com.chaya.app.history.ClearRange
import com.chaya.app.home.BarAction
import com.chaya.app.home.BarMiddle
import com.chaya.app.home.ChayaBar
import com.chaya.app.home.Place
import com.chaya.app.library.LibraryGrid
import com.chaya.app.platform.EngineSets
import com.chaya.app.platform.LinkState
import com.chaya.app.platform.PlatformChoice
import com.chaya.app.platform.PlatformFormatFixtures
import com.chaya.app.platform.PlatformMatcher
import com.chaya.app.platform.PlatformMedia
import com.chaya.app.streaming.StreamTrack
import com.chaya.app.subtitles.Chapter
import com.chaya.app.subtitles.LineSearch
import com.chaya.app.subtitles.SubtitleLine
import com.chaya.app.ui.player.ChapterSheet
import com.chaya.app.ui.player.PlayerSettingsSheet
import com.chaya.app.ui.player.SleepTimer
import com.chaya.app.ui.player.Transcript
import com.chaya.app.ui.theme.ChayaIcons
import com.chaya.app.ui.theme.ChayaTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h640dp")
class TouchTargetLayoutTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `ScreenHeader Back and HeaderButton measure at least 48dp`() {
        composeRule.setContent {
            ChayaTheme {
                ScreenHeader(title = "Settings", onBack = {}) {
                    HeaderButton(ChayaIcons.Search, "Search", onClick = {})
                }
            }
        }
        composeRule.onNodeWithContentDescription("Back")
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
        composeRule.onNodeWithContentDescription("Search")
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
    }

    @Test
    fun `Downloads PrimaryAction measures at least 48dp beside overflow button`() {
        val task = DownloadTask(
            id = 1,
            url = "https://cdn.example.com/a.mp4",
            pageUrl = null,
            fileName = "a.mp4",
            mimeType = "video/mp4",
            filePath = "/tmp/a.mp4",
            state = DownloadState.DOWNLOADING,
        )
        composeRule.setContent {
            ChayaTheme {
                ActionsRow(
                    task = task,
                    onPause = {},
                    onResume = {},
                    onCancel = {},
                    onDelete = {},
                    onOpen = {},
                    onPlay = {},
                )
            }
        }
        composeRule.onNodeWithContentDescription("Pause")
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
    }

    @Test
    fun `TabGrid close and overflow buttons measure at least 48dp`() {
        val tabs = listOf(TabSummary(1, "Launch Event 2026", "https://news.example/launch"))
        composeRule.setContent {
            ChayaTheme {
                TabGrid(
                    tabs = tabs,
                    activeId = 1,
                    onSelect = {},
                    onClose = {},
                    onNewTab = {},
                    onCloseAll = {},
                    onDismiss = {},
                )
            }
        }
        composeRule.onNodeWithContentDescription("Close Launch Event 2026")
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
        composeRule.onNodeWithContentDescription("More tab actions")
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
    }

    @Test
    fun `Library ScreenHeader fits four 48dp actions and title within 360dp without clipping or overlap`() {
        val labels = listOf("Search downloads", "Show as grid", "Import from this phone", "Settings")
        composeRule.setContent {
            ChayaTheme {
                Box(modifier = Modifier.width(360.dp)) {
                    ScreenHeader("Library") {
                        HeaderButton(ChayaIcons.Search, labels[0], onClick = {})
                        HeaderButton(ChayaIcons.Grid, labels[1], onClick = {})
                        HeaderButton(ChayaIcons.Import, labels[2], onClick = {})
                        HeaderButton(ChayaIcons.Settings, labels[3], onClick = {})
                    }
                }
            }
        }

        val titleNode = composeRule.onNodeWithText("Library").assertIsDisplayed()
        val titleBounds = titleNode.getUnclippedBoundsInRoot()
        assertTrue("Title clipped on left: $titleBounds", titleBounds.left >= 0.dp)
        assertTrue("Title width too narrow: $titleBounds", titleBounds.right - titleBounds.left >= 60.dp)

        val buttonBounds = labels.map { label ->
            val node = composeRule.onNodeWithContentDescription(label)
                .assertIsDisplayed()
                .assertWidthIsAtLeast(48.dp)
                .assertHeightIsAtLeast(48.dp)
            node.getUnclippedBoundsInRoot()
        }

        assertTrue("Title overlaps first button: title=$titleBounds first=${buttonBounds.first()}", titleBounds.right <= buttonBounds.first().left + 0.5.dp)
        buttonBounds.zipWithNext().forEachIndexed { idx, (a, b) ->
            assertTrue("Buttons $idx and ${idx + 1} overlap: $a vs $b", a.right <= b.left + 0.5.dp)
        }
        assertTrue("Last button clips past 360dp: ${buttonBounds.last()}", buttonBounds.last().right <= 360.dp + 0.5.dp)
    }

    @Test
    fun `AddressBar PasteChip measures at least 48dp with Button role and invokes onPaste`() {
        var pasted = 0
        composeRule.setContent {
            ChayaTheme {
                Box(modifier = Modifier.width(360.dp)) {
                    AddressBar(
                        url = "",
                        homeVisible = true,
                        input = "",
                        onInputChange = {},
                        onGo = {},
                        onPaste = { pasted++ },
                        onReload = {},
                    )
                }
            }
        }

        composeRule.onNodeWithText("Paste")
            .assertIsDisplayed()
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .performClick()

        assertEquals(1, pasted)
    }

    @Test
    fun `NewTabPage HomeChips measure at least 48dp with Button role and invoke callbacks`() {
        val opened = mutableListOf<String>()
        composeRule.setContent {
            ChayaTheme {
                Box(modifier = Modifier.width(360.dp)) {
                    NewTabPage(
                        visible = true,
                        showOnboardingHint = false,
                        onDismissOnboardingHint = {},
                        onSelectUrl = {},
                        onOpenBookmarks = { opened += "bookmarks" },
                        onOpenHistory = { opened += "history" },
                        onFindFiles = { opened += "files" },
                    )
                }
            }
        }

        val bookmarksNode = composeRule.onNodeWithText("Bookmarks")
            .assertIsDisplayed()
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        val historyNode = composeRule.onNodeWithText("History")
            .assertIsDisplayed()
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))

        val bookmarksBounds = bookmarksNode.getUnclippedBoundsInRoot()
        val historyBounds = historyNode.getUnclippedBoundsInRoot()
        assertTrue("HomeChips overlap: $bookmarksBounds vs $historyBounds", bookmarksBounds.right <= historyBounds.left + 0.5.dp)

        // Under them on a phone this narrow, and still clear of both
        val filesNode = composeRule.onNodeWithText("Find files")
            .assertIsDisplayed()
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        val filesBounds = filesNode.getUnclippedBoundsInRoot()
        assertTrue("HomeChips overlap: $bookmarksBounds vs $filesBounds", bookmarksBounds.bottom <= filesBounds.top + 0.5.dp)

        bookmarksNode.performClick()
        historyNode.performClick()
        filesNode.performClick()
        assertEquals(listOf("bookmarks", "history", "files"), opened)
    }

    @Test
    fun `editing AddressBar HomeChips measure at least 48dp with Button role and invoke callbacks`() {
        val opened = mutableListOf<String>()
        val address = "https://www.example.com/watch?v=1"
        composeRule.setContent {
            ChayaTheme {
                var input by remember { mutableStateOf(address) }
                Box(modifier = Modifier.width(360.dp)) {
                    AddressBar(
                        url = address,
                        homeVisible = false,
                        input = input,
                        onInputChange = { input = it },
                        onGo = {},
                        onPaste = {},
                        onReload = {},
                        onOpenBookmarks = { opened += "bookmarks" },
                        onOpenHistory = { opened += "history" },
                    )
                }
            }
        }

        composeRule.onNodeWithText("example.com").performClick()
        composeRule.onNodeWithText("Bookmarks")
            .assertIsDisplayed()
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .performClick()

        composeRule.onNodeWithText("example.com").performClick()
        composeRule.onNodeWithText("History")
            .assertIsDisplayed()
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .performClick()

        assertEquals(listOf("bookmarks", "history"), opened)
    }

    @Test
    fun `ChayaBar page controls and slots measure at least 48dp within 360dp without overlap or clipping`() {
        composeRule.setContent {
            ChayaTheme {
                Box(modifier = Modifier.width(360.dp)) {
                    ChayaBar(
                        place = Place.BROWSE,
                        middle = BarMiddle.Page(canGoBack = true, canGoForward = false, tabCount = 3),
                        action = BarAction.NewTab,
                        progress = null,
                        onPlace = {},
                        onAction = {},
                    )
                }
            }
        }

        val orderedDescriptions = listOf("Home", "Back", "Forward", "Tabs (3)", "Library", "New tab")
        val bounds = orderedDescriptions.map { desc ->
            val node = composeRule.onNodeWithContentDescription(desc)
                .assertIsDisplayed()
                .assertWidthIsAtLeast(48.dp)
                .assertHeightIsAtLeast(48.dp)
            desc to node.getUnclippedBoundsInRoot()
        }

        assertTrue("First control clipped on left: ${bounds.first()}", bounds.first().second.left >= 0.dp)
        bounds.zipWithNext().forEach { (a, b) ->
            assertTrue(
                "${a.first} overlaps ${b.first}: ${a.second} vs ${b.second}",
                a.second.right <= b.second.left + 0.5.dp,
            )
        }
        assertTrue("Last control clips past 360dp: ${bounds.last()}", bounds.last().second.right <= 360.dp + 0.5.dp)
    }

    @Test
    fun `PlatformSheet Settings action measures at least 48dp with Button role and invokes callback`() {
        var openedSettings = 0
        val match = PlatformMatcher.match("https://www.youtube.com/watch?v=dQw4w9WgXcQ")!!
        val choice = PlatformChoice(
            label = "1080p",
            detail = "MP4 · ≈ 48.0 MB",
            quality = 1080,
            file = PlatformFormatFixtures.format(id = "1080p", ext = "mp4", width = 1920, height = 1080),
            audioToMerge = null,
            isAudioOnly = false,
        )
        val state = LinkState.Found(
            match = match,
            media = PlatformMedia(
                id = "dQw4w9WgXcQ",
                title = "Never Gonna Give You Up",
                author = "Rick Astley",
                durationSeconds = 213.0,
                thumbnailUrl = null,
                pageUrl = match.url,
                extractor = "Youtube",
                isLive = false,
                formats = emptyList(),
            ),
            choices = listOf(choice),
        )

        composeRule.setContent {
            ChayaTheme {
                PlatformSheet(
                    state = state,
                    onDismiss = {},
                    onRetry = {},
                    onRetryWithSignIn = {},
                    initialTargetLanguage = "es",
                    aiConfigured = false,
                    onOpenAiModel = { openedSettings++ },
                )
            }
        }

        composeRule.onNodeWithText("Settings")
            .performScrollTo()
            .assertIsDisplayed()
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .performClick()

        assertEquals(1, openedSettings)
    }

    @Test
    fun `Diagnostics InsightsSection toggle row measures at least 48dp`() {
        var toggled = 0
        composeRule.setContent {
            ChayaTheme {
                InsightsSection(expanded = false, insights = null, onToggle = { toggled++ })
            }
        }
        composeRule.onNodeWithText("Insights (show)")
            .assertIsDisplayed()
            .assertHeightIsAtLeast(48.dp)
            .performClick()
        assertEquals(1, toggled)
    }

    @Test
    fun `EngineSection update switch row measures at least 48dp when subtitle fits on one line`() {
        val status = EngineSets.EngineStatus(
            versions = mapOf("yt-dlp" to "2026.1"),
            fromApp = true,
            started = true,
            waiting = null,
            checkedAt = null,
            updatesOn = true,
            note = null,
        )
        composeRule.setContent {
            ChayaTheme {
                Box(modifier = Modifier.width(500.dp)) {
                    EngineSection(status = status, onUpdatesChange = {})
                }
            }
        }
        composeRule.onNodeWithText("Keep it up to date")
            .assertIsDisplayed()
            .assertHeightIsAtLeast(48.dp)
    }

    @Test
    fun `History ClearDialog radio rows measure at least 48dp`() {
        composeRule.setContent {
            ChayaTheme {
                ClearDialog(onClear = {}, onDismiss = {})
            }
        }
        ClearRange.entries.forEach { option ->
            composeRule.onNodeWithText(option.label)
                .assertIsDisplayed()
                .assertHeightIsAtLeast(48.dp)
        }
    }

    @Test
    fun `AiModelScreen service radio row with empty note measures at least 48dp`() {
        composeRule.setContent {
            ChayaTheme {
                AiModelContent(
                    settings = AiSettings(),
                    keySaved = false,
                    models = emptyList(),
                    checking = Checking.Idle,
                    onNavigateBack = {},
                    actions = AiModelActions(),
                    savedKeys = emptySet(),
                )
            }
        }
        composeRule.onNodeWithText("Anthropic")
            .performScrollTo()
            .assertIsDisplayed()
            .assertHeightIsAtLeast(48.dp)
    }

    @Test
    fun `LibraryGrid UnfinishedPill measures at least 48dp and invokes onShowList`() {
        var shown = 0
        composeRule.setContent {
            ChayaTheme {
                LibraryGrid(
                    state = rememberLazyGridState(),
                    items = emptyList(),
                    selected = emptySet(),
                    unfinished = 2,
                    files = null,
                    onShowList = { shown++ },
                    onOpen = {},
                    onToggle = {},
                )
            }
        }
        composeRule.onNodeWithText("2 still downloading · Show list")
            .assertIsDisplayed()
            .assertHeightIsAtLeast(48.dp)
            .performClick()
        assertEquals(1, shown)
    }

    @Test
    fun `Transcript rows measure at least 48dp when onFix is null`() {
        composeRule.setContent {
            ChayaTheme {
                Transcript(
                    lines = listOf(SubtitleLine(0L, 2_000L, "Short line")),
                    language = "en",
                    current = 0,
                    onSeek = {},
                    onFix = null,
                )
            }
        }
        composeRule.onNodeWithText("Short line")
            .assertIsDisplayed()
            .assertHeightIsAtLeast(48.dp)
    }

    @Test
    fun `Transcript rows measure at least 48dp during clip selection`() {
        composeRule.setContent {
            ChayaTheme {
                Transcript(
                    lines = listOf(SubtitleLine(0L, 2_000L, "Selected line")),
                    language = "en",
                    current = 0,
                    onSeek = {},
                    onFix = {},
                    chosen = 0..0,
                    onChoose = {},
                )
            }
        }
        composeRule.onNodeWithText("Selected line")
            .assertIsDisplayed()
            .assertHeightIsAtLeast(48.dp)
    }

    @Test
    fun `SaidSheet single-line hit row measures at least 48dp`() {
        val hit = LineSearch.Hit(
            id = 1L,
            title = "Sample video",
            language = "en",
            start = 12_000L,
            end = 15_000L,
            text = "Hello world",
            marks = listOf(0..5),
        )
        composeRule.setContent {
            ChayaTheme {
                SaidSheet(
                    results = LineSearch.Results(hits = listOf(hit), total = 1),
                    onPlay = {},
                    onDismiss = {},
                )
            }
        }
        composeRule.onNodeWithText("Hello world")
            .assertIsDisplayed()
            .assertHeightIsAtLeast(48.dp)
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    @Test
    fun `QualitySelectorSheet TrackRow with blank facts measures at least 48dp in radio and checkbox modes`() {
        val state = QualityPickerState.Ready(
            tracks = listOf(
                StreamTrack(rendererType = 2, label = "1080p", streamKeys = emptyList(), detail = ""),
                StreamTrack(rendererType = 1, label = "English", streamKeys = emptyList(), detail = ""),
            ),
            url = "https://example.com/master.m3u8",
            mimeType = "application/x-mpegURL",
            durationSeconds = null,
        )
        composeRule.setContent {
            ChayaTheme {
                QualitySelectorSheet(state = state, onDismiss = {}, onDownload = {})
            }
        }
        composeRule.onNodeWithText("1080p")
            .assertIsDisplayed()
            .assertHeightIsAtLeast(48.dp)
        composeRule.onNodeWithText("English")
            .assertIsDisplayed()
            .assertHeightIsAtLeast(48.dp)
    }

    @Test
    fun `ChapterSheet single-line chapter row measures at least 48dp`() {
        val chapters = listOf(
            Chapter(0L, 60_000L, "Intro"),
            Chapter(60_000L, 120_000L, "Demo"),
        )
        composeRule.setContent {
            ChayaTheme {
                ChapterSheet(chapters = chapters, current = 0, onSeek = {}, onDismiss = {})
            }
        }
        composeRule.onNodeWithText("Intro")
            .assertIsDisplayed()
            .assertHeightIsAtLeast(48.dp)
    }

    @Config(sdk = [35], qualifiers = "w480dp-h640dp")
    @Test
    fun `PlayerSettingsViews Lock screen SettingRow measures at least 48dp`() {
        composeRule.setContent {
            ChayaTheme {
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
        composeRule.onNodeWithText("Lock screen")
            .assertIsDisplayed()
            .assertHeightIsAtLeast(48.dp)
    }
}
