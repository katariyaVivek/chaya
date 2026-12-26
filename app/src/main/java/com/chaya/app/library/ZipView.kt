package com.chaya.app.library

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.chaya.app.ui.components.ScreenHeader
import com.chaya.app.ui.components.assertiveLiveRegion
import com.chaya.app.ui.components.politeLiveRegion
import com.chaya.app.ui.theme.ChayaIcons
import com.chaya.app.ui.theme.LocalChayaColors
import com.chaya.app.ui.theme.PageMargin
import com.chaya.app.ui.theme.StaggeredAppear
import com.chaya.app.ui.theme.pressScale
import com.chaya.app.ui.theme.rememberHaptics
import java.io.File
import java.io.FileNotFoundException

/** Loading, ready, or failed state when reading an account's ZIP. */
sealed interface ZipLoadState {
    data object Loading : ZipLoadState
    data class Ready(val items: List<ZipItem>) : ZipLoadState
    data class Failed(val message: String) : ZipLoadState

    companion object {
        /** What reading a ZIP's listing came to, with a missing file told apart from one that cannot be read. */
        fun of(result: Result<List<ZipItem>>): ZipLoadState = result.fold(
            onSuccess = { Ready(it) },
            onFailure = { error ->
                Failed(
                    when (error) {
                        is FileNotFoundException -> "This ZIP file isn't on this phone anymore."
                        else -> "Couldn't read this ZIP. Check that the file is still on your phone and try again."
                    }
                )
            },
        )
    }
}

/**
 * What an account's ZIP holds, as a grid. A picture opens in the viewer; anything else opens in another app.
 * A long press offers Open, Share and Save to phone for that one file. Files are taken out one at a time, as
 * they are shown or used.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ZipView(
    title: String,
    state: ZipLoadState,
    /** The file taken out for [ZipItem], or null when it cannot be. */
    fileFor: suspend (ZipItem) -> File?,
    onClose: () -> Unit,
    onRetry: () -> Unit,
    onView: (ZipItem) -> Unit,
    onShare: (ZipItem) -> Unit,
    onSave: (ZipItem) -> Unit,
) {
    BackHandler(onBack = onClose)
    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(modifier = Modifier.fillMaxSize()) {
            ScreenHeader(title = title, onBack = onClose)
            val readyWithItems = state is ZipLoadState.Ready && state.items.isNotEmpty()
            Text(
                text = when (state) {
                    ZipLoadState.Loading -> "Opening archive"
                    is ZipLoadState.Failed -> "Couldn't read archive"
                    is ZipLoadState.Ready -> when (state.items.size) {
                        1 -> "1 file"
                        else -> "${state.items.size} files"
                    }
                },
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .padding(start = PageMargin, end = PageMargin, bottom = 8.dp)
                    .then(if (readyWithItems) Modifier.politeLiveRegion() else Modifier),
            )
            when (state) {
                ZipLoadState.Loading -> ZipLoadingState(modifier = Modifier.weight(1f))
                is ZipLoadState.Failed -> ZipErrorState(
                    message = state.message,
                    onRetry = onRetry,
                    modifier = Modifier.weight(1f),
                )
                is ZipLoadState.Ready -> if (state.items.isEmpty()) {
                    ZipEmptyState(modifier = Modifier.weight(1f))
                } else {
                    val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
                    LazyVerticalGrid(
                        columns = GridCells.Adaptive(minSize = 112.dp),
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(start = PageMargin, end = PageMargin, bottom = 24.dp + navBarBottom),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        itemsIndexed(state.items, key = { _, item -> item.path }) { _, item ->
                            ZipTile(item, fileFor, onView, onShare, onSave)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ZipLoadingState(modifier: Modifier = Modifier) {
    Box(
        modifier = modifier.fillMaxWidth().navigationBarsPadding(),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            CircularProgressIndicator(
                modifier = Modifier.size(32.dp),
                color = LocalChayaColors.current.signal,
                strokeWidth = 3.dp,
            )
            Spacer(Modifier.height(16.dp))
            Text(
                text = "Reading the ZIP",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.politeLiveRegion(),
            )
        }
    }
}

@Composable
private fun ZipEmptyState(modifier: Modifier = Modifier) {
    Box(
        modifier = modifier.fillMaxWidth().navigationBarsPadding(),
        contentAlignment = Alignment.Center,
    ) {
        StaggeredAppear(index = 0) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Box(
                    modifier = Modifier
                        .size(72.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = ChayaIcons.FolderZip,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(30.dp),
                    )
                }
                Spacer(Modifier.height(16.dp))
                Text(
                    text = "No files in this ZIP",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.politeLiveRegion(),
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "Nothing in this ZIP can be shown.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(horizontal = 40.dp),
                )
            }
        }
    }
}

@Composable
private fun ZipErrorState(
    message: String,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier.fillMaxWidth().navigationBarsPadding(),
        contentAlignment = Alignment.Center,
    ) {
        StaggeredAppear(index = 0) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Box(
                    modifier = Modifier
                        .size(72.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = ChayaIcons.Error,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(30.dp),
                    )
                }
                Spacer(Modifier.height(16.dp))
                Text(
                    text = "Couldn't open this ZIP",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(horizontal = 40.dp).assertiveLiveRegion(),
                )
                Spacer(Modifier.height(20.dp))
                Button(
                    onClick = onRetry,
                    shape = CircleShape,
                    modifier = Modifier.heightIn(min = 48.dp).pressScale(0.98f),
                ) {
                    Text("Try again", style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ZipTile(
    item: ZipItem,
    fileFor: suspend (ZipItem) -> File?,
    onView: (ZipItem) -> Unit,
    onShare: (ZipItem) -> Unit,
    onSave: (ZipItem) -> Unit,
) {
    val haptics = rememberHaptics()
    var menuOpen by remember { mutableStateOf(false) }
    // Only pictures are taken out to be shown; a video's frame would mean unpacking the whole video.
    val picture by produceState<File?>(initialValue = null, item.path) {
        if (item.kind == FileKind.PICTURE) value = fileFor(item)
    }
    Box(
        modifier = Modifier
            .aspectRatio(1f)
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .combinedClickable(
                onClickLabel = "Open",
                onLongClickLabel = "More actions",
                onClick = { onView(item) },
                onLongClick = {
                    haptics.held()
                    menuOpen = true
                },
            )
            .semantics(mergeDescendants = true) { contentDescription = item.name },
    ) {
        val shown = picture
        if (shown != null) {
            AsyncImage(model = shown, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        } else {
            NamedIcon(iconFor(item.kind), item.name, tint = tintFor(item.kind))
        }
        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
            DropdownMenuItem(text = { Text("Open") }, onClick = { menuOpen = false; onView(item) })
            DropdownMenuItem(text = { Text("Share") }, onClick = { menuOpen = false; onShare(item) })
            DropdownMenuItem(text = { Text("Save to phone") }, onClick = { menuOpen = false; onSave(item) })
        }
    }
}
