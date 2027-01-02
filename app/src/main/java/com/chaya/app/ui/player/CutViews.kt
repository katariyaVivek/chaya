package com.chaya.app.ui.player

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.chaya.app.cut.CutEngine
import com.chaya.app.cut.CutPlan
import com.chaya.app.subtitles.SubtitleLine
import com.chaya.app.subtitles.Chapter
import com.chaya.app.cut.CutSegment
import com.chaya.app.ui.components.MinTouchTarget
import com.chaya.app.ui.theme.ChayaIcons
import com.chaya.app.ui.theme.NightContainer
import com.chaya.app.ui.theme.NightGround
import com.chaya.app.ui.theme.NightInk
import com.chaya.app.ui.theme.NightMuted
import com.chaya.app.ui.theme.NightOutlineVariant
import com.chaya.app.ui.theme.StageAmber
import com.chaya.app.ui.theme.isLargeText

/** Default initial dial target when opening *I have…*: 6 minutes, or half the video if shorter, clamped to 2 min..length. */
internal fun defaultCutTargetMs(videoDurationMs: Long): Long {
    if (videoDurationMs <= CutEngine.MIN_TARGET_MS) return videoDurationMs.coerceAtLeast(0L)
    val preferred = minOf(360_000L, videoDurationMs / 2)
    return preferred.coerceIn(CutEngine.MIN_TARGET_MS, videoDurationMs)
}

/** Snaps a dragged dial value to 30-second steps while keeping exact endpoints ([minMs] and [maxMs]). */
internal fun snapCutTargetMs(rawMs: Long, minMs: Long, maxMs: Long): Long {
    if (maxMs <= minMs) return maxMs.coerceAtLeast(0L)
    val clamped = rawMs.coerceIn(minMs, maxMs)
    if (clamped >= maxMs - 15_000L) return maxMs
    if (clamped <= minMs + 15_000L) return minMs
    val step = 30_000L
    return ((clamped + step / 2) / step) * step
}

/** Converts a [CutPlan] into a [TimeCutSchedule] for [PlaybackService]. */
internal fun CutPlan.toTimeCutSchedule(): TimeCutSchedule =
    TimeCutSchedule(
        windows = keptSegments.map { CutWindow(it.startMs, it.endMs) },
        targetDurationMs = targetDurationMs,
    )

/**
 * The plan that [PlaybackService] is playing, for a player screen opened while its cut is still running (back from
 * the Library, or from the notification), so the seek bar shows the cut and it can be changed or ended.
 *
 * The passages are the ones [CutEngine] makes for the same length, kept as the schedule says, since a tap may have put
 * some back. When the subtitles or chapters have changed since and those no longer match, each gap in the schedule is
 * one skipped part.
 */
internal fun TimeCutSchedule.toCutPlan(
    lines: List<SubtitleLine>,
    chapters: List<Chapter>,
    videoDurationMs: Long,
): CutPlan {
    val kept = windows.toSet()
    val built = CutEngine.build(lines, chapters, videoDurationMs, targetDurationMs)
    val same = built.copy(segments = built.segments.map { it.copy(kept = CutWindow(it.startMs, it.endMs) in kept) })
    if (same.toTimeCutSchedule().windows == windows) return same

    fun part(startMs: Long, endMs: Long, kept: Boolean) =
        CutSegment(startMs, endMs, firstLineIndex = 0, lastLineIndex = 0, score = 0.0, kept = kept)
    val parts = mutableListOf<CutSegment>()
    var at = 0L
    for (window in windows) {
        if (window.startMs > at) parts += part(at, window.startMs, kept = false)
        parts += part(window.startMs, window.endMs, kept = true)
        at = window.endMs
    }
    if (videoDurationMs > at) parts += part(at, videoDurationMs, kept = false)
    return CutPlan(videoDurationMs, targetDurationMs, parts)
}

