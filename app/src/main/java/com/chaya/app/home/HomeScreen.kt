package com.chaya.app.home

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.traversalIndex
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import coil3.compose.AsyncImage
import com.chaya.app.ChayaApplication
import com.chaya.app.R
import com.chaya.app.download.DownloadTask
import com.chaya.app.downloads.DownloadsViewModel
import com.chaya.app.downloads.displayTitle
import com.chaya.app.history.PagesToOpen
import com.chaya.app.library.LibraryFiles
import com.chaya.app.library.LibraryItem
import com.chaya.app.library.SavedCard
import com.chaya.app.library.SavedOpenTarget
import com.chaya.app.library.openTargetOf
import com.chaya.app.library.rememberCover
import com.chaya.app.ui.components.ChayaName
import com.chaya.app.ui.components.HeaderButton
import com.chaya.app.ui.components.MinTouchTarget
import com.chaya.app.ui.components.headingSemantics
import com.chaya.app.ui.navigation.coverShape
import com.chaya.app.ui.navigation.sharedCover
import com.chaya.app.ui.player.Watched
import com.chaya.app.ui.player.clockOf
import com.chaya.app.ui.theme.ChayaIcons
import com.chaya.app.ui.theme.PageMargin
import com.chaya.app.ui.theme.tabular
import kotlinx.coroutines.launch


/**
 * Home: the newest saved video's picture with its name, Play and Share, the newest saved things in a row
 * under it, and how the downloads still going are getting on. Saved things open as the Library opens them.
 * At its foot, Chaya's places and "+" to paste a link or search.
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
    val app = LocalContext.current.applicationContext as ChayaApplication
    val watched by app.playbackPositions.watched.collectAsState()
    val shelf = remember(tasks, watched) { HomeShelf.of(tasks, watched = watched) }
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    fun message(text: String) {
        scope.launch { snackbarHostState.showSnackbar(text) }
    }

    HomeContent(
        shelf = shelf,
        files = viewModel.files,
        onPlace = onPlace,
        onPlay = onPlay,
        onViewPictures = onViewPictures,
        onOpenZip = onOpenZip,
        onOpenExternal = { task -> viewModel.open(task, ::message) },
        onShare = { task -> viewModel.share(listOf(task), ::message) },
        onOpenSettings = onOpenSettings,
        snackbarHostState = snackbarHostState,
    )
}

@Composable
internal fun HomeContent(
    shelf: HomeShelf,
    files: LibraryFiles?,
    onPlace: (Place) -> Unit,
    onPlay: (Long) -> Unit,
    onViewPictures: (Long, Boolean) -> Unit = { _, _ -> },
    onOpenZip: (Long) -> Unit = {},
    onOpenExternal: (DownloadTask) -> Unit = {},
    onShare: (DownloadTask) -> Unit = {},
    onOpenSettings: () -> Unit = {},
    snackbarHostState: SnackbarHostState = remember { SnackbarHostState() },
) {
    fun openTarget(target: SavedOpenTarget) {
        when (target) {
            is SavedOpenTarget.Player -> onPlay(target.taskId)
            is SavedOpenTarget.Pictures -> onViewPictures(target.taskId, target.post)
            is SavedOpenTarget.Zip -> onOpenZip(target.taskId)
            is SavedOpenTarget.External -> onOpenExternal(target.task)
        }
    }

    Box(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        Column(
            modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
            // With nothing saved at all, the first step stands in the middle of the page
            verticalArrangement = if (shelf.isEmpty) Arrangement.Center else Arrangement.Top,
        ) {
            // Room for what floats at the top; scrolled, the page goes on under it to the edge of the screen
            Spacer(Modifier.statusBarsPadding().height(HomeFloatClearance))
            val hero = shelf.hero
            if (hero != null) {
                Hero(
                    task = hero,
                    watched = shelf.heroWatched,
                    files = files,
                    onPlay = { openTarget(openTargetOf(hero)) },
                    onShare = { onShare(hero) },
                )
            } else {
                Welcome(onPaste = PagesToOpen::paste)
            }
            if (shelf.recent.isNotEmpty()) {
                Recent(
                    items = shelf.recent,
                    files = files,
                    onSeeAll = { onPlace(Place.LIBRARY) },
                    onItem = { item -> openTarget(openTargetOf(item)) },
                )
            }
            // Room for Chaya's bar over the foot of the page
            Spacer(Modifier.navigationBarsPadding().height(ChayaBarClearance + 16.dp))
        }
        TopFloats(onOpenSettings, named = !shelf.isEmpty)

        // Above Chaya's bar and the phone's own navigation, so a message is never under them
        SnackbarHost(snackbarHostState, modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = ChayaBarClearance))

        ChayaBar(
            place = Place.HOME,
            middle = BarMiddle.Browse,
            action = BarAction.Paste,
            progress = shelf.progress,
            onPlace = onPlace,
            // What was copied, in Browse: Browse in the bar's middle already goes there, so the circle pastes
            onAction = PagesToOpen::paste,
            modifier = Modifier.align(Alignment.BottomCenter),
        )
    }
}

/** The video left part-way, else the newest saved one: its picture, its name, Play and Share. */
@Composable
private fun Hero(
    task: DownloadTask,
    watched: Watched?,
    files: LibraryFiles?,
    onPlay: () -> Unit,
    onShare: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = PageMargin).padding(top = 8.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        HeroPicture(task, files, onPlay)
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = watched?.let { w ->
                    "Continue · ${clockOf(w.resumeAtMs)}" + if (w.lengthMs > 0) " of ${clockOf(w.lengthMs)}" else ""
                } ?: "Newest in your Library",
                style = MaterialTheme.typography.bodyMedium.tabular,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = displayTitle(task),
                style = MaterialTheme.typography.displaySmall,
                color = MaterialTheme.colorScheme.onBackground,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            InkButton(ChayaIcons.Play, "Play", onPlay, Modifier.weight(1f))
            IconButton(
                onClick = onShare,
                modifier = Modifier.size(HomeButtonHeight).border(1.dp, MaterialTheme.colorScheme.outlineVariant, CircleShape),
            ) {
                Icon(ChayaIcons.Share, contentDescription = "Share", tint = MaterialTheme.colorScheme.onSurface)
            }
        }
    }
}

