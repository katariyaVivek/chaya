package com.chaya.app.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import com.chaya.app.browser.addressBarContainerColor
import com.chaya.app.browser.addressBarPlaceholderColor
import com.chaya.app.download.DownloadState
import com.chaya.app.downloads.stateDotColor
import com.chaya.app.home.CardGround
import com.chaya.app.home.CardQuiet
import com.chaya.app.home.CardWords
import com.chaya.app.home.DECK_TEXT_SCRIM_ALPHA
import com.chaya.app.home.DeckProgressTrack
import com.chaya.app.home.SoundGrounds
import com.chaya.app.home.groundOf
import com.chaya.app.library.VIEWER_COUNTER_ALPHA
import com.chaya.app.library.VIEWER_TOP_BAR_SCRIM_ALPHA
import com.chaya.app.ui.player.PLAYING_TRANSLATED_LINE_ALPHA
import com.chaya.app.ui.player.TRANSLATED_LINE_ALPHA
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Stage's palette on the phone (Color.kt, Theme.kt): every text colour readable on the grounds it is set on (WCAG AA,
 * 4.5:1), the one strong control in ink, and Stage's amber kept as a signal, the same as Chaya for Windows has it.
 */
class StagePaletteTest {

    private fun luminance(c: Color): Double {
        fun channel(v: Float): Double = if (v <= 0.04045f) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
        return 0.2126 * channel(c.red) + 0.7152 * channel(c.green) + 0.0722 * channel(c.blue)
    }

    private fun compositeOver(foreground: Color, background: Color): Color {
        val fa = foreground.alpha
        val ba = background.alpha
        val outA = fa + ba * (1f - fa)
        if (outA == 0f) return Color.Transparent
        return Color(
            red = (foreground.red * fa + background.red * ba * (1f - fa)) / outA,
            green = (foreground.green * fa + background.green * ba * (1f - fa)) / outA,
            blue = (foreground.blue * fa + background.blue * ba * (1f - fa)) / outA,
            alpha = outA,
        )
    }

    private fun contrast(a: Color, b: Color): Double {
        val la = luminance(a)
        val lb = luminance(b)
        return (max(la, lb) + 0.05) / (min(la, lb) + 0.05)
    }

    private fun assertReadable(what: String, text: Color, ground: Color, at: Double = 4.5) {
        val effective = if (text.alpha < 1f) compositeOver(text, ground) else text
        val ratio = contrast(effective, ground)
        assertTrue("$what: %.2f:1, wanted %.1f:1".format(ratio, at), ratio >= at)
    }

    private fun assertTextReadable(name: String, s: ColorScheme) {
        for ((groundName, ground) in listOf(
            "background" to s.background,
            "surface" to s.surface,
            "surfaceContainerLow" to s.surfaceContainerLow,
            "surfaceContainer" to s.surfaceContainer,
            "surfaceContainerHigh" to s.surfaceContainerHigh,
        )) {
            assertReadable("$name onSurface on $groundName", s.onSurface, ground, at = 7.0)
            assertReadable("$name onSurfaceVariant on $groundName", s.onSurfaceVariant, ground)
        }
        assertReadable("$name onPrimary on primary", s.onPrimary, s.primary, at = 7.0)
        assertReadable("$name onPrimaryContainer on primaryContainer", s.onPrimaryContainer, s.primaryContainer)
        assertReadable("$name onSecondaryContainer", s.onSecondaryContainer, s.secondaryContainer)
        assertReadable("$name onTertiary on tertiary", s.onTertiary, s.tertiary)
        assertReadable("$name onTertiaryContainer", s.onTertiaryContainer, s.tertiaryContainer)
        assertReadable("$name onError on error", s.onError, s.error)
        // An audio file's icon is drawn in tertiary on the ground
        assertReadable("$name tertiary on background", s.tertiary, s.background, at = 3.0)
    }

    @Test
    fun `Day and Night keep every text colour readable on the grounds it is set on`() {
        assertTextReadable("Day", LightColorScheme)
        assertTextReadable("Night", DarkColorScheme)
    }

    @Test
    fun `PictureViewer top bar title and counter stay readable over bright and dark images`() {
        for ((imageName, imageColor) in listOf("white" to Color.White, "black" to Color.Black)) {
            val scrim = compositeOver(Color.Black.copy(alpha = VIEWER_TOP_BAR_SCRIM_ALPHA), imageColor)
            assertReadable("PictureViewer title over $imageName", Color.White, scrim)
            assertReadable(
                "PictureViewer counter over $imageName",
                Color.White.copy(alpha = VIEWER_COUNTER_ALPHA),
                scrim,
            )
        }
    }

    @Test
    fun `DownloadsScreen status dots meet non-text contrast for every state in Day and Night`() {
        val dayExtended = ChayaExtendedColors(SuccessLight, SuccessContainerLight, OnSuccessContainerLight, PlayerBackdrop)
        val nightExtended = ChayaExtendedColors(SuccessDark, SuccessContainerDark, OnSuccessContainerDark, PlayerBackdrop)
        for ((themeName, scheme, extended) in listOf(
            Triple("Day", LightColorScheme, dayExtended),
            Triple("Night", DarkColorScheme, nightExtended),
        )) {
            for (state in DownloadState.entries) {
                val dot = stateDotColor(state, scheme, extended)
                assertReadable("$themeName $state dot on surface", dot, scheme.surface, at = 3.0)
            }
        }
    }

