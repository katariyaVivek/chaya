package com.chaya.app.history

import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.chaya.app.ChayaApplication
import com.chaya.app.database.HistoryEntity
import com.chaya.app.detection.MediaUrlClassifier
import com.chaya.app.find.FindQuery
import com.chaya.app.find.Kept
import com.chaya.app.ui.components.ClosestNote
import com.chaya.app.ui.components.HeaderButton
import com.chaya.app.ui.components.IconEdge
import com.chaya.app.ui.components.MinTouchTarget
import com.chaya.app.ui.components.ScreenHeader
import com.chaya.app.ui.components.SectionLabel
import com.chaya.app.ui.components.SiteMonogram
import com.chaya.app.ui.theme.ChayaIcons
import com.chaya.app.ui.theme.PageMargin
import java.text.DateFormat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Initial and incremental row window size for the History screen. */
internal const val HISTORY_PAGE_SIZE = 100

/** How close to the bottom of the list the user scrolls before loading the next window. */
private const val HISTORY_LOAD_MORE_THRESHOLD = 10

/** Pause before running a history search query against SQLite. */
internal const val HISTORY_SEARCH_DEBOUNCE_MILLIS = 150L

/** The pages seen, by day, newest first; search, delete one, clear a span, or stop recording. */
@Composable
fun HistoryScreen(onNavigateBack: () -> Unit, onOpen: (String) -> Unit) {
    val record = (LocalContext.current.applicationContext as ChayaApplication).browsing
    HistoryScreen(
        record = record,
        onNavigateBack = onNavigateBack,
        onOpen = onOpen,
    )
}

