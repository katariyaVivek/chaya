package com.chaya.app.downloads

import androidx.compose.material.icons.filled.LibraryAdd
import androidx.compose.material.icons.filled.Tune
import com.chaya.app.ui.components.HeaderButton
import com.chaya.app.ui.components.ScrollBars
import com.chaya.app.ui.components.slidingBar
import androidx.compose.foundation.layout.systemBarsPadding
import com.chaya.app.ui.components.trackScrollBars
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalDensity
import com.chaya.app.ui.components.MinTouchTarget
import com.chaya.app.ui.components.ScreenHeader
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
// OpenInNew is directional — the plain Filled variant is deprecated in favor
// of the AutoMirrored one so LTR/RTL layouts mirror the glyph correctly.
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Collections
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DownloadDone
import androidx.compose.material.icons.filled.FolderZip
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import coil3.compose.AsyncImage
import com.chaya.app.download.DownloadNotification.formatFileSize
import com.chaya.app.download.DownloadState
import com.chaya.app.download.DownloadTask
import com.chaya.app.history.PagesToOpen
import com.chaya.app.home.BarAction
import com.chaya.app.home.BarMiddle
import com.chaya.app.home.ChayaBar
import com.chaya.app.home.ChayaBarClearance
import com.chaya.app.home.HomeShelf
import com.chaya.app.home.Place
import com.chaya.app.ui.components.assertiveLiveRegion
import com.chaya.app.ui.components.headingSemantics
import com.chaya.app.ui.components.politeLiveRegion
import com.chaya.app.ui.theme.ChayaExtendedColors
import com.chaya.app.ui.theme.ChayaMotion
import com.chaya.app.ui.theme.LocalChayaColors
import com.chaya.app.ui.theme.LocalReducedMotion
import com.chaya.app.ui.theme.StaggeredAppear
import com.chaya.app.ui.theme.pressScale
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.automirrored.filled.ViewList
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.TopAppBarDefaults
import com.chaya.app.history.SearchField
import com.chaya.app.speech.Making
import com.chaya.app.subtitles.LineSearch
import com.chaya.app.subtitles.SubtitlePipelineStage
import com.chaya.app.subtitles.Translating
import com.chaya.app.subtitles.pipelineLanguageName
import com.chaya.app.library.FileKind
import com.chaya.app.library.LibraryFiles
import com.chaya.app.library.LibraryFilter
import com.chaya.app.library.LibraryGrid
import com.chaya.app.library.LibraryIntents
import com.chaya.app.library.LibraryItem
import com.chaya.app.library.SavedOpenTarget
import com.chaya.app.library.SourceSite
import com.chaya.app.library.libraryItems
import com.chaya.app.library.openTargetOf
import com.chaya.app.library.unfinishedCount

@Composable
fun DownloadsScreen(
    /** A saved video, or a stream, plays in Chaya's player. */
    onPlay: (Long) -> Unit,
    /** A saved video plays in Chaya's player from a time (milliseconds). */
    onPlayAt: (Long, Long) -> Unit = { id, _ -> onPlay(id) },
    /** A saved picture, or a multi-file post, opens in Chaya's picture viewer. */
    onViewPictures: (Long, Boolean) -> Unit = { _, _ -> },
    /** A saved ZIP opens in Chaya's ZIP viewer. */
    onOpenZip: (Long) -> Unit = {},
    /** Chaya's places, at the Library's foot (Stage); none where the Library is shown on its own (tests). */
    onPlace: ((Place) -> Unit)? = null,
    /** Settings, as Home's header has it. */
    onOpenSettings: (() -> Unit)? = null,
    viewModel: DownloadsViewModel = viewModel()
) {
    val tasks by viewModel.downloads.collectAsState()
    val speechStates by viewModel.speechStates.collectAsState()
    val translationStates by viewModel.translationStates.collectAsState()
    val hidden by viewModel.pendingDeletes.collectAsState()
    val grid by viewModel.grid.collectAsState()
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val accessibilityManager = LocalAccessibilityManager.current

    val shown = remember(tasks, hidden) { tasks.filter { it.id !in hidden } }

    DisposableEffect(viewModel) {
        onDispose { viewModel.commitPendingDeletes() }
    }

    fun message(text: String) {
        scope.launch { snackbarHostState.showSnackbar(text) }
    }

    /** Hides the downloads now and deletes them for real unless Undo is tapped. */
    fun requestDelete(chosen: List<DownloadTask>) {
        if (chosen.isEmpty()) return
        val ids = chosen.map { it.id }
        // The same sum the snackbar does for SnackbarDuration.Short with an action
        val undoShownForMs = accessibilityManager?.calculateRecommendedTimeoutMillis(
            originalTimeoutMillis = SHORT_SNACKBAR_MS,
            containsIcons = true,
            containsText = true,
            containsControls = true
        ) ?: SHORT_SNACKBAR_MS
        viewModel.scheduleDelete(ids, undoShownForMs)
        snackbarHostState.currentSnackbarData?.dismiss()
        scope.launch {
            val result = snackbarHostState.showSnackbar(
                message = if (chosen.size == 1) "Deleted ${displayTitle(chosen.single()).take(40)}"
                else "Deleted ${chosen.size} downloads",
                actionLabel = "Undo",
                duration = SnackbarDuration.Short
            )
            ids.forEach { id ->
                if (result == SnackbarResult.ActionPerformed) viewModel.undoDelete(id) else viewModel.commitDelete(id)
            }
        }
    }

    // The phone's picker, for a video or sound of the person's own; Chaya keeps the right to read what is picked
    val pickVideo = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) viewModel.addOwnVideo(uri, ::message)
    }

    DownloadsContent(
        onPlace = onPlace,
        tasks = shown,
        speechStates = speechStates,
        translationStates = translationStates,
        grid = grid,
        onGridChange = viewModel::setGrid,
        files = viewModel.files,
        snackbarHostState = snackbarHostState,
        searchLines = viewModel::searchLines,
        actions = DownloadActions(
            pause = viewModel::pause,
            resume = viewModel::resume,
            cancel = viewModel::cancel,
            delete = ::requestDelete,
            open = { task -> viewModel.open(task, ::message) },
            play = onPlay,
            playAt = onPlayAt,
            viewPictures = onViewPictures,
            openZip = onOpenZip,
            saveAsFile = viewModel::saveAsFile,
            share = { chosen -> viewModel.share(chosen, ::message) },
            stopPipeline = viewModel::stopPipeline,
            retryPipeline = viewModel::retryPipeline,
        ),
        menu = DownloadsMenu(
            onAddVideo = { runCatching { pickVideo.launch(arrayOf("video/*", "audio/*")) }.onFailure { message("No app on this phone can pick a file") } },
            onOpenSettings = onOpenSettings,
        ),
    )
}