    @Test
    fun `Transcript translated lines stay readable on every row background`() {
        assertTrue("Non-playing translation stays dimmer than original", TRANSLATED_LINE_ALPHA < 1f)
        assertTrue("Playing translation stays dimmer than original", PLAYING_TRANSLATED_LINE_ALPHA < 1f)
        for ((groundName, ground) in listOf(
            "NightGround" to NightGround,
            "NightContainer" to NightContainer,
            "NightOutlineVariant" to NightOutlineVariant,
        )) {
            assertReadable(
                "Non-playing translated line on $groundName",
                NightMuted.copy(alpha = TRANSLATED_LINE_ALPHA),
                ground,
            )
            assertReadable(
                "Playing translated line on $groundName",
                NightInk.copy(alpha = PLAYING_TRANSLATED_LINE_ALPHA),
                ground,
            )
        }
    }

    @Test
    fun `the strong control is ink, the text colour itself, not a hue`() {
        assertEquals(LightColorScheme.onSurface, LightColorScheme.primary)
        assertEquals(DarkColorScheme.onSurface, DarkColorScheme.primary)
        assertEquals(LightColorScheme.background, LightColorScheme.onPrimary)
        assertEquals(DarkColorScheme.background, DarkColorScheme.onPrimary)
    }

    @Test
    fun `Stage's amber is the mark's light, the same in both themes, and too pale to be text by day`() {
        assertEquals(Color(0xFFF2B25A), StageAmber)
        assertEquals(Color(0xFFB9792F), StageAmberShadow)
        // The twin is always the darker sun, as a shadow is
        assertTrue(luminance(StageAmberShadow) < luminance(StageAmber))
        // Why it is a signal only: on Day's ground it would fail as text
        assertTrue(contrast(StageAmber, LightColorScheme.background) < 3.0)
        assertEquals(StageAmber, ChayaExtendedColors(Color.Unspecified, Color.Unspecified, Color.Unspecified, Color.Unspecified).signal)
    }

    @Test
    fun `AddressBar placeholder and text stay readable in Day and Night when focused and unfocused`() {
        for ((themeName, scheme) in listOf(
            "Day" to LightColorScheme,
            "Night" to DarkColorScheme,
        )) {
            for (focused in listOf(false, true)) {
                val stateName = if (focused) "focused" else "unfocused"
                val container = addressBarContainerColor(scheme, focused)
                val placeholder = addressBarPlaceholderColor(scheme, focused)
                assertReadable(
                    "$themeName AddressBar $stateName placeholder on container",
                    placeholder,
                    container,
                )
                assertReadable(
                    "$themeName AddressBar $stateName text on container",
                    scheme.onSurface,
                    container,
                    at = 7.0,
                )
            }
        }
    }

    @Test
    fun `Day and Night signal and signalOnPrimary meet non-text contrast across grounds and tracks`() {
        for ((themeName, scheme, extended) in listOf(
            Triple("Day", LightColorScheme, LightExtendedColors),
            Triple("Night", DarkColorScheme, DarkExtendedColors),
        )) {
            assertReadable(
                "$themeName signalOnPrimary on primary",
                extended.signalOnPrimary,
                scheme.primary,
                at = 3.0,
            )
            for ((surfaceName, surface) in listOf(
                "background" to scheme.background,
                "surface" to scheme.surface,
                "surfaceContainer" to scheme.surfaceContainer,
                "surfaceContainerHighest" to scheme.surfaceContainerHighest,
                "primaryContainer" to scheme.primaryContainer,
                "outlineVariant" to scheme.outlineVariant,
            )) {
                assertReadable(
                    "$themeName signal on $surfaceName",
                    extended.signal,
                    surface,
                    at = 3.0,
                )
            }
        }
        assertEquals(DayAmberDeep, LightExtendedColors.signal)
        assertEquals(StageAmber, DarkExtendedColors.signal)
        assertEquals(StageAmber, LightExtendedColors.signalOnPrimary)
        assertEquals(DayAmberDeep, DarkExtendedColors.signalOnPrimary)
    }

    private fun deckGrounds(): List<Pair<String, Color>> = buildList {
        add("CardGround" to CardGround)
        SoundGrounds.forEachIndexed { index, color -> add("SoundGrounds[$index]" to color) }
        add("CoverLooks.groundOf(white)" to groundOf(intArrayOf(0xFFFFFF)))
        add("CoverLooks.groundOf(red)" to groundOf(intArrayOf(0xFF0000)))
        add("CoverLooks.groundOf(green)" to groundOf(intArrayOf(0x00FF00)))
        add("CoverLooks.groundOf(blue)" to groundOf(intArrayOf(0x0000FF)))
        add("DARK_ENOUGH limit (#454545)" to Color(0xFF454545))
    }

    @Test
    fun `Home deck card words and quiet label stay readable over a white tall cover on every ground`() {
        for ((name, ground) in deckGrounds()) {
            val effectiveGround = compositeOver(ground.copy(alpha = DECK_TEXT_SCRIM_ALPHA), Color.White)
            assertReadable("DeckCard CardWords on $name over white", CardWords, effectiveGround, at = 9.0)
            assertReadable("DeckCard CardQuiet on $name over white", CardQuiet, effectiveGround, at = 4.5)
        }
    }

    @Test
    fun `Home deck progress track meets non-text contrast against every ground and filled progress`() {
        for ((name, ground) in deckGrounds()) {
            assertReadable("DeckProgressTrack on $name", DeckProgressTrack, ground, at = 3.0)
        }
        assertReadable("DeckCard CardWords on DeckProgressTrack", CardWords, DeckProgressTrack, at = 3.0)
    }
}
