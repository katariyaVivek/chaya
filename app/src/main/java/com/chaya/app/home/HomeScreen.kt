package com.chaya.app.home

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.traversalIndex
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.viewmodel.compose.viewModel
import com.chaya.app.ChayaApplication
import com.chaya.app.R
import com.chaya.app.download.DownloadTask
import com.chaya.app.downloads.DownloadActions
import com.chaya.app.downloads.DownloadsViewModel
import com.chaya.app.downloads.rememberDeleteWithUndo
import com.chaya.app.history.PagesToOpen
import com.chaya.app.library.FileToOpen
import com.chaya.app.library.LibraryFiles
import com.chaya.app.library.SavedOpenTarget
import com.chaya.app.library.libraryItems
import com.chaya.app.library.openTargetOf
import com.chaya.app.library.rememberCarefulOpener
import com.chaya.app.ui.components.ChayaMark
import com.chaya.app.ui.components.HeaderButton
import com.chaya.app.ui.components.headingSemantics
import com.chaya.app.ui.player.Watched
import com.chaya.app.ui.theme.ChayaIcons
import com.chaya.app.ui.theme.LocalChayaColors
import com.chaya.app.ui.theme.PageMargin
import com.chaya.app.ui.theme.pressScale
import com.chaya.app.update.AppUpdateState
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.launch


/**
 * Home: a deck of saved things, one at a time ([Deck]), and over it the two suns, which carry the downloads: they follow
 * how far these are, what they saved comes out of them onto the deck, and tapped they show what is saving and what did
 * not save. At its foot, Chaya's places and a circle that pastes a link.
 */
@Composable
fun HomeScreen(
    onPlace: (Place) -> Unit,
    onPlay: (Long) -> Unit,
    onViewPictures: (Long, Boolean) -> Unit = { _, _ -> },
    onOpenZip: (Long) -> Unit = {},
    /** Chaya's settings, from the circle at the top: Home is where they are. */
    onOpenSettings: () -> Unit = {},
    viewModel: DownloadsViewModel = viewModel(),
) {
    val tasks by viewModel.downloads.collectAsState()
    val hidden by viewModel.pendingDeletes.collectAsState()
    val app = LocalContext.current.applicationContext as ChayaApplication
    val watched by app.playbackPositions.watched.collectAsState()
    val restored by app.downloadManager.restored.collectAsState()
    val updateState by app.appUpdateState.collectAsState()
    var failuresSeenAt by remember { mutableLongStateOf(viewModel.failuresSeenAt) }
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    fun message(text: String) {
        scope.launch { snackbarHostState.showSnackbar(text) }
    }

    val openCarefully = rememberCarefulOpener()
    HomeContent(
        tasks = remember(tasks, hidden) { tasks.filter { it.id !in hidden } },
        watched = watched,
        files = viewModel.files,
        restored = restored,
        onPlace = onPlace,
        actions = DownloadActions(
            pause = viewModel::pause,
            resume = viewModel::resume,
            cancel = viewModel::cancel,
            delete = rememberDeleteWithUndo(viewModel, snackbarHostState),
            open = { task -> openCarefully(FileToOpen(task)) { viewModel.open(task, ::message) } },
            play = onPlay,
            viewPictures = onViewPictures,
            openZip = onOpenZip,
            saveAsFile = viewModel::saveAsFile,
            share = { chosen -> viewModel.share(chosen, ::message) },
        ),
        onOpenSettings = onOpenSettings,
        failuresSeenAt = failuresSeenAt,
        onFailuresSeen = {
            viewModel.failuresSeenAt = System.currentTimeMillis()
            failuresSeenAt = viewModel.failuresSeenAt
        },
        snackbarHostState = snackbarHostState,
        updateState = updateState,
    )
}

