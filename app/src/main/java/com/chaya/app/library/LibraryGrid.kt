package com.chaya.app.library

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.chaya.app.download.DownloadTask
import com.chaya.app.downloads.libraryDays
import com.chaya.app.ui.components.MinTouchTarget
import com.chaya.app.ui.components.SectionLabel
import com.chaya.app.ui.navigation.coverShape
import com.chaya.app.ui.navigation.sharedCover
import com.chaya.app.ui.theme.ChayaIcons
import com.chaya.app.ui.theme.PageMargin
import com.chaya.app.ui.theme.rememberHaptics
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Finished downloads as square tiles: pictures show themselves, videos a frame, a post's files one tile with
 * their count. Tap opens; a long press starts choosing several, and while choosing a tap adds or removes.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun LibraryGrid(
    state: LazyGridState,
    items: List<LibraryItem>,
    selected: Set<String>,
    /** Downloads still running, waiting or paused: the list is where they are followed. */
    unfinished: Int,
    files: LibraryFiles?,
    onShowList: () -> Unit,
    onOpen: (LibraryItem) -> Unit,
    onToggle: (LibraryItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    val choosing = selected.isNotEmpty()
    val haptics = rememberHaptics()
    val days = remember(items) { libraryDays(items) }
    // Stage's cards, two or more to a row, under the day each was saved; room at the foot for Chaya's bar
    LazyVerticalGrid(
        state = state,
        columns = GridCells.Adaptive(minSize = 150.dp),
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = PageMargin, end = PageMargin, top = 4.dp, bottom = 120.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (unfinished > 0) {
            item(key = "unfinished", span = { GridItemSpan(maxLineSpan) }) {
                UnfinishedPill(unfinished, onShowList)
            }
        }
        days.forEach { day ->
            item(key = "day:${day.title}", span = { GridItemSpan(maxLineSpan) }) {
                // The rows are already 8dp apart
                SectionLabel(day.title, below = 0.dp)
            }
            items(day.items, key = { it.key }) { item ->
                val isSelected = item.key in selected
                SavedCard(
                    item = item,
                    selected = if (choosing) isSelected else null,
                    files = files,
                    modifier = Modifier.padding(bottom = 8.dp).combinedClickable(
                        role = Role.Button,
                        onClickLabel = when {
                            !choosing -> "Open"
                            isSelected -> "Deselect"
                            else -> "Select"
                        },
                        onLongClickLabel = if (isSelected) "Deselect" else "Select",
                        onClick = { if (choosing) onToggle(item) else onOpen(item) },
                        onLongClick = {
                            haptics.held()
                            onToggle(item)
                        },
                    ),
                )
            }
        }
    }
}

@Composable
private fun UnfinishedPill(count: Int, onClick: () -> Unit) {
    Box(modifier = Modifier.padding(bottom = 8.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = MinTouchTarget)
                .clip(RoundedCornerShape(16.dp))
                .background(MaterialTheme.colorScheme.primaryContainer)
                .clickable(onClick = onClick)
                .padding(horizontal = 12.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                ChayaIcons.Download,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = "$count still downloading · Show list",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
            )
        }
    }
}

/** What a tile is called to a screen reader: its title, and its details when present. */
internal fun tileLabel(item: LibraryItem): String {
    val details = cardDetails(item)
    return if (details.isBlank()) item.title else "${item.title}, $details"
}

/**
 * A saved thing in the Library's grid (DESIGN.md, Saved card): its picture at 16:10 with its badges, its name, and what
 * it is. [modifier] gives its width and what a tap does.
 */
