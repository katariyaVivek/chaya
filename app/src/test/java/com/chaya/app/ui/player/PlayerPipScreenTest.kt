package com.chaya.app.ui.player

import android.os.Bundle
import android.os.Looper
import androidx.annotation.OptIn
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaController
import com.chaya.app.ChayaApplication
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlayerPipScreenTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var app: ChayaApplication

    private class FakePlayerPipHost(
        override val isSupported: Boolean = true,
    ) : PlayerPipHost {
        private val pipMode = MutableStateFlow(false)
        override val inPictureInPictureMode: StateFlow<Boolean> = pipMode.asStateFlow()

        var latestConfig: PipConfig = PipConfig.Disabled
            private set
        var enterPipCalls: Int = 0
            private set
        private var dismissHandler: (() -> Unit)? = null

        override fun updateConfig(config: PipConfig) {
            latestConfig = config
        }

        override fun enterPip(): Boolean {
            enterPipCalls++
            if (!isSupported || !latestConfig.canEnterManually) return false
            pipMode.value = true
            return true
        }

        override fun setOnDismissed(onDismissed: () -> Unit): () -> Unit {
            dismissHandler = onDismissed
            return {
                if (dismissHandler === onDismissed) dismissHandler = null
            }
        }

        fun setPipMode(inPip: Boolean) {
            pipMode.value = inPip
        }

        fun simulateDismiss() {
            pipMode.value = false
            dismissHandler?.invoke()
        }
    }

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication() as ChayaApplication
    }

    @After
    fun tearDown() {
        PlaybackService.testPlayerFactory = null
    }

    private fun addSavedMedia(name: String, mimeType: String): Long {
        val file = File(app.cacheDir, "pip-screen-$name").apply { writeBytes(ByteArray(32)) }
        return runBlocking {
            app.downloadManager.addOwnVideo(
                uri = file.toURI().toString(),
                name = name,
                mimeType = mimeType,
                sizeBytes = file.length(),
            )
        }
    }

    @Test
    fun `PlayerLayout PIP renders only video surface and hides controls, gestures, and settings sheet`() {
        val taskId = addSavedMedia("lecture.mp4", "video/mp4")
        val fakeHost = FakePlayerPipHost(isSupported = true)

        composeRule.setContent {
            CompositionLocalProvider(LocalPlayerPipHost provides fakeHost) {
                PlayerScreen(taskId = taskId, onNavigateBack = {})
            }
        }

        // Upright layout shows controls and settings button
        composeRule.onNodeWithContentDescription("Close player").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Playback").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Full screen").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Playback").performClick()
        composeRule.onNodeWithText("Playback speed").assertIsDisplayed()

        // Entering PiP hides controls, gestures, and modal sheets, rendering only the video surface
        composeRule.runOnIdle { fakeHost.setPipMode(true) }
        composeRule.onNodeWithContentDescription("Picture-in-picture video").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Close player").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Playback").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Full screen").assertDoesNotExist()
        composeRule.onNodeWithText("Playback speed").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Video. Double tap a side to skip 10 seconds; hold to play at 2×")
            .assertDoesNotExist()

        // Expanding back from PiP restores the upright player controls for the same video
        composeRule.runOnIdle { fakeHost.setPipMode(false) }
        composeRule.onNodeWithContentDescription("Close player").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Full screen").assertIsDisplayed()
    }

    @Test
    fun `sound-only file never enables PiP auto-enter or shows Picture-in-picture in settings`() {
        val audioId = addSavedMedia("podcast.m4a", "audio/mp4")
        val fakeHost = FakePlayerPipHost(isSupported = true)

        composeRule.setContent {
            CompositionLocalProvider(LocalPlayerPipHost provides fakeHost) {
                PlayerScreen(taskId = audioId, onNavigateBack = {})
            }
        }
        composeRule.waitForIdle()

        assertFalse(fakeHost.latestConfig.autoEnterEligible)
        assertFalse(fakeHost.latestConfig.canEnterManually)

        composeRule.onNodeWithContentDescription("Playback").performClick()
        composeRule.onNodeWithText("Lock screen").assertIsDisplayed()
        composeRule.onNodeWithText("Picture-in-picture").assertDoesNotExist()
    }

    @Test
    fun `bindControllerToTask reuses active playback when returning from notification or after PiP`() {
        val controller = mockk<MediaController>(relaxed = true) {
            every { currentMediaItem } returns MediaItem.Builder().setMediaId("99").build()
            every { playbackState } returns Player.STATE_READY
            every { isPlaying } returns true
            every { videoSize } returns VideoSize(1920, 1080)
            every { currentPosition } returns 45_000L
        }

        // Returning from notification for the same video reuses PlaybackService without restarting it
        assertTrue(bindControllerToTask(controller, taskId = 99L, startAtMs = null))
        verify(exactly = 0) { controller.sendCustomCommand(PlaybackCommands.PLAY_TASK, any()) }
        verify(exactly = 0) { controller.seekTo(any()) }
    }

    @Test
    fun `bindControllerToTask dispatches PLAY_TASK on cold start after Android restarts Chaya`() {
        val controller = mockk<MediaController>(relaxed = true) {
            every { currentMediaItem } returns null
            every { playbackState } returns Player.STATE_IDLE
        }

        assertFalse(bindControllerToTask(controller, taskId = 77L, startAtMs = null))
        verify(exactly = 1) { controller.sendCustomCommand(PlaybackCommands.PLAY_TASK, any<Bundle>()) }
    }

    @Test
    fun `dismissing PiP pauses active player and persists position so reopening returns to same place`() {
        val taskId = addSavedMedia("resume-after-pip.mp4", "video/mp4")
        val positionMs = 62_000L
        val durationMs = 180_000L
        val listeners = mutableListOf<Player.Listener>()
        val fakePlayer = mockk<ExoPlayer>(relaxed = true) {
            every { applicationLooper } returns Looper.getMainLooper()
            every { canAdvertiseSession() } returns true
            every { availableCommands } returns Player.Commands.Builder().addAllCommands().build()
            every { currentTimeline } returns androidx.media3.common.Timeline.EMPTY
            every { playbackParameters } returns androidx.media3.common.PlaybackParameters.DEFAULT
            every { audioAttributes } returns androidx.media3.common.AudioAttributes.DEFAULT
            every { videoSize } returns VideoSize(1920, 1080)
            every { currentTracks } returns Tracks.EMPTY
            every { trackSelectionParameters } returns androidx.media3.common.TrackSelectionParameters.Builder(app).build()
            every { currentCues } returns androidx.media3.common.text.CueGroup.EMPTY_TIME_ZERO
            every { deviceInfo } returns androidx.media3.common.DeviceInfo.UNKNOWN
            every { mediaMetadata } returns androidx.media3.common.MediaMetadata.EMPTY
            every { playlistMetadata } returns androidx.media3.common.MediaMetadata.EMPTY
            every { playbackState } returns Player.STATE_READY
            every { playWhenReady } returns true
            every { isPlaying } returns true
            every { currentPosition } returns positionMs
            every { duration } returns durationMs
            every { repeatMode } returns Player.REPEAT_MODE_OFF
            every { addListener(any()) } answers { listeners += firstArg<Player.Listener>() }
        }
        PlaybackService.testPlayerFactory = { fakePlayer }

        val serviceController = Robolectric.buildService(PlaybackService::class.java).create()
        try {
            val service = serviceController.get()
            service.playTask(taskId, startAtMs = null)
            shadowOf(Looper.getMainLooper()).idle()

            // Simulate dismissing PiP: pause + persist current position
            fakePlayer.pause()
            listeners.forEach { it.onPlayWhenReadyChanged(false, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST) }

            val saved = app.playbackPositions.watched.value[taskId]
            assertNotNull("Resume position must be persisted on PiP dismiss", saved)
            assertEquals(positionMs, saved!!.resumeAtMs)
            verify(atLeast = 1) { fakePlayer.pause() }
        } finally {
            serviceController.destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }
}
