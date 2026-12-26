package com.chaya.app.library

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import com.chaya.app.download.DownloadTask
import com.chaya.app.downloads.displayTitle
import com.chaya.app.ui.navigation.PictureViewerMode
import kotlinx.coroutines.launch
import java.io.File

/**
 * Route host for [PictureViewer]: resolves standalone pictures, multi-file posts, or pictures inside a ZIP
 * from [tasks] and [files]. Pops immediately if [taskId] is missing or deleted. [tasks] is null until the stored
 * downloads are loaded: a viewer brought back after Android closed the app waits for them rather than closing.
 */
@Composable
internal fun PictureViewerRoute(
    taskId: Long,
    mode: PictureViewerMode,
    startIndex: Int,
    tasks: List<DownloadTask>?,
    files: LibraryFiles?,
    onClose: () -> Unit,
    onPlay: (Long) -> Unit,
    onOpenExternal: (DownloadTask, (String) -> Unit) -> Unit,
    onShareTasks: (List<DownloadTask>, (String) -> Unit) -> Unit,
    onShareFile: (File, String, (String) -> Unit) -> Unit,
    onSaveFile: (File, String, String, (String) -> Unit) -> Unit,
) {
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    fun message(text: String) {
        scope.launch { snackbarHostState.showSnackbar(text) }
    }

    if (tasks == null) {
        Box(modifier = Modifier.fillMaxSize().background(Color.Black))
        return
    }
    if (mode == PictureViewerMode.ZIP) {
        val zipTask = tasks.firstOrNull { it.id == taskId }
        if (zipTask == null) {
            LaunchedEffect(Unit) { onClose() }
            return
        }
        val zipPictures by produceState<List<ZipItem>?>(initialValue = null, zipTask.id) {
            // A ZIP that can no longer be read has no pictures to show: the viewer closes, as for a missing one
            value = files?.zipItems(zipTask)?.getOrNull().orEmpty().filter { it.kind == FileKind.PICTURE }
        }
        val pictures = zipPictures
        if (pictures == null) {
            Box(modifier = Modifier.fillMaxSize().background(Color.Black))
            return
        }
        if (pictures.isEmpty()) {
            LaunchedEffect(Unit) { onClose() }
            return
        }
        fun withFile(item: ZipItem, use: (File) -> Unit) {
            scope.launch {
                val file = files?.zipFile(zipTask, item)
                if (file != null) use(file) else message("Couldn't take ${item.name} out of the ZIP")
            }
        }
        val pages = remember(zipTask.id, pictures) {
            pictures.map { picture ->
                ViewerPage(
                    key = picture.path,
                    title = picture.name,
                    model = null,
                    load = { files?.zipFile(zipTask, picture) },
                )
            }
        }
        Box(modifier = Modifier.fillMaxSize()) {
            PictureViewer(
                pages = pages,
                start = startIndex.coerceIn(0, pages.lastIndex),
                onClose = onClose,
                onShare = { index ->
                    pictures.getOrNull(index)?.let { item ->
                        withFile(item) { onShareFile(it, LibraryIntents.mimeOf(item.name), ::message) }
                    }
                },
                onPlay = {},
                onSave = { index ->
                    pictures.getOrNull(index)?.let { item ->
                        withFile(item) { onSaveFile(it, item.name, LibraryIntents.mimeOf(item.name), ::message) }
                    }
                },
            )
            SnackbarHost(
                snackbarHostState,
                modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding(),
            )
        }
        return
    }

    val resolved = remember(tasks, taskId, mode) {
        resolvePictureViewerPages(tasks, taskId, post = mode == PictureViewerMode.POST)
    }
    if (resolved == null) {
        LaunchedEffect(Unit) { onClose() }
        return
    }
    val pages = remember(resolved.tasks, files) {
        resolved.tasks.map { task ->
            val video = kindOf(task) == FileKind.VIDEO
            ViewerPage(
                key = "task:${task.id}",
                title = displayTitle(task),
                // A video in a post shows a frame of itself, else the post's poster, under its play button.
                model = if (video) task.thumbnailUrl else task.filePath?.let(::File) ?: task.thumbnailUrl,
                isVideo = video,
                load = if (video && files != null) suspend { files.frameFor(task) ?: task.thumbnailUrl } else null,
            )
        }
    }
    Box(modifier = Modifier.fillMaxSize()) {
        PictureViewer(
            pages = pages,
            start = resolved.startIndex,
            onClose = onClose,
            onShare = { index ->
                resolved.tasks.getOrNull(index)?.let { task -> onShareTasks(listOf(task), ::message) }
            },
            onPlay = { index ->
                resolved.tasks.getOrNull(index)?.let { task ->
                    if (playsInChaya(task)) onPlay(task.id) else onOpenExternal(task, ::message)
                }
            },
        )
        SnackbarHost(
            snackbarHostState,
            modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding(),
        )
    }
}

