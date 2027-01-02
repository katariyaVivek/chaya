package com.chaya.app.ui.player

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.chaya.app.speech.CloudSpeech
import com.chaya.app.speech.Engine
import com.chaya.app.speech.Making
import com.chaya.app.speech.Partial
import com.chaya.app.speech.SpeechModel
import com.chaya.app.ui.theme.ChayaTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Verifies [UprightMakeSubtitlesContainer] scrolls [MakeSubtitlesCard] above the floating [Controls] bar
 * with bottom clearance so the primary action button is never obscured at compact height and 200% font scale.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h640dp")
class UprightMakeSubtitlesScrollTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val noopControls = ControlActions(
        onSeeking = {},
        onSeekDone = {},
        onBack = {},
        onForward = {},
        onPlayPause = {},
        onSubtitles = {},
        onTurn = {},
    )

    private fun renderUpright(
        state: Making = Making.Idle,
        fetched: (SpeechModel) -> Boolean = { true },
        clouds: List<CloudSpeech> = emptyList(),
        partial: Partial? = null,
        onMake: (Engine) -> Unit = {},
    ) {
        composeRule.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density = base.density, fontScale = 2f),
            ) {
                ChayaTheme(darkTheme = true) {
                    Box(Modifier.fillMaxSize()) {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(horizontal = 16.dp),
                            verticalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            // Mirrors UprightTopBar + 16:9 Picture + title block above MakeSubtitlesCard
                            Spacer(Modifier.height(48.dp))
                            Spacer(Modifier.fillMaxWidth().aspectRatio(16f / 9f))
                            Spacer(Modifier.height(52.dp))
                            UprightMakeSubtitlesContainer(
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("make-subtitles-scroll"),
                            ) {
                                MakeSubtitlesCard(
                                    state = state,
                                    fetched = fetched,
                                    onMake = onMake,
                                    onStop = {},
                                    clouds = clouds,
                                    partial = partial,
                                )
                            }
                        }
                        Controls(
                            atMsProvider = { 0L },
                            lengthMs = 60_000L,
                            marks = emptyList(),
                            spans = emptyList(),
                            playing = false,
                            actions = noopControls,
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .testTag("floating-controls"),
                        )
                    }
                }
            }
        }
    }

    private fun swipeCardUp() {
        composeRule.onNodeWithTag("make-subtitles-scroll").performTouchInput {
            swipeUp(startY = height * 0.35f, endY = 0f)
        }
    }

    private fun scrollToBottomAndAssertAboveControls(buttonText: String) {
        composeRule.onNodeWithText(buttonText).performScrollTo()
        // Scroll all the way to the bottom so the 150.dp bottom padding lifts the button clear of Controls.
        repeat(4) { swipeCardUp() }
        val button = composeRule.onNodeWithText(buttonText)
        button.assertIsDisplayed()
        val buttonBounds = button.getBoundsInRoot()
        val controlsBounds = composeRule.onNodeWithTag("floating-controls").getBoundsInRoot()
        assertTrue(
            "Expected '$buttonText' bottom (${buttonBounds.bottom}) to clear floating Controls top (${controlsBounds.top})",
            buttonBounds.bottom <= controlsBounds.top,
        )
        button.performClick()
    }

    @Test
    fun `idle state primary CTA scrolls above floating Controls and triggers onMake`() {
        val made = mutableListOf<Engine>()
        renderUpright(
            state = Making.Idle,
            fetched = { true },
            onMake = { made += it },
        )

        scrollToBottomAndAssertAboveControls("Make subtitles")
        assertEquals(1, made.size)
    }

    @Test
    fun `partial resume state CTA scrolls above floating Controls and triggers onMake`() {
        val made = mutableListOf<Engine>()
        val partial = Partial(
            engine = Engine.OnPhone(SpeechModel.NANO),
            piecesDone = 9,
            pieces = 20,
            language = "en",
            segments = emptyList(),
        )
        renderUpright(
            state = Making.Idle,
            partial = partial,
            onMake = { made += it },
        )

        scrollToBottomAndAssertAboveControls("Resume · 45%")
        assertEquals(listOf<Engine>(Engine.OnPhone(SpeechModel.NANO)), made)
    }

    @Test
    fun `cloud configured state CTA scrolls above floating Controls and triggers onMake`() {
        val made = mutableListOf<Engine>()
        renderUpright(
            state = Making.Idle,
            fetched = { false },
            clouds = listOf(CloudSpeech.GROQ, CloudSpeech.OPENAI),
            onMake = { made += it },
        )

        composeRule.onNodeWithText("Groq").performScrollTo()
        val controlsTop = composeRule.onNodeWithTag("floating-controls").getBoundsInRoot().top
        repeat(10) {
            if (composeRule.onNodeWithText("Groq").getBoundsInRoot().bottom > controlsTop) {
                composeRule.onNodeWithTag("make-subtitles-scroll").performTouchInput {
                    swipeUp(startY = height * 0.35f, endY = height * 0.15f, durationMillis = 300)
                }
            }
        }
        composeRule.onNodeWithText("Groq").assertIsDisplayed().performClick()
        scrollToBottomAndAssertAboveControls("Send to Groq and make subtitles")
        assertEquals(listOf<Engine>(Engine.Cloud(CloudSpeech.GROQ)), made)
    }
}