@Composable
internal fun SavedCard(item: LibraryItem, files: LibraryFiles?, modifier: Modifier = Modifier, selected: Boolean? = null) {
    Column(
        modifier = Modifier
            // Rounded where the picture is, and square at the foot, where it cut the caption's first letter
            .clip(RoundedCornerShape(topStart = 14.dp, topEnd = 14.dp))
            .then(modifier)
            .semantics(mergeDescendants = true) {
                contentDescription = tileLabel(item)
                if (selected != null) this.selected = selected
            },
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Picture(item, selected == true, files)
        // What the caption says is the card's name, already its description: read once, not again as text
        Column(modifier = Modifier.clearAndSetSemantics {}) {
            Text(
                text = item.title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onBackground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = cardDetails(item),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** A card's picture at 16:10, Stage's frame: the picture itself, a frame of a video, or its kind's icon. */
@Composable
private fun Picture(item: LibraryItem, selected: Boolean, files: LibraryFiles?) {
    val cover = item.cover
    val kind = kindOf(cover)
    val picture = rememberCover(cover, files)
    Box(
        modifier = Modifier
            .then(if (item is LibraryItem.Single && kind == FileKind.VIDEO) Modifier.sharedCover(cover.id) else Modifier)
            .coverShape { 16f / 10f }
            .shadow(2.dp, RoundedCornerShape(14.dp))
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .then(
                if (selected) Modifier.border(3.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(14.dp))
                else Modifier
            ),
    ) {
        if (picture != null) {
            AsyncImage(
                model = picture,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            // Its name is under it
            Icon(iconFor(kind), contentDescription = null, tint = tintFor(kind), modifier = Modifier.align(Alignment.Center).size(28.dp))
        }

        if (kind == FileKind.VIDEO) {
            Badge(Modifier.align(Alignment.BottomStart)) {
                Icon(ChayaIcons.Play, contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp))
            }
        }
        if (item is LibraryItem.Post) {
            Badge(Modifier.align(Alignment.TopEnd).clearAndSetSemantics {}) {
                Icon(ChayaIcons.Pictures, contentDescription = null, tint = Color.White, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(4.dp))
                Text("${item.tasks.size}", style = MaterialTheme.typography.labelMedium, color = Color.White)
            }
        }
        if (selected) {
            Icon(
                ChayaIcons.CheckCircle,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(8.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surface)
                    .size(22.dp),
            )
        }
    }
}

/** A tile without a picture: its kind's icon over its name. */
@Composable
internal fun NamedIcon(icon: ImageVector, name: String, tint: Color) {
    Column(
        modifier = Modifier.fillMaxSize().padding(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(28.dp))
        Spacer(Modifier.size(8.dp))
        Text(
            text = name,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun Badge(modifier: Modifier, content: @Composable () -> Unit) {
    Row(
        modifier = modifier
            .padding(8.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(Color.Black.copy(alpha = 0.55f))
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) { content() }
}

internal fun iconFor(kind: FileKind?): ImageVector = when (kind) {
    FileKind.VIDEO -> ChayaIcons.Movie
    FileKind.PICTURE -> ChayaIcons.Pictures
    FileKind.AUDIO -> ChayaIcons.MusicNote
    FileKind.ZIP -> ChayaIcons.FolderZip
    null -> ChayaIcons.Document
}

@Composable
internal fun tintFor(kind: FileKind?): Color =
    if (kind == FileKind.AUDIO) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary

/**
 * What a tile shows: a picture's own file, a frame of a video (else the site's poster), nothing for the rest.
 * Worked out off the main thread.
 */
@Composable
internal fun rememberCover(task: DownloadTask, files: LibraryFiles?, large: Boolean = false): Any? {
    val cover by produceState<Any?>(initialValue = null, task.id, task.filePath, task.thumbnailUrl, large) {
        value = when (kindOf(task)) {
            FileKind.PICTURE -> withContext(Dispatchers.IO) { task.filePath?.let(::File)?.takeIf { it.isFile } }
                ?: task.thumbnailUrl
            FileKind.VIDEO -> (if (large) files?.largeFrameFor(task) else files?.frameFor(task)) ?: task.thumbnailUrl
            else -> null
        }
    }
    return cover
}
