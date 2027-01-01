package com.chaya.app.ui.player

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.layout.width
import androidx.compose.ui.unit.dp
import com.chaya.app.speech.CloudSpeech
import com.chaya.app.speech.OwnSpeech
import com.chaya.app.speech.Engine
import com.chaya.app.speech.Making
import com.chaya.app.speech.SpeechModel
import com.chaya.app.speech.TinyAsr
import com.chaya.app.ui.theme.ChayaTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SpeechViewsTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `the model's size is said before it is fetched, and the one chosen is made with`() {
        val made = mutableListOf<Engine>()
        composeRule.setContent {
            MakeSubtitlesCard(state = Making.Idle, fetched = { it == SpeechModel.TINY }, onMake = { made += it }, onStop = {})
        }
        composeRule.onNodeWithText("Make subtitles").assertExists()
        composeRule.onNodeWithText("More accurate · 148 MB").performClick()
        composeRule.onNodeWithText("Fetch 148 MB and make subtitles").performClick()
        assertEquals(listOf<Engine>(Engine.OnPhone(SpeechModel.BASE)), made)
    }

    @Test
    fun `while it listens it says how far, with Stop`() {
        var stopped = 0
        composeRule.setContent {
            MakeSubtitlesCard(state = Making.Listening(42), fetched = { true }, onMake = {}, onStop = { stopped++ })
        }
        composeRule.onNodeWithText("Listening").assertExists()
        composeRule.onNodeWithText(" · 42%").assertExists()
        composeRule.onNodeWithText("Stop").performClick()
        assertEquals(1, stopped)
    }

    @Test
    fun `a service with a key saved is offered, saying the sound is sent and what it costs`() {
        val made = mutableListOf<Engine>()
        composeRule.setContent {
            MakeSubtitlesCard(state = Making.Idle, fetched = { false }, onMake = { made += it }, onStop = {}, clouds = listOf(CloudSpeech.GROQ))
        }
        composeRule.onNodeWithText("Groq").performClick()
        composeRule.onNodeWithText("The video's sound is sent to Groq with your key (whisper-large-v3, about 11¢ an hour of video).").assertExists()
        composeRule.onNodeWithText("Send to Groq and make subtitles").performClick()
        assertEquals(listOf<Engine>(Engine.Cloud(CloudSpeech.GROQ)), made)
    }

    @Test
    fun `the person's own service is named by its host and model, and Gemini says what Google's free tier means`() {
        val made = mutableListOf<Engine>()
        composeRule.setContent {
            MakeSubtitlesCard(
                state = Making.Idle,
                fetched = { true },
                onMake = { made += it },
                onStop = {},
                clouds = listOf(CloudSpeech.GEMINI, CloudSpeech.OWN),
                own = OwnSpeech(address = "http://192.168.1.10:8000/v1", model = "large-v3"),
            )
        }
        composeRule.onNodeWithText("Gemini").performClick()
        composeRule.onNodeWithText(
            "The video's sound is sent to Gemini with your key (gemini-transcribe-1, about 19¢ an hour of video, or free on " +
                "Google's free tier, where Google may use it to improve its products).",
        ).assertExists()
        composeRule.onNodeWithText("Your service").performClick()
        composeRule.onNodeWithText("192.168.1.10 · seconds").assertExists()
        composeRule.onNodeWithText("The video's sound is sent to 192.168.1.10 (large-v3).").assertExists()
        composeRule.onNodeWithText("Send to 192.168.1.10 and make subtitles").performClick()
        assertEquals(listOf<Engine>(Engine.Cloud(CloudSpeech.OWN)), made)
    }

    @Test
    fun `without a key, the card says how to have a service listen, and while one does it says the sound is sent`() {
        var state by androidx.compose.runtime.mutableStateOf<Making>(Making.Idle)
        var setUp = 0
        composeRule.setContent { MakeSubtitlesCard(state = state, fetched = { true }, onMake = {}, onStop = {}, onSetUp = { setUp++ }) }
        // The way that exists, and a button that takes it: the card used to send people to a Library menu there isn't
        composeRule.onNodeWithText("Save a Groq, OpenAI or Gemini key under Home › Settings › AI model to have them listen instead: far more accurate, in seconds, for a few cents.").assertExists()
        composeRule.onNodeWithText("Set up AI model").performClick()
        assertEquals(1, setUp)
        state = Making.Listening(40, service = "Groq")
        composeRule.onNodeWithText("Groq is listening").assertExists()
        composeRule.onNodeWithText(" · 40%").assertExists()
        composeRule.onNodeWithText("The sound is sent to Groq five minutes at a time. You can leave Chaya; it carries on with a notification.").assertExists()
    }

    @Test
    fun `making that stopped is offered to carry on or start over, and a video waiting its turn can be stopped`() {
        val made = mutableListOf<Engine>()
        var startedOver = 0
        var stopped = 0
        var state by androidx.compose.runtime.mutableStateOf<Making>(Making.Idle)
        val partial = com.chaya.app.speech.Partial(Engine.Cloud(CloudSpeech.GROQ), 2, 5, "en", emptyList())
        composeRule.setContent {
            MakeSubtitlesCard(
                state = state, fetched = { true }, onMake = { made += it }, onStop = { stopped++ },
                partial = partial, onStartOver = { startedOver++ },
            )
        }
        composeRule.onNodeWithText("40% was heard with Groq before it stopped.").assertExists()
        composeRule.onNodeWithText("Resume · 40%").performClick()
        composeRule.onNodeWithText("Start over").performClick()
        assertEquals(listOf<Engine>(Engine.Cloud(CloudSpeech.GROQ)), made)
        assertEquals(1, startedOver)
        state = Making.Waiting
        composeRule.onNodeWithText("Waiting for the video before it").assertExists()
        composeRule.onNodeWithText("Stop").performClick()
        assertEquals(1, stopped)
    }

    @Test
    fun `TinyASR is offered after Parakeet, in the language last chosen, which its row changes`() {
        val made = mutableListOf<Engine>()
        val remembered = mutableListOf<String>()
        var tinyAsr by androidx.compose.runtime.mutableStateOf(TinyAsr.engineFor("hi"))
        composeRule.setContent {
            MakeSubtitlesCard(
                state = Making.Idle,
                fetched = { it == SpeechModel.TINYASR_HI_MR_UR },
                onMake = { made += it },
                onStop = {},
                models = listOf(SpeechModel.PARAKEET, SpeechModel.TINY),
                tinyAsr = tinyAsr,
                onLanguage = { remembered += it; tinyAsr = TinyAsr.engineFor(it) },
            )
        }
        composeRule.onNodeWithText("Fetch 671 MB and make subtitles").assertExists()
        composeRule.onNodeWithText("Spoken language").assertDoesNotExist()
        composeRule.onNodeWithText("Small and quick · on the phone").performClick()
        composeRule.onNodeWithText("Hindi").assertExists()
        composeRule.onNodeWithText("Make subtitles").performClick()
        assertEquals(listOf<Engine>(Engine.OnPhone(SpeechModel.TINYASR_HI_MR_UR, "hi")), made)

        // Another language: its own model, not on the phone yet
        composeRule.onNodeWithText("Spoken language").performClick()
        composeRule.onNodeWithText("Spanish").performScrollTo().assertHeightIsAtLeast(48.dp).performClick()
        assertEquals(listOf("es"), remembered)
        composeRule.onNodeWithText("Small and quick · 34 MB").assertExists()
        composeRule.onNodeWithText("Fetch 34 MB and make subtitles").performClick()
        assertEquals(Engine.OnPhone(SpeechModel.TINYASR_EN_ES_IT_PT, "es"), made.last())
    }

    @Test
    fun `making stopped with TinyASR says its language`() {
        assertEquals("TinyASR in Hindi", engineName(TinyAsr.engineFor("hi")!!))
        assertEquals("Parakeet", engineName(Engine.OnPhone(SpeechModel.PARAKEET)))
    }

    @Test
    // Real text widths: the stand-in drawing measures every word as almost nothing, so everything fits
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `both models on the phone are shown whole, side by side or one under the other, not one cut off at the edge`() {
        composeRule.setContent {
            androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.width(320.dp).testTag("card")) {
                MakeSubtitlesCard(state = Making.Idle, fetched = { false }, onMake = {}, onStop = {}, models = listOf(SpeechModel.PARAKEET, SpeechModel.TINY))
            }
        }
        // Where each choice's words end, as laid out: not clipped to what the screen shows, which hid the overflow
        fun right(node: androidx.compose.ui.semantics.SemanticsNode) = node.positionInRoot.x + node.size.width
        val card = right(composeRule.onNodeWithTag("card").fetchSemanticsNode())
        listOf("Parakeet", "Tiny").forEach { name ->
            val chip = right(composeRule.onNodeWithText(name).fetchSemanticsNode())
            assertTrue("$name ends at $chip, past the card's $card", chip <= card)
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `speech models sheet lists fetched models with 48dp Delete actions and updates when deleted`() {
        var fetched by androidx.compose.runtime.mutableStateOf(listOf(SpeechModel.PARAKEET, SpeechModel.TINY))
        val deleted = mutableListOf<SpeechModel>()
        composeRule.setContent {
            ChayaTheme {
                SpeechModelsDialog(
                    fetched = fetched,
                    onDelete = { model ->
                        deleted += model
                        fetched = fetched - model
                    },
                    onDismiss = {},
                )
            }
        }

        composeRule.onNodeWithText("Speech models")
            .assertIsDisplayed()
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        composeRule.onNodeWithText("Done").assertDoesNotExist()
        composeRule.onNodeWithText("Parakeet").assertIsDisplayed()
        composeRule.onNodeWithText("Tiny").assertIsDisplayed()

        val deleteButtons = composeRule.onAllNodes(androidx.compose.ui.test.hasText("Delete"))
        deleteButtons[0]
            .assertIsDisplayed()
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
            .performClick()

        assertEquals(listOf(SpeechModel.PARAKEET), deleted)
        composeRule.onNodeWithText("Parakeet").assertDoesNotExist()
        composeRule.onNodeWithText("Tiny").assertIsDisplayed()
    }

    @Test
    fun `speech models sheet shows empty state and back dismisses without deleting`() {
        var dismissed = 0
        val deleted = mutableListOf<SpeechModel>()
        composeRule.setContent {
            ChayaTheme {
                SpeechModelsDialog(
                    fetched = emptyList(),
                    onDelete = { deleted += it },
                    onDismiss = { dismissed++ },
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Speech models")
            .assertIsDisplayed()
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        composeRule.onNodeWithText(
            "No speech model is on this phone. One is fetched the first time you make subtitles with it.",
        ).assertIsDisplayed()

        val dialog = ShadowDialog.getLatestDialog()
        assertNotNull("Expected an active speech models sheet dialog", dialog)
        @Suppress("DEPRECATION")
        dialog.onBackPressed()
        composeRule.waitForIdle()

        assertEquals(emptyList<SpeechModel>(), deleted)
        assertEquals(1, dismissed)
    }
}
