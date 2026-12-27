package com.chaya.app.filesearch

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import coil3.ImageLoader
import coil3.compose.AsyncImage
import com.chaya.app.torrent.rememberTorrentStarter
import com.chaya.app.ui.components.HeaderButton
import com.chaya.app.ui.components.IconEdge
import com.chaya.app.ui.components.LinkSheet
import com.chaya.app.ui.components.MinTouchTarget
import com.chaya.app.ui.components.ScreenHeader
import com.chaya.app.ui.components.assertiveLiveRegion
import com.chaya.app.ui.components.politeLiveRegion
import com.chaya.app.ui.theme.ChayaIcons
import com.chaya.app.ui.theme.LocalChayaColors
import com.chaya.app.ui.theme.LocalReducedMotion
import com.chaya.app.ui.theme.PageMargin
import com.chaya.app.ui.theme.isLargeText
import com.chaya.app.ui.theme.tabular
import kotlinx.coroutines.launch

/** Finds files on the internet by name and saves them. [words] is what the address bar asked for; blank to start by typing. */
@Composable
fun FileSearchScreen(
    words: String,
    onNavigateBack: () -> Unit,
    /** Opens a file's folder in the browser. */
    onOpenPage: (String) -> Unit,
    onOpenAiModel: () -> Unit,
    viewModel: FileSearchViewModel = viewModel(),
    sites: MySitesViewModel = viewModel(),
) {
    val context = LocalContext.current
    // Before the first look at it, so the fields say what is searched for; nothing when Back returns here from a folder
    remember(viewModel) {
        viewModel.open(words)
        true
    }
    val run by viewModel.run.collectAsState()
    val downloads by viewModel.downloads.collectAsState()
    val mySites by sites.mySites.collectAsState()
    val siteStates by sites.siteStates.collectAsState()
    val saved = remember(downloads) { savedAddresses(downloads) }
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    fun say(message: String) {
        scope.launch { snackbarHostState.showSnackbar(message) }
    }

    // What waits for Android's question about notifications; started whatever the answer is
    var waiting by remember { mutableStateOf<(() -> Unit)?>(null) }
    val askNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        waiting?.invoke()
        waiting = null
    }

    fun askThen(start: () -> Unit) {
        val notificationsOn = Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(
            context, Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
        if (notificationsOn) {
            start()
        } else {
            waiting = start
            askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    val startTorrent = rememberTorrentStarter(snackbarHostState, viewModel::startTorrent)

    var managing by rememberSaveable { mutableStateOf(false) }
    if (managing) {
        LaunchedEffect(Unit) { sites.readSites() }
        MySitesSheet(mySites, siteStates, sites::addSite, sites::removeSite, onDismiss = { managing = false })
    }

    FileSearchContent(
        initial = run?.query ?: FileQuery(""),
        run = run,
        hasSites = mySites.isNotEmpty(),
        saved = saved,
        onSearch = viewModel::search,
        onTryAgain = viewModel::tryAgain,
        onSave = { file ->
            askThen {
                viewModel.save(file)
                say("Saving ${file.name}")
            }
        },
        onOpenPage = onOpenPage,
        onLookUp = { url -> if (!viewModel.lookUp(url)) onOpenPage(url) },
        onTorrent = { startTorrent(it.url, it.name) },
        onManageSites = { managing = true },
        onNavigateBack = onNavigateBack,
        snackbarHostState = snackbarHostState,
    )

    val link by viewModel.linkState.collectAsState()
    LinkSheet(
        state = link,
        onDismiss = viewModel::closeLink,
        onChoose = { choice, pipeline -> askThen { if (viewModel.saveLink(choice, pipeline)) say("Saving ${choice.label}") } },
        onSavePost = { indices ->
            askThen { if (viewModel.savePost(indices)) say(if (indices.size == 1) "Saving 1 item" else "Saving ${indices.size} items") }
        },
        onRetry = { viewModel.retryLink() },
        onRetryWithSignIn = { viewModel.retryLink(useSignIn = true) },
        onOpenWebpage = { url ->
            viewModel.closeLink()
            onOpenPage(url)
        },
        onOpenAiModel = {
            viewModel.closeLink()
            onOpenAiModel()
        },
    )
}

@Composable
internal fun FileSearchContent(
    initial: FileQuery,
    run: FileSearchRun?,
    hasSites: Boolean,
    saved: Set<String>,
    onSearch: (FileQuery) -> Unit,
    onTryAgain: () -> Unit,
    onSave: (FoundFile) -> Unit,
    onOpenPage: (String) -> Unit,
    onLookUp: (String) -> Unit,
    onTorrent: (FoundFile) -> Unit,
    onManageSites: () -> Unit,
    onNavigateBack: () -> Unit,
    snackbarHostState: SnackbarHostState = remember { SnackbarHostState() },
) {
    var words by rememberSaveable { mutableStateOf(initial.words) }
    var kind by rememberSaveable { mutableStateOf(initial.kind) }
    var newest by rememberSaveable { mutableStateOf(initial.newest) }
    var onlyMine by rememberSaveable { mutableStateOf(initial.onlyMine) }
    val focus = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current

    fun search() {
        if (words.isBlank()) return
        focusManager.clearFocus()
        onSearch(FileQuery(words, kind, newest, onlyMine && hasSites))
    }

    // A search already made is made again as chosen
    fun searchAgain() {
        if (run != null) search()
    }
    LaunchedEffect(Unit) {
        if (initial.words.isBlank()) runCatching { focus.requestFocus() }
    }

    Scaffold(
        topBar = {
            ScreenHeader("Find files", onBack = onNavigateBack) {
                HeaderButton(ChayaIcons.Globe, "Your sites", onClick = onManageSites)
            }
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        containerColor = MaterialTheme.colorScheme.background,
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(top = padding.calculateTopPadding())) {
            WordsField(words, onChange = { words = it }, onSearch = ::search, modifier = Modifier.focusRequester(focus))
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = PageMargin),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Choice("Newest first", newest) {
                    newest = it
                    searchAgain()
                }
                if (hasSites) {
                    Choice("Only your sites", onlyMine) {
                        onlyMine = it
                        searchAgain()
                    }
                }
                SearchKind.entries.forEach { offered ->
                    // Tapped again, every kind
                    Choice(offered.label, offered == kind) {
                        kind = if (it) offered else null
                        searchAgain()
                    }
                }
            }
            if (run == null) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(
                            bottom = 16.dp + WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding(),
                        ),
                ) {
                    Said(
                        "Type a file's name, spelled roughly. Chaya looks in open folders on the web (ODCrawler, Eyedex), the " +
                            "Internet Archive, YouTube, Dailymotion, PeerTube, Audius, NASA, F-Droid, arXiv and torrents. " +
                            "They receive the words you search for, and Chaya asks the servers of the files found whether " +
                            "each is still there. Add sites of your own to search them too."
                    )
                }
            } else {
                Results(run, saved, onTryAgain, onSave, onOpenPage, onLookUp, onTorrent)
            }
        }
    }
}