/**
 * The video's own picture, whole and with nothing over it: at its own shape between 16:9 and square (a Reel is shown as
 * its middle), and never taller than half the screen, so its name and Play are on the screen with it.
 */
@Composable
private fun HeroPicture(task: DownloadTask, files: LibraryFiles?, onPlay: () -> Unit) {
    // A frame as wide as the screen: a tile's small one, stretched, was a blur
    val picture = rememberCover(task, files, large = true)
    var shape by rememberSaveable(task.id) { mutableFloatStateOf(WIDEST_HERO) }
    val tallest = (LocalConfiguration.current.screenHeightDp / 2).dp
    Box(
        modifier = Modifier
            .sharedCover(task.id)
            .coverShape(tallest) { shape }
            .clip(RoundedCornerShape(18.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .clickable(onClick = onPlay)
            // Play, under it, says it once
            .clearAndSetSemantics {},
    ) {
        if (picture != null) {
            AsyncImage(
                model = picture,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                onSuccess = { shape = heroShape(it.result.image.width, it.result.image.height) },
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

private const val WIDEST_HERO = 16f / 9f

/** The shape, width over height, that Home shows a [width] by [height] picture at. */
internal fun heroShape(width: Int, height: Int): Float =
    if (width <= 0 || height <= 0) WIDEST_HERO else (width.toFloat() / height).coerceIn(1f, WIDEST_HERO)

private val HomeButtonHeight = 52.dp

/** The one strong control of a page, in ink. */
@Composable
private fun InkButton(icon: ImageVector, text: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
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
private val HomeFloatClearance = 64.dp

/**
 * What floats at the top of Home, each piece on its own as Chaya's bar does at its foot: Chaya's name in the middle and
 * Settings at the end, with the page going by behind and between them. No strip across the top: that cut the page off
 * under it like a sheet of paper. With nothing saved the mark stands large on the page instead, so the name is left out.
 * How far the downloads are is the bar's Library slot's, on every screen.
 */
@Composable
private fun TopFloats(onOpenSettings: () -> Unit, named: Boolean) {
    val ground = MaterialTheme.colorScheme.background
    Box(
        modifier = Modifier
            .fillMaxWidth()
            // Under the phone's clock the page fades out, so the clock can be read over any picture
            .background(Brush.verticalGradient(0f to ground, 0.35f to ground.copy(alpha = 0.8f), 1f to ground.copy(alpha = 0f)))
            .statusBarsPadding()
            .padding(horizontal = PageMargin)
            .padding(top = 4.dp, bottom = 12.dp)
            // Read before the page it floats over
            .semantics {
                isTraversalGroup = true
                traversalIndex = -1f
            },
    ) {
        if (named) {
            Float(Modifier.align(Alignment.Center)) {
                Box(Modifier.heightIn(min = MinTouchTarget).padding(horizontal = 16.dp), contentAlignment = Alignment.Center) {
                    ChayaName(Modifier.headingSemantics())
                }
            }
        }
        Float(Modifier.align(Alignment.CenterEnd)) { HeaderButton(ChayaIcons.Settings, "Settings", onClick = onOpenSettings) }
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

/** "Recently saved": the Library's newest, in a row, with "See all" for the rest. */
@Composable
private fun Recent(items: List<LibraryItem>, files: LibraryFiles?, onSeeAll: () -> Unit, onItem: (LibraryItem) -> Unit) {
    Column(modifier = Modifier.padding(top = 32.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = PageMargin, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Recently saved",
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onBackground,
                // "See all" keeps its line; with large text it is this that wraps
                modifier = Modifier.weight(1f).headingSemantics(),
            )
            TextButton(onClick = onSeeAll) {
                Text("See all", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        LazyRow(
            contentPadding = PaddingValues(horizontal = PageMargin),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // The Library's own card, so a saved thing looks the same on Home as where it is kept
            items(items, key = { it.key }) { item ->
                SavedCard(item, files, modifier = Modifier.width(168.dp).clickable { onItem(item) })
            }
        }
    }
}
