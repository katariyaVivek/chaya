package com.chaya.app.ui.player

import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.chaya.app.subtitles.Clip
import com.chaya.app.subtitles.Clips
import com.chaya.app.subtitles.PeakMeter
import com.chaya.app.ui.components.politeLiveRegion
import com.chaya.app.ui.theme.ChayaIcons
import com.chaya.app.ui.theme.NightContainer
import com.chaya.app.ui.theme.NightInk
import com.chaya.app.ui.theme.NightMuted
import com.chaya.app.ui.theme.NightOutlineVariant
import com.chaya.app.ui.theme.StageAmber
import com.chaya.app.ui.theme.isLargeText
import java.util.Locale
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** "0:12–0:31 · 19 s". */
fun clipFacts(start: Long, end: Long): String =
    "${clockOf(start)}–${clockOf(end)} · ${String.format(Locale.ROOT, if (end - start < 10_000) "%.1f s" else "%.0f s", (end - start) / 1000.0)}"

/** The clips under the video's name, beside its chapters: "3 clips", opening their list. */
@Composable
fun ClipsButton(count: Int, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(14.dp),
        color = NightContainer,
        border = BorderStroke(1.dp, NightOutlineVariant),
        modifier = modifier.semantics { contentDescription = "Clips" },
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(ChayaIcons.Cut, contentDescription = null, tint = NightMuted, modifier = Modifier.size(16.dp))
            Text(if (count == 1) "1 clip" else "$count clips", color = NightInk, style = MaterialTheme.typography.titleSmall)
        }
    }
}

