package com.chaya.app.ui.components

import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.dp
import com.chaya.app.platform.ItemKind
import com.chaya.app.platform.LinkState
import com.chaya.app.platform.PlatformChoice
import com.chaya.app.platform.PlatformException
import com.chaya.app.platform.PlatformFormatFixtures
import com.chaya.app.platform.PlatformMatcher
import com.chaya.app.platform.PlatformMedia
import com.chaya.app.platform.PostItem
import com.chaya.app.subtitles.SubtitlePipeline
import com.chaya.app.ui.theme.ChayaTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

/**
 * The sheet for a link on a supported site, with real Compose semantics: a note while the video is found,
 * the title with the qualities as tiles and one Save for the one picked, and a failure with the
 * actions that could help. Robolectric hosts the composition, so no emulator is needed.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlatformSheetTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val match = PlatformMatcher.match("https://www.youtube.com/watch?v=dQw4w9WgXcQ")!!

    private fun choice(label: String, detail: String, quality: Int?, audioOnly: Boolean = false) = PlatformChoice(
        label = label,
        detail = detail,
        quality = quality,
        file = PlatformFormatFixtures.format(id = label, ext = "mp4", width = 1, height = quality),
        audioToMerge = null,
        isAudioOnly = audioOnly,
    )

    private val best = choice("1080p", "MP4 · ≈ 48.0 MB", 1080)
    private val medium = choice("720p", "MP4 · ≈ 22.0 MB", 720)
    private val sound = choice("Audio only", "M4A · ≈ 3.0 MB", null, audioOnly = true)

    private fun found(vararg choices: PlatformChoice, author: String? = "Rick Astley") = LinkState.Found(
        match = match,
        media = PlatformMedia(
            id = "dQw4w9WgXcQ",
            title = "Never Gonna Give You Up",
            author = author,
            durationSeconds = 213.0,
            thumbnailUrl = null,
            pageUrl = match.url,
            extractor = "Youtube",
            isLive = false,
            formats = emptyList(),
        ),
        choices = choices.toList(),
    )

    private fun show(
        state: LinkState,
        onChoose: (PlatformChoice) -> Unit = {},
        onRetry: () -> Unit = {},
        onRetryWithSignIn: () -> Unit = {},
        onSavePost: (List<Int>) -> Unit = {},
        onChooseWithSubtitles: ((PlatformChoice, SubtitlePipeline?) -> Unit)? = null,
    ) {
        composeRule.setContent {
            PlatformSheet(
                state = state,
                onDismiss = {},
                onChoose = onChoose,
                onRetry = onRetry,
                onRetryWithSignIn = onRetryWithSignIn,
                onSavePost = onSavePost,
                onChooseWithSubtitles = onChooseWithSubtitles,
            )
        }
    }

    private fun scrollTo(text: String) {
        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(text))
    }

    // ---- looking ---- //

    @Test
    fun `while the video is found the sheet says so and names the site`() {
        show(LinkState.Looking(match))

        composeRule.onNodeWithText("Finding the video…").assertIsDisplayed()
        composeRule.onNodeWithText("From YouTube. This takes a few seconds.").assertIsDisplayed()
    }

    @Test
    fun `while an Instagram post is found the sheet says post, since it may hold only pictures`() {
        show(LinkState.Looking(PlatformMatcher.match("https://www.instagram.com/p/DAbc123/")!!))

        composeRule.onNodeWithText("Finding the post…").assertIsDisplayed()
    }

    @Test
    fun `with no link there is nothing to show`() {
        show(LinkState.Idle)

        composeRule.onNodeWithText("Finding the video…").assertDoesNotExist()
    }

    // ---- found ---- //

    @Test
    fun `a found video shows its title, its facts, and Save for the best at most 1080p`() {
        show(found(best, medium, sound))

        composeRule.onNodeWithText("Found on YouTube").assertIsDisplayed()
        composeRule.onNodeWithText("Never Gonna Give You Up").assertIsDisplayed()
        composeRule.onNodeWithText("Rick Astley · 3:33").assertIsDisplayed()
        composeRule.onNodeWithText("Save 1080p").assertIsDisplayed()
        composeRule.onNodeWithText("MP4 · ≈ 48.0 MB").assertIsDisplayed()
    }

    @Test
    fun `every quality is a tile, and picking one changes what Save saves`() {
        val chosen = mutableListOf<PlatformChoice>()
        show(found(best, medium, sound), onChoose = { chosen += it })

        composeRule.onNodeWithText("Save 1080p").performClick()
        composeRule.onNodeWithText("720p").performScrollTo().performClick()
        composeRule.onNodeWithText("MP4 · ≈ 22.0 MB").assertIsDisplayed()
        composeRule.onNodeWithText("Save 720p").performClick()
        composeRule.onNodeWithText("Audio").performScrollTo().performClick()
        composeRule.onNodeWithText("Save audio").performClick()

        assertEquals(listOf(best, medium, sound), chosen)
    }

    @Test
    fun `4K is offered but not picked first`() {
        show(found(choice("2160p", "MP4 · ≈ 310 MB", 2160), best))

        composeRule.onNodeWithText("2160p").assertIsDisplayed()
        composeRule.onNodeWithText("Save 1080p").assertIsDisplayed()
    }

    @Test
    fun `sound alone offers Save audio`() {
        show(found(sound))

        composeRule.onNodeWithText("Save audio").assertIsDisplayed()
    }

    @Test
    fun `a bare file with no quality to name just says Save`() {
        show(found(choice("Video", "MP4", quality = null)))

        composeRule.onNodeWithText("Save").assertIsDisplayed()
    }

    @Test
    fun `a video with no author or length shows only what is known`() {
        val state = found(best, author = null).let { it.copy(media = it.media.copy(durationSeconds = null)) }
        show(state)

        composeRule.onNodeWithText("Found on YouTube").assertIsDisplayed()
        composeRule.onNodeWithText("Never Gonna Give You Up").assertIsDisplayed()
        // No empty line under the name, which would stand it off centre beside the picture
        composeRule.onAllNodesWithText("").assertCountEquals(0)
    }

    @Test
    fun `make subtitles row is a single merged switch that toggles on and off`() {
        val saved = mutableListOf<Pair<PlatformChoice, SubtitlePipeline?>>()
        show(found(best, medium), onChooseWithSubtitles = { choice, pipeline -> saved += choice to pipeline })

        composeRule.onAllNodes(isToggleable()).assertCountEquals(1)
        val switchRow = composeRule.onNode(
            hasText("Make subtitles") and hasText("Runs automatically after download"),
        )
        switchRow
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch))
            .assertIsOff()

        switchRow.performScrollTo().performClick()
        switchRow.assertIsOn()

        composeRule.onNodeWithText("Save 1080p").performClick()
        assertEquals(1, saved.size)
        assertNotNull(saved.single().second)

        switchRow.performClick()
        switchRow.assertIsOff()
    }

    // ---- failed ---- //

    @Test
    fun `a failure says why and offers to try again`() {
        var retried = 0
        show(
            LinkState.Failed(match, PlatformException(PlatformException.Kind.PRIVATE), signInMayHelp = false),
            onRetry = { retried++ },
        )

        composeRule.onNodeWithText("Couldn't get this video").assertIsDisplayed()
        composeRule.onNodeWithText("This video is private.").assertIsDisplayed()
        composeRule.onNodeWithText("Try again").performClick()
        assertEquals(1, retried)
        composeRule.onNodeWithText("Use my sign-in").assertDoesNotExist()
    }

    @Test
    fun `a sign-in wall offers the account, with a word about the risk, and only on request`() {
        var withAccount = 0
        show(
            LinkState.Failed(match, PlatformException(PlatformException.Kind.BOT_CHECK), signInMayHelp = true),
            onRetryWithSignIn = { withAccount++ },
        )

        composeRule.onNodeWithText("Use my sign-in").assertIsDisplayed()
        composeRule.onNodeWithText("This uses the account you're signed in to here", substring = true).assertIsDisplayed()
        assertEquals("nothing happens until it is tapped", 0, withAccount)
        composeRule.onNodeWithText("Use my sign-in").performClick()
        assertEquals(1, withAccount)
    }

    @Test
    fun `every failure kind has a message that fits on the sheet`() {
        PlatformException.Kind.entries.forEach { kind ->
            assertTrue("$kind", PlatformException(kind).message.orEmpty().isNotBlank())
        }
    }

    // ---- a post with pictures ---- //

    private val postMatch = PlatformMatcher.match("https://www.instagram.com/p/Cabc123/")!!

    private fun post(vararg items: PostItem) = LinkState.FoundPost(
        match = postMatch,
        media = PlatformMedia(
            id = "Cabc123", title = "Sunset at the lake", author = "someone", durationSeconds = null,
            thumbnailUrl = null, pageUrl = postMatch.url, extractor = "Instagram", isLive = false,
            formats = emptyList(), items = items.toList(),
        ),
    )

    private fun picture(n: Int) = PostItem("https://cdn.example/$n.jpg", kind = ItemKind.PICTURE, ext = "jpg", width = 1, height = 1)

    @Test
    fun `a post shows its caption, what it holds, and saves everything from the main button`() {
        val saved = mutableListOf<List<Int>>()
        show(post(picture(1), picture(2), picture(3)), onSavePost = { saved += it })

        composeRule.onNodeWithText("Sunset at the lake").assertIsDisplayed()
        composeRule.onNodeWithText("someone · 3 pictures · Instagram").assertIsDisplayed()
        composeRule.onNodeWithText("Save all 3").performClick()

        assertEquals(listOf(listOf(0, 1, 2)), saved)
    }

    @Test
    fun `an album's songs are counted and saved as sounds`() {
        val songs = (1..2).map { PostItem("https://cdn.example/$it.flac", kind = ItemKind.SOUND, ext = "flac", width = null, height = null) }
        val saved = mutableListOf<List<Int>>()
        show(post(*songs.toTypedArray()), onSavePost = { saved += it })

        composeRule.onNodeWithText("someone · 2 sounds · Instagram").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Save sound 1 of 2")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .performClick()
        assertEquals(listOf(listOf(0)), saved)
        assertEquals("audio/flac", songs[0].mimeType)
    }

    @Test
    fun `tapping one item saves just that one`() {
        val saved = mutableListOf<List<Int>>()
        val clip = PostItem("https://cdn.example/clip.mp4", kind = ItemKind.VIDEO, ext = "mp4", width = 1, height = 1)
        show(post(picture(1), clip), onSavePost = { saved += it })

        composeRule.onNodeWithText("someone · 2 items · Instagram").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Save picture 1 of 2")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        composeRule.onNodeWithContentDescription("Save video 2 of 2")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .performClick()

        assertEquals(listOf(listOf(1)), saved)
    }

    @Test
    fun `a post of one picture has one button and no grid`() {
        show(post(picture(1)))

        composeRule.onNodeWithText("Save picture").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Save picture 1 of 1").assertDoesNotExist()
    }

    // ---- language picker sheet ---- //

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `tapping More opens a language picker bottom sheet with 48dp rows and selecting updates target`() {
        val saved = mutableListOf<Pair<PlatformChoice, SubtitlePipeline?>>()
        var sheetDismissed = 0
        composeRule.setContent {
            ChayaTheme {
                PlatformSheet(
                    state = found(best, medium),
                    onDismiss = { sheetDismissed++ },
                    onRetry = {},
                    onRetryWithSignIn = {},
                    onChooseWithSubtitles = { choice, pipeline -> saved += choice to pipeline },
                )
            }
        }

        composeRule.onNodeWithText("More").performScrollTo().performClick()
        composeRule.waitForIdle()

        composeRule.onNode(hasText("Translate into") and isHeading()).assertIsDisplayed()
        composeRule.onNodeWithText("Close").assertDoesNotExist()

        composeRule.onAllNodesWithText("Off")[1]
            .assertIsDisplayed()
            .assertHeightIsAtLeast(48.dp)
        composeRule.onNodeWithText("French")
            .assertIsDisplayed()
            .assertHeightIsAtLeast(48.dp)
            .performClick()
        composeRule.waitForIdle()

        composeRule.onNode(hasText("Translate into") and isHeading()).assertDoesNotExist()
        composeRule.onNodeWithText("French").assertIsSelected()
        assertEquals(0, sheetDismissed)

        composeRule.onNodeWithText("Save 1080p").performClick()
        assertEquals(1, saved.size)
        assertEquals("fr", saved.single().second?.targetLanguage)
    }

    @Test
    fun `back dismisses only the language picker sheet while PlatformSheet stays open`() {
        var sheetDismissed = 0
        composeRule.setContent {
            ChayaTheme {
                PlatformSheet(
                    state = found(best, medium),
                    onDismiss = { sheetDismissed++ },
                    onRetry = {},
                    onRetryWithSignIn = {},
                )
            }
        }

        composeRule.onNodeWithText("More").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNode(hasText("Translate into") and isHeading()).assertIsDisplayed()

        val pickerDialog = ShadowDialog.getLatestDialog()
        assertNotNull("Expected active language picker sheet dialog", pickerDialog)
        @Suppress("DEPRECATION")
        pickerDialog.onBackPressed()
        composeRule.waitForIdle()

        composeRule.onNode(hasText("Translate into") and isHeading()).assertDoesNotExist()
        composeRule.onNodeWithText("Save 1080p").assertIsDisplayed()
        composeRule.onNodeWithText("Never Gonna Give You Up").performScrollTo().assertIsDisplayed()
        assertEquals(0, sheetDismissed)
    }
}