/**
 * Route host for [ZipView]: resolves the ZIP task from [tasks], lists its entries, and routes picture taps
 * to [onOpenPicture] so Back returns to [ZipView]. Pops immediately if [taskId] is missing or deleted; [tasks] is
 * null until the stored downloads are loaded, and the viewer waits for them, as [PictureViewerRoute] does.
 */
@Composable
internal fun ZipViewerRoute(
    taskId: Long,
    tasks: List<DownloadTask>?,
    files: LibraryFiles?,
    onClose: () -> Unit,
    onOpenPicture: (Long, Int) -> Unit,
    onOpenFile: (String, File, String, (String) -> Unit) -> Unit,
    onShareFile: (File, String, (String) -> Unit) -> Unit,
    onSaveFile: (File, String, String, (String) -> Unit) -> Unit,
) {
    if (tasks == null) {
        Box(modifier = Modifier.fillMaxSize().background(Color.Black))
        return
    }
    val zipTask = tasks.firstOrNull { it.id == taskId }
    if (zipTask == null) {
        LaunchedEffect(Unit) { onClose() }
        return
    }
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    fun message(text: String) {
        scope.launch { snackbarHostState.showSnackbar(text) }
    }

    var retry by remember(zipTask.id) { mutableIntStateOf(0) }
    val zipState by produceState<ZipLoadState>(initialValue = ZipLoadState.Loading, zipTask.id, retry) {
        value = ZipLoadState.Loading
        value = ZipLoadState.of(files?.zipItems(zipTask) ?: Result.success(emptyList()))
    }
    val zipItems = (zipState as? ZipLoadState.Ready)?.items.orEmpty()
    suspend fun fileOf(item: ZipItem) = files?.zipFile(zipTask, item)
    fun withFile(item: ZipItem, use: (File) -> Unit) {
        scope.launch {
            val file = fileOf(item)
            if (file != null) use(file) else message("Couldn't take ${item.name} out of the ZIP")
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        ZipView(
            title = displayTitle(zipTask),
            state = zipState,
            fileFor = ::fileOf,
            onClose = onClose,
            onRetry = { retry++ },
            onView = { item ->
                if (item.kind == FileKind.PICTURE) {
                    val pictures = zipItems.filter { it.kind == FileKind.PICTURE }
                    val index = pictures.indexOf(item).coerceAtLeast(0)
                    onOpenPicture(zipTask.id, index)
                } else {
                    withFile(item) { onOpenFile(item.name, it, LibraryIntents.mimeOf(item.name), ::message) }
                }
            },
            onShare = { item -> withFile(item) { onShareFile(it, LibraryIntents.mimeOf(item.name), ::message) } },
            onSave = { item -> withFile(item) { onSaveFile(it, item.name, LibraryIntents.mimeOf(item.name), ::message) } },
        )
        SnackbarHost(
            snackbarHostState,
            modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding(),
        )
    }
}