/** What the Downloads screen does with downloads, for [DownloadsContent]. */
internal class DownloadActions(
    val pause: (Long) -> Unit = {},
    val resume: (Long) -> Unit = {},
    val cancel: (Long) -> Unit = {},
    /** Deletes these, with Undo. */
    val delete: (List<DownloadTask>) -> Unit = {},
    /** Opens a finished file in another app. */
    val open: (DownloadTask) -> Unit = {},
    /** Plays a stream that lives in the cache, in the app. */
    val play: (Long) -> Unit = {},
    /** Plays a saved video from a time (milliseconds): a line found by the search. */
    val playAt: (Long, Long) -> Unit = { _, _ -> },
    /** Opens a saved picture or multi-file post in Chaya's picture viewer. */
    val viewPictures: (Long, Boolean) -> Unit = { _, _ -> },
    /** Opens a saved ZIP archive in Chaya's ZIP viewer. */
    val openZip: (Long) -> Unit = {},
    val saveAsFile: (Long) -> Unit = {},
    val share: (List<DownloadTask>) -> Unit = {},
    val stopPipeline: (Long) -> Unit = {},
    val retryPipeline: (Long) -> Unit = {},
)

/** How long typing must pause before what is said in the saved videos is searched. */
private const val SEARCH_PAUSE_MS = 150L

/** How long SnackbarDuration.Short lasts, before the phone's accessibility settings make it longer. */
private const val SHORT_SNACKBAR_MS = 4_000L

/**
 * What the header's own actions lead to beyond the Library itself: a video of the person's own, and Settings (how
 * Chaya looks, the AI and speech models, Diagnostics), here as on Home, so changing one needs no trip there. Bookmarks
 * and History are the browser's.
 */
internal class DownloadsMenu(
    /** Opens the phone's picker to add a video of the person's own. */
    val onAddVideo: () -> Unit = {},
    /** Opens Settings; none where the Library is shown on its own (tests). */
    val onOpenSettings: (() -> Unit)? = null,
)

