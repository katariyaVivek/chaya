package com.chaya.app.home

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import android.graphics.Bitmap
import com.chaya.app.download.DownloadState
import com.chaya.app.download.DownloadTask
import com.chaya.app.downloads.DownloadActions
import com.chaya.app.ui.player.Watched
import com.chaya.app.ui.theme.ChayaTheme
import com.chaya.app.update.AppUpdateState
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Home in the hand: the deck swiped, opened and added to, and the two suns over it opened. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h740dp")
class HomeDeckTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val now = System.currentTimeMillis()
    private val events = mutableListOf<String>()
    private var tasks by mutableStateOf(listOf(task(3), task(2), task(1)))
    private var watched by mutableStateOf<Map<Long, Watched>>(emptyMap())
    private var seenAt by mutableStateOf(0L)
    private var fontScale by mutableStateOf(1f)
    private var updateState by mutableStateOf<AppUpdateState>(AppUpdateState.Unknown)

    private fun task(id: Long, state: DownloadState = DownloadState.COMPLETED, title: String = "Video $id") = DownloadTask(
        id = id, url = "https://cdn.example/$id", pageUrl = "https://www.youtube.com/watch?v=$id", fileName = "$title.mp4",
        title = title, mimeType = "video/mp4", state = state, createdAt = now - 100_000 + id * 1000, updatedAt = now - 100_000 + id * 1000,
    )

    private val home = @androidx.compose.runtime.Composable {
        val base = LocalDensity.current
        CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale)) {
            ChayaTheme {
                Box(Modifier.fillMaxSize()) {
                    HomeContent(
                        tasks = tasks,
                        files = null,
                        onPlace = { events += "place $it" },
                        actions = DownloadActions(play = { events += "play $it" }, resume = { events += "again $it" }, pause = { events += "pause $it" }),
                        watched = watched,
                        onOpenSettings = { events += "settings" },
                        failuresSeenAt = seenAt,
                        onFailuresSeen = { seenAt = now },
                        updateState = updateState,
                    )
                }
            }
        }
    }

    private val inHand: SemanticsNode
        get() = composeRule.onNode(hasContentDescription(" of ", substring = true)).fetchSemanticsNode()

    private fun card(title: String) = composeRule.onNode(hasContentDescription("$title.", substring = true))

    @Test
    fun `swiped left the next card is in hand, swiped right the last one is back, and a tap opens it`() {
        composeRule.setContent(home)
        card("Video 3").assertIsDisplayed()

        card("Video 3").performTouchInput { swipeLeft() }
        composeRule.waitForIdle()
        card("Video 2").performClick()

        card("Video 2").performTouchInput { swipeRight() }
        composeRule.waitForIdle()
        card("Video 3").performClick()
        assertEquals(listOf("play 2", "play 3"), events)
    }

    @Test
    fun `a small push does not turn the card, and before the first there is nothing`() {
        composeRule.setContent(home)
        card("Video 3").performTouchInput { swipeLeft(startX = centerX, endX = centerX - 40.dp.toPx(), durationMillis = 800) }
        composeRule.waitForIdle()
        card("Video 3").assertExists()
        card("Video 3").performTouchInput { swipeRight() }
        composeRule.waitForIdle()
        card("Video 3").assertExists()
    }

    @Test
    fun `without a swipe, a screen reader goes to the next card and the one before, and only the card in hand is read`() {
        composeRule.setContent(home)
        fun act(label: String) {
            val action = inHand.config.getOrNull(SemanticsActions.CustomActions).orEmpty().first { it.label == label }
            composeRule.runOnIdle { action.action() }
            composeRule.waitForIdle()
        }
        fun labels() = inHand.config.getOrNull(SemanticsActions.CustomActions).orEmpty().map { it.label }

        assertEquals(listOf("Next card"), labels())
        composeRule.onAllNodes(SemanticsMatcher("a card") { node -> "Video" in node.config.toString() }).assertCountEquals(1)
        act("Next card")
        card("Video 2").assertExists()
        assertEquals(listOf("Next card", "Card before"), labels())
        act("Card before")
        card("Video 3").assertExists()
    }

    @Test
    fun `the deck ends, and starts over`() {
        composeRule.setContent(home)
        listOf(3, 2, 1).forEach {
            card("Video $it").performTouchInput { swipeLeft() }
            composeRule.waitForIdle()
        }
        composeRule.onNodeWithText("That's everything").assertIsDisplayed()
        composeRule.onNodeWithText("Open the Library").performClick()
        assertEquals(listOf("place LIBRARY"), events)

        composeRule.onNodeWithText("Start over").performClick()
        composeRule.waitForIdle()
        card("Video 3").assertIsDisplayed()
    }

    @Test
    fun `one saved video is one card, with nothing to swipe to`() {
        tasks = listOf(task(1))
        composeRule.setContent(home)
        card("Video 1").performTouchInput { swipeLeft() }
        composeRule.waitForIdle()
        card("Video 1").assertExists()
        composeRule.onNodeWithText("That's everything").assertDoesNotExist()
    }

    @Test
    fun `what is saved meanwhile lands on top, also as the very first`() {
        tasks = emptyList()
        composeRule.setContent(home)
        composeRule.onNodeWithText("Save what you watch").assertExists()
        composeRule.onAllNodesWithText("Nothing is saving").assertCountEquals(0)

        tasks = listOf(task(1))
        composeRule.waitForIdle()
        card("Video 1").assertIsDisplayed()

        tasks = listOf(task(2), task(1))
        composeRule.waitForIdle()
        card("Video 2").assertIsDisplayed()
        card("Video 2").performTouchInput { swipeLeft() }
        composeRule.waitForIdle()
        card("Video 1").assertExists()
    }

    @Test
    fun `the card in hand is still in hand after the app was put away`() {
        val restoration = StateRestorationTester(composeRule)
        restoration.setContent(home)
        card("Video 3").performTouchInput { swipeLeft() }
        composeRule.waitForIdle()

        restoration.emulateSavedInstanceStateRestore()
        card("Video 2").assertIsDisplayed()
    }

    @Test
    fun `the suns say what is saving and did not save, and open it, where it can be paused or tried again`() {
        tasks = listOf(task(9, DownloadState.DOWNLOADING), task(8, DownloadState.FAILED), task(1))
        composeRule.setContent(home)

        composeRule.onNodeWithContentDescription("1 saving, 1 didn't save").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Saving now").assertExists()
        composeRule.onNodeWithText("Didn't save").assertExists()
        composeRule.onNodeWithContentDescription("Pause", substring = true).performClick()
        composeRule.onNodeWithContentDescription("Try again", substring = true).performClick()
        assertEquals(listOf("pause 9", "again 8"), events)
        // Looked at: the dot is gone
        composeRule.onNodeWithContentDescription("1 saving").assertExists()
    }

    @Test
    fun `with nothing saving the suns still open, and say so`() {
        tasks = listOf(task(1).copy(updatedAt = now - 3 * 86_400_000L))
        composeRule.setContent(home)
        composeRule.onNodeWithContentDescription("Nothing is saving").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Nothing is saving").assertExists()
        composeRule.onNodeWithText("Paste a link, or save", substring = true).assertExists()
        composeRule.onNodeWithText("Open the Library").performClick()
        assertEquals(listOf("place LIBRARY"), events)
    }

    @Test
    fun `nothing is said to be saved before the stored downloads are read`() {
        composeRule.setContent { ChayaTheme { HomeContent(tasks = emptyList(), files = null, onPlace = {}, actions = DownloadActions(), restored = false) } }
        composeRule.onNodeWithText("Save what you watch").assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "w740dp-h360dp-land")
    fun `on its side the page is too short for a card, and scrolls`() {
        composeRule.setContent(home)
        val card = card("Video 3").getUnclippedBoundsInRoot()
        assertTrue("The card keeps its height", card.bottom - card.top >= 299.dp)
        assertFalse("It starts under the suns", card.top < 56.dp)
    }

    private fun assertInsideEndCard(text: String) {
        val interaction = composeRule.onNodeWithText(text)
        interaction.performScrollTo().assertIsDisplayed()
        val node = interaction.fetchSemanticsNode()
        val cardBounds = checkNotNull(node.parent) { "$text has no parent EndCard" }.boundsInRoot
        val childBounds = node.boundsInRoot
        assertTrue(
            "$text extends outside EndCard bounds: child=$childBounds card=$cardBounds",
            childBounds.top >= cardBounds.top - 1f && childBounds.bottom <= cardBounds.bottom + 1f,
        )
        val layouts = mutableListOf<TextLayoutResult>()
        interaction.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val layout = layouts.single()
        assertFalse("$text overflowed height: ${layout.multiParagraph.height}px in ${childBounds.height}px", layout.didOverflowHeight)
        assertTrue(
            "$text was squeezed vertically: textHeight=${layout.multiParagraph.height}px child=${childBounds.height}px",
            childBounds.height >= layout.multiParagraph.height - 1f,
        )
    }

    @Test
    @Config(qualifiers = "w360dp-h624dp")
    fun `at 2x text on a 360dp phone EndCard scrolls to every control when all cards are shown and still swipes right`() {
        fontScale = 2f
        composeRule.setContent(home)
        listOf(3, 2, 1).forEach {
            card("Video $it").performTouchInput { swipeLeft() }
            composeRule.waitForIdle()
        }

        // Heading and body are reachable unclipped inside EndCard
        assertInsideEndCard("That's everything")
        assertTrue(
            "Heading should be marked as heading",
            composeRule.onNodeWithText("That's everything").fetchSemanticsNode().config.getOrNull(SemanticsProperties.Heading) != null,
        )
        assertInsideEndCard("What you save next is laid on top.")

        // EndCard scrolls vertically to reach Open the Library unclipped and clickable
        assertInsideEndCard("Open the Library")
        val openLibrary = composeRule.onNodeWithText("Open the Library")
        openLibrary.performClick()
        assertEquals(listOf("place LIBRARY"), events)

        // Vertical scrolling inside EndCard must not block the horizontal swipe back to the previous card
        openLibrary.performTouchInput { swipeRight() }
        composeRule.waitForIdle()
        card("Video 1").assertExists()

        // Swipe back to EndCard and verify Start over is reachable unclipped and works
        card("Video 1").performTouchInput { swipeLeft() }
        composeRule.waitForIdle()
        assertInsideEndCard("Start over")
        composeRule.onNodeWithText("Start over").performClick()
        composeRule.waitForIdle()
        card("Video 3").assertExists()
    }

    @Test
    @Config(qualifiers = "w360dp-h624dp")
    fun `at 2x text on a 360dp phone EndCard scrolls to every control when more remain in the Library`() {
        fontScale = 2f
        tasks = (8L downTo 1L).map { task(it) }
        composeRule.setContent(home)
        repeat(Deck.MOST) {
            composeRule.onNode(hasContentDescription(" of ", substring = true)).performTouchInput { swipeLeft() }
            composeRule.waitForIdle()
        }

        assertInsideEndCard("That's your deck")
        assertInsideEndCard("The rest is in the Library. There's a new deck tomorrow.")

        assertInsideEndCard("Open the Library")
        composeRule.onNodeWithText("Open the Library").performClick()
        assertEquals(listOf("place LIBRARY"), events)

        assertInsideEndCard("Start over")
        composeRule.onNodeWithText("Start over").performClick()
        composeRule.waitForIdle()
        composeRule.onNode(hasContentDescription("1 of ${Deck.MOST}", substring = true)).assertExists()
    }

    @Test
    fun `at 2x text DeckCard gives the title the full inner card width above Play, keeping the row at default text`() {
        val longTitle = "A wonderfully long documentary title about mountains and rivers"
        tasks = listOf(task(1, title = longTitle))
        composeRule.setContent(home)

        // Default 1.0x keeps the side-by-side Row (~212dp beside the 56dp Play circle + 12dp gap)
        val defaultBounds = composeRule.onNodeWithText(longTitle, useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertTrue("Default title should stay beside Play circle (~212dp), got ${defaultBounds.width}", defaultBounds.width <= 220.dp)

        // Under isLargeText() (2.0x), DeckCard stacks text above Play so the title uses the full 280dp inner width
        fontScale = 2f
        composeRule.waitForIdle()
        val largeBounds = composeRule.onNodeWithText(longTitle, useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertTrue("Large-text title should use full inner card width (~280dp), got ${largeBounds.width}", largeBounds.width >= 260.dp)
    }

    @Test
    fun `a screen reader can reach EndCard via Next card and step back with Card before while reading EndCard's controls`() {
        composeRule.setContent(home)
        fun actOnDeckCard(label: String) {
            val action = inHand.config.getOrNull(SemanticsActions.CustomActions).orEmpty().first { it.label == label }
            composeRule.runOnIdle { action.action() }
            composeRule.waitForIdle()
        }

        // Advance from Video 3 -> Video 2 -> Video 1
        actOnDeckCard("Next card")
        card("Video 2").assertExists()
        actOnDeckCard("Next card")
        card("Video 1").assertExists()

        // While Video 1 is in hand, the peeking background EndCard must remain hidden from semantics
        composeRule.onNodeWithText("That's everything").assertDoesNotExist()

        // Advance from Video 1 -> EndCard via Next card
        actOnDeckCard("Next card")
        composeRule.onNodeWithText("That's everything").assertIsDisplayed()
        composeRule.onNodeWithText("What you save next is laid on top.").assertExists()
        composeRule.onNodeWithText("Start over").assertExists()
        composeRule.onNodeWithText("Open the Library").assertExists()

        // EndCard exposes Card before custom action and returns to Video 1
        val endCardNode = composeRule.onNode(
            SemanticsMatcher("EndCard with Card before") { node ->
                node.config.getOrNull(SemanticsActions.CustomActions).orEmpty().any { it.label == "Card before" }
            },
        ).fetchSemanticsNode()
        val cardBefore = endCardNode.config[SemanticsActions.CustomActions].first { it.label == "Card before" }
        composeRule.runOnIdle { cardBefore.action() }
        composeRule.waitForIdle()

        card("Video 1").assertExists()
        composeRule.onNodeWithText("That's everything").assertDoesNotExist()
    }

    @Test
    fun `a screen reader can step back from EndCard with Card before after swiping left to it`() {
        composeRule.setContent(home)
        listOf(3, 2, 1).forEach {
            card("Video $it").performTouchInput { swipeLeft() }
            composeRule.waitForIdle()
        }
        composeRule.onNodeWithText("That's everything").assertIsDisplayed()

        val endCardNode = composeRule.onNode(
            SemanticsMatcher("EndCard with Card before") { node ->
                node.config.getOrNull(SemanticsActions.CustomActions).orEmpty().any { it.label == "Card before" }
            },
        ).fetchSemanticsNode()
        val cardBefore = endCardNode.config[SemanticsActions.CustomActions].first { it.label == "Card before" }
        composeRule.runOnIdle { cardBefore.action() }
        composeRule.waitForIdle()

        card("Video 1").assertExists()
    }

    private fun createTallWhiteCover(): File {
        val file = File.createTempFile("tall-white-cover-", ".png")
        val bitmap = Bitmap.createBitmap(120, 240, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(android.graphics.Color.WHITE)
        FileOutputStream(file).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        return file
    }

    @Test
    fun `partially watched tall card keeps text band, feather, and progress track displayed and unclipped at 1x and 2x text`() {
        val coverFile = createTallWhiteCover()
        try {
            val title = "A tall bright cover with a long title for readability"
            tasks = listOf(
                task(1, title = title).copy(
                    thumbnailUrl = coverFile.toURI().toString(),
                ),
            )
            watched = mapOf(1L to Watched(atMs = 30_000L, lengthMs = 60_000L, stoppedAt = now - 60_000L))
            composeRule.setContent(home)

            for (scale in listOf(1f, 2f)) {
                fontScale = scale
                composeRule.waitForIdle()

                val cardBounds = card(title).getUnclippedBoundsInRoot()
                val feather = composeRule.onNodeWithTag(DECK_TEXT_FEATHER_TAG, useUnmergedTree = true)
                val band = composeRule.onNodeWithTag(DECK_TEXT_BAND_TAG, useUnmergedTree = true)
                val track = composeRule.onNodeWithTag(DECK_PROGRESS_TRACK_TAG, useUnmergedTree = true)
                val whyNode = composeRule.onNodeWithText("You stopped at 0:30", useUnmergedTree = true)
                val titleNode = composeRule.onNodeWithText(title, useUnmergedTree = true)

                feather.assertIsDisplayed()
                band.assertIsDisplayed()
                track.assertIsDisplayed()
                whyNode.assertIsDisplayed()
                titleNode.assertIsDisplayed()

                val featherBounds = feather.getUnclippedBoundsInRoot()
                val bandBounds = band.getUnclippedBoundsInRoot()
                val trackBounds = track.getUnclippedBoundsInRoot()
                val whyBounds = whyNode.getUnclippedBoundsInRoot()
                val titleBounds = titleNode.getUnclippedBoundsInRoot()

                assertTrue(
                    "At ${scale}x feather should be ~48dp tall, got ${featherBounds.height}",
                    abs((featherBounds.height - 48.dp).value) <= 1f,
                )
                assertTrue(
                    "At ${scale}x feather should sit directly above text band: feather.bottom=${featherBounds.bottom}, band.top=${bandBounds.top}",
                    abs((featherBounds.bottom - bandBounds.top).value) <= 1f,
                )
                assertTrue(
                    "At ${scale}x text band should stay inside card bounds: band=$bandBounds card=$cardBounds",
                    bandBounds.top >= cardBounds.top - 1.dp && bandBounds.bottom <= cardBounds.bottom + 1.dp,
                )
                assertTrue(
                    "At ${scale}x reason label should sit inside opaque text band: why=$whyBounds band=$bandBounds",
                    whyBounds.top >= bandBounds.top - 1.dp && whyBounds.bottom <= bandBounds.bottom + 1.dp,
                )
                assertTrue(
                    "At ${scale}x title should sit inside opaque text band: title=$titleBounds band=$bandBounds",
                    titleBounds.top >= bandBounds.top - 1.dp && titleBounds.bottom <= bandBounds.bottom + 1.dp,
                )
                assertTrue(
                    "At ${scale}x progress track should be ~4dp tall at card bottom inside opaque band: track=$trackBounds band=$bandBounds card=$cardBounds",
                    abs((trackBounds.height - 4.dp).value) <= 1f &&
                        trackBounds.top >= bandBounds.top - 1.dp &&
                        trackBounds.bottom <= cardBounds.bottom + 1.dp,
                )
            }
        } finally {
            coverFile.delete()
        }
    }

    @Test
    fun `unwatched card hides the progress track while keeping the text band and feather`() {
        tasks = listOf(task(1, title = "Unwatched clip"))
        watched = mapOf(1L to Watched(atMs = 0L, lengthMs = 60_000L, stoppedAt = now - 60_000L))
        composeRule.setContent(home)

        composeRule.onNodeWithTag(DECK_TEXT_FEATHER_TAG, useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag(DECK_TEXT_BAND_TAG, useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag(DECK_PROGRESS_TRACK_TAG, useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun `Home Settings button shows the signal dot and update spoken name only for Available`() {
        composeRule.setContent(home)

        for (hiddenState in listOf(
            AppUpdateState.Unknown,
            AppUpdateState.UpToDate,
            AppUpdateState.Failed("offline"),
        )) {
            updateState = hiddenState
            composeRule.waitForIdle()
            composeRule.onNodeWithTag(HOME_SETTINGS_UPDATE_DOT_TAG, useUnmergedTree = true).assertDoesNotExist()
            composeRule.onNodeWithContentDescription("Settings").assertIsDisplayed()
        }

        updateState = AppUpdateState.Available(
            version = "0.7.0",
            releaseUrl = "https://github.com/katariyaVivek/chaya/releases/tag/v0.7.0",
        )
        composeRule.waitForIdle()

        composeRule.onNodeWithTag(HOME_SETTINGS_UPDATE_DOT_TAG, useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Settings, Chaya 0.7.0 available").assertIsDisplayed().performClick()
        assertEquals(listOf("settings"), events)
    }

    @Test
    fun `update indicator on Settings keeps the two suns failure indicator independent`() {
        tasks = listOf(task(8, DownloadState.FAILED), task(1))
        updateState = AppUpdateState.Available(
            version = "0.7.0",
            releaseUrl = "https://github.com/katariyaVivek/chaya/releases/tag/v0.7.0",
        )
        composeRule.setContent(home)

        composeRule.onNodeWithContentDescription("Nothing is saving, 1 didn't save").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Settings, Chaya 0.7.0 available").assertIsDisplayed()
        composeRule.onNodeWithTag(HOME_SETTINGS_UPDATE_DOT_TAG, useUnmergedTree = true).assertIsDisplayed()
    }
}