@Composable
internal fun HomeContent(
    tasks: List<DownloadTask>,
    files: LibraryFiles?,
    onPlace: (Place) -> Unit,
    actions: DownloadActions,
    watched: Map<Long, Watched> = emptyMap(),
    /** The stored downloads are read: before that, an empty Home would say nothing is saved. */
    restored: Boolean = true,
    onOpenSettings: () -> Unit = {},
    failuresSeenAt: Long = 0L,
    onFailuresSeen: () -> Unit = {},
    snackbarHostState: SnackbarHostState = remember { SnackbarHostState() },
    updateState: AppUpdateState = AppUpdateState.Unknown,
) {
    val today = rememberToday()
    val zone = remember(today) { ZoneId.systemDefault() }
    val saving = remember(tasks, today, zone, failuresSeenAt) {
        SavingNow.of(tasks, today = today.atStartOfDay(zone).toInstant().toEpochMilli(), seenAt = failuresSeenAt)
    }
    var sheetOpen by rememberSaveable { mutableStateOf(false) }

    fun openTarget(target: SavedOpenTarget) {
        when (target) {
            is SavedOpenTarget.Player -> actions.play(target.taskId)
            is SavedOpenTarget.Pictures -> actions.viewPictures(target.taskId, target.post)
            is SavedOpenTarget.Zip -> actions.openZip(target.taskId)
            is SavedOpenTarget.External -> actions.open(target.task)
        }
    }

    Box(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        if (restored) {
            val items = remember(tasks) { libraryItems(tasks) }
            var deck by rememberSaveable(stateSaver = Deck.Saver) { mutableStateOf(Deck.deal(items, watched, today, zone)) }
            if (items.isEmpty()) {
                Column(
                    modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
                    // The first step stands in the middle of the page
                    verticalArrangement = Arrangement.Center,
                ) {
                    Spacer(Modifier.statusBarsPadding().height(HomeFloatClearance))
                    Welcome(onPaste = PagesToOpen::paste)
                    Spacer(Modifier.navigationBarsPadding().height(ChayaBarClearance + 16.dp))
                }
            } else {
                DeckView(
                    deck = deck,
                    items = items,
                    watched = watched,
                    today = today,
                    zone = zone,
                    files = files,
                    onDeck = { deck = it },
                    onOpen = { item -> openTarget(openTargetOf(item)) },
                    onOpenLibrary = { onPlace(Place.LIBRARY) },
                )
            }
            TopFloats(
                saving = saving,
                // Nothing saved and nothing on its way: the mark stands large on the page instead
                suns = items.isNotEmpty() || !saving.isEmpty,
                updateState = updateState,
                onOpenSaving = {
                    onFailuresSeen()
                    sheetOpen = true
                },
                onOpenSettings = onOpenSettings,
            )
        }

        // Above Chaya's bar and the phone's own navigation, so a message is never under them
        SnackbarHost(snackbarHostState, modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = ChayaBarClearance))

        ChayaBar(
            place = Place.HOME,
            middle = BarMiddle.Browse,
            action = BarAction.Paste,
            // Here the suns say how far the downloads are; one place is enough
            progress = null,
            onPlace = onPlace,
            // What was copied, in Browse: Browse in the bar's middle already goes there, so the circle pastes
            onAction = PagesToOpen::paste,
            modifier = Modifier.align(Alignment.BottomCenter),
        )
    }

    if (sheetOpen) {
        SavingSheet(
            saving = saving,
            files = files,
            actions = actions,
            onOpen = { task -> openTarget(openTargetOf(task)) },
            onOpenLibrary = { onPlace(Place.LIBRARY) },
            onDismiss = {
                // What failed while it was open was seen there too
                onFailuresSeen()
                sheetOpen = false
            },
        )
    }
}

/** Today, looked at again each time Home comes back in front: a phone left overnight has a new deck in the morning. */
@Composable
private fun rememberToday(): LocalDate {
    var today by remember { mutableStateOf(LocalDate.now()) }
    LifecycleResumeEffect(Unit) {
        today = LocalDate.now()
        onPauseOrDispose {}
    }
    return today
}

private val HomeButtonHeight = 52.dp

/** The one strong control of a page, in ink. */
@Composable
internal fun InkButton(icon: ImageVector, text: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Button(
        onClick = onClick,
        modifier = modifier.heightIn(min = HomeButtonHeight),
        shape = CircleShape,
        colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary,
        ),
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(8.dp))
        Text(text, style = MaterialTheme.typography.titleMedium)
    }
}

/**
 * With nothing saved yet: Chaya's mark, what Chaya is for, and Paste a link, named in words: the bar's circle does the
 * same, but an icon alone left people without a first step.
 */
