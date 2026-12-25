package com.chaya.app.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalDensity

/** Text from half as large again: where what stood side by side goes one under another, so words are not cut off. */
private const val LARGE_TEXT = 1.5f

/** Whether the person has the phone's text set large ([LARGE_TEXT]). */
@Composable
fun isLargeText(): Boolean = LocalDensity.current.fontScale >= LARGE_TEXT