/**
 * The Downloads screen: the list, best for what is downloading, or the grid of what is done. Kind, site and
 * title narrow either; in the grid a long press chooses several to share or delete; pictures open in the viewer
 * and an account's ZIP opens to show what it holds.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DownloadsContent(
    tasks: List<DownloadTask>,
    onPlace: ((Place) -> Unit)? = null,
    speechStates: Map<Long, Making> = emptyMap(),
    translationStates: Map<Long, Translating> = emptyMap(),
    grid: Boolean,
    onGridChange: (Boolean) -> Unit,
    files: LibraryFiles?,
    actions: DownloadActions,
    menu: DownloadsMenu = DownloadsMenu(),
    snackbarHostState: SnackbarHostState = remember { SnackbarHostState() },
    /**
     * Finds the lines said in these finished downloads that hold every word searched for, among the ids given; none
     * where the Library is shown on its own (tests).
     */
    searchLines: (suspend (String, List<DownloadTask>, Set<Long>) -> LineSearch.Results)? = null,
) {
    var filterIndex by rememberSaveable { mutableIntStateOf(0) }
    val filter = DownloadFilter.entries[filterIndex]
    var kind by rememberSaveable { mutableStateOf<FileKind?>(null) }
    var site by rememberSaveable { mutableStateOf<SourceSite?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    var searching by rememberSaveable { mutableStateOf(false) }
    var chosen by remember { mutableStateOf(emptySet<String>()) }

    val narrowed = LibraryFilter(kind, site, query)
    // What is said in the saved videos, searched as the words are typed: the videos the kind and site leave in view
    var said by remember { mutableStateOf(LineSearch.Results()) }
    var saidOpen by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(searchLines, searching, query, kind, site, tasks) {
        val find = searchLines
        if (find == null || !searching || query.isBlank()) {
            said = LineSearch.Results()
            return@LaunchedEffect
        }
        // Waits for a pause in the typing
        delay(SEARCH_PAUSE_MS)
        val finished = tasks.filter { it.state == DownloadState.COMPLETED }
        val among = finished.filter(LibraryFilter(kind, site)::matches).map { it.id }.toSet()
        said = find(query, finished, among)
    }
    val listed = remember(tasks, narrowed) { tasks.filter(narrowed::matches) }
    val sections = remember(listed, filter) { groupDownloads(listed, filter) }
    val items = remember(tasks, narrowed) { libraryItems(tasks, narrowed) }
    // Something chosen and then deleted, or filtered away, is no longer chosen.
    val chosenItems = items.filter { it.key in chosen }
    if (grid && chosenItems.size != chosen.size) chosen = chosenItems.map { it.key }.toSet()
    val choosing = grid && chosen.isNotEmpty()

    BackHandler(enabled = choosing) { chosen = emptySet() }

    fun openTarget(target: SavedOpenTarget) {
        when (target) {
            is SavedOpenTarget.Player -> actions.play(target.taskId)
            is SavedOpenTarget.Pictures -> actions.viewPictures(target.taskId, target.post)
            is SavedOpenTarget.Zip -> actions.openZip(target.taskId)
            is SavedOpenTarget.External -> actions.open(target.task)
        }
    }

    fun openItem(item: LibraryItem) = openTarget(openTargetOf(item))

    fun openTask(task: DownloadTask) = openTarget(openTargetOf(task))

    val threshold = with(LocalDensity.current) { 12.dp.toPx() }
    val pinned = choosing || searching || (if (grid) items.isEmpty() else sections.isEmpty())
    val bars = remember(grid, pinned, filter, narrowed, threshold) { ScrollBars(threshold) }
    val visible = bars.visibleFraction()
    val gridState = rememberLazyGridState()
    val listState = rememberLazyListState()
    val scrollInput = if (pinned) Modifier else Modifier.trackScrollBars(bars) {
        if (grid) gridState.canScrollForward else listState.canScrollForward
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Scaffold(
            modifier = Modifier.systemBarsPadding(),
            topBar = {
                Column(Modifier.slidingBar(visible)) {
                    if (choosing) {
                        val picked = chosenItems.flatMap { it.tasks }
                        TopAppBar(
                            title = { Text("${chosen.size} chosen", style = MaterialTheme.typography.titleLarge) },
                            navigationIcon = {
                                IconButton(onClick = { chosen = emptySet() }) {
                                    Icon(Icons.Default.Close, contentDescription = "Stop choosing")
                                }
                            },
                            actions = {
                                IconButton(onClick = { actions.share(picked.filter(LibraryIntents::canShare)) }) {
                                    Icon(Icons.Default.Share, contentDescription = "Share chosen")
                                }
                                IconButton(onClick = {
                                    actions.delete(picked)
                                    chosen = emptySet()
                                }) {
                                    Icon(Icons.Default.Delete, contentDescription = "Delete chosen")
                                }
                            },
                            colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)
                        )
                    } else {
                        // The header every screen has. The Library is a place, so no Back: the bar leads elsewhere.
                        ScreenHeader("Library") {
                            HeaderButton(
                                Icons.Default.Search,
                                if (searching) "Close search" else "Search downloads",
                                onClick = {
                                    searching = !searching
                                    if (!searching) query = ""
                                },
                            )
                            HeaderButton(
                                if (grid) Icons.AutoMirrored.Filled.ViewList else Icons.Default.GridView,
                                if (grid) "Show as list" else "Show as grid",
                                onClick = { onGridChange(!grid) },
                            )
                            // Its own videos, from the phone: not "Add a video", which read as a second way to save one
                            HeaderButton(Icons.Default.LibraryAdd, "Import from this phone", onClick = menu.onAddVideo)
                            menu.onOpenSettings?.let { HeaderButton(Icons.Default.Tune, "Settings", onClick = it) }
                        }
                        Text(
                            "${librarySummary(tasks)} · everything stays on this phone",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(start = 20.dp, end = 20.dp, bottom = 4.dp),
                        )
                    }
                    if (searching) SearchField(query, onChange = { query = it }, placeholder = "Search titles and what's said")
                    if (searching && said.total > 0) SaidRow(said, onClick = { saidOpen = true })
                    if (!grid) FilterRow(selected = filter, onSelect = { filterIndex = it.ordinal })
                    NarrowRow(kind = kind, site = site, onKind = { kind = it }, onSite = { site = it })
                }
            },
            // Above Chaya's bar floating at the foot, which would cover it ("Deleted …" could not be read)
            snackbarHost = {
                SnackbarHost(
                    snackbarHostState,
                    modifier = if (onPlace != null && !choosing) Modifier.padding(bottom = ChayaBarClearance) else Modifier,
                )
            },
            containerColor = MaterialTheme.colorScheme.background
        ) { padding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .then(scrollInput)
                    .padding(padding)
            ) {
                when {
                    grid && items.isEmpty() -> EmptyDownloads(
                        filter = DownloadFilter.DONE,
                        hasAnyDownloads = tasks.isNotEmpty(),
                        narrowed = !narrowed.isEmpty,
                        modifier = Modifier.weight(1f)
                    )
                    grid -> LibraryGrid(
                        state = gridState,
                        items = items,
                        selected = chosen,
                        unfinished = unfinishedCount(tasks),
                        files = files,
                        onShowList = {
                            filterIndex = DownloadFilter.ACTIVE.ordinal
                            onGridChange(false)
                        },
                        onOpen = ::openItem,
                        onToggle = { item -> chosen = if (item.key in chosen) chosen - item.key else chosen + item.key },
                        modifier = Modifier.weight(1f)
                    )
                    sections.isEmpty() -> EmptyDownloads(
                        filter = filter,
                        hasAnyDownloads = tasks.isNotEmpty(),
                        narrowed = !narrowed.isEmpty,
                        modifier = Modifier.weight(1f)
                    )
                    else -> LazyColumn(
                        state = listState,
                        modifier = Modifier.weight(1f),
                        // Room at the foot for Chaya's bar, when it is there
                        contentPadding = PaddingValues(top = 4.dp, bottom = if (onPlace != null) 120.dp else 24.dp)
                    ) {
                        sections.forEach { section ->
                            item(key = "section:${section.title}") { SectionLabel(section.title) }
                            items(section.items, key = { "task:${it.id}" }) { task ->
                                val subtitleStage = subtitleRowStage(task, speechStates[task.id], translationStates[task.id])
                                SwipeableDownloadCard(
                                    task = task,
                                    subtitleStage = subtitleStage,
                                    modifier = Modifier.animateItem(),
                                    onPause = { actions.pause(task.id) },
                                    onResume = { actions.resume(task.id) },
                                    onCancel = { actions.cancel(task.id) },
                                    onDelete = { actions.delete(listOf(task)) },
                                    onOpen = { actions.open(task) },
                                    onView = { openTask(task) },
                                    onPlay = { actions.play(task.id) },
                                    onSaveAsFile = { actions.saveAsFile(task.id) },
                                    onShare = { actions.share(listOf(task)) },
                                    onStopPipeline = { actions.stopPipeline(task.id) },
                                    onRetryPipeline = { actions.retryPipeline(task.id) },
                                )
                            }
                        }
                    }
                }
            }
        }

        if (saidOpen && said.total > 0) {
            SaidSheet(
                results = said,
                onPlay = { hit ->
                    saidOpen = false
                    actions.playAt(hit.id, hit.start)
                },
                onDismiss = { saidOpen = false },
            )
        }

        if (onPlace != null && !choosing) {
            ChayaBar(
                place = Place.LIBRARY,
                middle = BarMiddle.Browse,
                action = BarAction.Paste,
                progress = remember(tasks) { HomeShelf.progressOf(tasks) },
                onPlace = onPlace,
                onAction = PagesToOpen::paste,
                modifier = Modifier.align(Alignment.BottomCenter).slidingBar(visible, bottom = true),
            )
        }
    }
}

