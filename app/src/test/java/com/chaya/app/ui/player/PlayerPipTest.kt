package com.chaya.app.ui.player

import android.graphics.Rect
import android.os.Build
import android.util.Rational
import androidx.lifecycle.Lifecycle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlayerPipTest {

    @Test
    fun `aspect ratio preserves normal wide and tall videos and clamps extremes to 1 over 2_39 through 2_39`() {
        assertEquals(PipAspectRatio(1920, 1080), PipAspectRatio.of(1920, 1080))
        assertEquals(PipAspectRatio(1080, 1920), PipAspectRatio.of(1080, 1920))
        assertEquals(PipAspectRatio(1080, 1080), PipAspectRatio.of(1080, 1080))

        // Ultra-wide (> 2.39) clamps to 239:100
        assertEquals(
            PipAspectRatio(PipAspectRatio.MAX_NUMERATOR, PipAspectRatio.MAX_DENOMINATOR),
            PipAspectRatio.of(3000, 1000),
        )
        // Ultra-tall (< 1/2.39) clamps to 100:239
        assertEquals(
            PipAspectRatio(PipAspectRatio.MIN_NUMERATOR, PipAspectRatio.MIN_DENOMINATOR),
            PipAspectRatio.of(100, 400),
        )
    }

    @Test
    fun `aspect ratio applies pixel width-height ratio and rejects invalid dimensions`() {
        assertEquals(PipAspectRatio(864, 480), PipAspectRatio.of(720, 480, pixelWidthHeightRatio = 1.2f))
        // Anamorphic stretching beyond 2.39 clamps cleanly
        assertEquals(
            PipAspectRatio(PipAspectRatio.MAX_NUMERATOR, PipAspectRatio.MAX_DENOMINATOR),
            PipAspectRatio.of(1000, 500, pixelWidthHeightRatio = 2f),
        )
        // Non-finite or non-positive pixel ratio falls back to 1f
        assertEquals(PipAspectRatio(1280, 720), PipAspectRatio.of(1280, 720, pixelWidthHeightRatio = Float.NaN))
        assertEquals(PipAspectRatio(1280, 720), PipAspectRatio.of(1280, 720, pixelWidthHeightRatio = 0f))

        assertNull(PipAspectRatio.of(0, 1080))
        assertNull(PipAspectRatio.of(1920, 0))
        assertNull(PipAspectRatio.of(-100, 1080))
    }

    @Test
    fun `auto-enter is eligible only on player while video is playing, never for audio-only or failed`() {
        assertTrue(
            canAutoEnterPip(
                onPlayerScreen = true,
                isPlaying = true,
                hasVideo = true,
                isFailed = false,
                deviceSupportsPip = true,
            ),
        )
        assertFalse(
            canAutoEnterPip(
                onPlayerScreen = false,
                isPlaying = true,
                hasVideo = true,
                isFailed = false,
                deviceSupportsPip = true,
            ),
        )
        assertFalse(
            canAutoEnterPip(
                onPlayerScreen = true,
                isPlaying = false,
                hasVideo = true,
                isFailed = false,
                deviceSupportsPip = true,
            ),
        )
        assertFalse(
            canAutoEnterPip(
                onPlayerScreen = true,
                isPlaying = true,
                hasVideo = false,
                isFailed = false,
                deviceSupportsPip = true,
            ),
        )
        assertFalse(
            canAutoEnterPip(
                onPlayerScreen = true,
                isPlaying = true,
                hasVideo = true,
                isFailed = true,
                deviceSupportsPip = true,
            ),
        )
        assertFalse(
            canAutoEnterPip(
                onPlayerScreen = true,
                isPlaying = true,
                hasVideo = true,
                isFailed = false,
                deviceSupportsPip = false,
            ),
        )
    }

    @Test
    fun `manual PiP entry requires player screen, video track, non-failed state, and device support`() {
        assertTrue(canEnterPipManually(onPlayerScreen = true, hasVideo = true, isFailed = false, deviceSupportsPip = true))
        assertFalse(canEnterPipManually(onPlayerScreen = false, hasVideo = true, isFailed = false, deviceSupportsPip = true))
        assertFalse(canEnterPipManually(onPlayerScreen = true, hasVideo = false, isFailed = false, deviceSupportsPip = true))
        assertFalse(canEnterPipManually(onPlayerScreen = true, hasVideo = true, isFailed = true, deviceSupportsPip = true))
        assertFalse(canEnterPipManually(onPlayerScreen = true, hasVideo = true, isFailed = false, deviceSupportsPip = false))
    }

    @Test
    fun `onUserLeaveHint enters PiP only on Android 8 through 11 when eligible and not already in PiP`() {
        for (api in listOf(Build.VERSION_CODES.O, Build.VERSION_CODES.P, Build.VERSION_CODES.Q, Build.VERSION_CODES.R)) {
            assertTrue("API $api should use onUserLeaveHint", shouldEnterPipOnUserLeaveHint(api, eligible = true, alreadyInPip = false))
            assertFalse("API $api ineligible", shouldEnterPipOnUserLeaveHint(api, eligible = false, alreadyInPip = false))
            assertFalse("API $api already in PiP", shouldEnterPipOnUserLeaveHint(api, eligible = true, alreadyInPip = true))
        }
        for (api in listOf(Build.VERSION_CODES.S, Build.VERSION_CODES.TIRAMISU, Build.VERSION_CODES.UPSIDE_DOWN_CAKE, 35)) {
            assertFalse("API $api uses setAutoEnterEnabled instead", shouldEnterPipOnUserLeaveHint(api, eligible = true, alreadyInPip = false))
        }
    }

    @Test
    fun `PiP window dismissal is distinguished from expanding back to full player`() {
        assertTrue(wasPipWindowDismissed(isInPictureInPictureMode = false, lifecycleState = Lifecycle.State.CREATED))
        assertFalse(wasPipWindowDismissed(isInPictureInPictureMode = false, lifecycleState = Lifecycle.State.STARTED))
        assertFalse(wasPipWindowDismissed(isInPictureInPictureMode = false, lifecycleState = Lifecycle.State.RESUMED))
        assertFalse(wasPipWindowDismissed(isInPictureInPictureMode = true, lifecycleState = Lifecycle.State.CREATED))
        assertFalse(wasPipWindowDismissed(isInPictureInPictureMode = true, lifecycleState = Lifecycle.State.STARTED))
    }

    @Test
    fun `buildPictureInPictureParams on API 35 sets aspect ratio, sourceRectHint, and autoEnterEnabled`() {
        val hint = Rect(0, 100, 1080, 708)
        val enabled = buildPictureInPictureParams(
            aspectRatio = PipAspectRatio.of(1920, 1080),
            sourceRectHint = hint,
            autoEnterEnabled = true,
        )
        assertEquals(Rational(1920, 1080), enabled.aspectRatio)
        assertEquals(hint, enabled.sourceRectHint)
        assertTrue(enabled.isAutoEnterEnabled)
        assertTrue(enabled.isSeamlessResizeEnabled)

        val disabled = buildPictureInPictureParams(
            aspectRatio = PipAspectRatio.of(4000, 1000),
            sourceRectHint = Rect(), // empty rect ignored
            autoEnterEnabled = false,
        )
        assertEquals(Rational(239, 100), disabled.aspectRatio)
        assertNull(disabled.sourceRectHint)
        assertFalse(disabled.isAutoEnterEnabled)
    }

    @Test
    @Config(sdk = [28])
    fun `buildPictureInPictureParams on API 28 succeeds without invoking API 31 methods`() {
        val hint = Rect(10, 20, 310, 220)
        val params = buildPictureInPictureParams(
            aspectRatio = PipAspectRatio.of(100, 500),
            sourceRectHint = hint,
            autoEnterEnabled = true,
        )
        assertNotNull(params)
    }
}
