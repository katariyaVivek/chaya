package com.chaya.app.ui.navigation

import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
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
import com.chaya.app.download.DownloadTask
import com.chaya.app.downloads.DownloadsScreen
import com.chaya.app.downloads.DownloadsViewModel
import com.chaya.app.filesearch.FileSearchScreen
import com.chaya.app.history.BookmarksScreen
import com.chaya.app.history.HistoryScreen
import com.chaya.app.history.PagesToOpen
import com.chaya.app.home.HomeScreen
import com.chaya.app.home.Place
import com.chaya.app.home.PlaceStep
import com.chaya.app.library.FileToOpen
import com.chaya.app.library.PictureViewerRoute
import com.chaya.app.library.SavedOpenTarget
import com.chaya.app.library.ZipViewerRoute
import com.chaya.app.library.openTargetOf
import com.chaya.app.library.rememberCarefulOpener
import com.chaya.app.settings.SettingsScreen
import com.chaya.app.supercut.SUPERCUT_ROUTE
import com.chaya.app.supercut.SupercutScreen
import com.chaya.app.supercut.SupercutToOpen
import com.chaya.app.ui.player.PlayerScreen
import com.chaya.app.ui.theme.ChayaMotion
import com.chaya.app.ui.theme.LocalReducedMotion
import com.chaya.app.ui.theme.PlayerBackdrop
import kotlinx.coroutines.flow.StateFlow

/** Fade-through transitions: soft rise + scale on enter, quick fade on exit. */
private fun <T> enterTween() = tween<T>(ChayaMotion.DurationMedium, easing = ChayaMotion.EasingStandard)
private fun exitTween() = tween<Float>(ChayaMotion.DurationShort, easing = ChayaMotion.EasingExit)

internal fun chayaNavEnterTransition(reducedMotion: Boolean, toPlayer: Boolean = false): EnterTransition =
    // The player's picture comes from the card tapped; the screen growing as well would pull it off its way
    if (reducedMotion || toPlayer) fadeIn(enterTween())
    else fadeIn(enterTween()) + scaleIn(initialScale = 0.965f, animationSpec = enterTween())

/**
 * Going back, the screen under is there already, whole and in its place, and what covered it fades. Growing into place
 * as a new screen does, it had the player's black showing round its edges.
 */
internal val chayaNavPopEnterTransition: EnterTransition = EnterTransition.None

internal fun chayaNavExitTransition(): ExitTransition = fadeOut(exitTween())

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
 * it. The browser opened from *Find files* opens over it, keeping the results as they were for Back.
 */