@Composable
private fun FilterRow(selected: DownloadFilter, onSelect: (DownloadFilter) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        DownloadFilter.entries.forEach { option ->
            Chip(label = option.label, selected = option == selected, onClick = { onSelect(option) })
        }
    }
}

/** Kind and site, each tapped again to let go; one row, scrolled sideways. */
@Composable
private fun NarrowRow(
    kind: FileKind?,
    site: SourceSite?,
    onKind: (FileKind?) -> Unit,
    onSite: (SourceSite?) -> Unit,
) {
    val scroll = rememberScrollState()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .fadingEnds(scroll)
            .horizontalScroll(scroll)
            .padding(start = 16.dp, end = 16.dp, bottom = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        FileKind.entries.forEach { option ->
            Chip(label = option.label, selected = option == kind, onClick = { onKind(option.takeIf { it != kind }) })
        }
        Box(
            modifier = Modifier
                .size(width = 1.dp, height = 20.dp)
                .background(MaterialTheme.colorScheme.outlineVariant)
        )
        SourceSite.entries.forEach { option ->
            Chip(label = option.label, selected = option == site, onClick = { onSite(option.takeIf { it != site }) })
        }
    }
}

/**
 * Fades a scrolling row's ends where more of it lies beyond them: "YouTube" cut off at the screen's edge read as the
 * last choice, with nothing to say the row goes on.
 */
