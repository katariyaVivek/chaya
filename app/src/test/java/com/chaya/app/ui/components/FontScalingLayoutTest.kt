package com.chaya.app.ui.components

import androidx.compose.foundation.layout.Box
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
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.media3.common.util.UnstableApi
import com.chaya.app.browser.NewTabPage
import com.chaya.app.browser.TabSummary
import com.chaya.app.download.DownloadNotification.formatFileSize
import com.chaya.app.download.DownloadState
import com.chaya.app.download.DownloadTask
import com.chaya.app.downloads.DownloadActions
import com.chaya.app.downloads.DownloadsContent
import com.chaya.app.home.HomeContent
import com.chaya.app.home.Welcome
import com.chaya.app.library.ZipLoadState
import com.chaya.app.library.ZipView
import com.chaya.app.platform.LinkState
import com.chaya.app.platform.Platform
import com.chaya.app.platform.PlatformChoice
import com.chaya.app.platform.PlatformException
import com.chaya.app.platform.PlatformFormatFixtures
import com.chaya.app.platform.PlatformMatcher
import com.chaya.app.platform.PlatformMedia
import com.chaya.app.platform.PostItem
import com.chaya.app.platform.ProfileMatch
import com.chaya.app.streaming.StreamTrack
import com.chaya.app.ui.theme.ChayaTheme
import kotlin.math.abs
import org.junit.After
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
 * Verifies that headers, quality tiles, failed-lookup recovery actions, and primary CTA buttons expand vertically
 * and wrap horizontally without clipping or overflow at 2.0x system font scale on a 360dp phone.
 *
 * Uses [RuntimeEnvironment.setFontScale] so both screen content and [androidx.compose.material3.ModalBottomSheet]
 * dialog windows receive the 2.0x system font scale.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h640dp")
class FontScalingLayoutTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val phoneWidth = 360.dp
    private val match = PlatformMatcher.match("https://www.youtube.com/watch?v=dQw4w9WgXcQ")!!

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

    private fun assertTextNotClippedVertically(label: String, node: SemanticsNodeInteraction) {
        val layout = textLayoutOf(node)
        val bounds = node.getUnclippedBoundsInRoot()
        val requiredHeight = with(composeRule.density) { layout.multiParagraph.height.toDp() }
        assertFalse("$label overflowed height: layout=$requiredHeight bounds=${bounds.height}", layout.didOverflowHeight)
        assertTrue(
            "$label clipped vertically: required $requiredHeight in ${bounds.height}",
            requiredHeight <= bounds.height + 0.5.dp,
        )
    }

    private fun assertTextNotClipped(label: String, node: SemanticsNodeInteraction) {
        val layout = textLayoutOf(node)
        val bounds = node.getUnclippedBoundsInRoot()
        val (requiredWidth, requiredHeight) = with(composeRule.density) {
            layout.multiParagraph.maxIntrinsicWidth.toDp() to layout.multiParagraph.height.toDp()
        }
        assertFalse("$label overflowed height: layout=$requiredHeight bounds=${bounds.height}", layout.didOverflowHeight)
        assertTrue(
            "$label clipped horizontally: required $requiredWidth in ${bounds.width}",
            requiredWidth <= bounds.width + 0.5.dp,
        )
        assertTrue(
            "$label clipped vertically: required $requiredHeight in ${bounds.height}",
            requiredHeight <= bounds.height + 0.5.dp,
        )
    }

    private fun assertButtonTextFits(label: String, minHeight: Dp = 48.dp, scrollFirst: Boolean = false) {
        val button = composeRule.onNode(hasClickAction() and hasText(label))
        if (scrollFirst) button.performScrollTo()
        button.assertIsDisplayed().assertHeightIsAtLeast(minHeight)
        val buttonBounds = button.getUnclippedBoundsInRoot()

        val textNode = composeRule.onNodeWithText(label, useUnmergedTree = true)
        assertTextNotClippedVertically(label, textNode)
        val textBounds = textNode.getUnclippedBoundsInRoot()
        assertTrue(
            "$label text extends above button: text=$textBounds button=$buttonBounds",
            textBounds.top >= buttonBounds.top - 0.5.dp,
        )
        assertTrue(
            "$label text extends below button: text=$textBounds button=$buttonBounds",
            textBounds.bottom <= buttonBounds.bottom + 0.5.dp,
        )
    }

    private fun overlaps(a: DpRect, b: DpRect): Boolean {
        val horizontalOverlap = a.left < b.right - 0.5.dp && b.left < a.right - 0.5.dp
        val verticalOverlap = a.top < b.bottom - 0.5.dp && b.top < a.bottom - 0.5.dp
        return horizontalOverlap && verticalOverlap
    }

    private fun choice(label: String, quality: Int?, sizeBytes: Long?, audioOnly: Boolean = false) = PlatformChoice(
        label = label,
        detail = if (audioOnly) "M4A" else "MP4",
        quality = quality,
        file = PlatformFormatFixtures.format(
            id = label,
            ext = if (audioOnly) "m4a" else "mp4",
            width = quality,
            height = quality,
            size = sizeBytes,
        ),
        audioToMerge = null,
        isAudioOnly = audioOnly,
    )

    private fun foundState(vararg choices: PlatformChoice) = LinkState.Found(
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
        choices = choices.toList(),
    )

    @Test
    fun `ScreenHeader headlineMedium title fits vertically without clipping at 2x font scale`() {
        setScaledContent {
            ScreenHeader(title = "Library", onBack = {})
        }
        val titleNode = composeRule.onNodeWithText("Library").assertIsDisplayed()
        assertTextNotClippedVertically("ScreenHeader title", titleNode)
    }

    @Test
    fun `TabGrid header headlineMedium title fits vertically without clipping at 2x font scale`() {
        val tabs = listOf(
            TabSummary(1, "Alpha", "https://alpha.example"),
            TabSummary(2, "Beta", "https://beta.example"),
            TabSummary(3, "Gamma", "https://gamma.example"),
        )
        setScaledContent {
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
        val titleNode = composeRule.onNodeWithText("3 tabs").assertIsDisplayed()
        assertTextNotClippedVertically("TabGrid header title", titleNode)
    }

    @Test
    fun `PlatformSheet QualityTile labels and sizes fit without clipping and match row height at 2x font scale`() {
        val c1080 = choice("1080p", 1080, 48_000_000L)
        val c720 = choice("720p", 720, 22_000_000L)
        val c480 = choice("480p", 480, 11_000_000L)
        val cAudio = choice("Audio only", null, null, audioOnly = true)

        setScaledContent {
            PlatformSheet(
                state = foundState(c1080, c720, c480, cAudio),
                onDismiss = {},
                onRetry = {},
                onRetryWithSignIn = {},
            )
        }

        val labels = listOf("1080p", "720p", "480p", "Audio")
        val tileBounds = labels.associateWith { label ->
            val tile = composeRule.onNode(hasClickAction() and hasText(label)).assertIsDisplayed()
            val text = composeRule.onNodeWithText(label, useUnmergedTree = true)
            assertTextNotClipped("QualityTile $label", text)
            val bounds = tile.getUnclippedBoundsInRoot()
            assertTrue("QualityTile $label overflows 360dp: $bounds", bounds.right <= phoneWidth + 0.5.dp)
            bounds
        }

        listOf(48_000_000L, 22_000_000L, 11_000_000L).forEach { bytes ->
            val sizeText = formatFileSize(bytes)
            val sizeNode = composeRule.onNodeWithText(sizeText, useUnmergedTree = true).assertIsDisplayed()
            assertTextNotClipped("QualityTile size $sizeText", sizeNode)
        }

        // At 2.0x font scale, 4 tiles wrap into 2 rows of 2 and sibling tiles in each row match height.
        val tile1080 = tileBounds.getValue("1080p")
        val tile720 = tileBounds.getValue("720p")
        val tile480 = tileBounds.getValue("480p")
        val tileAudio = tileBounds.getValue("Audio")
        assertTrue("480p should wrap to a second row below 1080p: $tile480 vs $tile1080", tile480.top >= tile1080.bottom - 0.5.dp)
        assertTrue(
            "Row 1 sibling heights should match: 1080p=${tile1080.height} vs 720p=${tile720.height}",
            abs((tile1080.height - tile720.height).value) <= 0.5f,
        )
        assertTrue(
            "Row 2 sibling heights should match (480p with size vs Audio without size): 480p=${tile480.height} vs Audio=${tileAudio.height}",
            abs((tile480.height - tileAudio.height).value) <= 0.5f,
        )
    }

    @Test
    fun `PlatformSheet Failed recovery buttons wrap within 360dp without overflow or clipping at 2x font scale`() {
        val state = LinkState.Failed(
            match = match,
            problem = PlatformException(PlatformException.Kind.BOT_CHECK),
            signInMayHelp = true,
        )
        setScaledContent {
            PlatformSheet(
                state = state,
                onDismiss = {},
                onRetry = {},
                onRetryWithSignIn = {},
            )
        }

        val labels = listOf("Try again", "Use my sign-in", "Open webpage")
        val bounds = labels.map { label ->
            assertButtonTextFits(label, minHeight = 48.dp)
            val rect = composeRule.onNode(hasClickAction() and hasText(label)).getUnclippedBoundsInRoot()
            assertTrue("$label clips past left edge: $rect", rect.left >= -0.5.dp)
            assertTrue("$label overflows 360dp width: $rect", rect.right <= phoneWidth + 0.5.dp)
            label to rect
        }

        for (i in bounds.indices) {
            for (j in i + 1 until bounds.size) {
                val (nameA, rectA) = bounds[i]
                val (nameB, rectB) = bounds[j]
                assertFalse("$nameA overlaps $nameB: $rectA vs $rectB", overlaps(rectA, rectB))
            }
        }
    }

    @Test
    fun `Home's deck Start over button expands vertically without clipping at 2x font scale`() {
        val saved = (1L..2L).map {
            DownloadTask(
                id = it, url = "https://cdn.example/$it", pageUrl = "https://example.com/$it", fileName = "$it.mp4", title = "Video $it",
                mimeType = "video/mp4", state = DownloadState.COMPLETED, updatedAt = it,
            )
        }
        setScaledContent {
            HomeContent(tasks = saved, files = null, onPlace = {}, actions = DownloadActions())
        }
        repeat(saved.size) {
            composeRule.onNode(hasContentDescription(" of ", substring = true)).performTouchInput { swipeLeft() }
            composeRule.waitForIdle()
        }
        assertButtonTextFits("Start over", minHeight = 50.dp)
    }

    @Test
    fun `HomeScreen Welcome Paste a link button expands vertically without clipping at 2x font scale`() {
        setScaledContent {
            Welcome(onPaste = {})
        }
        assertButtonTextFits("Paste a link", minHeight = 50.dp)
    }

    @Test
    fun `PlatformSheet Found Save button expands vertically without clipping at 2x font scale`() {
        setScaledContent {
            PlatformSheet(
                state = foundState(choice("1080p", 1080, 48_000_000L)),
                onDismiss = {},
                onRetry = {},
                onRetryWithSignIn = {},
            )
        }
        assertButtonTextFits("Save 1080p", minHeight = 52.dp)
    }

    @Test
    fun `PlatformSheet Post Save all button expands vertically without clipping at 2x font scale`() {
        val postState = LinkState.FoundPost(
            match = match,
            media = PlatformMedia(
                id = "post1",
                title = "Holiday Photos",
                author = "Traveler",
                durationSeconds = null,
                thumbnailUrl = null,
                pageUrl = match.url,
                extractor = "Instagram",
                isLive = false,
                formats = emptyList(),
                items = listOf(
                    PostItem(url = "https://cdn.example/1.jpg", ext = "jpg", width = 1080, height = 1080, isVideo = false),
                    PostItem(url = "https://cdn.example/2.jpg", ext = "jpg", width = 1080, height = 1080, isVideo = false),
                    PostItem(url = "https://cdn.example/3.jpg", ext = "jpg", width = 1080, height = 1080, isVideo = false),
                ),
            ),
        )
        setScaledContent {
            PlatformSheet(
                state = postState,
                onDismiss = {},
                onRetry = {},
                onRetryWithSignIn = {},
            )
        }
        assertButtonTextFits("Save all 3", minHeight = 48.dp)
    }

    @Test
    fun `ProfileSheet primary and secondary buttons expand vertically without clipping at 2x font scale`() {
        val profile = ProfileMatch(Platform.INSTAGRAM, "chaya", "https://www.instagram.com/chaya/")
        setScaledContent {
            ProfileSheet(
                profile = profile,
                signedIn = true,
                onSave = {},
                onSignIn = {},
                onDismiss = {},
            )
        }
        assertButtonTextFits("Save all posts with my sign-in", minHeight = 48.dp, scrollFirst = true)
        assertButtonTextFits("Try without signing in", minHeight = 48.dp, scrollFirst = true)
    }

    @Test
    fun `NotificationRationaleSheet Allow button expands vertically without clipping at 2x font scale`() {
        setScaledContent {
            NotificationRationaleSheet(
                fileName = "Sample.mp4",
                onAllow = {},
                onNotNow = {},
            )
        }
        assertButtonTextFits("Allow", minHeight = 48.dp, scrollFirst = true)
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    @Test
    fun `QualitySelectorSheet Save button expands vertically without clipping at 2x font scale`() {
        val state = QualityPickerState.Ready(
            tracks = listOf(
                StreamTrack(rendererType = 2, label = "1080p", streamKeys = emptyList(), detail = "H.264"),
            ),
            url = "https://example.com/master.m3u8",
            mimeType = "application/x-mpegURL",
            durationSeconds = 120.0,
        )
        setScaledContent {
            QualitySelectorSheet(state = state, onDismiss = {}, onDownload = {})
        }
        assertButtonTextFits("Save 1080p", minHeight = 48.dp)
    }

    @Test
    fun `ZipView Try again button expands vertically without clipping at 2x font scale`() {
        setScaledContent {
            ZipView(
                title = "@chaya",
                state = ZipLoadState.Failed("Couldn't read this ZIP."),
                fileFor = { null },
                onClose = {},
                onRetry = {},
                onView = {},
                onShare = {},
                onSave = {},
            )
        }
        assertButtonTextFits("Try again", minHeight = 48.dp)
    }

    /** Every word shown: neither cut at the end of its last line nor taller than its place. */
    private fun assertWhole(label: String, node: SemanticsNodeInteraction) {
        val layout = textLayoutOf(node)
        assertFalse("$label is cut off", (0 until layout.lineCount).any { layout.isLineEllipsized(it) } || layout.didOverflowHeight)
    }

    private fun saved(id: Long, title: String, state: DownloadState) = DownloadTask(
        id = id,
        url = "https://cdn.example/$id.mp4",
        pageUrl = "https://www.youtube.com/watch?v=$id",
        fileName = "$title.mp4",
        title = title,
        mimeType = "video/mp4",
        filePath = "/tmp/$id.mp4",
        state = state,
        downloadedBytes = 96_000_000,
        totalBytes = 240_000_000,
    )

    @Test
    fun `a download's name and how far it is are whole at 2x font scale`() {
        setScaledContent {
            DownloadsContent(
                tasks = listOf(
                    saved(1, "How the lighthouse keeper lives", DownloadState.DOWNLOADING),
                    saved(2, "Walking the ridge at dusk", DownloadState.COMPLETED),
                ),
                grid = false,
                onGridChange = {},
                files = null,
                actions = DownloadActions(),
            )
        }
        listOf("How the lighthouse keeper lives", "Walking the ridge at dusk", "40%").forEach { words ->
            assertWhole(words, composeRule.onNodeWithText(words, useUnmergedTree = true))
        }
        assertWhole("the saved line", composeRule.onNodeWithText("YouTube", substring = true, useUnmergedTree = true))
        // How far it is has the width under the picture too, not only what is left beside it
        val name = composeRule.onNodeWithText("How the lighthouse keeper lives", useUnmergedTree = true).getUnclippedBoundsInRoot()
        val far = composeRule.onNodeWithText("40%", useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertTrue("progress starts at ${far.left}, the name at ${name.left}", far.left < name.left)
    }

    @Test
    fun `the quick sites' names are whole at 2x font scale`() {
        setScaledContent {
            NewTabPage(visible = true, showOnboardingHint = false, onDismissOnboardingHint = {}, onSelectUrl = {})
        }
        listOf("YouTube", "Instagram", "TikTok").forEach { name ->
            assertWhole(name, composeRule.onNodeWithText(name, useUnmergedTree = true))
        }
        // One under the other at this size, and not touching
        val (bookmarks, history) = listOf("Bookmarks", "History").map {
            composeRule.onNode(hasClickAction() and hasText(it)).getUnclippedBoundsInRoot()
        }
        assertTrue("History at $history touches Bookmarks at $bookmarks", history.top >= bookmarks.bottom + 7.5.dp)
    }
}
