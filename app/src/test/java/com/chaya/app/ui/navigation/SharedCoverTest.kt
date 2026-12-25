package com.chaya.app.ui.navigation

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.chaya.app.ui.theme.LocalReducedMotion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A saved video's picture is carried between the card tapped and the player, and between no other two screens. */
@OptIn(ExperimentalSharedTransitionApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SharedCoverTest {

    @get:Rule
    val composeRule = createComposeRule()

    /** Goes from a screen whose cards are [cardsFrom]'s to one whose picture is [pictureFrom]'s: was it carried? */
    private fun carried(cardsFrom: String?, pictureFrom: String?, reducedMotion: Boolean = false): Boolean {
        var opened by mutableStateOf(false)
        var carrying = false
        var arrived = false
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            CompositionLocalProvider(LocalReducedMotion provides reducedMotion) {
                CoverFlights {
                    val scope = this
                    AnimatedContent(opened, transitionSpec = { EnterTransition.None togetherWith ExitTransition.None }, label = "nav") { player ->
                        scope.CoversOf(if (player) pictureFrom else cardsFrom, this) {
                            Box(Modifier.fillMaxSize()) {
                                if (player) {
                                    arrived = true
                                    Box(Modifier.sharedCover(1).size(300.dp, 170.dp))
                                }
                                else Box(Modifier.offset(20.dp, 400.dp).sharedCover(1).size(150.dp, 90.dp))
                            }
                        }
                    }
                    if (isTransitionActive) carrying = true
                }
            }
        }
        composeRule.mainClock.advanceTimeBy(100)
        composeRule.runOnUiThread { opened = true }
        Snapshot.sendApplyNotifications()
        repeat(10) { composeRule.mainClock.advanceTimeByFrame() }
        assertTrue("The player is shown", arrived)
        return carrying
    }

    @Test
    fun `from the card to the player it was opened in`() = assertTrue(carried(Screen.Downloads.route, Screen.Downloads.route))

    @Test
    fun `not between Home and the Library, which both show the newest video`() =
        assertFalse(carried(Screen.Home.route, Screen.Downloads.route))

    @Test
    fun `not when the player was opened from a notification`() = assertFalse(carried(Screen.Home.route, null))

    @Test
    fun `not when the phone asks for less motion`() =
        assertFalse(carried(Screen.Home.route, Screen.Home.route, reducedMotion = true))

    /** Goes to the player and back, and gives [watch] each frame of the way back. */
    private fun goBack(card: @Composable () -> Unit, picture: @Composable () -> Unit, watch: () -> Unit) {
        lateinit var nav: NavHostController
        composeRule.setContent {
            CoverFlights {
                val scope = this
                nav = rememberNavController()
                NavHost(
                    nav,
                    startDestination = "cards",
                    enterTransition = { chayaNavEnterTransition(reducedMotion = false, toPlayer = true) },
                    exitTransition = { chayaNavExitTransition() },
                    popEnterTransition = { chayaNavPopEnterTransition },
                    popExitTransition = { chayaNavExitTransition() },
                ) {
                    composable("cards") { scope.CoversOf("cards", this) { Box(Modifier.fillMaxSize()) { card() } } }
                    composable("player") { scope.CoversOf("cards", this) { Box(Modifier.fillMaxSize()) { picture() } } }
                }
            }
        }
        composeRule.runOnUiThread { nav.navigate("player") }
        composeRule.waitForIdle()
        composeRule.mainClock.autoAdvance = false
        composeRule.runOnUiThread { nav.popBackStack() }
        Snapshot.sendApplyNotifications()
        repeat(30) {
            composeRule.mainClock.advanceTimeByFrame()
            watch()
        }
    }

    @Test
    fun `on the way back the picture arriving is the size of the one leaving, not stretched to it`() {
        var arriving = IntSize.Zero
        var leaving = IntSize.Zero
        val seen = mutableSetOf<IntSize>()
        goBack(
            card = { Box(Modifier.offset(20.dp, 300.dp).width(150.dp).sharedCover(1).coverShape { 16f / 10f }.onSizeChanged { arriving = it }) },
            picture = { Box(Modifier.sharedCover(1).size(300.dp, 169.dp).onSizeChanged { leaving = it }) },
        ) {
            if (seen.add(arriving) && seen.size in 3..8) {
                assertEquals("wide", leaving.width.toFloat(), arriving.width.toFloat(), 1f)
                assertEquals("tall", leaving.height.toFloat(), arriving.height.toFloat(), 1f)
            }
        }
        assertTrue("It got smaller a little at a time: $seen", seen.size > 8)
    }

    @Test
    fun `going back, the screen under is in its place from the first frame`() {
        val places = mutableSetOf<Rect>()
        goBack(card = { Box(Modifier.offset(20.dp, 300.dp).size(150.dp).testTag("row")) }, picture = {}) {
            composeRule.onAllNodesWithTag("row").fetchSemanticsNodes().forEach { places += it.boundsInRoot }
        }
        assertEquals("Everywhere it was seen: $places", 1, places.size)
    }
}
