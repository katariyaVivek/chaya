package com.chaya.app.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.chaya.app.detection.MediaNamer
import com.chaya.app.download.DownloadNotification.formatFileSize
import com.chaya.app.download.QualityCap
import com.chaya.app.filesearch.LocalSearchThumbnailImageLoader
import com.chaya.app.filesearch.SearchThumbnailLoader
import com.chaya.app.platform.ItemKind
import com.chaya.app.platform.LinkState
import com.chaya.app.platform.Platform
import com.chaya.app.platform.PlatformChoice
import com.chaya.app.platform.PlaylistKind
import com.chaya.app.platform.PlaylistMatch
import com.chaya.app.platform.PlaylistState
import com.chaya.app.platform.PlaylistVideo
import com.chaya.app.platform.PostItem
import com.chaya.app.platform.firstPick
import com.chaya.app.subtitles.SubtitlePipeline
import com.chaya.app.subtitles.pipelineCaption
import com.chaya.app.subtitles.pipelineLanguageName
import com.chaya.app.ui.player.translateTargets
import com.chaya.app.ui.theme.ChayaIcons
import com.chaya.app.ui.theme.PageMargin
import com.chaya.app.ui.theme.isLargeText
import com.chaya.app.ui.theme.pressScale
import com.chaya.app.ui.theme.rememberHaptics

/**
 * The video behind a link on YouTube, Instagram, TikTok or X: a note while it is being found, then what was
 * found with the qualities it can be saved at, or why it cannot be saved. A post with pictures shows every
 * item in it instead; [onSavePost] gets the positions (from 0) of the items to save.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlatformSheet(
    state: LinkState,
    onDismiss: () -> Unit,
    onChoose: (PlatformChoice) -> Unit = {},
    onRetry: () -> Unit,
    onRetryWithSignIn: () -> Unit,
    onOpenWebpage: (String) -> Unit = {},
    onSavePost: (List<Int>) -> Unit = {},
    onChooseWithSubtitles: ((PlatformChoice, SubtitlePipeline?) -> Unit)? = null,
    initialTargetLanguage: String? = null,
    quickLanguages: List<String> = listOf("en", "es", "ja"),
    aiConfigured: Boolean = true,
    onOpenAiModel: (() -> Unit)? = null,
    watchPlaylist: PlaylistMatch? = null,
    onOpenPlaylist: ((PlaylistMatch) -> Unit)? = null,
) {
    if (state is LinkState.Idle) return
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        when (state) {
            LinkState.Idle -> Unit
            is LinkState.Looking -> Looking(state, watchPlaylist, onOpenPlaylist)
            is LinkState.Found -> Found(
                state = state,
                onChoose = { choice, pipeline ->
                    if (onChooseWithSubtitles != null) onChooseWithSubtitles(choice, pipeline)
                    else onChoose(choice)
                },
                initialTargetLanguage = initialTargetLanguage,
                quickLanguages = quickLanguages,
                aiConfigured = aiConfigured,
                onOpenAiModel = onOpenAiModel,
                onOpenWebpage = onOpenWebpage,
                watchPlaylist = watchPlaylist,
                onOpenPlaylist = onOpenPlaylist,
            )
            is LinkState.FoundPost -> Post(state, onSavePost, onOpenWebpage)
            is LinkState.Failed -> Failed(state, onRetry, onRetryWithSignIn, onOpenWebpage, watchPlaylist, onOpenPlaylist)
        }
    }
}

@Composable
private fun Looking(
    state: LinkState.Looking,
    watchPlaylist: PlaylistMatch? = null,
    onOpenPlaylist: ((PlaylistMatch) -> Unit)? = null,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .navigationBarsPadding()
            .padding(horizontal = PageMargin, vertical = 24.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.5.dp)
            Spacer(Modifier.width(16.dp))
            SheetHeading(
                text = "Finding the ${state.match.lookingFor}…",
                modifier = Modifier.politeLiveRegion(),
            )
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = "From ${state.match.siteName}. This takes a few seconds.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (watchPlaylist != null && onOpenPlaylist != null) {
            Spacer(Modifier.height(16.dp))
            OutlinedButton(
                onClick = { onOpenPlaylist(watchPlaylist) },
                shape = CircleShape,
                modifier = Modifier.heightIn(min = 48.dp).pressScale(0.98f),
            ) {
                Text("View whole playlist", style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

/**
 * A video found (Stage): its picture, "Found on YouTube" and its name; its qualities as tiles, one picked (the best at
 * most 1080p, [firstPick]); inline subtitle options for video choices; and one Save for the pick, in ink.
 */
