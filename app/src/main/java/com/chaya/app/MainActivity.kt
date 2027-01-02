package com.chaya.app

import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.chaya.app.browser.webSearchOf
import com.chaya.app.history.PagesToOpen
import com.chaya.app.ui.navigation.ChayaNavHost
import com.chaya.app.ui.navigation.Screen
import com.chaya.app.ui.player.ActivityPlayerPipHost
import com.chaya.app.ui.player.LocalPlayerPipHost
import com.chaya.app.ui.player.PipConfig
import com.chaya.app.ui.theme.ChayaTheme

class MainActivity : ComponentActivity() {
    internal val pipHost: ActivityPlayerPipHost by lazy { ActivityPlayerPipHost(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        pipHost.onPictureInPictureModeChanged(isInPictureInPictureMode, lifecycle.currentState)
        // Not again after a rotation: the same share would open its sheet a second time.
        if (savedInstanceState == null) {
            takeSharedLink(intent)
            takeOpenedDownload(intent)
        }
        val app = application as ChayaApplication
        app.checkEngineSoon()
        app.checkAppUpdateSoon()
        setContent {
            val mode by (application as ChayaApplication).themeSettings.mode.collectAsState()
            val dark = mode.isDark(isSystemInDarkTheme())
            val navController = rememberNavController()
            // The player and picture viewer are dark in either theme: their picture is the light
            val route = navController.currentBackStackEntryAsState().value?.destination?.route
            val darkBars = dark || Screen.usesDarkBars(route)
            // The bars' icons follow the app's choice, not the phone's, or they vanish on a light screen.
            DisposableEffect(darkBars) {
                enableEdgeToEdge(
                    statusBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT) { darkBars },
                    navigationBarStyle = SystemBarStyle.auto(LIGHT_SCRIM, DARK_SCRIM) { darkBars },
                )
                onDispose {}
            }
            DisposableEffect(route) {
                if (route != Screen.Player.route) {
                    pipHost.updateConfig(PipConfig.Disabled)
                }
                onDispose {}
            }
            CompositionLocalProvider(LocalPlayerPipHost provides pipHost) {
                ChayaTheme(darkTheme = dark) {
                    ChayaNavHost(navController = navController)
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        (application as ChayaApplication).resumeSpeech()
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        pipHost.onUserLeaveHint()
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration,
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        pipHost.onPictureInPictureModeChanged(isInPictureInPictureMode, lifecycle.currentState)
    }

    /** A share arriving while Chaya is already open (the activity is single-task). */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        takeSharedLink(intent)
        takeOpenedDownload(intent)
    }

    /**
     * A page's *Web search* on chosen words searches in a new tab here, not in Google's app: WebView starts it through
     * this activity, its context. Every other intent goes on as asked.
     */
    override fun startActivity(intent: Intent, options: Bundle?) {
        val words = webSearchOf(intent)
        if (words != null) PagesToOpen.openInNewTab(words) else super.startActivity(intent, options)
    }

    private companion object {
        // The same scrims enableEdgeToEdge() uses by default for three-button navigation.
        val LIGHT_SCRIM = Color.argb(0xe6, 0xFF, 0xFF, 0xFF)
        val DARK_SCRIM = Color.argb(0x80, 0x1b, 0x1b, 0x1b)
    }

    /** "Share > Chaya" from another app hands over text, usually with a link in it. */
    /** A "Download complete" notification tapped: its download is opened once the screens are up. */
    private fun takeOpenedDownload(intent: Intent?) {
        val id = intent?.getLongExtra(OpenedDownloads.EXTRA_DOWNLOAD_ID, -1L) ?: return
        if (id >= 0) OpenedDownloads.offer(id)
    }

    private fun takeSharedLink(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND && intent.type?.startsWith("text/") == true) {
            intent.getStringExtra(Intent.EXTRA_TEXT)?.let(SharedLinks::offer)
        }
    }
}
