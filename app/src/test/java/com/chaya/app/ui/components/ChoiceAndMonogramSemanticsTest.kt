package com.chaya.app.ui.components

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.chaya.app.browser.AdBlockBadge
import com.chaya.app.browser.AddressBar
import com.chaya.app.browser.NewTabPage
import com.chaya.app.diagnostics.InsightsSection
import com.chaya.app.history.PageRow
import com.chaya.app.home.BarAction
import com.chaya.app.home.BarMiddle
import com.chaya.app.home.ChayaBar
import com.chaya.app.home.Place
import com.chaya.app.platform.LinkState
import com.chaya.app.platform.PlatformChoice
import com.chaya.app.platform.PlatformFormatFixtures
import com.chaya.app.platform.PlatformMatcher
import com.chaya.app.platform.PlatformMedia
import com.chaya.app.speech.CloudSpeech
import com.chaya.app.speech.Making
import com.chaya.app.speech.SpeechModel
import com.chaya.app.subtitles.Finding
import com.chaya.app.subtitles.Translation
import com.chaya.app.subtitles.TranslationPlace
import com.chaya.app.subtitles.Translating
import com.chaya.app.subtitles.VideoTranslations
import com.chaya.app.ui.player.ExportPanel
import com.chaya.app.ui.player.Exporting
import com.chaya.app.ui.player.FullScreenTopBar
import com.chaya.app.ui.player.HighlightsSheet
import com.chaya.app.ui.player.MakeSubtitlesCard
import com.chaya.app.ui.player.PlayerSettingsSheet
import com.chaya.app.ui.player.SleepTimer
import com.chaya.app.ui.player.TranslateSheet
import com.chaya.app.ui.player.speedLabel
import com.chaya.app.ui.theme.ChayaTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Verifies TalkBack radio-choice groups, button roles, expanded/collapsed state descriptions,
 * separated trailing icon actions, and silent decorative monograms across all migrated Android screens.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ChoiceAndMonogramSemanticsTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val isRadioButton = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton)
    private val isButton = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)
    private val isTab = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)
    private val hasNoSelected = SemanticsMatcher.keyNotDefined(SemanticsProperties.Selected)
    private val isSelectableGroup = SemanticsMatcher.keyIsDefined(SemanticsProperties.SelectableGroup)
    private val hasSelectableGroupAncestor = hasAnyAncestor(isSelectableGroup)

    private fun hasClickLabel(label: String) = SemanticsMatcher("OnClick label == '$label'") { node ->
        SemanticsActions.OnClick in node.config && node.config[SemanticsActions.OnClick].label == label
    }

    private fun hasStateDescription(expected: String) =
        SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, expected)

    private fun hasAncestorMatching(node: SemanticsNode, predicate: (SemanticsNode) -> Boolean): Boolean {
        var current = node.parent
        while (current != null) {
            if (predicate(current)) return true
            current = current.parent
        }
        return false
    }

    // ---- PlatformSheet ---- //

    @Test
    fun `PlatformSheet language chips expose radio group and More exposes Button without Selected`() {
        val youtubeMatch = PlatformMatcher.match("https://www.youtube.com/watch?v=dQw4w9WgXcQ")!!
        val choice = PlatformChoice(
            label = "1080p",
            detail = "MP4",
            quality = 1080,
            file = PlatformFormatFixtures.format(id = "1080p", ext = "mp4", width = 1920, height = 1080),
            audioToMerge = null,
            isAudioOnly = false,
        )
        composeRule.setContent {
            ChayaTheme {
                PlatformSheet(
                    state = LinkState.Found(
                        match = youtubeMatch,
                        media = PlatformMedia(
                            id = "dQw4w9WgXcQ",
                            title = "Demo video",
                            author = "Creator",
                            durationSeconds = 60.0,
                            thumbnailUrl = null,
                            pageUrl = youtubeMatch.url,
                            extractor = "Youtube",
                            isLive = false,
                            formats = emptyList(),
                        ),
                        choices = listOf(choice),
                    ),
                    onDismiss = {},
                    onRetry = {},
                    onRetryWithSignIn = {},
                    onChooseWithSubtitles = { _, _ -> },
                    quickLanguages = listOf("es", "ja"),
                )
            }
        }

        composeRule.onNodeWithText("Off")
            .performScrollTo()
            .assert(isRadioButton)
            .assert(hasSelectableGroupAncestor)
            .assertIsSelected()

        composeRule.onNodeWithText("Spanish")
            .performScrollTo()
            .assert(isRadioButton)
            .assert(hasSelectableGroupAncestor)
            .assertIsNotSelected()
            .performClick()

        composeRule.onNodeWithText("Spanish").assertIsSelected()
        composeRule.onNodeWithText("Off").assertIsNotSelected()

        composeRule.onNodeWithText("More")
            .performScrollTo()
            .assert(isButton)
            .assert(hasNoSelected)
            .performClick()

        // LanguagePickerSheet opened via "More"
        composeRule.onNodeWithText("Japanese")
            .assert(isRadioButton)
            .assert(hasSelectableGroupAncestor)
            .assertIsNotSelected()
    }

    // ---- TranslateViews ---- //

    @Test
    fun `TranslateSheet exposes radio groups for targets, PlaceChip, and VersionRow with separate Delete button`() {
        var shown by mutableStateOf<Int?>(0)
        var place by mutableStateOf(TranslationPlace.UNDER)
        var deletedIndex = -1
        val version = Translation(
            from = "en",
            to = "es",
            model = "Groq · llama-3.3-70b",
            made = 1L,
            lines = listOf("Hola"),
        )
        composeRule.setContent {
            TranslateSheet(
                from = "en",
                translations = VideoTranslations(versions = listOf(version), shown = shown, place = place),
                state = Translating.Idle,
                onTranslate = {},
                onStop = {},
                onShow = { shown = it },
                onDelete = { deletedIndex = it },
                onPlace = { place = it },
                onSetUp = {},
                onDismiss = {},
            )
        }

        // Target language chips
        composeRule.onNodeWithText("French")
            .performScrollTo()
            .assert(isRadioButton)
            .assert(hasSelectableGroupAncestor)
            .assertIsNotSelected()
            .performClick()
        composeRule.onNodeWithText("French").assertIsSelected()

        // VersionRow radio group
        composeRule.onNodeWithText("Original only")
            .performScrollTo()
            .assert(isRadioButton)
            .assert(hasSelectableGroupAncestor)
            .assertIsNotSelected()

        val spanishRow = composeRule.onNode(hasText("Spanish") and hasText("Groq · llama-3.3-70b"))
            .performScrollTo()
            .assert(isRadioButton)
            .assert(hasSelectableGroupAncestor)
            .assertIsSelected()
            .fetchSemanticsNode()

        // Delete IconButton is a separate sibling, not nested under the radio selectable node
        val deleteNode = composeRule.onNodeWithContentDescription("Delete the Spanish translation")
            .performScrollTo()
            .assert(isButton)
            .assert(hasNoSelected)
            .fetchSemanticsNode()
        assertFalse(
            "Delete button must not be nested inside a selectable radio row",
            hasAncestorMatching(deleteNode) { it.id == spanishRow.id || SemanticsProperties.Selected in it.config },
        )
        composeRule.onNodeWithContentDescription("Delete the Spanish translation").performClick()
        assertEquals(0, deletedIndex)

        // PlaceChip radio group
        composeRule.onNodeWithText("English and Spanish")
            .performScrollTo()
            .assert(isRadioButton)
            .assert(hasSelectableGroupAncestor)
            .assertIsSelected()
        composeRule.onNodeWithText("Spanish only")
            .performScrollTo()
            .assert(isRadioButton)
            .assert(hasSelectableGroupAncestor)
            .assertIsNotSelected()
            .performClick()
        composeRule.onNodeWithText("Spanish only").assertIsSelected()
    }

    // ---- PlayerSettingsViews ---- //

    @Test
    fun `PlayerSettingsSheet exposes radio groups on speed and sleep timer and Button role on Lock screen`() {
        var speed by mutableStateOf(1f)
        var sleep by mutableStateOf<SleepTimer>(SleepTimer.Off)
        composeRule.setContent {
            PlayerSettingsSheet(
                speed = speed,
                onSpeed = { speed = it },
                loop = false,
                onLoop = {},
                sleep = sleep,
                nowMs = 0L,
                onSleep = { sleep = it },
                onLock = {},
                onDismiss = {},
            )
        }

        // Playback speed ChoiceRow
        composeRule.onNode(hasText(speedLabel(1f)) and hasClickAction())
            .assert(isRadioButton)
            .assert(hasSelectableGroupAncestor)
            .assertIsSelected()
        composeRule.onNode(hasText(speedLabel(1.5f)) and hasClickAction())
            .performScrollTo()
            .assert(isRadioButton)
            .assert(hasSelectableGroupAncestor)
            .assertIsNotSelected()
            .performClick()
        composeRule.onNode(hasText(speedLabel(1.5f)) and hasClickAction()).assertIsSelected()

        // Sleep timer ChoiceRow
        composeRule.onNode(hasText("Off") and hasClickAction())
            .assert(isRadioButton)
            .assert(hasSelectableGroupAncestor)
            .assertIsSelected()
        composeRule.onNode(hasText("15 min") and hasClickAction())
            .performScrollTo()
            .assert(isRadioButton)
            .assert(hasSelectableGroupAncestor)
            .assertIsNotSelected()
            .performClick()
        composeRule.onNode(hasText("15 min") and hasClickAction()).assertIsSelected()

        // SettingRow (Lock screen)
        composeRule.onNodeWithText("Lock screen")
            .assert(isButton)
    }

    // ---- HighlightViews ---- //

    @Test
    fun `HighlightsSheet highlight count chips expose radio group and update selected state`() {
        composeRule.setContent {
            HighlightsSheet(
                found = null,
                state = Finding.Idle,
                onPlay = {},
                onFind = {},
                onStop = {},
                onSetUp = {},
                onDismiss = {},
            )
        }

        composeRule.onNodeWithText("5")
            .assert(isRadioButton)
            .assert(hasSelectableGroupAncestor)
            .assertIsSelected()
        composeRule.onNodeWithText("10")
            .assert(isRadioButton)
            .assert(hasSelectableGroupAncestor)
            .assertIsNotSelected()
            .performClick()
        composeRule.onNodeWithText("10").assertIsSelected()
        composeRule.onNodeWithText("5").assertIsNotSelected()
        composeRule.onNodeWithText("20")
            .assert(isRadioButton)
            .assert(hasSelectableGroupAncestor)
            .assertIsNotSelected()
    }

    // ---- SpeechViews ---- //

    @Test
    fun `SpeechViews MakeSubtitlesCard speech engine chips expose radio group`() {
        composeRule.setContent {
            MakeSubtitlesCard(
                state = Making.Idle,
                fetched = { false },
                onMake = {},
                onStop = {},
                models = listOf(SpeechModel.TINY),
                clouds = listOf(CloudSpeech.GROQ),
            )
        }

        composeRule.onNode(hasText(SpeechModel.TINY.label))
            .assert(isRadioButton)
            .assert(hasSelectableGroupAncestor)
            .assertIsSelected()
        composeRule.onNode(hasText(CloudSpeech.GROQ.label))
            .assert(isRadioButton)
            .assert(hasSelectableGroupAncestor)
            .assertIsNotSelected()
            .performClick()
        composeRule.onNode(hasText(CloudSpeech.GROQ.label)).assertIsSelected()
    }

    // ---- ExportViews ---- //

    @Test
    fun `ExportPanel format, style, and size chips expose radio groups`() {
        composeRule.setContent {
            ExportPanel(
                hasSubtitles = true,
                state = Exporting.Idle,
                onExport = { _, _, _ -> },
                onStop = {},
                onShare = { _, _ -> },
                onSave = { _, _ -> },
            )
        }

        // Format chips
        composeRule.onNodeWithText("Video with subtitles")
            .assert(isRadioButton)
            .assert(hasSelectableGroupAncestor)
            .assertIsSelected()
        composeRule.onNodeWithText("Video")
            .assert(isRadioButton)
            .assert(hasSelectableGroupAncestor)
            .assertIsNotSelected()

        // Caption style chips
        composeRule.onNodeWithText("Box")
            .assert(isRadioButton)
            .assert(hasSelectableGroupAncestor)
            .assertIsSelected()
        composeRule.onNodeWithText("Outline")
            .assert(isRadioButton)
            .assert(hasSelectableGroupAncestor)
            .assertIsNotSelected()
            .performClick()
        composeRule.onNodeWithText("Outline").assertIsSelected()

        // Size chips
        composeRule.onNodeWithText("As it is")
            .assert(isRadioButton)
            .assert(hasSelectableGroupAncestor)
            .assertIsSelected()
        composeRule.onNodeWithText("10 MB")
            .performScrollTo()
            .assert(isRadioButton)
            .assert(hasSelectableGroupAncestor)
            .assertIsNotSelected()
            .performClick()
        composeRule.onNodeWithText("10 MB").assertIsSelected()
    }

    // ---- ChayaBar ---- //

    @Test
    fun `ChayaBar PageControls container does not expose Selected`() {
        composeRule.setContent {
            ChayaTheme {
                ChayaBar(
                    place = Place.BROWSE,
                    middle = BarMiddle.Page(canGoBack = true, canGoForward = false, tabCount = 2),
                    action = BarAction.Paste,
                    progress = null,
                    onPlace = {},
                    onBack = {},
                    onForward = {},
                    onTabs = {},
                    onAction = {},
                )
            }
        }

        // Home tab still exposes Role.Tab and Selected = false
        composeRule.onNodeWithContentDescription("Home")
            .assert(isTab)
            .assertIsNotSelected()

        // Back/Forward/Tabs controls must not have any ancestor marked Selected
        val backNode = composeRule.onNodeWithContentDescription("Back").fetchSemanticsNode()
        assertFalse(
            "PageControls container must not expose Selected semantics",
            hasAncestorMatching(backNode) { SemanticsProperties.Selected in it.config },
        )
    }

    // ---- DiagnosticsScreen ---- //

    @Test
    fun `Diagnostics InsightsSection exposes Button role and Collapsed or Expanded stateDescription`() {
        composeRule.setContent {
            ChayaTheme {
                var expanded by remember { mutableStateOf(false) }
                InsightsSection(
                    expanded = expanded,
                    insights = null,
                    onToggle = { expanded = !expanded },
                )
            }
        }

        composeRule.onNodeWithText("Insights (show)")
            .assert(isButton)
            .assert(hasStateDescription("Collapsed"))
            .performClick()

        composeRule.onNodeWithText("Insights (hide)")
            .assert(isButton)
            .assert(hasStateDescription("Expanded"))
    }

    // ---- PlayerScreen ---- //

    @Test
    fun `FullScreenTopBar chapter trigger exposes Button role and Chapters click label`() {
        composeRule.setContent {
            ChayaTheme(darkTheme = true) {
                FullScreenTopBar(
                    title = "Demo",
                    chapterTitle = { "Introduction" },
                    canShare = true,
                    onClose = {},
                    onChapters = {},
                    onShare = {},
                    onSettings = {},
                )
            }
        }

        composeRule.onNodeWithText("Introduction")
            .assert(isButton)
            .assert(hasClickLabel("Chapters"))
    }

    // ---- BrowserChrome ---- //

    @Test
    fun `BrowserChrome UrlPill exposes Edit address Button separate from Bookmark, Shield, and Refresh buttons`() {
        var edited = false
        var bookmarkedToggled = false
        var adBlockClicked = false
        var reloaded = false
        composeRule.setContent {
            ChayaTheme {
                AddressBar(
                    url = "https://example.com/watch",
                    homeVisible = false,
                    input = "",
                    onInputChange = {},
                    onGo = {},
                    onPaste = {},
                    onReload = { reloaded = true },
                    adBlock = AdBlockBadge(active = true, blocked = 3),
                    onAdBlock = { adBlockClicked = true },
                    bookmarked = false,
                    onToggleBookmark = { bookmarkedToggled = true },
                    onEditing = { if (it) edited = true },
                )
            }
        }

        val urlNode = composeRule.onNodeWithText("example.com")
            .assert(isButton)
            .assert(hasClickLabel("Edit address"))
            .fetchSemanticsNode()

        val bookmarkNode = composeRule.onNodeWithContentDescription("Add bookmark")
            .assert(isButton)
            .fetchSemanticsNode()
        val shieldNode = composeRule.onNodeWithContentDescription("Ad blocker: 3 blocked")
            .assert(isButton)
            .fetchSemanticsNode()
        val refreshNode = composeRule.onNodeWithContentDescription("Refresh")
            .assert(isButton)
            .fetchSemanticsNode()

        for (sibling in listOf(bookmarkNode, shieldNode, refreshNode)) {
            assertNotEquals(urlNode.id, sibling.id)
            assertFalse(
                "Trailing UrlPill IconButton must be a sibling, not nested under the clickable address region",
                hasAncestorMatching(sibling) { it.id == urlNode.id || SemanticsActions.OnClick in it.config },
            )
        }

        composeRule.onNodeWithContentDescription("Add bookmark").performClick()
        composeRule.onNodeWithContentDescription("Ad blocker: 3 blocked").performClick()
        composeRule.onNodeWithContentDescription("Refresh").performClick()
        composeRule.onNodeWithText("example.com").performClick()

        assertTrue(bookmarkedToggled)
        assertTrue(adBlockClicked)
        assertTrue(reloaded)
        assertTrue(edited)
    }

    @Test
    fun `BrowserChrome SiteTile exposes Button role and hides decorative monogram from TalkBack`() {
        composeRule.setContent {
            ChayaTheme {
                NewTabPage(
                    visible = true,
                    showOnboardingHint = false,
                    onDismissOnboardingHint = {},
                    onSelectUrl = {},
                )
            }
        }

        val ytNode = composeRule.onNodeWithText("YouTube")
            .assert(isButton)
            .fetchSemanticsNode()
        val ytTexts = ytNode.config[SemanticsProperties.Text].map { it.text }
        assertEquals(listOf("YouTube"), ytTexts)

        composeRule.onNodeWithText("Y").assertDoesNotExist()
        composeRule.onNodeWithText("In").assertDoesNotExist()
        composeRule.onNodeWithText("Tk").assertDoesNotExist()
    }

    // ---- HistoryScreen ---- //

    @Test
    fun `HistoryScreen PageRow exposes Button role, hides decorative monogram, and separates Remove button`() {
        var opened = false
        var removed = false
        composeRule.setContent {
            ChayaTheme {
                PageRow(
                    url = "https://news.example/launch",
                    title = "Launch",
                    detail = "10:00 AM",
                    onOpen = { opened = true },
                    onRemove = { removed = true },
                    removeLabel = "Remove from history",
                )
            }
        }

        val rowNode = composeRule.onNodeWithText("Launch")
            .assert(isButton)
            .fetchSemanticsNode()
        val rowTexts = rowNode.config[SemanticsProperties.Text].map { it.text }
        assertFalse("Decorative monogram 'N' must not be merged into PageRow text: $rowTexts", "N" in rowTexts)
        composeRule.onNodeWithText("N").assertDoesNotExist()

        val removeNode = composeRule.onNodeWithContentDescription("Remove from history")
            .assert(isButton)
            .fetchSemanticsNode()
        assertFalse(
            "Remove button must be a sibling of PageRow's clickable area, not nested inside it",
            hasAncestorMatching(removeNode) { it.id == rowNode.id || SemanticsActions.OnClick in it.config },
        )

        composeRule.onNodeWithContentDescription("Remove from history").performClick()
        composeRule.onNodeWithText("Launch").performClick()
        assertTrue(removed)
        assertTrue(opened)
    }
}
