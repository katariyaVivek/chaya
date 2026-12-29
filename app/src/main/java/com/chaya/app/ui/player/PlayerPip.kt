package com.chaya.app.ui.player

import android.app.Activity
import android.app.PictureInPictureParams
import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.Build
import android.util.Rational
import androidx.annotation.RequiresApi
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.lifecycle.Lifecycle
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Picture-in-picture aspect ratio clamped to Android's supported `[100/239, 239/100]` (`[1/2.39, 2.39]`)
 * range so `PictureInPictureParams.Builder.setAspectRatio` never throws `IllegalArgumentException` on
 * ultra-wide or ultra-tall videos.
 */
data class PipAspectRatio(val numerator: Int, val denominator: Int) {
    fun toRational(): Rational = Rational(numerator, denominator)

    companion object {
        const val MIN_NUMERATOR = 100
        const val MIN_DENOMINATOR = 239
        const val MAX_NUMERATOR = 239
        const val MAX_DENOMINATOR = 100

        private const val MIN_RATIO = MIN_NUMERATOR.toDouble() / MIN_DENOMINATOR.toDouble()
        private const val MAX_RATIO = MAX_NUMERATOR.toDouble() / MAX_DENOMINATOR.toDouble()

        /**
         * Computes the display aspect ratio from raw video dimensions and pixel width/height ratio,
         * clamping extreme ratios into Android's PiP bounds. Returns `null` when dimensions are unknown.
         */
        fun of(width: Int, height: Int, pixelWidthHeightRatio: Float = 1f): PipAspectRatio? {
            if (width <= 0 || height <= 0) return null
            val par = pixelWidthHeightRatio.takeIf { it.isFinite() && it > 0f } ?: 1f
            val displayWidth = (width.toDouble() * par.toDouble()).roundToInt().coerceAtLeast(1)
            val ratio = displayWidth.toDouble() / height.toDouble()
            return when {
                ratio < MIN_RATIO -> PipAspectRatio(MIN_NUMERATOR, MIN_DENOMINATOR)
                ratio > MAX_RATIO -> PipAspectRatio(MAX_NUMERATOR, MAX_DENOMINATOR)
                else -> PipAspectRatio(displayWidth, height)
            }
        }
    }
}

/**
 * Current picture-in-picture configuration reported by [PlayerScreen] to [MainActivity].
 */
data class PipConfig(
    val autoEnterEligible: Boolean = false,
    val canEnterManually: Boolean = false,
    val aspectRatio: PipAspectRatio? = null,
    val sourceRectHint: Rect? = null,
) {
    companion object {
        val Disabled = PipConfig()
    }
}

/**
 * Whether going home from Chaya should automatically enter picture-in-picture mode: only while on
 * the player screen, only while a video is actively playing, never for sound-only files, never after
 * a playback failure, and only on devices that advertise PiP support.
 */
internal fun canAutoEnterPip(
    onPlayerScreen: Boolean,
    isPlaying: Boolean,
    hasVideo: Boolean,
    isFailed: Boolean,
    deviceSupportsPip: Boolean,
): Boolean = onPlayerScreen && isPlaying && hasVideo && !isFailed && deviceSupportsPip

/**
 * Whether the user can manually enter picture-in-picture from [PlayerSettingsSheet]: only while on
 * the player screen for a video (never sound-only), not failed, on a PiP-capable device.
 */
internal fun canEnterPipManually(
    onPlayerScreen: Boolean,
    hasVideo: Boolean,
    isFailed: Boolean,
    deviceSupportsPip: Boolean,
): Boolean = onPlayerScreen && hasVideo && !isFailed && deviceSupportsPip

/**
 * On Android 8–11 (API 26–30), `MainActivity.onUserLeaveHint` enters PiP when eligible. On Android
 * 12+ (API 31+), `PictureInPictureParams.Builder.setAutoEnterEnabled(true)` handles going home
 * directly so `onUserLeaveHint` must not call `enterPictureInPictureMode`.
 */
internal fun shouldEnterPipOnUserLeaveHint(
    sdkInt: Int,
    eligible: Boolean,
    alreadyInPip: Boolean,
): Boolean = sdkInt in Build.VERSION_CODES.O until Build.VERSION_CODES.S && eligible && !alreadyInPip

/**
 * Android signals that the user closed (dismissed) the floating PiP window by moving the activity to
 * `CREATED` (calling `onStop`) before dispatching `onPictureInPictureModeChanged(false)`. Expanding
 * PiP back into the full player dispatches `onPictureInPictureModeChanged(false)` while the activity
 * is still at least `STARTED`.
 */
internal fun wasPipWindowDismissed(
    isInPictureInPictureMode: Boolean,
    lifecycleState: Lifecycle.State,
): Boolean = !isInPictureInPictureMode && lifecycleState == Lifecycle.State.CREATED

/**
 * Builds [PictureInPictureParams] for API 26+, guarding API 31+ options (`setAutoEnterEnabled` and
 * `setSeamlessResizeEnabled`) behind `Build.VERSION.SDK_INT >= Build.VERSION_CODES.S`.
 */