@Composable
private fun WordsField(words: String, onChange: (String) -> Unit, onSearch: () -> Unit, modifier: Modifier = Modifier) {
    TextField(
        value = words,
        onValueChange = onChange,
        placeholder = { Text("A file's name") },
        leadingIcon = { Icon(ChayaIcons.Search, contentDescription = null) },
        trailingIcon = if (words.isEmpty()) null else {
            {
                IconButton(onClick = { onChange("") }) {
                    Icon(ChayaIcons.Close, contentDescription = "Clear", modifier = Modifier.size(20.dp))
                }
            }
        },
        singleLine = true,
        shape = RoundedCornerShape(24.dp),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { onSearch() }),
        colors = TextFieldDefaults.colors(
            focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            focusedIndicatorColor = Color.Transparent,
            unfocusedIndicatorColor = Color.Transparent,
        ),
        modifier = modifier.fillMaxWidth().padding(horizontal = PageMargin, vertical = 8.dp),
    )
}

@Composable
private fun Choice(label: String, selected: Boolean, onChoose: (Boolean) -> Unit) {
    FilterChip(
        selected = selected,
        onClick = { onChoose(!selected) },
        label = { Text(label) },
        shape = RoundedCornerShape(16.dp),
        border = if (selected) null else BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        colors = FilterChipDefaults.filterChipColors(
            containerColor = Color.Transparent,
            labelColor = MaterialTheme.colorScheme.onSurfaceVariant,
            selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
            selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
        ),
    )
}