@Composable
internal fun Welcome(onPaste: () -> Unit) {
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = PageMargin, vertical = 24.dp)) {
        // Its drawing starts an eighth of its width in: moved out by that, the sun stands on the words' own edge
        Image(
            painterResource(R.drawable.chaya_mark),
            contentDescription = "Chaya",
            modifier = Modifier.offset(x = (-6).dp).size(64.dp),
        )
        Spacer(Modifier.height(24.dp))
        Text(
            text = "Save what you watch",
            style = MaterialTheme.typography.displaySmall,
            color = MaterialTheme.colorScheme.onBackground,
            modifier = Modifier.headingSemantics(),
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = "Copy a link from YouTube, Instagram, TikTok, X or Pinterest and paste it here, or browse to " +
                "any page with a video on it.",
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(24.dp))
        InkButton(ChayaIcons.Paste, "Paste a link", onPaste)
    }
}

/** How far under the status bar the page starts, for the pieces of [TopFloats] to stand over none of it. */
internal val HomeFloatClearance = 64.dp

/** The two suns' circle, a little larger than Settings': it is what Home is about. */
private val SunsSize = 56.dp

/** Test tag for the signal dot shown on Home's Settings button when an update is available. */
internal const val HOME_SETTINGS_UPDATE_DOT_TAG = "home_settings_update_dot"

/**
 * What floats at the top of Home, each piece on its own as Chaya's bar does at its foot: the two suns in the middle and
 * Settings at the end. The suns follow the downloads, and a dot on them says one did not save; a signal dot on Settings
 * says a newer Chaya is out on GitHub.
 */
@Composable
private fun TopFloats(
    saving: SavingNow,
    suns: Boolean,
    updateState: AppUpdateState,
    onOpenSaving: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val ground = MaterialTheme.colorScheme.background
    Box(
        modifier = Modifier
            .fillMaxWidth()
            // Under the phone's clock the page fades out, so on a short screen, where it scrolls, the clock can be read
            .background(Brush.verticalGradient(0f to ground, 0.35f to ground.copy(alpha = 0.8f), 1f to ground.copy(alpha = 0f)))
            .statusBarsPadding()
            .padding(horizontal = PageMargin)
            .padding(top = 4.dp)
            .heightIn(min = SunsSize)
            // Read before the page it floats over
            .semantics {
                isTraversalGroup = true
                traversalIndex = -1f
            },
    ) {
        if (suns) {
            Box(Modifier.align(Alignment.Center).pressScale()) {
                Float {
                    Box(
                        modifier = Modifier
                            .size(SunsSize)
                            .clickable(onClickLabel = "Show what is saving", role = Role.Button, onClick = onOpenSaving)
                            .semantics { contentDescription = saving.spoken },
                        contentAlignment = Alignment.Center,
                    ) {
                        ChayaMark(saving.mark, Modifier.size(40.dp))
                    }
                }
                if (saving.unseen > 0) {
                    Box(
                        Modifier
                            .align(Alignment.TopEnd)
                            .size(14.dp)
                            .background(MaterialTheme.colorScheme.error, CircleShape)
                            .border(2.dp, MaterialTheme.colorScheme.background, CircleShape),
                    )
                }
            }
        }
        Box(Modifier.align(Alignment.CenterEnd)) {
            Float {
                HeaderButton(
                    ChayaIcons.Settings,
                    description = "Settings" + if (updateState is AppUpdateState.Available) ", Chaya ${updateState.version} available" else "",
                    onClick = onOpenSettings,
                )
            }
            if (updateState.isUpdateAvailable) {
                Box(
                    Modifier
                        .align(Alignment.TopEnd)
                        .size(12.dp)
                        .background(LocalChayaColors.current.signal, CircleShape)
                        .border(2.dp, MaterialTheme.colorScheme.background, CircleShape)
                        .testTag(HOME_SETTINGS_UPDATE_DOT_TAG),
                )
            }
        }
    }
}

/** One floating piece, as Chaya's bar is drawn. A tap on it stays on it: under it may be a video that would play. */
@Composable
private fun Float(modifier: Modifier = Modifier, content: @Composable () -> Unit) = Surface(
    shape = CircleShape,
    color = MaterialTheme.colorScheme.surfaceContainer,
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    shadowElevation = 2.dp,
    modifier = modifier,
    content = content,
)
