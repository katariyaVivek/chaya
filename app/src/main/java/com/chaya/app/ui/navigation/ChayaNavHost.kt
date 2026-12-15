package com.chaya.app.ui.navigation

import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavController
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.navArgument
import com.chaya.app.ChayaApplication
import com.chaya.app.OpenedDownloads
import com.chaya.app.SharedLinks
import com.chaya.app.browser.BrowserScreen
import com.chaya.app.diagnostics.DiagnosticsScreen
import com.chaya.app.downloads.DownloadsScreen
import com.chaya.app.history.BookmarksScreen
import com.chaya.app.history.HistoryScreen
import com.chaya.app.history.PagesToOpen
import com.chaya.app.library.playsInChaya
import com.chaya.app.home.HomeScreen
import com.chaya.app.home.Place
import com.chaya.app.home.PlaceStep
import com.chaya.app.settings.SettingsScreen
import com.chaya.app.ui.player.PlayerScreen
import com.chaya.app.ui.theme.ChayaMotion

/** Fade-through transitions: soft rise + scale on enter, quick fade on exit. */
private fun <T> enterTween() = tween<T>(ChayaMotion.DurationMedium, easing = ChayaMotion.EasingStandard)
private fun exitTween() = tween<Float>(ChayaMotion.DurationShort, easing = ChayaMotion.EasingExit)

/** The screen each of Chaya's places is. */
private val Place.route: String
    get() = when (this) {
        Place.HOME -> Screen.Home.route
        Place.BROWSE -> Screen.Browser.route
        Place.LIBRARY -> Screen.Downloads.route
    }

/**
 * Brings [place] forward (Stage): Home first; Browse over it; the Library over the browser's page when the browser is
 * open, so Back from it is that page, else over Home. Which is shown is the back stack's top, never a flag kept beside
 * it.
 */
internal fun NavController.goTo(place: Place) {
    fun onStack(route: String) = runCatching { getBackStackEntry(route) }.isSuccess
    val route = place.route
    when (PlaceStep.of(shown = currentDestination?.route == route, onStack = onStack(route))) {
        PlaceStep.STAY -> Unit
        PlaceStep.GO_BACK -> popBackStack(route, inclusive = false)
        PlaceStep.OPEN -> navigate(route) {
            popUpTo(place.opensOver(browseOpen = onStack(Screen.Browser.route)).route)
            launchSingleTop = true
        }
    }
}

