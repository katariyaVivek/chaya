package com.chaya.app.home

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import com.chaya.app.ui.theme.ChayaTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs
import kotlin.math.sqrt

/** Where the bar's places sit and whether their names fit, on narrow and wide phones and with large text. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w480dp-h800dp-xxhdpi")
class ChayaBarLayoutTest {

    @get:Rule
    val composeRule = createComposeRule()

    private var phoneWidth by mutableStateOf(412.dp)
    private var fontScale by mutableStateOf(1f)
    private var place by mutableStateOf(Place.HOME)
    private var tabCount by mutableStateOf(3)
    private var tabsShown by mutableStateOf(false)

    private fun show() {
        composeRule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                ChayaTheme {
                    Box(Modifier.requiredWidth(phoneWidth)) {
                        ChayaBar(
                            place = place,
                            middle = if (place == Place.BROWSE) BarMiddle.Page(true, true, tabCount, tabsShown) else BarMiddle.Browse,
                            action = BarAction.Paste,
                            progress = null,
                            onPlace = {},
                            onAction = {},
                        )
                    }
                }
            }
        }
    }

    private fun slot(description: String): DpRect =
        composeRule.onNodeWithContentDescription(description).getUnclippedBoundsInRoot()

    private fun assertDp(message: String, expected: Dp, actual: Dp) =
        assertEquals(message, expected.value, actual.value, 0.5f)

    @Test
    fun `Home and the Library grow with the phone, and the page's controls keep 48dp each`() {
        show()
        mapOf(360.dp to 56.dp, 384.dp to 68.dp, 412.dp to 80.dp, 480.dp to 80.dp).forEach { (width, expected) ->
            phoneWidth = width
            place = Place.BROWSE
            composeRule.waitForIdle()

            assertDp("Home on $width", expected, slot("Home").width)
            assertDp("Library on $width", expected, slot("Library").width)
            listOf("Back", "Forward", "Tabs (3)").forEach {
                assertTrue("$it on $width is ${slot(it).width}", slot(it).width >= 47.9.dp)
            }
        }
    }

    @Test
    fun `Home and the Library stay where they are when browsing starts`() {
        show()
        listOf(320.dp, 360.dp, 412.dp).forEach { width ->
            phoneWidth = width
            place = Place.HOME
            composeRule.waitForIdle()
            val home = slot("Home")
            val library = slot("Library")
            place = Place.BROWSE
            composeRule.waitForIdle()

            assertEquals("Home on $width", home, slot("Home"))
            assertEquals("Library on $width", library, slot("Library"))
        }
    }

    @Test
    fun `the lit place is as far from the pill's side as from its top and bottom`() {
        show()
        // The pill starts 12dp in from the phone's side; the ink circle is as tall as the pill and level with it
        val circle = slot("Paste a link")
        val home = slot("Home")

        assertDp("side", 4.dp, home.left - 12.dp)
        assertDp("top", 4.dp, home.top - circle.top)
        assertDp("bottom", 4.dp, circle.bottom - home.bottom)
    }

    @Test
    fun `no name runs into the lit place's round ends, whatever the phone's width and text size`() {
        show()
        for (width in listOf(360.dp, 412.dp)) for (scale in listOf(1f, 1.3f, 2f)) {
            phoneWidth = width
            fontScale = scale
            composeRule.waitForIdle()
            listOf("Home", "Library").forEach { assertNameInsideCurve(it, "$it on $width at text size $scale") }
        }
    }

    @Test
    fun `names follow the phone's text size while they fit, all at one size`() {
        show()
        val usual = nameSize("Library")
        fontScale = 1.3f
        composeRule.waitForIdle()

        assertEquals(usual * 1.3f, nameSize("Library"), 0.5f)
        fontScale = 2f
        composeRule.waitForIdle()
        assertEquals(nameSize("Library"), nameSize("Home"), 0.01f)
        assertEquals(nameSize("Library"), nameSize("Browse"), 0.01f)
    }

    @Test
    fun `tab count badge fits one and two digits without clipping at large font scales`() {
        show()
        phoneWidth = 360.dp
        place = Place.BROWSE
        for (scale in listOf(1f, 1.5f, 2f)) for (count in listOf(3, 50)) for (shown in listOf(false, true)) {
            fontScale = scale
            tabCount = count
            tabsShown = shown
            composeRule.waitForIdle()

            val buttonDesc = if (shown) "Back to the page" else "Tabs ($count)"
            val tabsButton = slot(buttonDesc)
            val label = "tab count $count (tabsShown=$shown) at ${scale}x"
            assertTrue("$label button width is ${tabsButton.width}", tabsButton.width >= 47.9.dp)
            listOf("Back", "Forward").forEach {
                assertTrue("$it width at ${scale}x is ${slot(it).width}", slot(it).width >= 47.9.dp)
            }

            val text = "$count"
            val layout = layoutOf(text)
            val textBounds = composeRule.onNodeWithText(text, useUnmergedTree = true).getUnclippedBoundsInRoot()
            val (wide, tall) = with(composeRule.density) {
                layout.multiParagraph.maxIntrinsicWidth.toDp() to layout.multiParagraph.height.toDp()
            }
            assertFalse("$label overflowed height: $tall in ${textBounds.height}", layout.didOverflowHeight)
            assertTrue("$label clipped horizontally: $wide in ${textBounds.width}", wide <= textBounds.width + 0.5.dp)
            assertTrue("$label clipped vertically: $tall in ${textBounds.height}", tall <= textBounds.height + 0.5.dp)
            assertTrue("$label exceeds 28dp icon box width: ${textBounds.width}", textBounds.width <= 28.dp + 0.5.dp)
            assertTrue("$label exceeds 28dp icon box height: ${textBounds.height}", textBounds.height <= 28.dp + 0.5.dp)
            assertTrue("$label extends outside Tabs button: text=$textBounds button=$tabsButton",
                textBounds.left >= tabsButton.left - 0.5.dp &&
                    textBounds.right <= tabsButton.right + 0.5.dp &&
                    textBounds.top >= tabsButton.top - 0.5.dp &&
                    textBounds.bottom <= tabsButton.bottom + 0.5.dp,
            )
        }
    }

    private fun layoutOf(name: String): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        composeRule.onNodeWithText(name, useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
        return results.single()
    }

    /** The name's size in pixels. */
    private fun nameSize(name: String): Float = layoutOf(name).layoutInput.run { with(density) { style.fontSize.toPx() } }

    /** All of the name is drawn, and its feet, where the curve closes in on it, are inside the slot's rounded shape. */
    private fun assertNameInsideCurve(name: String, message: String) {
        val layout = layoutOf(name)
        val slot = slot(name)
        val text = composeRule.onNodeWithText(name, useUnmergedTree = true).getUnclippedBoundsInRoot()
        // Measured here: hasVisualOverflow is true for any Text narrower than the room it was offered
        val (wide, tall, baseline) = with(composeRule.density) {
            Triple(layout.multiParagraph.maxIntrinsicWidth.toDp(), layout.multiParagraph.height.toDp(), text.top + layout.firstBaseline.toDp())
        }
        assertTrue("$message is cut off: $wide wide in ${text.width}", wide <= text.width + 0.5.dp)
        assertTrue("$message is cut off: $tall tall in ${text.height}", tall <= text.height + 0.5.dp)
        val radius = slot.height.value / 2
        val below = abs((baseline - slot.top).value - radius)
        val halfChord = slot.width.value / 2 - radius + sqrt(radius * radius - below * below)
        assertTrue("$message: half its width is ${wide / 2}, the curve allows $halfChord", wide.value / 2 <= halfChord)
    }
}
