package com.chaya.app.ui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.chaya.app.detection.MediaSheetModel
import com.chaya.app.detection.RankedMedia
import com.chaya.app.model.MediaKind
import com.chaya.app.ui.theme.ChayaIcons
import com.chaya.app.ui.theme.ChayaMotion
import com.chaya.app.ui.theme.LocalReducedMotion
import com.chaya.app.ui.theme.PageMargin
import com.chaya.app.ui.theme.isLargeText
import com.chaya.app.ui.theme.pressScale
import com.chaya.app.ui.theme.rememberHaptics

/**
 * Presents a page's media the way a person thinks about it: the main video
 * first with its real title, other media below, likely ads folded away, and
 * stream pieces hidden behind a one-line footnote.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DetectedMediaSheet(
    model: MediaSheetModel,
    onDismiss: () -> Unit,
    onDownload: (RankedMedia) -> Unit,
    /** Opens the quality picker; offered for streams, whose Download starts at the best quality. */
    onChooseQuality: (RankedMedia) -> Unit = {},
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var adsExpanded by rememberSaveable { mutableStateOf(false) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
            item(key = "header") {
                SheetHeader(count = model.visibleCount)
            }

            if (model.isEmpty) {
                item(key = "empty") {
                    Note("Nothing found yet. Play or scroll the page.")
                }
            }

            model.primary?.let { primary ->
                item(key = "primary") {
                    PrimaryMediaCard(item = primary, onDownload = onDownload, onChooseQuality = onChooseQuality)
                }
            }

            if (model.primary == null && model.likelyAds.isNotEmpty()) {
                item(key = "only-ads") {
                    Note("Only ads so far. Play the video you want, then check again.")
                }
            }

            if (model.others.isNotEmpty()) {
                item(key = "others-label") {
                    SectionLabel(
                        if (model.primary != null) "More on this page" else "On this page",
                        Modifier.padding(horizontal = PageMargin),
                    )
                }
                items(model.others, key = { "other:" + it.media.normalizedUrl }) { item ->
                    MediaRow(item = item, onDownload = onDownload)
                }
            }

            if (model.likelyAds.isNotEmpty()) {
                item(key = "ads-toggle") {
                    AdsToggle(
                        count = model.likelyAds.size,
                        expanded = adsExpanded,
                        onToggle = { adsExpanded = !adsExpanded },
                    )
                }
                if (adsExpanded) {
                    items(model.likelyAds, key = { "ad:" + it.media.normalizedUrl }) { item ->
                        MediaRow(item = item, onDownload = onDownload, dimmed = true)
                    }
                }
            }

            if (model.hiddenSegmentCount > 0) {
                item(key = "segments") {
                    Note(
                        text = "${model.hiddenSegmentCount} stream " +
                            (if (model.hiddenSegmentCount == 1) "piece" else "pieces") +
                            " hidden. They're parts of a stream, not separate videos.",
                        small = true,
                    )
                }
            }
        }
    }
}