private fun Modifier.fadingEnds(scroll: ScrollState, width: Dp = 28.dp): Modifier = this
    .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
    .drawWithContent {
        drawContent()
        val edge = width.toPx().coerceAtMost(size.width / 2)
        if (scroll.canScrollForward) drawRect(
            brush = Brush.horizontalGradient(listOf(Color.Black, Color.Transparent), startX = size.width - edge, endX = size.width),
            topLeft = Offset(size.width - edge, 0f),
            size = Size(edge, size.height),
            blendMode = BlendMode.DstIn,
        )
        if (scroll.canScrollBackward) drawRect(
            brush = Brush.horizontalGradient(listOf(Color.Transparent, Color.Black), startX = 0f, endX = edge),
            size = Size(edge, size.height),
            blendMode = BlendMode.DstIn,
        )
    }

@Composable
private fun Chip(label: String, selected: Boolean, onClick: () -> Unit) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(label) },
        shape = RoundedCornerShape(16.dp),
        border = null,
        colors = FilterChipDefaults.filterChipColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            labelColor = MaterialTheme.colorScheme.onSurfaceVariant,
            selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
            selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer
        )
    )
}

@Composable
private fun SectionLabel(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 16.dp, bottom = 4.dp).headingSemantics()
    )
}

@Composable
private fun EmptyDownloads(
    filter: DownloadFilter,
    hasAnyDownloads: Boolean,
    modifier: Modifier = Modifier,
    narrowed: Boolean = false,
) {
    val (title, body) = when {
        !hasAnyDownloads -> "Nothing saved yet" to "Open a page with a video and tap Save at the foot of the screen."
        narrowed -> "Nothing matches" to "Try another kind, site or title."
        filter == DownloadFilter.ACTIVE -> "All caught up" to "Nothing is running, waiting or needs attention."
        filter == DownloadFilter.DONE -> "Nothing finished yet" to "Finished downloads show up here."
        else -> "Nothing saved yet" to "Open a page with a video and tap Save at the foot of the screen."
    }
    Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        StaggeredAppear(index = 0) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Box(
                    modifier = Modifier
                        .size(72.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.DownloadDone,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(30.dp)
                    )
                }
                Spacer(Modifier.height(16.dp))
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.politeLiveRegion()
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = body,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 40.dp)
                )
            }
        }
    }
}

/** Swipe left to delete finished, paused and failed downloads; the list offers Undo afterwards. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SwipeableDownloadCard(
    task: DownloadTask,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onCancel: () -> Unit,
    onDelete: () -> Unit,
    onOpen: () -> Unit,
    onView: () -> Unit,
    onPlay: () -> Unit,
    onSaveAsFile: () -> Unit,
    modifier: Modifier = Modifier,
    subtitleStage: SubtitleRowStage? = null,
    onShare: () -> Unit = {},
    onStopPipeline: () -> Unit = {},
    onRetryPipeline: () -> Unit = {},
) {
    val currentDelete by rememberUpdatedState(onDelete)
    val inFlight = task.state.isUnderway || subtitleStage?.inFlight == true
    val dismissState = rememberSwipeToDismissBoxState(
        confirmValueChange = { value ->
            if (value == SwipeToDismissBoxValue.EndToStart) {
                currentDelete()
                true
            } else {
                false
            }
        }
    )

    SwipeToDismissBox(
        state = dismissState,
        modifier = modifier,
        enableDismissFromStartToEnd = false,
        enableDismissFromEndToStart = !inFlight,
        backgroundContent = { DeleteBackdrop() }
    ) {
        DownloadCard(
            task = task,
            subtitleStage = subtitleStage,
            onPause = onPause,
            onResume = onResume,
            onCancel = onCancel,
            onDelete = onDelete,
            onOpen = onOpen,
            onView = onView,
            onPlay = onPlay,
            onSaveAsFile = onSaveAsFile,
            onShare = onShare,
            onStopPipeline = onStopPipeline,
            onRetryPipeline = onRetryPipeline,
        )
    }
}

@Composable
private fun DeleteBackdrop() {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.errorContainer)
            .padding(end = 24.dp),
        contentAlignment = Alignment.CenterEnd
    ) {
        Icon(
            imageVector = Icons.Default.Delete,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onErrorContainer
        )
    }
}

@Composable
private fun DownloadCard(
    task: DownloadTask,
    subtitleStage: SubtitleRowStage? = null,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onCancel: () -> Unit,
    onDelete: () -> Unit,
    onOpen: () -> Unit,
    onView: () -> Unit,
    onPlay: () -> Unit,
    onSaveAsFile: () -> Unit,
    onShare: () -> Unit,
    onStopPipeline: () -> Unit = {},
    onRetryPipeline: () -> Unit = {},
) {
    // Videos play in Chaya, pictures and ZIPs open in Chaya's built-in viewers, anything else opens externally.
    val openAction = when (openTargetOf(task)) {
        is SavedOpenTarget.Player -> onPlay
        is SavedOpenTarget.Pictures, is SavedOpenTarget.Zip -> onView
        is SavedOpenTarget.External -> onOpen
    }

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
    ) {
        Row(
            modifier = Modifier
                .defaultMinSize(minHeight = MinTouchTarget)
                .then(
                    if (task.state == DownloadState.COMPLETED) Modifier.clickable(onClick = openAction)
                    else Modifier
                )
                .padding(start = 10.dp, top = 10.dp, bottom = 10.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            DownloadThumb(task)

            Spacer(Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = displayTitle(task),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(4.dp))
                StateArea(task, subtitleStage)
            }

            Spacer(Modifier.width(4.dp))
            ActionsRow(
                task = task,
                onPause = onPause,
                onResume = onResume,
                onCancel = onCancel,
                onDelete = onDelete,
                onOpen = onOpen,
                onPlay = onPlay,
                onSaveAsFile = onSaveAsFile,
                onShare = onShare,
                onView = onView,
                subtitleStage = subtitleStage,
                onStopPipeline = onStopPipeline,
                onRetryPipeline = onRetryPipeline,
            )
        }
    }
}

/** Poster or page image when known; a tonal media-type icon underneath shows through until it loads. */
@Composable
private fun DownloadThumb(task: DownloadTask) {
    Box(
        modifier = Modifier
            .size(width = 72.dp, height = 46.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = iconForMime(task.mimeType),
            contentDescription = null,
            tint = if (task.mimeType?.startsWith("audio/") == true)
                MaterialTheme.colorScheme.tertiary
            else MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(22.dp)
        )
        task.thumbnailUrl?.let { url ->
            AsyncImage(
                model = url,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.matchParentSize()
            )
        }
    }
}

