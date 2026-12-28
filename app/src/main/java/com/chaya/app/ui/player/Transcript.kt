package com.chaya.app.ui.player

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.chaya.app.subtitles.SubtitleLine
import com.chaya.app.ui.components.MinTouchTarget
import com.chaya.app.ui.components.headingSemantics
import com.chaya.app.ui.theme.ChayaIcons
import com.chaya.app.ui.theme.LocalReducedMotion
import com.chaya.app.ui.theme.NightContainer
import com.chaya.app.ui.theme.NightInk
import com.chaya.app.ui.theme.NightMuted
import com.chaya.app.ui.theme.NightOutlineVariant
import com.chaya.app.ui.theme.isLargeText
import com.chaya.app.ui.theme.rememberHaptics
import java.util.Locale

internal const val TRANSLATED_LINE_ALPHA = 0.9f
internal const val PLAYING_TRANSLATED_LINE_ALPHA = 0.78f

/** "English" for "en", "Portuguese (Brazil)" for "pt-BR"; the tag itself when the phone has no name for it. */
fun languageName(tag: String): String {
    val locale = Locale.forLanguageTag(tag)
    val name = locale.getDisplayName(Locale.getDefault())
    return name.takeIf { it.isNotBlank() && !it.equals(tag, ignoreCase = true) } ?: tag
}

/**
 * The video's subtitles as a transcript (Stage, as Chaya for Windows has it): every line with the time it is said, the
 * one being said in ink and the rest muted, kept in view as the video plays. Tapping a line plays from it; a long press
 * on one, or the pencil by the heading (for the line being said), puts it right ([onFix]).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun Transcript(
    lines: List<SubtitleLine>,
    language: String,
    current: Int?,
    onSeek: (Long) -> Unit,
    modifier: Modifier = Modifier,
    bottomPadding: Dp = 0.dp,
    onFix: ((Int) -> Unit)? = null,
    /** A translation shown under each line, one for each (null for a line not translated yet); none without one. */
    translated: List<String?>? = null,
    /** Deletes these subtitles (asked first), so new ones can be made; none where they can't be. */
    onDelete: (() -> Unit)? = null,
    /** Lines chosen for a clip, lit; while some are, a tap chooses up to that line instead of playing it. */
    chosen: IntRange? = null,
    /** A long press starts choosing lines (for a clip, or to put one right); null leaves a long press to [onFix]. */
    onChoose: ((Int) -> Unit)? = null,
) {
    val haptics = rememberHaptics()
    val list = rememberLazyListState()
    val largeText = isLargeText()
    val reducedMotion = LocalReducedMotion.current
    // Follows the line being said, with the one before it in view (item 0 is the heading), unless the person is scrolling
    LaunchedEffect(current) {
        if (current != null && !list.isScrollInProgress) {
            if (reducedMotion) list.scrollToItem(current) else list.animateScrollToItem(current)
        }
    }
    LazyColumn(
        state = list,
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(bottom = bottomPadding),
    ) {
        item(key = "heading") {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(bottom = 4.dp)) {
                Text(
                    text = "Transcript · ${languageName(language)}",
                    color = NightMuted,
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.padding(start = 4.dp).weight(1f).headingSemantics(),
                )
                if (onDelete != null) {
                    IconButton(onClick = onDelete, modifier = Modifier.size(MinTouchTarget)) {
                        Icon(ChayaIcons.Delete, contentDescription = "Delete these subtitles", tint = NightMuted, modifier = Modifier.size(18.dp))
                    }
                }
            }
        }
        itemsIndexed(lines, key = { index, _ -> index }) { index, line ->
            val now = index == current
            val lit = chosen != null && index in chosen
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = MinTouchTarget)
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (lit) NightOutlineVariant else if (now) NightContainer else Color.Transparent)
                    .combinedClickable(
                        onClickLabel = if (chosen != null && onChoose != null) "Choose up to here" else "Play from here",
                        onLongClickLabel = if (onChoose != null) "Choose lines" else if (onFix != null) "Put this line right" else null,
                        onLongClick = (onChoose ?: onFix)?.let { act ->
                            {
                                haptics.held()
                                act(index)
                            }
                        },
                        onClick = { if (chosen != null && onChoose != null) onChoose(index) else onSeek(line.start) },
                    )
                    .semantics {
                        selected = if (chosen != null) lit else now
                        if (chosen != null && now) stateDescription = "Playing"
                    }
                    .padding(horizontal = 8.dp, vertical = 8.dp),
                verticalAlignment = Alignment.Top,
            ) {
                if (!largeText) {
                    Text(
                        text = clockOf(line.start),
                        color = NightMuted,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.widthIn(min = 48.dp),
                    )
                }
                Column(Modifier.weight(1f)) {
                    if (largeText) {
                        Text(
                            text = clockOf(line.start),
                            color = NightMuted,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier.widthIn(min = 48.dp).padding(bottom = 2.dp),
                        )
                    }
                    Text(
                        text = line.text,
                        color = if (now) NightInk else NightMuted,
                        style = MaterialTheme.typography.bodyLarge.copy(
                            fontWeight = if (now) FontWeight.SemiBold else FontWeight.Normal,
                        ),
                    )
                    translated?.getOrNull(index)?.let { under ->
                        Text(
                            text = under,
                            color = if (now) NightInk.copy(alpha = PLAYING_TRANSLATED_LINE_ALPHA) else NightMuted.copy(alpha = TRANSLATED_LINE_ALPHA),
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                }
                // Beside each line: its words, and its translation's, put right
                if (onFix != null && chosen == null) {
                    IconButton(onClick = { onFix(index) }, modifier = Modifier.size(MinTouchTarget)) {
                        Icon(
                            ChayaIcons.Edit,
                            contentDescription = "Put the line at ${clockOf(line.start)} right",
                            tint = NightMuted.copy(alpha = if (now) 1f else 0.6f),
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }
        }
    }
}

/**
 * The line being said, over the foot of the picture: white on a dark band, as subtitles are drawn. Hidden from
 * accessibility services, which read the transcript's line instead of the same words twice.
 */
@Composable
fun SubtitleOverlay(text: String, modifier: Modifier = Modifier, under: String? = null) {
    Box(modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), contentAlignment = Alignment.BottomCenter) {
        Text(
            text = if (under == null) text else "$text\n$under",
            color = Color.White,
            textAlign = TextAlign.Center,
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .background(Color.Black.copy(alpha = 0.62f))
                .padding(horizontal = 8.dp, vertical = 4.dp)
                .clearAndSetSemantics {},
        )
    }
}