@Composable
internal fun HistoryScreen(
    record: BrowsingRecord,
    onNavigateBack: () -> Unit,
    onOpen: (String) -> Unit,
    now: Long = remember { System.currentTimeMillis() },
    zone: ZoneId = ZoneId.systemDefault(),
    pageSize: Int = HISTORY_PAGE_SIZE,
    searchDebounceMillis: Long = HISTORY_SEARCH_DEBOUNCE_MILLIS,
) {
    val recording by record.recording.collectAsState()
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    var debouncedQuery by remember { mutableStateOf("") }
    var limit by remember(pageSize) { mutableIntStateOf(pageSize) }
    var loadedCount by remember(record) { mutableIntStateOf(0) }
    var days by remember(record) { mutableStateOf(emptyList<Pair<String, List<HistoryEntity>>>()) }
    var closest by remember(record) { mutableStateOf(false) }

    LaunchedEffect(query, pageSize, searchDebounceMillis) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) {
            debouncedQuery = ""
        } else {
            delay(searchDebounceMillis)
            debouncedQuery = trimmed
        }
        limit = pageSize
    }

    LaunchedEffect(record, debouncedQuery, limit, now, zone) {
        val flow = if (debouncedQuery.isEmpty()) {
            record.recentHistory(limit).map { Kept(it) }
        } else {
            record.matchingHistory(debouncedQuery, limit)
        }
        flow
            .map { kept -> kept to historyByDay(kept.items, now, zone) }
            .flowOn(Dispatchers.Default)
            .collect { (kept, grouped) ->
                loadedCount = kept.items.size
                closest = kept.closest
                days = grouped
            }
    }

    HistoryScaffold(
        days = days,
        closest = closest,
        query = query,
        onQueryChange = { query = it },
        recording = recording,
        onRecordingChange = record::setRecording,
        // The navigation host goes back to the browser once a page is picked.
        onOpen = onOpen,
        onDelete = { url -> scope.launch { record.removeFromHistory(url) } },
        onClear = { range -> scope.launch { record.clearHistory(range) } },
        onNavigateBack = onNavigateBack,
        hasMore = loadedCount >= limit,
        loadedCount = loadedCount,
        onLoadMore = { limit += pageSize },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HistoryContent(
    rows: List<HistoryEntity>,
    recording: Boolean,
    onRecordingChange: (Boolean) -> Unit,
    onOpen: (String) -> Unit,
    onDelete: (String) -> Unit,
    onClear: (ClearRange) -> Unit,
    onNavigateBack: () -> Unit,
    now: Long = System.currentTimeMillis(),
    zone: ZoneId = ZoneId.systemDefault(),
) {
    var query by remember { mutableStateOf("") }
    val shown = remember(rows, query) { FindQuery(query).keep(rows) { pageText(it.url, it.title) } }
    val days = remember(shown, now, zone) { historyByDay(shown.items, now, zone) }

    HistoryScaffold(
        days = days,
        closest = shown.closest,
        query = query,
        onQueryChange = { query = it },
        recording = recording,
        onRecordingChange = onRecordingChange,
        onOpen = onOpen,
        onDelete = onDelete,
        onClear = onClear,
        onNavigateBack = onNavigateBack,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HistoryScaffold(
    days: List<Pair<String, List<HistoryEntity>>>,
    /** Whether the pages are only the nearest to the words searched for. */
    closest: Boolean,
    query: String,
    onQueryChange: (String) -> Unit,
    recording: Boolean,
    onRecordingChange: (Boolean) -> Unit,
    onOpen: (String) -> Unit,
    onDelete: (String) -> Unit,
    onClear: (ClearRange) -> Unit,
    onNavigateBack: () -> Unit,
    hasMore: Boolean = false,
    loadedCount: Int = 0,
    onLoadMore: (() -> Unit)? = null,
) {
    var menuOpen by remember { mutableStateOf(false) }
    var clearing by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()

    if (onLoadMore != null && hasMore) {
        val shouldLoadMore by remember(listState) {
            derivedStateOf {
                val layoutInfo = listState.layoutInfo
                val totalItems = layoutInfo.totalItemsCount
                val lastVisible = layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: return@derivedStateOf false
                val threshold = minOf(HISTORY_LOAD_MORE_THRESHOLD, (totalItems / 4).coerceAtLeast(1))
                totalItems > 0 && lastVisible >= totalItems - 1 - threshold
            }
        }
        LaunchedEffect(shouldLoadMore, loadedCount) {
            if (shouldLoadMore) onLoadMore()
        }
    }

    Scaffold(
        topBar = {
            ScreenHeader("History", onBack = onNavigateBack) {
                Box {
                    HeaderButton(ChayaIcons.More, "More", onClick = { menuOpen = true })
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        DropdownMenuItem(
                            text = { Text("Clear history") },
                            onClick = {
                                menuOpen = false
                                clearing = true
                            },
                        )
                    }
                }
            }
        },
        containerColor = MaterialTheme.colorScheme.background,
    ) { padding ->
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(bottom = 24.dp),
        ) {
            item(key = "recording") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = MinTouchTarget)
                        .toggleable(value = recording, role = Role.Switch, onValueChange = onRecordingChange)
                        .padding(horizontal = PageMargin, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Save history", style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
                        Text(
                            text = if (recording) "Pages you open are kept on this phone only" else "Off: pages you open are not kept",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(checked = recording, onCheckedChange = null)
                }
            }
            item(key = "search") {
                SearchField(query, onChange = onQueryChange, placeholder = "Search history")
            }
            if (closest) item(key = "closest") { ClosestNote() }
            if (days.isEmpty()) {
                item(key = "empty") {
                    Empty(if (query.isBlank()) "Pages you open show up here." else "Nothing in history matches “${query.trim()}”")
                }
            }
            days.forEach { (day, pages) ->
                item(key = "day:$day") {
                    SectionLabel(day, Modifier.padding(horizontal = PageMargin))
                }
                items(pages, key = { "page:${it.url}" }) { page ->
                    PageRow(
                        url = page.url,
                        title = page.title,
                        detail = timeOf(page.visitedAt),
                        onOpen = { onOpen(page.url) },
                        onRemove = { onDelete(page.url) },
                        removeLabel = "Delete ${page.title.ifBlank { page.url }} from history",
                    )
                }
            }
        }
    }

    if (clearing) ClearDialog(onClear = { range ->
        clearing = false
        onClear(range)
    }, onDismiss = { clearing = false })
}

