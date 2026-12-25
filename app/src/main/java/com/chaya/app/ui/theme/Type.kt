package com.chaya.app.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import com.chaya.app.R

/**
 * Onest (OFL, assets/licenses/OFL-Onest.txt), one file for every weight. Its *y* has the curve of the line of light in
 * Chaya's mark, so the name beside the mark needs no face of its own. Scripts it lacks come from the phone's font.
 */
@OptIn(ExperimentalTextApi::class)
internal val Onest = FontFamily(
    listOf(FontWeight.Normal, FontWeight.Medium, FontWeight.SemiBold).map { weight ->
        Font(R.font.onest, weight, variationSettings = FontVariation.Settings(FontVariation.weight(weight.weight)))
    },
)

private fun style(size: Int, line: Int, weight: FontWeight = FontWeight.Normal, tracking: TextUnit = 0.sp) =
    TextStyle(fontFamily = Onest, fontSize = size.sp, lineHeight = line.sp, fontWeight = weight, letterSpacing = tracking)

private val Display = style(28, 34, FontWeight.SemiBold, (-0.6).sp)
private val PageTitle = style(24, 30, FontWeight.SemiBold, (-0.4).sp)
private val Section = style(20, 26, FontWeight.SemiBold, (-0.3).sp)

/**
 * Six sizes for the whole app: 28, 24, 20, 16, 14 and 12, told apart by size first and weight second (DESIGN.md,
 * Typography). Every text uses one of these; `TypeScaleTest` keeps a size of its own out of the screens.
 */
val Typography = Typography(
    displayLarge = Display,
    displayMedium = Display,
    displaySmall = Display,
    headlineLarge = Display,
    headlineMedium = PageTitle,
    headlineSmall = Section,
    titleLarge = Section,
    titleMedium = style(16, 22, FontWeight.SemiBold, (-0.1).sp),
    titleSmall = style(14, 20, FontWeight.SemiBold),
    bodyLarge = style(16, 24),
    bodyMedium = style(14, 20),
    bodySmall = style(12, 16),
    labelLarge = style(14, 20, FontWeight.Medium),
    labelMedium = style(12, 16, FontWeight.Medium),
    labelSmall = style(12, 16, FontWeight.Medium),
)

/** Digits all as wide as each other, for a number that changes while it is read: a size, a speed, a time. */
val TextStyle.tabular: TextStyle get() = copy(fontFeatureSettings = "tnum")