/** Unified post-download subtitle stage displayed on a completed download row. */
internal data class SubtitleRowStage(
    val label: String,
    val detail: String,
    val fraction: Float?,
    val failed: Boolean,
    val inFlight: Boolean,
)

/** Derives the row's subtitle pipeline status when the download has finished and subtitle work is active or failed. */
internal fun subtitleRowStage(
    task: DownloadTask,
    making: Making?,
    translating: Translating?,
): SubtitleRowStage? {
    if (task.state != DownloadState.COMPLETED) return null
    if (making != null && making.isWorking) {
        return when (making) {
            Making.Waiting -> SubtitleRowStage("Making subtitles", "Waiting…", null, failed = false, inFlight = true)
            is Making.Fetching -> SubtitleRowStage(
                label = "Making subtitles",
                detail = "Fetching ${making.model.label}…",
                fraction = if (making.total > 0) making.done.toFloat() / making.total else null,
                failed = false,
                inFlight = true,
            )
            is Making.Listening -> SubtitleRowStage(
                label = "Making subtitles",
                detail = "${making.percent}%",
                fraction = making.percent / 100f,
                failed = false,
                inFlight = true,
            )
            else -> null
        }
    }
    if (translating is Translating.Running) {
        val lang = pipelineLanguageName(translating.to)
        val frac = if (translating.total > 0) translating.done.toFloat() / translating.total else null
        val detail = if (translating.total > 0) "${translating.done} of ${translating.total}" else "Starting…"
        return SubtitleRowStage("Translating into $lang", detail, frac, failed = false, inFlight = true)
    }
    val pipeline = task.subtitlePipeline ?: return null
    return when (pipeline.stage) {
        SubtitlePipelineStage.PENDING -> SubtitleRowStage(
            label = if (pipeline.makeSubtitles) "Making subtitles" else "Translating",
            detail = "Starting…",
            fraction = null,
            failed = false,
            inFlight = true,
        )
        SubtitlePipelineStage.TRANSCRIBING -> SubtitleRowStage(
            label = "Making subtitles",
            detail = "Starting…",
            fraction = null,
            failed = false,
            inFlight = true,
        )
        SubtitlePipelineStage.TRANSLATING -> SubtitleRowStage(
            label = pipeline.targetLanguage?.let { "Translating into ${pipelineLanguageName(it)}" } ?: "Translating",
            detail = "Starting…",
            fraction = null,
            failed = false,
            inFlight = true,
        )
        SubtitlePipelineStage.FAILED -> SubtitleRowStage(
            label = "Failed",
            detail = pipeline.error?.takeIf { it.isNotBlank() } ?: "Couldn't finish subtitles",
            fraction = null,
            failed = true,
            inFlight = false,
        )
        SubtitlePipelineStage.DONE, SubtitlePipelineStage.STOPPED -> null
    }
}

/** Animated state area: progress while downloading or running subtitles, a status line otherwise. */
@Composable
internal fun StateArea(task: DownloadTask, subtitleStage: SubtitleRowStage? = null) {
    val reducedMotion = LocalReducedMotion.current
    val key = when {
        task.state == DownloadState.DOWNLOADING -> "downloading"
        subtitleStage?.inFlight == true -> "subtitles-running"
        subtitleStage?.failed == true -> "subtitles-failed"
        else -> task.state.name
    }
    AnimatedContent(
        targetState = key,
        transitionSpec = {
            if (reducedMotion) {
                fadeIn(ChayaMotion.tweenShort()) togetherWith fadeOut(ChayaMotion.tweenShort())
            } else {
                (fadeIn(ChayaMotion.tweenShort()) +
                        slideInVertically(ChayaMotion.tweenShort()) { it / 2 }) togetherWith
                        (fadeOut(ChayaMotion.tweenShort()) +
                        slideOutVertically(ChayaMotion.tweenShort()) { -it / 2 })
            }
        },
        label = "stateArea"
    ) { mode ->
        when (mode) {
            "downloading" -> ProgressBlock(task)
            "subtitles-running" -> if (subtitleStage != null) SubtitleProgressBlock(subtitleStage) else StateLine(task, task.state)
            "subtitles-failed" -> if (subtitleStage != null) SubtitleFailedLine(subtitleStage) else StateLine(task, task.state)
            else -> StateLine(task, task.state)
        }
    }
}