@Composable
internal fun ClearDialog(onClear: (ClearRange) -> Unit, onDismiss: () -> Unit) {
    var range by remember { mutableStateOf(ClearRange.LAST_HOUR) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Clear history") },
        text = {
            Column(Modifier.selectableGroup().verticalScroll(rememberScrollState())) {
                ClearRange.entries.forEach { option ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = MinTouchTarget)
                            .clip(RoundedCornerShape(14.dp))
                            .selectable(selected = option == range, role = Role.RadioButton, onClick = { range = option })
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = option == range, onClick = null)
                        Spacer(Modifier.width(8.dp))
                        Text(option.label, style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { onClear(range) }) { Text("Clear") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/**
 * A search pill above a list. With [onSearch] the keyboard's key is *Search* and runs it; with [onClear] a cross
 * empties the field.
 */
@Composable
internal fun SearchField(
    query: String,
    onChange: (String) -> Unit,
    placeholder: String,
    onSearch: (() -> Unit)? = null,
    onClear: (() -> Unit)? = null,
) {
    TextField(
        value = query,
        onValueChange = onChange,
        placeholder = { Text(placeholder) },
        leadingIcon = { Icon(ChayaIcons.Search, contentDescription = null) },
        trailingIcon = onClear?.takeIf { query.isNotEmpty() }?.let { clear ->
            { IconButton(onClick = clear) { Icon(ChayaIcons.Close, contentDescription = "Clear search") } }
        },
        keyboardOptions = if (onSearch != null) KeyboardOptions(imeAction = ImeAction.Search) else KeyboardOptions.Default,
        keyboardActions = if (onSearch != null) KeyboardActions(onSearch = { onSearch() }) else KeyboardActions.Default,
        singleLine = true,
        shape = RoundedCornerShape(24.dp),
        colors = TextFieldDefaults.colors(
            focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            focusedIndicatorColor = Color.Transparent,
            unfocusedIndicatorColor = Color.Transparent,
        ),
        modifier = Modifier.fillMaxWidth().padding(horizontal = PageMargin, vertical = 8.dp),
    )
}

/** One page: the site's monogram, its title and site, and an × to remove it. */
@Composable
internal fun PageRow(url: String, title: String, detail: String, onOpen: () -> Unit, onRemove: () -> Unit, removeLabel: String) {
    val host = MediaUrlClassifier.hostOf(url)?.removePrefix("www.") ?: url
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = MinTouchTarget)
            .padding(end = IconEdge),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .defaultMinSize(minHeight = MinTouchTarget)
                .clickable(role = Role.Button, onClick = onOpen)
                .padding(start = PageMargin, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SiteMonogram(
                text = host.firstOrNull()?.uppercase() ?: "?",
                size = 40.dp,
                shape = CircleShape,
                textStyle = MaterialTheme.typography.titleSmall,
            )
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = title.ifBlank { host },
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = if (detail.isEmpty()) host else "$host · $detail",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        IconButton(onClick = onRemove) {
            Icon(ChayaIcons.Close, contentDescription = removeLabel, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
        }
    }
}

@Composable
internal fun Empty(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.fillMaxWidth().padding(horizontal = PageMargin, vertical = 32.dp),
    )
}

private fun timeOf(millis: Long): String = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(millis))

/** Pages grouped by the day they were last seen, newest day first: "Today", "Yesterday", then dates. */
internal fun historyByDay(rows: List<HistoryEntity>, now: Long, zone: ZoneId): List<Pair<String, List<HistoryEntity>>> {
    if (rows.isEmpty()) return emptyList()
    val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    val format = DateTimeFormatter.ofPattern("EEEE, d MMMM")
    val formatWithYear = DateTimeFormatter.ofPattern("EEEE, d MMMM yyyy")
    val ordered = if (isSortedDescendingByVisitedAt(rows)) rows else rows.sortedByDescending { it.visitedAt }
    return ordered
        .groupBy { Instant.ofEpochMilli(it.visitedAt).atZone(zone).toLocalDate() }
        .map { (day: LocalDate, pages) ->
            val label = when (day) {
                today -> "Today"
                today.minusDays(1) -> "Yesterday"
                else -> day.format(if (day.year == today.year) format else formatWithYear)
            }
            label to pages
        }
}

private fun isSortedDescendingByVisitedAt(rows: List<HistoryEntity>): Boolean {
    for (i in 1 until rows.size) {
        if (rows[i].visitedAt > rows[i - 1].visitedAt) return false
    }
    return true
}