@Composable
private fun Found(
    state: LinkState.Found,
    onChoose: (PlatformChoice, SubtitlePipeline?) -> Unit,
    initialTargetLanguage: String?,
    quickLanguages: List<String>,
    aiConfigured: Boolean,
    onOpenAiModel: (() -> Unit)?,
    onOpenWebpage: (String) -> Unit,
    watchPlaylist: PlaylistMatch? = null,
    onOpenPlaylist: ((PlaylistMatch) -> Unit)? = null,
) {
    val choices = state.choices
    if (choices.isEmpty()) return
    val haptics = rememberHaptics()
    var picked by remember(state.media.title, choices.size) { mutableIntStateOf(firstPick(choices).coerceAtLeast(0)) }
    val choice = choices[picked.coerceIn(0, choices.lastIndex)]
    var makeSubtitles by remember(state.media.id) { mutableStateOf(false) }
    var targetLanguage by remember(state.media.id, initialTargetLanguage) { mutableStateOf(initialTargetLanguage) }
    var moreLanguagesOpen by remember { mutableStateOf(false) }

    val caption = if (choice.isAudioOnly) {
        choice.detail.takeIf { it.isNotEmpty() }
    } else {
        pipelineCaption(makeSubtitles, targetLanguage) ?: choice.detail.takeIf { it.isNotEmpty() }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = PageMargin, end = PageMargin, bottom = 20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            FoundHeader(state)
            Qualities(choices, picked, onPick = { picked = it })
            if (!choice.isAudioOnly) {
                SubtitlesSection(
                    makeSubtitles = makeSubtitles,
                    onMakeSubtitlesChange = { makeSubtitles = it },
                    targetLanguage = targetLanguage,
                    quickLanguages = quickLanguages,
                    onSelectLanguage = { targetLanguage = it },
                    onOpenMore = { moreLanguagesOpen = true },
                    aiConfigured = aiConfigured,
                    onOpenAiModel = onOpenAiModel,
                )
            }
        }
        Button(
            onClick = {
                val pipeline = if (choice.isAudioOnly) null else SubtitlePipeline.requested(makeSubtitles, targetLanguage)
                haptics.saved()
                onChoose(choice, pipeline)
            },
            shape = CircleShape,
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
            ),
            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).pressScale(0.98f),
        ) {
            Icon(imageVector = ChayaIcons.Download, contentDescription = null, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
            Text(saveLabel(choice), style = MaterialTheme.typography.titleMedium)
        }
        if (caption != null) {
            Text(
                text = caption,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (watchPlaylist != null && onOpenPlaylist != null) {
            OutlinedButton(
                onClick = { onOpenPlaylist(watchPlaylist) },
                shape = CircleShape,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).pressScale(0.98f),
            ) {
                Text("View whole playlist", style = MaterialTheme.typography.labelLarge)
            }
        }
        TextButton(
            onClick = { onOpenWebpage(state.match.url) },
            shape = CircleShape,
            modifier = Modifier.align(Alignment.CenterHorizontally),
        ) {
            Text(
                text = "Open webpage",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    if (moreLanguagesOpen) {
        LanguagePickerSheet(
            selected = targetLanguage,
            onSelect = { tag ->
                targetLanguage = tag
                moreLanguagesOpen = false
            },
            onDismiss = { moreLanguagesOpen = false },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SubtitlesSection(
    makeSubtitles: Boolean,
    onMakeSubtitlesChange: (Boolean) -> Unit,
    targetLanguage: String?,
    quickLanguages: List<String>,
    onSelectLanguage: (String?) -> Unit,
    onOpenMore: () -> Unit,
    aiConfigured: Boolean,
    onOpenAiModel: (() -> Unit)?,
) {
    val displayedLanguages = remember(targetLanguage, quickLanguages) {
        buildList {
            if (!targetLanguage.isNullOrBlank()) add(targetLanguage)
            addAll(quickLanguages)
        }.distinct().take(3)
    }

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = MinTouchTarget)
                    .toggleable(
                        value = makeSubtitles,
                        role = Role.Switch,
                        onValueChange = onMakeSubtitlesChange,
                    ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Make subtitles",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = "Runs automatically after download",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = makeSubtitles,
                    onCheckedChange = null,
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Translate into",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(
                    modifier = Modifier.selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    LanguageChip(
                        label = "Off",
                        chosen = targetLanguage == null,
                        onClick = { onSelectLanguage(null) },
                    )
                    displayedLanguages.forEach { tag ->
                        LanguageChip(
                            label = pipelineLanguageName(tag),
                            chosen = targetLanguage == tag,
                            onClick = { onSelectLanguage(tag) },
                        )
                    }
                    ActionChoiceChip(
                        label = "More",
                        onClick = onOpenMore,
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                        contentColor = MaterialTheme.colorScheme.onSurface,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        textStyle = MaterialTheme.typography.labelMedium,
                    )
                }
            }

            if (targetLanguage != null && !aiConfigured) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "Set up an AI model to translate.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (onOpenAiModel != null) {
                        TouchTargetBox(onClick = onOpenAiModel) {
                            Text(
                                text = "Settings",
                                style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LanguageChip(label: String, chosen: Boolean, onClick: () -> Unit) {
    RadioChoiceChip(
        label = label,
        selected = chosen,
        onClick = onClick,
        containerColor = if (chosen) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = if (chosen) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
        border = if (chosen) null else BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        textStyle = MaterialTheme.typography.labelMedium,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LanguagePickerSheet(
    selected: String?,
    onSelect: (String?) -> Unit,
    onDismiss: () -> Unit,
) {
    val allLanguages = remember { translateTargets() }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        dragHandle = { BottomSheetDefaults.DragHandle() },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = PageMargin, end = PageMargin, bottom = 24.dp, top = 4.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SheetHeading(text = "Translate into")
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp)
                    .selectableGroup(),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                item(key = "off") {
                    LanguageSheetRow(
                        label = "Off",
                        chosen = selected == null,
                        onClick = { onSelect(null) },
                    )
                }
                items(allLanguages, key = { it }) { tag ->
                    LanguageSheetRow(
                        label = pipelineLanguageName(tag),
                        chosen = selected == tag,
                        onClick = { onSelect(tag) },
                    )
                }
            }
        }
    }
}

@Composable
private fun LanguageSheetRow(label: String, chosen: Boolean, onClick: () -> Unit) {
    RadioChoiceSurface(
        selected = chosen,
        onClick = onClick,
        shape = RoundedCornerShape(12.dp),
        containerColor = if (chosen) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
        contentColor = if (chosen) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
        contentAlignment = Alignment.CenterStart,
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = MinTouchTarget),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium.copy(
                fontWeight = if (chosen) FontWeight.SemiBold else FontWeight.Normal,
            ),
            color = if (chosen) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 12.dp),
        )
    }
}

/** The found video's picture, small, beside "Found on YouTube" and its name. */
@Composable
private fun FoundHeader(state: LinkState.Found) {
    val media = state.media
    var posterFailed by remember(media.thumbnailUrl) { mutableStateOf(false) }
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(
            modifier = Modifier
                .width(96.dp)
                .height(60.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHigh),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = ChayaIcons.Movie,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(24.dp),
            )
            if (media.thumbnailUrl != null && !posterFailed) {
                AsyncImage(
                    model = media.thumbnailUrl,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    onError = { posterFailed = true },
                    modifier = Modifier.matchParentSize(),
                )
            }
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "Found on ${state.match.siteName}",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            SheetHeading(
                text = media.title,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            subtitleOf(state).takeIf { it.isNotEmpty() }?.let { facts ->
                Text(
                    text = facts,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** The qualities as tiles, four to a row (two at large font scales), the one picked in ink: one choice, as radio buttons are. */
@Composable
private fun Qualities(choices: List<PlatformChoice>, picked: Int, onPick: (Int) -> Unit) {
    val tilesPerRow = if (isLargeText()) {
        QUALITIES_IN_A_ROW_LARGE_FONT
    } else {
        QUALITIES_IN_A_ROW
    }
    Column(modifier = Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        choices.withIndex().chunked(tilesPerRow).forEach { row ->
            Row(
                modifier = Modifier.height(IntrinsicSize.Min),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                row.forEach { (index, choice) ->
                    QualityTile(
                        choice = choice,
                        picked = index == picked,
                        onClick = { onPick(index) },
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                    )
                }
                repeat(tilesPerRow - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

private const val QUALITIES_IN_A_ROW = 4
private const val QUALITIES_IN_A_ROW_LARGE_FONT = 2

@Composable
private fun QualityTile(choice: PlatformChoice, picked: Boolean, onClick: () -> Unit, modifier: Modifier) {
    val shape = RoundedCornerShape(16.dp)
    val size = choice.sizeBytes?.takeIf { it > 0 }?.let(::formatFileSize)
    Column(
        modifier = modifier
            .heightIn(min = 60.dp)
            .clip(shape)
            .background(if (picked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerLow)
            .border(1.dp, if (picked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant, shape)
            .selectable(selected = picked, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = if (choice.isAudioOnly) "Audio" else choice.label,
            style = MaterialTheme.typography.titleSmall,
            color = if (picked) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
        )
        if (size != null) {
            Text(
                text = size,
                style = MaterialTheme.typography.labelSmall,
                color = if (picked) MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.75f) else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun Post(state: LinkState.FoundPost, onSaveThese: (List<Int>) -> Unit, onOpenWebpage: (String) -> Unit) {
    val haptics = rememberHaptics()
    fun onSave(chosen: List<Int>) {
        haptics.saved()
        onSaveThese(chosen)
    }
    val postItems = state.items
    val rows = postItems.withIndex().chunked(POST_COLUMNS)

    LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
        item(key = "post") {
            Column(modifier = Modifier.padding(start = PageMargin, end = PageMargin, top = 8.dp, bottom = 12.dp)) {
                SheetHeading(
                    text = state.media.title,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = listOfNotNull(state.media.author, countOf(postItems), state.match.siteName)
                        .joinToString(" · "),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(16.dp))
                Button(
                    onClick = { onSave(postItems.indices.toList()) },
                    shape = CircleShape,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).pressScale(0.98f),
                ) {
                    Icon(ChayaIcons.Download, contentDescription = null, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(saveAllLabel(postItems), style = MaterialTheme.typography.labelLarge)
                }
                if (state.match.platform == Platform.OTHER) {
                    // Read from the page as it came: what its scripts would add shows only when it is open
                    TextButton(onClick = { onOpenWebpage(state.match.url) }, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text("Open webpage", style = MaterialTheme.typography.labelLarge)
                    }
                }
                if (postItems.size > 1) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = "Or tap one to save just that.",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        if (postItems.size > 1) {
            items(rows, key = { row -> "row" + row.first().index }) { row ->
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(horizontal = PageMargin, vertical = 4.dp),
                ) {
                    row.forEach { (index, item) ->
                        PostTile(
                            item = item,
                            description = "Save ${item.kind.noun} ${index + 1} of ${postItems.size}",
                            onClick = { onSave(listOf(index)) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                    // Keep the last row's tiles the same size as the others.
                    repeat(POST_COLUMNS - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}

@Composable
private fun PostTile(item: PostItem, description: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    var failed by remember(item.url) { mutableStateOf(false) }
    Box(
        modifier = modifier
            .aspectRatio(1f)
            .pressScale(0.97f)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(12.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        if (item.kind == ItemKind.PICTURE && !failed) {
            AsyncImage(
                model = item.url,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                onError = { failed = true },
                modifier = Modifier.matchParentSize().clip(RoundedCornerShape(12.dp)),
            )
        } else {
            Icon(
                imageVector = when (item.kind) {
                    ItemKind.PICTURE -> ChayaIcons.Download
                    ItemKind.VIDEO -> ChayaIcons.Play
                    ItemKind.SOUND -> ChayaIcons.MusicNote
                },
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(28.dp),
            )
        }
        Surface(
            shape = RoundedCornerShape(50),
            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f),
            modifier = Modifier.align(Alignment.BottomEnd).padding(8.dp).size(26.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = ChayaIcons.Download,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

private const val POST_COLUMNS = 3

/** "4 pictures", "3 videos", "5 items" for a mix. */
private fun countOf(items: List<PostItem>): String {
    val kinds = items.map { it.kind.noun }.distinct()
    val noun = if (kinds.size == 1) kinds.single() else "item"
    return if (items.size == 1) "1 $noun" else "${items.size} ${noun}s"
}

/** "Save picture", "Save video", or "Save all 5". */
private fun saveAllLabel(items: List<PostItem>): String =
    if (items.size == 1) "Save ${items.single().kind.noun}" else "Save all ${items.size}"

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Failed(
    state: LinkState.Failed,
    onRetry: () -> Unit,
    onRetryWithSignIn: () -> Unit,
    onOpenWebpage: (String) -> Unit,
    watchPlaylist: PlaylistMatch? = null,
    onOpenPlaylist: ((PlaylistMatch) -> Unit)? = null,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .navigationBarsPadding()
            .padding(horizontal = PageMargin, vertical = 24.dp),
    ) {
        Row(verticalAlignment = Alignment.Top) {
            Icon(
                imageVector = ChayaIcons.Error,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error,
                modifier = Modifier.size(24.dp),
            )
            Spacer(Modifier.width(12.dp))
            Column {
                Text(
                    text = state.match.siteName,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(2.dp))
                SheetHeading(text = "Couldn't get this video")
                Spacer(Modifier.height(4.dp))
                Text(
                    text = state.problem.message ?: "The site didn't say why. The video may be private, removed or not shown where you are.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.assertiveLiveRegion(),
                )
            }
        }
        Spacer(Modifier.height(20.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(
                onClick = onRetry,
                shape = CircleShape,
                modifier = Modifier.heightIn(min = 48.dp).pressScale(0.98f),
            ) {
                Text("Try again", style = MaterialTheme.typography.labelLarge)
            }
            if (state.signInMayHelp) {
                FilledTonalButton(
                    onClick = onRetryWithSignIn,
                    shape = CircleShape,
                    modifier = Modifier.heightIn(min = 48.dp).pressScale(0.98f),
                ) {
                    Text("Use my sign-in", style = MaterialTheme.typography.labelLarge)
                }
            }
            if (watchPlaylist != null && onOpenPlaylist != null) {
                OutlinedButton(
                    onClick = { onOpenPlaylist(watchPlaylist) },
                    shape = CircleShape,
                    modifier = Modifier.heightIn(min = 48.dp).pressScale(0.98f),
                ) {
                    Text("View whole playlist", style = MaterialTheme.typography.labelLarge)
                }
            }
            FilledTonalButton(
                onClick = { onOpenWebpage(state.match.url) },
                shape = CircleShape,
                modifier = Modifier.heightIn(min = 48.dp).pressScale(0.98f),
            ) {
                Text("Open webpage", style = MaterialTheme.typography.labelLarge)
            }
        }
        if (state.signInMayHelp) {
            Spacer(Modifier.height(12.dp))
            Text(
                text = "This uses the account you're signed in to here. Some sites limit accounts that " +
                    "download a lot, so it is only done when you ask.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** "Save 1080p", "Save audio", or just "Save" for a bare file with no quality to name. */
private fun saveLabel(choice: PlatformChoice): String = when {
    choice.isAudioOnly -> "Save audio"
    choice.quality == null -> "Save"
    else -> "Save ${choice.label}"
}

/** "Rick Astley · 3:33"; the site is said above the name. */
private fun subtitleOf(state: LinkState.Found): String =
    listOfNotNull(
        state.media.author,
        state.media.durationSeconds?.let { MediaNamer.formatDuration(it) },
    ).joinToString(" · ")

/**
 * Multi-select picker sheet for a YouTube playlist or channel: videos stream in as flat listing runs,
 * the person chooses which videos to save, one quality ceiling, and whether to make subtitles, then queues
 * them for lazy per-video lookup in [com.chaya.app.download.DownloadManager].
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlaylistSheet(
    state: PlaylistState,
    onDismiss: () -> Unit,
    onSave: (List<PlaylistVideo>, QualityCap, Boolean) -> Unit,
    onRetry: () -> Unit,
    onOpenWebpage: (String) -> Unit = {},
) {
    if (state is PlaylistState.Idle) return
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        when (state) {
            PlaylistState.Idle -> Unit
            is PlaylistState.Listing -> PlaylistPickerBody(
                match = state.match,
                title = state.title,
                videos = state.videos,
                skipped = state.skipped,
                listing = true,
                onSave = onSave,
                onOpenWebpage = onOpenWebpage,
            )
            is PlaylistState.Ready -> PlaylistPickerBody(
                match = state.match,
                title = state.title,
                videos = state.videos,
                skipped = state.skipped,
                listing = false,
                onSave = onSave,
                onOpenWebpage = onOpenWebpage,
            )
            is PlaylistState.Failed -> PlaylistFailedBody(
                state = state,
                onRetry = onRetry,
                onOpenWebpage = onOpenWebpage,
            )
        }
    }
}

@Composable
internal fun PlaylistSheetContent(
    state: PlaylistState,
    onSave: (List<PlaylistVideo>, QualityCap, Boolean) -> Unit,
    onRetry: () -> Unit,
    onOpenWebpage: (String) -> Unit = {},
) {
    when (state) {
        PlaylistState.Idle -> Unit
        is PlaylistState.Listing -> PlaylistPickerBody(
            match = state.match,
            title = state.title,
            videos = state.videos,
            skipped = state.skipped,
            listing = true,
            onSave = onSave,
            onOpenWebpage = onOpenWebpage,
        )
        is PlaylistState.Ready -> PlaylistPickerBody(
            match = state.match,
            title = state.title,
            videos = state.videos,
            skipped = state.skipped,
            listing = false,
            onSave = onSave,
            onOpenWebpage = onOpenWebpage,
        )
        is PlaylistState.Failed -> PlaylistFailedBody(
            state = state,
            onRetry = onRetry,
            onOpenWebpage = onOpenWebpage,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PlaylistPickerBody(
    match: PlaylistMatch,
    title: String?,
    videos: List<PlaylistVideo>,
    skipped: Int,
    listing: Boolean,
    onSave: (List<PlaylistVideo>, QualityCap, Boolean) -> Unit,
    onOpenWebpage: (String) -> Unit,
) {
    val haptics = rememberHaptics()
    var selectNewByDefault by remember(match.url) { mutableStateOf(true) }
    var toggledIds by remember(match.url) { mutableStateOf(emptySet<String>()) }
    var quality by remember(match.url) { mutableStateOf(QualityCap.UP_TO_1080P) }
    var makeSubtitles by remember(match.url) { mutableStateOf(false) }

    fun isSelected(id: String): Boolean = if (selectNewByDefault) id !in toggledIds else id in toggledIds

    val selectedVideos = remember(videos, selectNewByDefault, toggledIds) {
        videos.filter { isSelected(it.id) }
    }

    val heading = title?.takeIf { it.isNotBlank() }
        ?: if (match.kind == PlaylistKind.CHANNEL) "YouTube channel" else "YouTube playlist"
    val countWord = if (videos.size == 1) "1 video" else "${videos.size} videos"
    val subtitle = buildString {
        append("YouTube")
        if (listing && videos.isEmpty()) {
            append(" · Finding videos…")
        } else {
            append(" · ")
            append(countWord)
            if (skipped > 0) append(" · $skipped skipped")
            if (listing) append(" · finding more…")
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .navigationBarsPadding()
            .padding(start = PageMargin, end = PageMargin, bottom = 20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Header
        Column(modifier = Modifier.fillMaxWidth()) {
            Text(
                text = heading,
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.politeLiveRegion(),
            )
        }

        if (videos.isEmpty() && listing) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.5.dp)
                Spacer(Modifier.width(16.dp))
                Text(
                    text = "Finding videos from YouTube…",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            // Selection bar: chosen count + Select all / Clear
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "${selectedVideos.size} chosen",
                    style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = {
                        selectNewByDefault = true
                        toggledIds = emptySet()
                    },
                    enabled = selectedVideos.size < videos.size,
                    shape = CircleShape,
                ) {
                    Text("Select all", style = MaterialTheme.typography.labelLarge)
                }
                TextButton(
                    onClick = {
                        selectNewByDefault = false
                        toggledIds = emptySet()
                    },
                    enabled = selectedVideos.isNotEmpty(),
                    shape = CircleShape,
                ) {
                    Text("Clear", style = MaterialTheme.typography.labelLarge)
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            // Scrollable video list
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 280.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(videos, key = { it.id }) { video ->
                    val checked = isSelected(video.id)
                    PlaylistVideoRow(
                        video = video,
                        selected = checked,
                        onToggle = {
                            toggledIds = if (video.id in toggledIds) toggledIds - video.id else toggledIds + video.id
                        },
                    )
                }
                if (listing) {
                    item(key = "playlist-listing-more") {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(12.dp))
                            Text(
                                text = "Finding more videos…",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            // Quality cap chips
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Quality",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(
                    modifier = Modifier.fillMaxWidth().selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    QualityCap.entries.forEach { option ->
                        val picked = quality == option
                        Surface(
                            shape = CircleShape,
                            color = if (picked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHigh,
                            border = if (picked) null else BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                            modifier = Modifier
                                .defaultMinSize(minHeight = 48.dp)
                                .clip(CircleShape)
                                .selectable(
                                    selected = picked,
                                    role = Role.RadioButton,
                                    onClick = { quality = option },
                                ),
                        ) {
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                            ) {
                                Text(
                                    text = option.label,
                                    style = MaterialTheme.typography.labelLarge,
                                    color = if (picked) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                                )
                            }
                        }
                    }
                }
            }

            // Optional subtitles switch for video qualities
            if (!quality.audioOnly) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 48.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .toggleable(
                            value = makeSubtitles,
                            role = Role.Switch,
                            onValueChange = { makeSubtitles = it },
                        )
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Make subtitles",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                    )
                    Switch(
                        checked = makeSubtitles,
                        onCheckedChange = null,
                    )
                }
            }
        }

        // Primary ink CTA
        Button(
            onClick = {
                haptics.saved()
                onSave(selectedVideos, quality, !quality.audioOnly && makeSubtitles)
            },
            enabled = selectedVideos.isNotEmpty(),
            shape = CircleShape,
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
            ),
            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).pressScale(0.98f),
        ) {
            Icon(imageVector = ChayaIcons.Download, contentDescription = null, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
            Text(
                text = savePlaylistLabel(selectedVideos.size),
                style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"),
            )
        }
        Text(
            text = "${quality.label} · saved one by one",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
        TextButton(
            onClick = { onOpenWebpage(match.url) },
            shape = CircleShape,
            modifier = Modifier.align(Alignment.CenterHorizontally),
        ) {
            Text(
                text = "Open webpage",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun PlaylistVideoRow(
    video: PlaylistVideo,
    selected: Boolean,
    onToggle: () -> Unit,
) {
    val context = LocalContext.current
    val imageLoader = LocalSearchThumbnailImageLoader.current ?: remember(context.applicationContext) {
        SearchThumbnailLoader.forContext(context)
    }
    val thumbnailUrl = video.thumbnailUrl?.takeIf { it.startsWith("https://") }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 48.dp)
            .clip(RoundedCornerShape(12.dp))
            .toggleable(
                value = selected,
                role = Role.Checkbox,
                onValueChange = { onToggle() },
            )
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .width(96.dp)
                .aspectRatio(16f / 9f)
                .clip(RoundedCornerShape(12.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHigh),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = ChayaIcons.Movie,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
            if (thumbnailUrl != null) {
                AsyncImage(
                    model = thumbnailUrl,
                    contentDescription = null,
                    imageLoader = imageLoader,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f),
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = video.title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            val duration = video.formattedDuration
            if (duration != null) {
                Spacer(Modifier.height(2.dp))
                Text(
                    text = duration,
                    style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        Box(
            modifier = Modifier
                .size(24.dp)
                .clip(CircleShape)
                .then(
                    if (selected) {
                        Modifier.background(MaterialTheme.colorScheme.primary)
                    } else {
                        Modifier.border(1.5.dp, MaterialTheme.colorScheme.outline, CircleShape)
                    }
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (selected) {
                Icon(
                    imageVector = ChayaIcons.Check,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PlaylistFailedBody(
    state: PlaylistState.Failed,
    onRetry: () -> Unit,
    onOpenWebpage: (String) -> Unit,
) {
    val heading = if (state.match.kind == PlaylistKind.CHANNEL) {
        "Couldn't list this channel"
    } else {
        "Couldn't list this playlist"
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .navigationBarsPadding()
            .padding(horizontal = PageMargin, vertical = 24.dp),
    ) {
        Row(verticalAlignment = Alignment.Top) {
            Icon(
                imageVector = ChayaIcons.Error,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error,
                modifier = Modifier.size(24.dp),
            )
            Spacer(Modifier.width(12.dp))
            Column {
                Text(
                    text = "YouTube",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(2.dp))
                SheetHeading(text = heading)
                Spacer(Modifier.height(4.dp))
                Text(
                    text = state.problem.message ?: "The playlist couldn't be listed right now.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.assertiveLiveRegion(),
                )
            }
        }
        Spacer(Modifier.height(20.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(
                onClick = onRetry,
                shape = CircleShape,
                modifier = Modifier.heightIn(min = 48.dp).pressScale(0.98f),
            ) {
                Text("Try again", style = MaterialTheme.typography.labelLarge)
            }
            FilledTonalButton(
                onClick = { onOpenWebpage(state.match.url) },
                shape = CircleShape,
                modifier = Modifier.heightIn(min = 48.dp).pressScale(0.98f),
            ) {
                Text("Open webpage", style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

private fun savePlaylistLabel(count: Int): String = when (count) {
    0 -> "Select videos to save"
    1 -> "Save 1 video"
    else -> "Save $count videos"
}