@Composable
private fun SubtitleProgressBlock(stage: SubtitleRowStage) {
    val fraction by animateFloatAsState(
        targetValue = (stage.fraction ?: 0f).coerceIn(0f, 1f),
        animationSpec = ChayaMotion.tweenStandard(),
        label = "subtitleProgressFraction",
    )
    val barModifier = Modifier
        .fillMaxWidth()
        .height(5.dp)
        .clip(CircleShape)

    Column {
        if (stage.fraction != null) {
            LinearProgressIndicator(
                progress = { fraction },
                modifier = barModifier,
                color = LocalChayaColors.current.signal,
                trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                strokeCap = StrokeCap.Round,
            )
        } else {
            LinearProgressIndicator(
                modifier = barModifier,
                color = LocalChayaColors.current.signal,
                trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                strokeCap = StrokeCap.Round,
            )
        }
        Spacer(Modifier.height(5.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = stage.label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = stage.detail,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun SubtitleFailedLine(stage: SubtitleRowStage) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            modifier = Modifier
                .size(7.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.error)
        )
        Spacer(Modifier.width(7.dp))
        Text(
            text = "${stage.label} · ${stage.detail}",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.error,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false).assertiveLiveRegion(),
        )
    }
}

@Composable
private fun ProgressBlock(task: DownloadTask) {
    val progress = progressOf(task)
    val fraction by animateFloatAsState(
        targetValue = (progress.fraction ?: 0f).coerceIn(0f, 1f),
        animationSpec = ChayaMotion.tweenStandard(),
        label = "progressFraction"
    )
    val barModifier = Modifier
        .fillMaxWidth()
        .height(5.dp)
        .clip(CircleShape)

    Column {
        // Streams never report a total size, so they get a moving bar instead of a stuck 0%.
        if (progress.fraction != null) {
            LinearProgressIndicator(
                progress = { fraction },
                modifier = barModifier,
                color = LocalChayaColors.current.signal,
                trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                strokeCap = StrokeCap.Round
            )
        } else {
            LinearProgressIndicator(
                modifier = barModifier,
                color = LocalChayaColors.current.signal,
                trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                strokeCap = StrokeCap.Round
            )
        }
        Spacer(Modifier.height(5.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = progress.label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary
            )
            Text(
                text = progress.detail,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (progress.rate.isNotEmpty()) {
            Spacer(Modifier.height(2.dp))
            Text(
                text = progress.rate,
                style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

internal fun stateDotColor(
    state: DownloadState,
    colorScheme: ColorScheme,
    extended: ChayaExtendedColors,
): Color = when (state) {
    DownloadState.COMPLETED -> extended.success
    DownloadState.FAILED -> colorScheme.error
    DownloadState.PAUSED, DownloadState.WAITING_FOR_NETWORK -> colorScheme.tertiary
    else -> colorScheme.onSurfaceVariant
}

@Composable
private fun StateLine(task: DownloadTask, state: DownloadState) {
    val extended = LocalChayaColors.current
    val dotColor = stateDotColor(state, MaterialTheme.colorScheme, extended)

    val label = when (state) {
        DownloadState.QUEUED -> "Waiting to start"
        DownloadState.WAITING_FOR_NETWORK -> "Waiting for connection · ${formatFileSize(task.downloadedBytes)}"
        DownloadState.PAUSED -> "Paused · ${formatFileSize(task.downloadedBytes)}"
        DownloadState.COMPLETED -> completedLine(task)
        DownloadState.FAILED -> task.error?.userMessage?.takeIf { it.isNotBlank() }?.let { "Failed · $it" }
            ?: "Failed"
        DownloadState.CANCELLED -> "Stopped · ${formatFileSize(task.downloadedBytes)}"
        DownloadState.DOWNLOADING -> ""
    }

    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            modifier = Modifier
                .size(7.dp)
                .clip(CircleShape)
                .background(dotColor)
        )
        Spacer(Modifier.width(7.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = if (state == DownloadState.FAILED) MaterialTheme.colorScheme.error
            else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false).then(
                if (state == DownloadState.FAILED) Modifier.assertiveLiveRegion() else Modifier
            )
        )
    }
}

/**
 * One tonal action for what the download needs next, plus a menu for the
 * secondary ones (cancel a running download, delete the rest).
 */
@Composable
internal fun ActionsRow(
    task: DownloadTask,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onCancel: () -> Unit,
    onDelete: () -> Unit,
    onOpen: () -> Unit,
    onPlay: () -> Unit,
    onSaveAsFile: () -> Unit = {},
    onShare: () -> Unit = {},
    onView: () -> Unit = onOpen,
    subtitleStage: SubtitleRowStage? = null,
    onStopPipeline: () -> Unit = {},
    onRetryPipeline: () -> Unit = {},
) {
    var menuOpen by remember { mutableStateOf(false) }

    // Cancel is the only way out of a queued download, so it is the primary action there.
    val menuItems: List<Pair<String, () -> Unit>> = when {
        task.state == DownloadState.DOWNLOADING || task.state == DownloadState.WAITING_FOR_NETWORK ->
            listOf("Cancel" to onCancel)
        task.state == DownloadState.QUEUED -> emptyList()
        // A stream that lives only in the cache plays here; saving it makes a file other apps can open.
        task.canSaveAsFile -> listOf("Save as MP4" to onSaveAsFile, "Delete" to onDelete)
        LibraryIntents.canShare(task) -> listOf("Share" to onShare, "Delete" to onDelete)
        else -> listOf("Delete" to onDelete)
    }

    Row(verticalAlignment = Alignment.CenterVertically) {
        when {
            subtitleStage?.inFlight == true -> PrimaryAction(Icons.Default.Close, "Stop", onStopPipeline)
            subtitleStage?.failed == true -> PrimaryAction(Icons.Default.Refresh, "Try again", onRetryPipeline, highlighted = true)
            task.state == DownloadState.DOWNLOADING || task.state == DownloadState.WAITING_FOR_NETWORK ->
                PrimaryAction(Icons.Default.Pause, "Pause", onPause)
            task.state == DownloadState.QUEUED -> PrimaryAction(Icons.Default.Close, "Cancel", onCancel)
            task.state == DownloadState.PAUSED || task.state == DownloadState.CANCELLED ->
                PrimaryAction(Icons.Default.PlayArrow, "Resume", onResume, highlighted = true)
            task.state == DownloadState.FAILED -> {
                // Retry only when it could help (pointless for 404s; a denied link is worth trying again
                // when it was looked up from a link, since a fresh lookup gives a new address).
                if (task.canTryAgain) {
                    PrimaryAction(Icons.Default.Refresh, "Try again", onResume, highlighted = true)
                }
            }
            task.state == DownloadState.COMPLETED -> when (openTargetOf(task)) {
                is SavedOpenTarget.Player -> PrimaryAction(Icons.Default.PlayArrow, "Play", onPlay, highlighted = true)
                is SavedOpenTarget.Pictures -> PrimaryAction(Icons.Default.Collections, "View", onView, highlighted = true)
                is SavedOpenTarget.Zip -> PrimaryAction(Icons.Default.FolderZip, "View", onView, highlighted = true)
                is SavedOpenTarget.External -> PrimaryAction(Icons.AutoMirrored.Filled.OpenInNew, "Open", onOpen, highlighted = true)
            }
        }

        if (menuItems.isNotEmpty()) {
            Box {
                IconButton(onClick = { menuOpen = true }, modifier = Modifier.pressScale(0.88f)) {
                    Icon(
                        imageVector = Icons.Default.MoreVert,
                        contentDescription = "More actions",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    menuItems.forEach { (label, action) ->
                        DropdownMenuItem(
                            text = { Text(label) },
                            onClick = {
                                menuOpen = false
                                action()
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PrimaryAction(
    icon: ImageVector,
    description: String,
    onClick: () -> Unit,
    highlighted: Boolean = false
) {
    val containerColor = if (highlighted) MaterialTheme.colorScheme.primaryContainer
    else MaterialTheme.colorScheme.surfaceContainerHigh
    val contentColor = if (highlighted) MaterialTheme.colorScheme.onPrimaryContainer
    else MaterialTheme.colorScheme.onSurfaceVariant
    IconButton(
        onClick = onClick,
        modifier = Modifier.size(MinTouchTarget).pressScale(0.9f),
    ) {
        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(CircleShape)
                .background(containerColor),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = description,
                tint = contentColor,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

private fun iconForMime(mimeType: String?): ImageVector = when {
    mimeType?.startsWith("video/") == true -> Icons.Default.Movie
    mimeType?.startsWith("audio/") == true -> Icons.Default.MusicNote
    else -> Icons.Default.Movie
}

/**
 * The line under a finished download. A stream that is still only in the cache says so (it plays in Chaya), with
 * the reason when saving it as a file did not work; a file says how it was saved when there is something to add.
 */
internal fun completedLine(task: DownloadTask): String {
    if (task.canSaveAsFile) {
        return listOfNotNull(task.saveNote ?: "Plays in Chaya", finishedDetails(task).ifEmpty { null }).joinToString(" · ")
    }
    val details = listOfNotNull(finishedDetails(task).ifEmpty { null }, task.saveNote).joinToString(" · ")
    return if (details.isEmpty()) "Saved" else "Saved · $details"
}