internal fun NavController.goTo(place: Place) {
    fun onStack(route: String) = runCatching { getBackStackEntry(route) }.isSuccess
    val route = place.route
    if (place == Place.BROWSE && currentDestination?.route == Screen.FindFiles.route) {
        navigate(route)
        return
    }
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
internal fun PendingIntentEffects(
    navController: NavHostController,
    restored: StateFlow<Boolean> = (LocalContext.current.applicationContext as ChayaApplication).downloadManager.restored,
    downloads: StateFlow<List<DownloadTask>> = (LocalContext.current.applicationContext as ChayaApplication).downloadManager.downloads,
) {
    // A link shared to Chaya is opened by the browser; brought forward, or opened, whatever is showing. The browser's
    // pages live in WebViewHolder, not on its screen, so they are as they were left.
    val sharedLink by SharedLinks.pending.collectAsState()
    LaunchedEffect(sharedLink) {
        if (sharedLink != null) navController.goTo(Place.BROWSE)
    }
    // A page picked on the History or Bookmarks screen, or what was copied, from the bar's Paste a link on Home or in
    // the Library, is opened by the browser too.
    val pageToOpen by PagesToOpen.pending.collectAsState()
    LaunchedEffect(pageToOpen) {
        if (pageToOpen != null) navController.goTo(Place.BROWSE)
    }

    // Play all from the Library's Said in videos sheet opens the full-screen clipped playlist reel.
    val supercutToOpen by SupercutToOpen.pending.collectAsState()
    LaunchedEffect(supercutToOpen) {
        val results = supercutToOpen ?: return@LaunchedEffect
        SupercutToOpen.consume(results)
        navController.navigate(SUPERCUT_ROUTE) { launchSingleTop = true }
    }

    // A "Download complete" notification tapped: wait until stored downloads have finished restoring on cold start
    // before consuming the pending ID, then open videos in the player, pictures and ZIPs in Chaya's viewers,
    // and anything else in the Library.
    val openedDownload by OpenedDownloads.pending.collectAsState()
    val downloadsRestored by restored.collectAsState()
    LaunchedEffect(openedDownload, downloadsRestored) {
        val id = openedDownload ?: return@LaunchedEffect
        if (!downloadsRestored) return@LaunchedEffect
        OpenedDownloads.consume(id)
        val task = downloads.value.firstOrNull { it.id == id }
        when (val target = task?.let(::openTargetOf)) {
            is SavedOpenTarget.Player -> {
                val currentPlayerId = navController.currentBackStackEntry
                    ?.takeIf { it.destination.route == Screen.Player.route }
                    ?.arguments?.getLong(Screen.PLAYER_ARGS)
                if (currentPlayerId != target.taskId) {
                    navController.navigate(Screen.playerRoute(target.taskId))
                }
            }
            is SavedOpenTarget.Pictures -> navController.navigate(Screen.pictureViewerRoute(target.taskId, target.post))
            is SavedOpenTarget.Zip -> navController.navigate(Screen.zipViewerRoute(target.taskId))
            is SavedOpenTarget.External, null -> navController.goTo(Place.LIBRARY)
        }
    }
}

@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
fun ChayaNavHost(navController: NavHostController) {
    fun go(place: Place) = navController.goTo(place)

    // The browser's page state lives as long as the activity, not its screen: the screen leaves the back stack when
    // Home is brought forward, and a state made afresh on its return would show the start page over the page the tab
    // still holds, and then save that tab as empty. Its tabs live in WebViewHolder for the same reason.
    val activityOwner = checkNotNull(LocalViewModelStoreOwner.current) { "Chaya's screens need a ViewModelStoreOwner" }

    val app = LocalContext.current.applicationContext as ChayaApplication
    PendingIntentEffects(navController = navController)

    val reducedMotion = LocalReducedMotion.current
    CoverFlights {
        NavHost(
            navController = navController,
            startDestination = Screen.Home.route,
            enterTransition = { chayaNavEnterTransition(reducedMotion, toPlayer = targetState.destination.route == Screen.Player.route) },
            exitTransition = { chayaNavExitTransition() },
            popEnterTransition = { chayaNavPopEnterTransition },
            popExitTransition = { chayaNavExitTransition() }
        ) {
            composable(Screen.Home.route) {
                CoversOf(Screen.Home.route, this) {
                    HomeScreen(
                        onPlace = ::go,
                        onPlay = { taskId -> navController.navigate(Screen.playerRoute(taskId)) },
                        onViewPictures = { taskId, post -> navController.navigate(Screen.pictureViewerRoute(taskId, post)) },
                        onOpenZip = { taskId -> navController.navigate(Screen.zipViewerRoute(taskId)) },
                        onOpenSettings = { navController.navigate(Screen.Settings.route) { launchSingleTop = true } },
                    )
                }
            }
            composable(Screen.Browser.route) {
                BrowserScreen(
                    // The bar's Home and Library are places, as on Home and in the Library; the tabs stay as they were
                    onPlace = ::go,
                    onNavigateToHistory = { navController.navigate(Screen.History.route) },
                    onNavigateToBookmarks = { navController.navigate(Screen.Bookmarks.route) },
                    onFindFiles = { words -> navController.navigate(Screen.findFilesRoute(words)) { launchSingleTop = true } },
                    openedOverResults = { navController.previousBackStackEntry?.destination?.route == Screen.FindFiles.route },
                    onBackToResults = { navController.popBackStack() },
                    onOpenAiModel = { navController.navigate(Screen.AiModel.route) },
                    viewModel = viewModel(viewModelStoreOwner = activityOwner),
                )
            }
            composable(Screen.Downloads.route) {
                CoversOf(Screen.Downloads.route, this) {
                    DownloadsScreen(
                        onPlay = { taskId ->
                            navController.navigate(Screen.playerRoute(taskId))
                        },
                        onPlayAt = { taskId, atMs -> navController.navigate(Screen.playerRoute(taskId, atMs)) },
                        onViewPictures = { taskId, post -> navController.navigate(Screen.pictureViewerRoute(taskId, post)) },
                        onOpenZip = { taskId -> navController.navigate(Screen.zipViewerRoute(taskId)) },
                        onPlace = ::go,
                        onOpenSettings = { navController.navigate(Screen.Settings.route) { launchSingleTop = true } },
                    )
                }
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
                // The player looks its video up once, so it waits for the stored downloads: brought back after Android
                // closed the app, it would otherwise find none and close.
                val restored by app.downloadManager.restored.collectAsState()
                if (!restored) {
                    Box(modifier = Modifier.fillMaxSize().background(PlayerBackdrop))
                } else {
                    val openedFrom = remember { navController.previousBackStackEntry?.destination?.route }
                    CoversOf(openedFrom, this) {
                        PlayerScreen(
                            taskId = taskId,
                            startAtMs = at,
                            onNavigateBack = { navController.popBackStack() },
                            onOpenAiModel = { navController.navigate(Screen.AiModel.route) },
                        )
                    }
                }
            }
            composable(
                route = Screen.PictureViewer.route,
                arguments = listOf(
                    navArgument(Screen.VIEWER_TASK_ID) { type = NavType.LongType },
                    navArgument(Screen.VIEWER_MODE) {
                        type = NavType.StringType
                        defaultValue = PictureViewerMode.SINGLE.arg
                    },
                    navArgument(Screen.VIEWER_INDEX) {
                        type = NavType.IntType
                        defaultValue = 0
                    },
                ),
            ) { backStackEntry ->
                val taskId = backStackEntry.arguments?.getLong(Screen.VIEWER_TASK_ID) ?: -1L
                val mode = PictureViewerMode.fromArg(backStackEntry.arguments?.getString(Screen.VIEWER_MODE))
                val index = backStackEntry.arguments?.getInt(Screen.VIEWER_INDEX) ?: 0
                val downloadsViewModel: DownloadsViewModel = viewModel(viewModelStoreOwner = activityOwner)
                val tasks by app.downloadManager.downloads.collectAsState()
                val restored by app.downloadManager.restored.collectAsState()
                val openCarefully = rememberCarefulOpener()
                PictureViewerRoute(
                    taskId = taskId,
                    mode = mode,
                    startIndex = index,
                    tasks = tasks.takeIf { restored },
                    files = app.libraryFiles,
                    onClose = { navController.popBackStack() },
                    onPlay = { id -> navController.navigate(Screen.playerRoute(id)) },
                    onOpenExternal = { task, onError -> openCarefully(FileToOpen(task)) { downloadsViewModel.open(task, onError) } },
                    onShareTasks = { chosen, onError -> downloadsViewModel.share(chosen, onError) },
                    onShareFile = { file, mime, onError -> downloadsViewModel.shareFile(file, mime, onError) },
                    onSaveFile = { file, name, mime, onMessage -> downloadsViewModel.saveFile(file, name, mime, onMessage) },
                )
            }
            composable(
                route = Screen.ZipViewer.route,
                arguments = listOf(
                    navArgument(Screen.VIEWER_TASK_ID) { type = NavType.LongType },
                ),
            ) { backStackEntry ->
                val taskId = backStackEntry.arguments?.getLong(Screen.VIEWER_TASK_ID) ?: -1L
                val downloadsViewModel: DownloadsViewModel = viewModel(viewModelStoreOwner = activityOwner)
                val tasks by app.downloadManager.downloads.collectAsState()
                val restored by app.downloadManager.restored.collectAsState()
                val openCarefully = rememberCarefulOpener()
                ZipViewerRoute(
                    taskId = taskId,
                    tasks = tasks.takeIf { restored },
                    files = app.libraryFiles,
                    onClose = { navController.popBackStack() },
                    onOpenPicture = { zipId, index -> navController.navigate(Screen.zipPictureRoute(zipId, index)) },
                    onOpenFile = { name, file, mime, onError -> openCarefully(FileToOpen(name, mime, file)) { downloadsViewModel.openFile(file, mime, onError) } },
                    onShareFile = { file, mime, onError -> downloadsViewModel.shareFile(file, mime, onError) },
                    onSaveFile = { file, name, mime, onMessage -> downloadsViewModel.saveFile(file, name, mime, onMessage) },
                )
            }
            composable(Screen.Diagnostics.route) {
                DiagnosticsScreen(onNavigateBack = { navController.popBackStack() })
            }
            composable(Screen.History.route) {
                HistoryScreen(onNavigateBack = { navController.popBackStack() }, onOpen = PagesToOpen::open)
            }
            composable(
                route = Screen.FindFiles.route,
                arguments = listOf(
                    navArgument(Screen.FIND_WORDS) {
                        type = NavType.StringType
                        defaultValue = ""
                    },
                ),
            ) { backStackEntry ->
                FileSearchScreen(
                    words = backStackEntry.arguments?.getString(Screen.FIND_WORDS).orEmpty(),
                    onNavigateBack = { navController.popBackStack() },
                    onOpenPage = PagesToOpen::openInNewTab,
                    onOpenAiModel = { navController.navigate(Screen.AiModel.route) },
                    // The search is this entry's own: another Find files, opened from a result's page, can be over it
                    sites = viewModel(viewModelStoreOwner = activityOwner),
                )
            }
            composable(Screen.AiModel.route) {
                com.chaya.app.ai.AiModelScreen(onNavigateBack = { navController.popBackStack() })
            }
            composable(Screen.Bookmarks.route) {
                BookmarksScreen(onNavigateBack = { navController.popBackStack() }, onOpen = PagesToOpen::open)
            }
            composable(SUPERCUT_ROUTE) {
                SupercutScreen(
                    onClose = { navController.popBackStack() },
                    onOpenVideo = { taskId, atMs -> navController.navigate(Screen.playerRoute(taskId, atMs)) },
                )
            }
        }
    }
}
