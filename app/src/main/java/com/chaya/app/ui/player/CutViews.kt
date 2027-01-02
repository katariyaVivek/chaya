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

/** The dial's steps. */
private const val CUT_STEP_MS = 30_000L

/**
 * The longest short version of a video with [spokenMs] of speech: the last half minute that still leaves something out.
 * Null when there is too little speech to choose from, and no short version is offered: a film with a minute of talk
 * in it has nothing to leave out.
 */
internal fun longestCutMs(spokenMs: Long): Long? =
    ((spokenMs - 1) / CUT_STEP_MS * CUT_STEP_MS).takeIf { it > CutEngine.MIN_TARGET_MS }

/** Where the dial starts: 6 minutes, or half of the speech when that is shorter. */
internal fun defaultCutTargetMs(spokenMs: Long, longestMs: Long): Long =
    snapCutTargetMs(minOf(360_000L, spokenMs / 2), longestMs)

/** A dragged dial value at its nearest half minute, from 2 minutes to [longestMs]. */
internal fun snapCutTargetMs(rawMs: Long, longestMs: Long): Long =
    ((rawMs + CUT_STEP_MS / 2) / CUT_STEP_MS * CUT_STEP_MS).coerceIn(CutEngine.MIN_TARGET_MS, longestMs)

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

/** Pill button under the video title in [PlayerScreen]: *Short version*, with its length while it plays. */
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
                if (active) stateDescription = "Playing the short version"
            },
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                ChayaIcons.FastForward,
                contentDescription = null,
                tint = if (active) StageAmber else NightMuted,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = if (activePlan != null) "Short version · ${clockOf(activePlan.playedDurationMs)}" else "Short version",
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
 * The sheet *Short version* opens: what it does, how much of the video will play, and a dial for how long it may take,
 * from 2 minutes to [longestMs] ([longestCutMs]), with the seek track showing what stays as it moves.
 */
@Composable
internal fun CutSheet(
    videoDurationMs: Long,
    longestMs: Long,
    targetMs: Long,
    plan: CutPlan,
    onTargetChange: (Long) -> Unit,
    onPlayCut: () -> Unit,
    onFullVideo: () -> Unit,
    onDismiss: () -> Unit,
) {
    PlayerSheet(onDismiss = onDismiss, heading = "Short version") {
        CutSheetBody(
            videoDurationMs = videoDurationMs,
            longestMs = longestMs,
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
    longestMs: Long,
    targetMs: Long,
    plan: CutPlan,
    onTargetChange: (Long) -> Unit,
    onPlayCut: () -> Unit,
    onFullVideo: () -> Unit,
) {
    val tabularCaption = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum")

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            text = "Plays only the most important spoken parts and skips the rest. The saved video stays as it is.",
            color = NightMuted,
            style = MaterialTheme.typography.bodyMedium,
        )
        Text(
            text = "Plays ${clockOf(plan.playedDurationMs)} of ${clockOf(videoDurationMs)}",
            color = NightInk,
            style = MaterialTheme.typography.headlineSmall.copy(fontFeatureSettings = "tnum"),
        )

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
                Slider(
                    value = targetMs.coerceIn(CutEngine.MIN_TARGET_MS, longestMs).toFloat(),
                    onValueChange = { raw -> onTargetChange(snapCutTargetMs(raw.toLong(), longestMs)) },
                    valueRange = CutEngine.MIN_TARGET_MS.toFloat()..longestMs.toFloat(),
                    colors = SliderDefaults.colors(
                        thumbColor = NightInk,
                        activeTrackColor = NightInk,
                        inactiveTrackColor = PlayerOverlayTokens.seekTrackUnplayed,
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = MinTouchTarget)
                        .semantics {
                            contentDescription = "Length of the short version"
                            stateDescription = "At most ${clockOf(targetMs)}"
                        },
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(clockOf(CutEngine.MIN_TARGET_MS), color = NightMuted, style = tabularCaption, maxLines = 1, softWrap = false)
                    Text(clockOf(longestMs), color = NightMuted, style = tabularCaption, maxLines = 1, softWrap = false)
                }
            }
        }

        Button(
            onClick = onPlayCut,
            shape = CircleShape,
            colors = ButtonDefaults.buttonColors(containerColor = NightInk, contentColor = NightGround),
            modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = MinTouchTarget),
        ) {
            Text("Play short version", style = MaterialTheme.typography.titleMedium, maxLines = 1, softWrap = false)
        }
        OutlinedButton(
            onClick = onFullVideo,
            shape = CircleShape,
            border = BorderStroke(1.dp, NightOutlineVariant),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = NightInk),
            modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = MinTouchTarget),
        ) {
            Text("Play full video", style = MaterialTheme.typography.titleMedium, maxLines = 1, softWrap = false)
        }
    }
}