internal fun buildPictureInPictureParams(
    aspectRatio: PipAspectRatio?,
    sourceRectHint: Rect?,
    autoEnterEnabled: Boolean,
): PictureInPictureParams {
    val builder = PictureInPictureParams.Builder()
    aspectRatio?.let { builder.setAspectRatio(it.toRational()) }
    sourceRectHint?.takeIf { !it.isEmpty }?.let { builder.setSourceRectHint(it) }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        applyApi31PipOptions(builder, autoEnterEnabled)
    }
    return builder.build()
}

@RequiresApi(Build.VERSION_CODES.S)
private fun applyApi31PipOptions(
    builder: PictureInPictureParams.Builder,
    autoEnterEnabled: Boolean,
) {
    builder.setAutoEnterEnabled(autoEnterEnabled)
    builder.setSeamlessResizeEnabled(true)
}

/**
 * Bridge between [MainActivity]'s Android PiP callbacks and [PlayerScreen]'s Compose state.
 */
interface PlayerPipHost {
    /** True when the device advertises [PackageManager.FEATURE_PICTURE_IN_PICTURE]. */
    val isSupported: Boolean

    /** Current PiP window state of the host activity. */
    val inPictureInPictureMode: StateFlow<Boolean>

    /** Updates the host activity's [PictureInPictureParams] and eligibility state. */
    fun updateConfig(config: PipConfig)

    /** Enters picture-in-picture mode immediately when eligible. Returns true if entered. */
    fun enterPip(): Boolean

    /**
     * Registers [onDismissed] to run if the user closes the floating PiP window (stopping audio so
     * it never keeps playing with no way to stop it). Returns a cleanup lambda.
     */
    fun setOnDismissed(onDismissed: () -> Unit): () -> Unit

    /** No-op host used when [PlayerScreen] is mounted outside [MainActivity] (e.g. unit tests). */
    object Unsupported : PlayerPipHost {
        override val isSupported: Boolean = false
        override val inPictureInPictureMode: StateFlow<Boolean> = MutableStateFlow(false)
        override fun updateConfig(config: PipConfig) = Unit
        override fun enterPip(): Boolean = false
        override fun setOnDismissed(onDismissed: () -> Unit): () -> Unit = {}
    }
}

val LocalPlayerPipHost = staticCompositionLocalOf<PlayerPipHost> { PlayerPipHost.Unsupported }

/**
 * [PlayerPipHost] backed by an [Activity] (specifically [com.chaya.app.MainActivity]).
 */
class ActivityPlayerPipHost(
    private val activity: Activity,
) : PlayerPipHost {
    private val pipMode = MutableStateFlow(false)
    private var config: PipConfig = PipConfig.Disabled
    private var dismissHandler: (() -> Unit)? = null

    override val isSupported: Boolean
        get() = activity.packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)

    override val inPictureInPictureMode: StateFlow<Boolean> = pipMode.asStateFlow()

    override fun updateConfig(config: PipConfig) {
        this.config = config
        if (!isSupported) return
        val params = buildPictureInPictureParams(
            aspectRatio = config.aspectRatio,
            sourceRectHint = config.sourceRectHint,
            autoEnterEnabled = config.autoEnterEligible,
        )
        runCatching { activity.setPictureInPictureParams(params) }
    }

    override fun enterPip(): Boolean {
        if (!isSupported || !config.canEnterManually || activity.isInPictureInPictureMode) return false
        val params = buildPictureInPictureParams(
            aspectRatio = config.aspectRatio,
            sourceRectHint = config.sourceRectHint,
            autoEnterEnabled = config.autoEnterEligible,
        )
        return runCatching { activity.enterPictureInPictureMode(params) }.getOrDefault(false)
    }

    override fun setOnDismissed(onDismissed: () -> Unit): () -> Unit {
        dismissHandler = onDismissed
        return {
            if (dismissHandler === onDismissed) {
                dismissHandler = null
            }
        }
    }

    /** Called from [Activity.onUserLeaveHint] for API 26–30 auto-enter fallback. */
    fun onUserLeaveHint() {
        if (!isSupported) return
        if (!shouldEnterPipOnUserLeaveHint(Build.VERSION.SDK_INT, config.autoEnterEligible, activity.isInPictureInPictureMode)) {
            return
        }
        val params = buildPictureInPictureParams(
            aspectRatio = config.aspectRatio,
            sourceRectHint = config.sourceRectHint,
            autoEnterEnabled = false,
        )
        runCatching { activity.enterPictureInPictureMode(params) }
    }

    /** Called from [Activity.onCreate] and [Activity.onPictureInPictureModeChanged]. */
    fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        lifecycleState: Lifecycle.State,
    ) {
        val wasInPip = pipMode.value
        pipMode.value = isInPictureInPictureMode
        if (wasInPip && wasPipWindowDismissed(isInPictureInPictureMode, lifecycleState)) {
            dismissHandler?.invoke()
        }
    }
}
