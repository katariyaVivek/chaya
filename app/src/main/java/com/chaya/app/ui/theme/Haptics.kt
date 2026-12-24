package com.chaya.app.ui.theme

import android.os.Build
import android.view.HapticFeedbackConstants
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalView

/**
 * What Chaya lets a hand feel, and it is only two things: that a save was taken, and that a long press took hold. The
 * phone's own touch feedback setting turns both off.
 */
class ChayaHaptics internal constructor(private val feel: (Int) -> Unit) {
    fun saved() = feel(SAVED)
    fun held() = feel(HapticFeedbackConstants.LONG_PRESS)

    internal companion object {
        /** Android's own "that worked" from Android 11; before it, the click of a menu opened by a button. */
        val SAVED = if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.CONTEXT_CLICK
    }
}

@Composable
fun rememberHaptics(): ChayaHaptics {
    val view = LocalView.current
    return remember(view) { ChayaHaptics { view.performHapticFeedback(it) } }
}