@Composable
fun ChayaNavHost(navController: NavHostController) {
    fun go(place: Place) = navController.goTo(place)

    // The browser's page state lives as long as the activity, not its screen: the screen leaves the back stack when
    // Home is brought forward, and a state made afresh on its return would show the start page over the page the tab
    // still holds, and then save that tab as empty. Its tabs live in WebViewHolder for the same reason.
    val activityOwner = checkNotNull(LocalViewModelStoreOwner.current) { "Chaya's screens need a ViewModelStoreOwner" }

    // A link shared to Chaya is opened by the browser; brought forward, or opened, whatever is showing. The browser's
    // pages live in WebViewHolder, not on its screen, so they are as they were left.
    val sharedLink by SharedLinks.pending.collectAsState()
    LaunchedEffect(sharedLink) {
        if (sharedLink != null) go(Place.BROWSE)
    }
    // A page picked on the History or Bookmarks screen, or what was copied, from the bar's Paste a link on Home or in
    // the Library, is opened by the browser too.
    val pageToOpen by PagesToOpen.pending.collectAsState()
    LaunchedEffect(pageToOpen) {
        if (pageToOpen != null) go(Place.BROWSE)
    }

    // A "Download complete" notification tapped: a video or a sound plays, anything else (a picture, an archive) is
    // shown in the Library.
    val app = LocalContext.current.applicationContext as ChayaApplication
    val openedDownload by OpenedDownloads.pending.collectAsState()
    LaunchedEffect(openedDownload) {
        val id = openedDownload ?: return@LaunchedEffect
        OpenedDownloads.consume(id)
        val task = app.downloadManager.downloads.value.firstOrNull { it.id == id }
        if (task != null && playsInChaya(task)) navController.navigate(Screen.playerRoute(id)) else go(Place.LIBRARY)
    }

    NavHost(
        navController = navController,
        startDestination = Screen.Home.route,
        enterTransition = {
            fadeIn(enterTween()) + scaleIn(initialScale = 0.965f, animationSpec = enterTween())
        },
        exitTransition = { fadeOut(exitTween()) },
        popEnterTransition = {
            fadeIn(enterTween()) + scaleIn(initialScale = 0.965f, animationSpec = enterTween())
        },
        popExitTransition = { fadeOut(exitTween()) }
    ) {
        composable(Screen.Home.route) {
            HomeScreen(
                onPlace = ::go,
                onPlay = { taskId -> navController.navigate(Screen.playerRoute(taskId)) },
                onOpenSettings = { navController.navigate(Screen.Settings.route) { launchSingleTop = true } },
            )
        }
        composable(Screen.Browser.route) {
            BrowserScreen(
                // The bar's Home and Library are places, as on Home and in the Library; the tabs stay as they were
                onPlace = ::go,
                onNavigateToHistory = { navController.navigate(Screen.History.route) },
                onNavigateToBookmarks = { navController.navigate(Screen.Bookmarks.route) },
                onOpenAiModel = { navController.navigate(Screen.AiModel.route) },
                viewModel = viewModel(viewModelStoreOwner = activityOwner),
            )
        }
        composable(Screen.Downloads.route) {
            DownloadsScreen(
                onPlay = { taskId ->
                    navController.navigate(Screen.playerRoute(taskId))
                },
                onPlayAt = { taskId, atMs -> navController.navigate(Screen.playerRoute(taskId, atMs)) },
                onPlace = ::go,
                onOpenSettings = { navController.navigate(Screen.Settings.route) { launchSingleTop = true } },
            )
        }
        composable(Screen.Settings.route) {
            val themeSettings = (LocalContext.current.applicationContext as ChayaApplication).themeSettings
            val themeMode by themeSettings.mode.collectAsState()
            SettingsScreen(
                onNavigateBack = { navController.popBackStack() },
                onOpenAiModel = { navController.navigate(Screen.AiModel.route) },
                onOpenDiagnostics = { navController.navigate(Screen.Diagnostics.route) },
                themeMode = themeMode,
                onThemeModeChange = themeSettings::set,
            )
        }
        composable(
            route = Screen.Player.route,
            arguments = listOf(
                navArgument(Screen.PLAYER_ARGS) { type = NavType.LongType },
                navArgument(Screen.PLAYER_AT) {
                    type = NavType.LongType
                    defaultValue = -1L
                },
            )
        ) { backStackEntry ->
            val taskId = backStackEntry.arguments?.getLong(Screen.PLAYER_ARGS) ?: -1L
            val at = backStackEntry.arguments?.getLong(Screen.PLAYER_AT)?.takeIf { it >= 0 }
            PlayerScreen(
                taskId = taskId,
                startAtMs = at,
                onNavigateBack = { navController.popBackStack() },
                onOpenAiModel = { navController.navigate(Screen.AiModel.route) },
            )
        }
        composable(Screen.Diagnostics.route) {
            DiagnosticsScreen(onNavigateBack = { navController.popBackStack() })
        }
        composable(Screen.History.route) {
            HistoryScreen(onNavigateBack = { navController.popBackStack() }, onOpen = PagesToOpen::open)
        }
        composable(Screen.AiModel.route) {
            com.chaya.app.ai.AiModelScreen(onNavigateBack = { navController.popBackStack() })
        }
        composable(Screen.Bookmarks.route) {
            BookmarksScreen(onNavigateBack = { navController.popBackStack() }, onOpen = PagesToOpen::open)
        }
    }
}
