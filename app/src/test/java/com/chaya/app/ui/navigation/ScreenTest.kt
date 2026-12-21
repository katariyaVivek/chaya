package com.chaya.app.ui.navigation

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Navigation routes and system-bar rules for Chaya's built-in media viewers. */
class ScreenTest {
    @Test
    fun `the player opens where the video was left, or at a time`() {
        assertEquals("player/12", Screen.playerRoute(12))
        assertEquals("player/12?at=5000", Screen.playerRoute(12, 5000))
        assertEquals("player/{taskId}?at={at}", Screen.Player.route)
    }

    @Test
    fun `picture and ZIP viewer routes use primitive arguments`() {
        assertEquals("pictures/5?mode=single", Screen.pictureViewerRoute(5))
        assertEquals("pictures/2?mode=post", Screen.pictureViewerRoute(2, post = true))
        assertEquals("pictures/7?mode=zip&index=3", Screen.zipPictureRoute(7, 3))
        assertEquals("pictures/7?mode=zip&index=0", Screen.zipPictureRoute(7, -1))
        assertEquals("zip/7", Screen.zipViewerRoute(7))
        assertEquals("pictures/{taskId}?mode={mode}&index={index}", Screen.PictureViewer.route)
        assertEquals("zip/{taskId}", Screen.ZipViewer.route)

        assertEquals(PictureViewerMode.SINGLE, PictureViewerMode.fromArg("single"))
        assertEquals(PictureViewerMode.POST, PictureViewerMode.fromArg("post"))
        assertEquals(PictureViewerMode.ZIP, PictureViewerMode.fromArg("zip"))
        assertEquals(PictureViewerMode.SINGLE, PictureViewerMode.fromArg(null))
        assertEquals(PictureViewerMode.SINGLE, PictureViewerMode.fromArg("unknown"))
    }

    @Test
    fun `dark system bars apply to both Player and PictureViewer`() {
        assertTrue(Screen.usesDarkBars(Screen.Player.route))
        assertTrue(Screen.usesDarkBars(Screen.PictureViewer.route))
        assertFalse(Screen.usesDarkBars(Screen.ZipViewer.route))
        assertFalse(Screen.usesDarkBars(Screen.Home.route))
        assertFalse(Screen.usesDarkBars(Screen.Downloads.route))
        assertFalse(Screen.usesDarkBars(Screen.Settings.route))
        assertFalse(Screen.usesDarkBars(null))
    }

    @Test
    fun `ChayaTheme stays pure Compose with no system bar or window mutations`() {
        val themeSource = File("src/main/java/com/chaya/app/ui/theme/Theme.kt").readText()
        val forbidden = listOf(
            "enableEdgeToEdge",
            "WindowInsetsController",
            "statusBarColor",
            "navigationBarColor",
            "isAppearanceLightStatusBars",
            "isAppearanceLightNavigationBars",
            "LocalView",
        )
        for (token in forbidden) {
            assertFalse("Theme.kt must not mutate system bars ($token)", themeSource.contains(token))
        }
    }
}