/** Pill button under the video title in [PlayerScreen]: *I have…* (or active cut length). */
@Composable
internal fun CutButton(
    activePlan: CutPlan?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val active = activePlan != null
    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = NightContainer,
        border = BorderStroke(1.dp, if (active) NightInk else NightOutlineVariant),
        modifier = modifier
            .defaultMinSize(minWidth = MinTouchTarget, minHeight = MinTouchTarget)
            .semantics {
                if (active) stateDescription = "Cut active"
            },
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                ChayaIcons.History,
                contentDescription = null,
                tint = if (active) StageAmber else NightMuted,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = if (activePlan != null) "${clockOf(activePlan.playedDurationMs)} cut" else "I have…",
                color = NightInk,
                style = MaterialTheme.typography.titleSmall.copy(fontFeatureSettings = "tnum"),
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * Segmented seek track drawn when a time-fitted cut is active or being previewed:
 * kept passages are bright ([NightInk] played, [PlayerOverlayTokens.seekTrackCutKeptUnplayed] unplayed)
 * and skipped gaps are dimmed ([PlayerOverlayTokens.seekTrackDisabled]).
 */
@Composable
internal fun CutTrack(
    fraction: Float,
    lengthMs: Long,
    cutPlan: CutPlan,
    enabled: Boolean,
    modifier: Modifier = Modifier,
) {
    val playedColor = if (enabled) NightInk else NightMuted
    val keptUnplayedColor = if (enabled) PlayerOverlayTokens.seekTrackCutKeptUnplayed else PlayerOverlayTokens.seekTrackDisabled
    val skippedColor = PlayerOverlayTokens.seekTrackDisabled
    Canvas(modifier = modifier.fillMaxWidth().height(4.dp)) {
        val height = size.height
        val corner = CornerRadius(height / 2)
        // Base dimmed track representing skipped gaps across the full video length
        drawRoundRect(
            color = skippedColor,
            topLeft = Offset.Zero,
            size = Size(size.width, height),
            cornerRadius = corner,
        )
        if (lengthMs <= 0L) return@Canvas
        val playedTo = fraction.coerceIn(0f, 1f) * size.width
        for (segment in cutPlan.keptSegments) {
            val startX = (segment.startMs.toFloat() / lengthMs).coerceIn(0f, 1f) * size.width
            val endX = (segment.endMs.toFloat() / lengthMs).coerceIn(0f, 1f) * size.width
            if (endX <= startX) continue
            drawRoundRect(
                color = keptUnplayedColor,
                topLeft = Offset(startX, 0f),
                size = Size(endX - startX, height),
                cornerRadius = corner,
            )
            val playedEnd = minOf(endX, playedTo)
            if (playedEnd > startX) {
                drawRoundRect(
                    color = playedColor,
                    topLeft = Offset(startX, 0f),
                    size = Size(playedEnd - startX, height),
                    cornerRadius = corner,
                )
            }
        }
    }
}

/**
 * Time dial bottom sheet opened from *I have…*: lets the listener drag from 2 minutes up to full video
 * length while updating the seek track live, then start the cut or return to the full video.
 */
@Composable
internal fun CutSheet(
    videoDurationMs: Long,
    targetMs: Long,
    plan: CutPlan,
    onTargetChange: (Long) -> Unit,
    onPlayCut: () -> Unit,
    onFullVideo: () -> Unit,
    onDismiss: () -> Unit,
) {
    PlayerSheet(onDismiss = onDismiss, heading = "I have…") {
        CutSheetBody(
            videoDurationMs = videoDurationMs,
            targetMs = targetMs,
            plan = plan,
            onTargetChange = onTargetChange,
            onPlayCut = onPlayCut,
            onFullVideo = onFullVideo,
        )
    }
}

@Composable
internal fun CutSheetBody(
    videoDurationMs: Long,
    targetMs: Long,
    plan: CutPlan,
    onTargetChange: (Long) -> Unit,
    onPlayCut: () -> Unit,
    onFullVideo: () -> Unit,
) {
    val canDial = videoDurationMs > CutEngine.MIN_TARGET_MS
    val clampedTarget = if (canDial) targetMs.coerceIn(CutEngine.MIN_TARGET_MS, videoDurationMs) else videoDurationMs
    val largeText = isLargeText()
    val tabularHeadline = MaterialTheme.typography.headlineMedium.copy(fontFeatureSettings = "tnum")
    val tabularBody = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum")
    val tabularCaption = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum")
    val passageWord = if (plan.keptCount == 1) "passage" else "passages"

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = clockOf(clampedTarget),
                color = NightInk,
                style = tabularHeadline,
                maxLines = 1,
                softWrap = false,
            )
            Text(
                text = if (plan.isFullVideo) {
                    "Full video · ${clockOf(plan.playedDurationMs)} · ${plan.keptCount} $passageWord"
                } else {
                    "Cut length ${clockOf(plan.playedDurationMs)} · ${plan.keptCount} $passageWord kept"
                },
                color = NightMuted,
                style = tabularBody,
            )
        }

        Surface(
            shape = RoundedCornerShape(14.dp),
            color = NightContainer,
            border = BorderStroke(1.dp, NightOutlineVariant),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CutTrack(
                    fraction = 0f,
                    lengthMs = videoDurationMs,
                    cutPlan = plan,
                    enabled = true,
                )
                if (canDial) {
                    Slider(
                        value = clampedTarget.toFloat(),
                        onValueChange = { raw ->
                            onTargetChange(snapCutTargetMs(raw.toLong(), CutEngine.MIN_TARGET_MS, videoDurationMs))
                        },
                        valueRange = CutEngine.MIN_TARGET_MS.toFloat()..videoDurationMs.toFloat(),
                        colors = SliderDefaults.colors(
                            thumbColor = NightInk,
                            activeTrackColor = NightInk,
                            inactiveTrackColor = PlayerOverlayTokens.seekTrackUnplayed,
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = MinTouchTarget)
                            .semantics { contentDescription = "Available time" },
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(clockOf(CutEngine.MIN_TARGET_MS), color = NightMuted, style = tabularCaption, maxLines = 1, softWrap = false)
                        Text(clockOf(videoDurationMs), color = NightMuted, style = tabularCaption, maxLines = 1, softWrap = false)
                    }
                } else {
                    Text(
                        text = "This video is already under 2 minutes.",
                        color = NightMuted,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }

        if (largeText) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = onPlayCut,
                    shape = CircleShape,
                    colors = ButtonDefaults.buttonColors(containerColor = NightInk, contentColor = NightGround),
                    modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = MinTouchTarget),
                ) {
                    Text("Play cut", style = MaterialTheme.typography.titleMedium, maxLines = 1, softWrap = false)
                }
                OutlinedButton(
                    onClick = onFullVideo,
                    shape = CircleShape,
                    border = BorderStroke(1.dp, NightOutlineVariant),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = NightInk),
                    modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = MinTouchTarget),
                ) {
                    Text("Full video", style = MaterialTheme.typography.titleMedium, maxLines = 1, softWrap = false)
                }
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedButton(
                    onClick = onFullVideo,
                    shape = CircleShape,
                    border = BorderStroke(1.dp, NightOutlineVariant),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = NightInk),
                    modifier = Modifier.weight(1f).defaultMinSize(minHeight = MinTouchTarget),
                ) {
                    Text("Full video", style = MaterialTheme.typography.titleMedium, maxLines = 1, softWrap = false)
                }
                Button(
                    onClick = onPlayCut,
                    shape = CircleShape,
                    colors = ButtonDefaults.buttonColors(containerColor = NightInk, contentColor = NightGround),
                    modifier = Modifier.weight(1f).defaultMinSize(minHeight = MinTouchTarget),
                ) {
                    Text("Play cut", style = MaterialTheme.typography.titleMedium, maxLines = 1, softWrap = false)
                }
            }
        }
    }
}