/**
 * Lines chosen in the transcript: how many and their span, *Clip* to make them one, *Put right* for one line, and ×.
 * Tapping more lines in the transcript takes the choice to them.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ChosenBar(count: Int, start: Long, end: Long, onClip: () -> Unit, onFix: (() -> Unit)?, onCancel: () -> Unit, modifier: Modifier = Modifier) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = NightContainer,
        border = BorderStroke(1.dp, NightOutlineVariant),
        shadowElevation = 2.dp,
        modifier = modifier.fillMaxWidth().padding(horizontal = 12.dp),
    ) {
        val summaryModifier = Modifier.padding(vertical = 8.dp).semantics(mergeDescendants = true) {}.politeLiveRegion()
        if (isLargeText()) {
            Column(modifier = Modifier.padding(start = 16.dp, end = 4.dp, bottom = 4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).then(summaryModifier)) {
                        Text(if (count == 1) "1 line" else "$count lines", color = NightInk, style = MaterialTheme.typography.titleSmall)
                        Text(clipFacts(start, end), color = NightMuted, style = MaterialTheme.typography.bodySmall)
                    }
                    IconButton(onClick = onCancel, modifier = Modifier.size(48.dp)) { Icon(ChayaIcons.Close, contentDescription = "Stop choosing", tint = NightMuted) }
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (onFix != null) TextButton(onClick = onFix, modifier = Modifier.heightIn(min = 48.dp)) { Text("Put right", color = NightMuted) }
                    TextButton(onClick = onClip, modifier = Modifier.heightIn(min = 48.dp)) { Text("Clip", color = NightInk, style = MaterialTheme.typography.titleSmall) }
                }
            }
        } else {
            Row(modifier = Modifier.padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).then(summaryModifier)) {
                    Text(if (count == 1) "1 line" else "$count lines", color = NightInk, style = MaterialTheme.typography.titleSmall)
                    Text(clipFacts(start, end), color = NightMuted, style = MaterialTheme.typography.bodySmall)
                }
                if (onFix != null) TextButton(onClick = onFix) { Text("Put right", color = NightMuted) }
                TextButton(onClick = onClip) { Text("Clip", color = NightInk, style = MaterialTheme.typography.titleSmall) }
                IconButton(onClick = onCancel) { Icon(ChayaIcons.Close, contentDescription = "Stop choosing", tint = NightMuted) }
            }
        }
    }
}

/** Every clip of the video, in order: its name and span; a tap opens it on its timeline. */
@Composable
fun ClipsSheet(clips: List<Clip>, onOpen: (Clip) -> Unit, onDismiss: () -> Unit) {
    PlayerSheet(onDismiss = onDismiss, spacing = 8.dp) {
        Heading("Clips")
        clips.forEach { clip ->
            Surface(
                onClick = { onOpen(clip) },
                shape = RoundedCornerShape(14.dp),
                color = NightContainer,
                border = BorderStroke(1.dp, NightOutlineVariant),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(horizontal = 12.dp, vertical = 12.dp)) {
                    Text(clip.name, color = NightInk, style = MaterialTheme.typography.titleMedium)
                    Text(clipFacts(clip.start, clip.end), color = NightMuted, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
        Text(
            "Make one by choosing lines in the transcript (a long press, then tap the last line), or from a highlight.",
            color = NightMuted,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

/**
 * A clip on its timeline: the part of the video around it, its frames along the top and its sound's loudness under
 * them, the clip lit between two handles that are dragged to trim it (snapping to the lines and chapters), and where
 * the video is. Name and trim edits save automatically; *Play* and *Delete* sit under the timeline, and [extra] adds
 * export controls with a callback to flush pending edits before exporting.
 */
@Composable
fun ClipEditor(
    clip: Clip,
    durationMs: Long,
    atMsProvider: () -> Long,
    edges: Pair<List<Long>, List<Long>>,
    videoId: Long,
    file: Uri?,
    onPlay: (Clip) -> Unit,
    onSeek: (Long) -> Unit,
    onChange: (Clip) -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
    onEdit: () -> Unit = {},
    extra: @Composable (clip: Clip, flush: () -> Unit) -> Unit = { _, _ -> },
) {
    var edited by remember(clip.id) { mutableStateOf(clip) }
    var persisted by remember(clip.id) { mutableStateOf(clip) }
    val currentOnChange by rememberUpdatedState(onChange)
    val currentOnEdit by rememberUpdatedState(onEdit)
    fun flush() {
        if (edited != persisted) {
            persisted = edited
            currentOnChange(edited)
        }
    }
    LaunchedEffect(clip.id, edited.name) {
        if (edited.name == persisted.name) return@LaunchedEffect
        delay(NAME_SAVE_DEBOUNCE_MS)
        flush()
    }
    val window = remember(clip.id, durationMs) { Clips.window(clip, durationMs) }
    val context = LocalContext.current
    val peaks by produceState<ByteArray?>(null, videoId, file) {
        value = file?.let { withContext(Dispatchers.IO) { ClipMedia.soundPeaks(context, videoId, it) } }
    }
    val frameHeight = with(LocalDensity.current) { 44.dp.roundToPx() }
    val frames by produceState(emptyList<ImageBitmap?>(), window, file) {
        val uri = file ?: return@produceState
        val times = (0 until FRAMES).map { window.first + (window.last - window.first) * (2 * it + 1) / (2 * FRAMES) }
        value = withContext(Dispatchers.IO) { times.map { ClipMedia.frameAt(context, uri, it, frameHeight)?.asImageBitmap() } }
    }
    PlayerSheet(
        onDismiss = {
            flush()
            onDismiss()
        },
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Heading("Clip · ${clipFacts(edited.start, edited.end)}")
            Text("Saved", color = NightMuted, style = MaterialTheme.typography.labelMedium)
        }
        TextField(
            value = edited.name,
            onValueChange = {
                if (it != edited.name) {
                    edited = edited.copy(name = it)
                    currentOnEdit()
                }
            },
            singleLine = true,
            textStyle = MaterialTheme.typography.bodyLarge.copy(color = NightInk),
            shape = RoundedCornerShape(14.dp),
            colors = TextFieldDefaults.colors(
                focusedContainerColor = NightContainer,
                unfocusedContainerColor = NightContainer,
                focusedIndicatorColor = NightContainer,
                unfocusedIndicatorColor = NightContainer,
                cursorColor = NightInk,
            ),
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "The clip's name" },
        )
        ClipTimeline(
            window = window,
            clip = edited,
            atMsProvider = atMsProvider,
            peaks = peaks,
            frames = frames,
            onEdge = { start, ms ->
                val next = Clips.moveEdge(edited, start, ms, if (start) edges.first else edges.second, durationMs)
                if (next != edited) {
                    edited = next
                    currentOnEdit()
                }
            },
            onEdgeDone = ::flush,
            onSeek = onSeek,
        )
        Text("Drag an edge to trim it; it settles on the nearest line.", color = NightMuted, style = MaterialTheme.typography.bodyMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { flush(); onPlay(edited) }) { Text("Play", color = NightInk) }
            TextButton(onClick = onDelete) { Text("Delete", color = NightMuted) }
        }
        HorizontalDivider(color = NightOutlineVariant)
        extra(edited, ::flush)
    }
}

@Composable
fun ClipEditor(
    clip: Clip,
    durationMs: Long,
    atMs: Long,
    edges: Pair<List<Long>, List<Long>>,
    videoId: Long,
    file: Uri?,
    onPlay: (Clip) -> Unit,
    onSeek: (Long) -> Unit,
    onChange: (Clip) -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
    onEdit: () -> Unit = {},
    extra: @Composable (clip: Clip, flush: () -> Unit) -> Unit = { _, _ -> },
) = ClipEditor(
    clip = clip,
    durationMs = durationMs,
    atMsProvider = { atMs },
    edges = edges,
    videoId = videoId,
    file = file,
    onPlay = onPlay,
    onSeek = onSeek,
    onChange = onChange,
    onDelete = onDelete,
    onDismiss = onDismiss,
    onEdit = onEdit,
    extra = extra,
)

private const val FRAMES = 6
private const val NAME_SAVE_DEBOUNCE_MS = 350L
private const val TRIM_STEP_MS = 2_000L

/** The timeline itself (see [ClipEditor]). */
@Composable
fun ClipTimeline(
    window: LongRange,
    clip: Clip,
    atMsProvider: () -> Long,
    peaks: ByteArray?,
    frames: List<ImageBitmap?>,
    onEdge: (start: Boolean, ms: Long) -> Unit,
    onSeek: (Long) -> Unit,
    modifier: Modifier = Modifier,
    onEdgeDone: () -> Unit = {},
) {
    val span = (window.last - window.first).coerceAtLeast(1)
    val current by rememberUpdatedState(clip)
    val currentOnEdge by rememberUpdatedState(onEdge)
    val currentOnEdgeDone by rememberUpdatedState(onEdgeDone)
    val handleReach = with(LocalDensity.current) { 28.dp.toPx() }
    // A trim from an accessibility action is finished at once, like a drag that has ended
    fun trim(start: Boolean, ms: Long): Boolean {
        currentOnEdge(start, ms)
        currentOnEdgeDone()
        return true
    }
    Box(
        modifier
            .fillMaxWidth()
            .height(96.dp)
            .clip(RoundedCornerShape(12.dp))
            .semantics {
                contentDescription = "Clip timeline"
                stateDescription = clipFacts(clip.start, clip.end)
                customActions = listOf(
                    CustomAccessibilityAction("Move start earlier") { trim(true, maxOf(0L, current.start - TRIM_STEP_MS)) },
                    CustomAccessibilityAction("Move start later") { trim(true, current.start + TRIM_STEP_MS) },
                    CustomAccessibilityAction("Move end earlier") { trim(false, current.end - TRIM_STEP_MS) },
                    CustomAccessibilityAction("Move end later") { trim(false, current.end + TRIM_STEP_MS) },
                    CustomAccessibilityAction("Seek to clip start") {
                        onSeek(current.start)
                        true
                    },
                )
            }
            .pointerInput(window) {
                detectTapGestures { offset -> onSeek(window.first + (offset.x / size.width * span).toLong()) }
            }
            .pointerInput(window) {
                var dragging: Boolean? = null
                var moved = false
                detectHorizontalDragGestures(
                    onDragStart = { offset ->
                        val x = { ms: Long -> (ms - window.first).toFloat() / span * size.width }
                        val toStart = abs(offset.x - x(current.start))
                        val toEnd = abs(offset.x - x(current.end))
                        dragging = when {
                            minOf(toStart, toEnd) > handleReach -> null
                            toStart <= toEnd -> true
                            else -> false
                        }
                        moved = false
                    },
                    onDragEnd = {
                        if (moved) currentOnEdgeDone()
                        dragging = null
                        moved = false
                    },
                    onDragCancel = {
                        if (moved) currentOnEdgeDone()
                        dragging = null
                        moved = false
                    },
                ) { change, _ ->
                    val start = dragging ?: return@detectHorizontalDragGestures
                    change.consume()
                    moved = true
                    currentOnEdge(start, window.first + (change.position.x.coerceIn(0f, size.width.toFloat()) / size.width * span).toLong())
                }
            },
    ) {
        Canvas(Modifier.fillMaxWidth().height(96.dp)) {
            drawRoundRect(NightContainer, cornerRadius = CornerRadius(12.dp.toPx()))
            // Frames along the top
            val frameHeight = 44.dp.toPx()
            val slot = size.width / FRAMES
            frames.forEachIndexed { i, frame ->
                frame ?: return@forEachIndexed
                val w = minOf(slot, frame.width * frameHeight / frame.height)
                drawImage(
                    frame,
                    dstOffset = IntOffset((i * slot + (slot - w) / 2).toInt(), 0),
                    dstSize = IntSize(w.toInt(), frameHeight.toInt()),
                    alpha = 0.85f,
                )
            }
            // The sound's loudness under them, a bar for each few peaks
            val soundTop = frameHeight + 6.dp.toPx()
            val soundHeight = size.height - soundTop - 6.dp.toPx()
            peaks?.let { levels ->
                val bars = (size.width / 3.dp.toPx()).toInt().coerceAtLeast(1)
                for (b in 0 until bars) {
                    val from = window.first + span * b / bars
                    val to = window.first + span * (b + 1) / bars
                    val a = (from * PeakMeter.PER_SECOND / 1000).toInt().coerceIn(0, levels.size)
                    val z = (to * PeakMeter.PER_SECOND / 1000).toInt().coerceIn(a, levels.size)
                    val level = (a until maxOf(z, a + 1).coerceAtMost(levels.size)).maxOfOrNull { levels[it].toInt() and 0xff } ?: 0
                    val h = maxOf(1.dp.toPx(), soundHeight * level / 255f)
                    drawRect(NightMuted.copy(alpha = 0.7f), topLeft = Offset(b * size.width / bars, soundTop + (soundHeight - h) / 2), size = Size(maxOf(1f, size.width / bars - 1.dp.toPx()), h))
                }
            }
            fun x(ms: Long) = ((ms - window.first).toFloat() / span * size.width).coerceIn(0f, size.width)
            val left = x(clip.start)
            val right = x(clip.end)
            // Outside the clip dimmed; the clip outlined in amber, its handles in ink
            drawRect(Color.Black.copy(alpha = 0.5f), size = Size(left, size.height))
            drawRect(Color.Black.copy(alpha = 0.5f), topLeft = Offset(right, 0f), size = Size(size.width - right, size.height))
            val stroke = 2.dp.toPx()
            drawRect(StageAmber, topLeft = Offset(left, 0f), size = Size(right - left, stroke))
            drawRect(StageAmber, topLeft = Offset(left, size.height - stroke), size = Size(right - left, stroke))
            val handle = 8.dp.toPx()
            drawRoundRect(NightInk, topLeft = Offset(left - handle / 2, 0f), size = Size(handle, size.height), cornerRadius = CornerRadius(handle / 2))
            drawRoundRect(NightInk, topLeft = Offset(right - handle / 2, 0f), size = Size(handle, size.height), cornerRadius = CornerRadius(handle / 2))
            // Where the video is
            val atMs = atMsProvider()
            if (atMs in window) drawRect(Color.White, topLeft = Offset(x(atMs) - 1.dp.toPx(), 0f), size = Size(2.dp.toPx(), size.height))
        }
    }
}

@Composable
fun ClipTimeline(
    window: LongRange,
    clip: Clip,
    atMs: Long,
    peaks: ByteArray?,
    frames: List<ImageBitmap?>,
    onEdge: (start: Boolean, ms: Long) -> Unit,
    onSeek: (Long) -> Unit,
    modifier: Modifier = Modifier,
    onEdgeDone: () -> Unit = {},
) = ClipTimeline(
    window = window,
    clip = clip,
    atMsProvider = { atMs },
    peaks = peaks,
    frames = frames,
    onEdge = onEdge,
    onSeek = onSeek,
    modifier = modifier,
    onEdgeDone = onEdgeDone,
)