@Composable
private fun SheetHeader(count: Int) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = PageMargin, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Stage's name for it, as Chaya for Windows has it
        SheetHeading(text = "Found on this page")
        if (count > 0) {
            Spacer(Modifier.width(8.dp))
            Text(
                text = "$count",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

/**
 * The page's main item: real title, facts, and the one primary action on the sheet.
 * A poster gets the full 16:9 stage; without one (or when it fails to load) the
 * card stays compact rather than framing an empty box.
 */
@Composable
private fun PrimaryMediaCard(
    item: RankedMedia,
    onDownload: (RankedMedia) -> Unit,
    onChooseQuality: (RankedMedia) -> Unit,
) {
    val haptics = rememberHaptics()
    var thumbnailFailed by remember(item.thumbnailUrl) { mutableStateOf(false) }
    val showStage = item.thumbnailUrl != null && !thumbnailFailed

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier
            .padding(horizontal = PageMargin, vertical = 8.dp)
            .fillMaxWidth(),
    ) {
        Column {
            if (showStage) {
                MediaThumbnail(
                    item = item,
                    iconSize = 36.dp,
                    onError = { thumbnailFailed = true },
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(16f / 9f),
                )
            }
            Column(modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (!showStage) {
                        MediaThumbnail(
                            item = item.copy(thumbnailUrl = null),
                            iconSize = 24.dp,
                            corner = 14.dp,
                            modifier = Modifier.size(52.dp),
                        )
                        Spacer(Modifier.width(12.dp))
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = item.title,
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = item.subtitle,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Spacer(Modifier.height(16.dp))
                // Stage: one Save in ink, the strong control; for a stream, Quality beside it to pick another
                val saveButton: @Composable (Modifier) -> Unit = { buttonModifier ->
                    Button(
                        onClick = {
                            haptics.saved()
                            onDownload(item)
                        },
                        shape = CircleShape,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                        modifier = buttonModifier
                            .heightIn(min = 52.dp)
                            .pressScale(0.98f),
                    ) {
                        Icon(
                            imageVector = ChayaIcons.Download,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("Save", style = MaterialTheme.typography.titleMedium)
                    }
                }
                val qualityButton: @Composable (Modifier) -> Unit = { buttonModifier ->
                    OutlinedButton(
                        onClick = { onChooseQuality(item) },
                        shape = CircleShape,
                        modifier = buttonModifier
                            .heightIn(min = 52.dp)
                            .pressScale(0.98f),
                    ) {
                        Text("Quality", style = MaterialTheme.typography.titleMedium)
                    }
                }
                if (isLargeText() && item.kind == MediaKind.STREAM) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        saveButton(Modifier.fillMaxWidth())
                        qualityButton(Modifier.fillMaxWidth())
                    }
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        saveButton(Modifier.weight(1f))
                        // A stream's Save starts at the best quality; this is how to pick another.
                        if (item.kind == MediaKind.STREAM) {
                            qualityButton(Modifier)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MediaRow(
    item: RankedMedia,
    onDownload: (RankedMedia) -> Unit,
    dimmed: Boolean = false,
) {
    val haptics = rememberHaptics()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = MinTouchTarget)
            .clickable {
                haptics.saved()
                onDownload(item)
            }
            .padding(horizontal = PageMargin, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        MediaThumbnail(
            item = item,
            iconSize = 20.dp,
            modifier = Modifier
                .size(width = 64.dp, height = 40.dp)
                .then(if (dimmed) Modifier.alpha(0.72f) else Modifier),
            corner = 10.dp,
        )
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = item.title,
                style = MaterialTheme.typography.titleSmall,
                color = if (dimmed) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = item.subtitle,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(8.dp))
        Icon(
            imageVector = ChayaIcons.Download,
            contentDescription = "Save",
            tint = if (dimmed) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(22.dp),
        )
    }
}

/** Poster or page image when known; a tonal kind icon underneath shows through until (or unless) it loads. */
@Composable
private fun MediaThumbnail(
    item: RankedMedia,
    iconSize: Dp,
    modifier: Modifier = Modifier,
    corner: Dp = 0.dp,
    onError: () -> Unit = {},
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(corner))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = iconFor(item.kind),
            contentDescription = null,
            tint = if (item.kind == MediaKind.AUDIO) MaterialTheme.colorScheme.tertiary
            else MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(iconSize),
        )
        item.thumbnailUrl?.let { url ->
            AsyncImage(
                model = url,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                onError = { onError() },
                modifier = Modifier.matchParentSize(),
            )
        }
    }
}

@Composable
private fun AdsToggle(count: Int, expanded: Boolean, onToggle: () -> Unit) {
    val targetRotation = if (expanded) 180f else 0f
    val rotation = if (LocalReducedMotion.current) {
        targetRotation
    } else {
        animateFloatAsState(
            targetValue = targetRotation,
            animationSpec = ChayaMotion.tweenShort(),
            label = "adsChevron",
        ).value
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = MinTouchTarget)
            .clickable(onClick = onToggle)
            .padding(horizontal = PageMargin, vertical = 12.dp)
            .semantics { contentDescription = if (expanded) "Hide likely ads" else "Show likely ads" },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = "Likely ads · $count",
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Icon(
            imageVector = ChayaIcons.ChevronDown,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.rotate(rotation).testTag("adsChevron"),
        )
    }
}

@Composable
private fun Note(text: String, small: Boolean = false) {
    Text(
        text = text,
        style = if (small) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = PageMargin, vertical = if (small) 12.dp else 20.dp),
    )
}

private fun iconFor(kind: MediaKind): ImageVector = when (kind) {
    MediaKind.AUDIO -> ChayaIcons.MusicNote
    MediaKind.STREAM -> ChayaIcons.Stream
    else -> ChayaIcons.Movie
}