@Composable
private fun Results(
    run: FileSearchRun,
    saved: Set<String>,
    onTryAgain: () -> Unit,
    onSave: (FoundFile) -> Unit,
    onOpenPage: (String) -> Unit,
    onLookUp: (String) -> Unit,
    onTorrent: (FoundFile) -> Unit,
) {
    val looking = run.lookingWords
    val failed = run.failedWords
    val reducedMotion = LocalReducedMotion.current
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            bottom = 16.dp + WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding(),
        ),
    ) {
        if (looking != null) {
            item(key = "looking") {
                Column(Modifier.padding(horizontal = PageMargin, vertical = 12.dp)) {
                    Text(
                        text = looking,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.politeLiveRegion(),
                    )
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                        color = LocalChayaColors.current.signal,
                        trackColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    )
                }
            }
        }
        items(run.files, key = { it.url }) { file ->
            val inLibrary = file.url in saved || file.torrent in saved
            FileRow(
                file = file,
                saved = inLibrary,
                onSave = {
                    when (file.foundAs) {
                        FoundAs.FILE -> onSave(file)
                        FoundAs.VIDEO_PAGE, FoundAs.PAGE -> onLookUp(file.url)
                        FoundAs.TORRENT -> onTorrent(file)
                    }
                },
                onOpen = {
                    when (file.foundAs) {
                        FoundAs.FILE -> onOpenPage(file.folder ?: file.url)
                        FoundAs.VIDEO_PAGE -> onLookUp(file.url)
                        FoundAs.PAGE -> onOpenPage(file.url)
                        FoundAs.TORRENT -> if (!inLibrary) onTorrent(file)
                    }
                },
                modifier = if (reducedMotion) Modifier else Modifier.animateItem(),
            )
        }
        if (looking == null && run.files.isEmpty() && run.failed.size < run.answers.size) {
            item(key = "none") {
                Said(
                    text = "No file named like “${run.query.words}” was found. Try fewer words" + if (run.query.kind != null) ", or every kind of file." else ".",
                    modifier = Modifier.politeLiveRegion(),
                )
            }
        }
        if (failed.isNotEmpty()) {
            item(key = "failed") {
                Column(Modifier.padding(horizontal = PageMargin, vertical = 12.dp)) {
                    failed.forEach {
                        Text(
                            text = it,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.assertiveLiveRegion(),
                        )
                    }
                    TextButton(onClick = onTryAgain, contentPadding = PaddingValues(0.dp)) { Text("Try again") }
                }
            }
        }
    }
}

@Composable
private fun FileRow(file: FoundFile, saved: Boolean, onSave: () -> Unit, onOpen: () -> Unit, modifier: Modifier = Modifier) {
    val detailBelow = isLargeText()
    val actionable = !(file.foundAs == FoundAs.TORRENT && saved)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = MinTouchTarget)
            .then(
                if (actionable) Modifier.clickable(role = Role.Button, onClickLabel = opensAs(file.foundAs), onClick = onOpen)
                else Modifier,
            )
            .padding(start = PageMargin, end = IconEdge, top = 8.dp, bottom = 8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Picture(file)
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = file.name,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = if (detailBelow) 4 else 3,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!detailBelow) {
                    FileDetail(file.detail, maxLines = 2)
                }
            }
            IconButton(onClick = onSave, enabled = !saved) {
                Icon(
                    imageVector = if (saved) ChayaIcons.Done else ChayaIcons.Download,
                    contentDescription = if (saved) "${file.name} is in the Library" else "Save ${file.name}",
                    tint = if (saved) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                )
            }
        }
        if (detailBelow) {
            Spacer(Modifier.height(8.dp))
            FileDetail(
                text = file.detail,
                maxLines = 4,
                modifier = Modifier.fillMaxWidth().padding(end = PageMargin - IconEdge),
            )
        }
    }
}

@Composable
private fun FileDetail(text: String, maxLines: Int, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium.tabular,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier,
    )
}

private fun opensAs(foundAs: FoundAs): String = when (foundAs) {
    FoundAs.FILE -> "Open its folder"
    FoundAs.VIDEO_PAGE -> "See its qualities"
    FoundAs.PAGE -> "Open the page"
    FoundAs.TORRENT -> "Save it"
}

internal val LocalSearchThumbnailImageLoader = staticCompositionLocalOf<ImageLoader?> { null }

/** The result's picture; its kind's icon underneath shows through until it loads, or without one. */
@Composable
private fun Picture(file: FoundFile) {
    val context = LocalContext.current
    val imageLoader = LocalSearchThumbnailImageLoader.current ?: remember(context.applicationContext) {
        SearchThumbnailLoader.forContext(context)
    }
    val thumbnailUrl = file.thumbnailUrl?.takeIf { it.startsWith("https://") }
    Box(
        modifier = Modifier
            .size(width = 104.dp, height = 64.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = if (file.foundAs == FoundAs.PAGE) ChayaIcons.Globe else iconOf(file.kind),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(24.dp),
        )
        if (thumbnailUrl != null) {
            AsyncImage(
                model = thumbnailUrl,
                contentDescription = null,
                imageLoader = imageLoader,
                contentScale = ContentScale.Crop,
                modifier = Modifier.matchParentSize(),
            )
        }
    }
}

private fun iconOf(kind: SearchKind?): ImageVector = when (kind) {
    SearchKind.VIDEO -> ChayaIcons.Movie
    SearchKind.AUDIO -> ChayaIcons.MusicNote
    SearchKind.PICTURE -> ChayaIcons.Pictures
    SearchKind.ARCHIVE -> ChayaIcons.FolderZip
    SearchKind.DOCUMENT, null -> ChayaIcons.Document
}

/** A paragraph in the place of results. */
@Composable
private fun Said(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.fillMaxWidth().padding(horizontal = PageMargin, vertical = 24.dp).then(modifier),
    )
}
