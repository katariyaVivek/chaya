package com.chaya.app.ui.player

import com.chaya.app.ui.components.assertiveLiveRegion

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.chaya.app.subtitles.CaptionLook
import com.chaya.app.subtitles.ClipExport
import com.chaya.app.ui.theme.NightContainer
import com.chaya.app.ui.theme.NightGround
import com.chaya.app.ui.theme.NightInk
import com.chaya.app.ui.theme.NightMuted
import com.chaya.app.ui.theme.StageAmber
import java.io.File

/** What a clip is saved as. */
enum class ExportKind(val label: String, val extension: String, val mimeType: String) {
    WITH_SUBTITLES("Video with subtitles", "mp4", "video/mp4"),
    VIDEO("Video", "mp4", "video/mp4"),
    SRT("Subtitles (SRT)", "srt", "application/x-subrip"),
}

/** How saving a clip is going. One value. */
sealed class Exporting {
    data object Idle : Exporting()
    data class Running(val progress: Float) : Exporting()
    data class Done(val file: File, val mimeType: String) : Exporting()
    data class Failed(val message: String) : Exporting()
}

/** "10 MB", or "As it is". */
fun sizeLabel(mb: Int?) = if (mb == null) "As it is" else "$mb MB"

/**
 * Under a clip's timeline: what to save it as (a video with its subtitles drawn on, a clean video, or its subtitles as
 * SRT), caption style chips when burning subtitles, a size to fit for sending, *Save clip* in ink; then how far, with
 * *Stop*; then *Share* in ink beside *Save to phone* once made. Changing format, style, or size notifies
 * [onOptionsChanged] so any finished or running export clears.
 */
@Composable
fun ExportPanel(
    hasSubtitles: Boolean,
    state: Exporting,
    onExport: (ExportKind, Int?, CaptionLook) -> Unit,
    onStop: () -> Unit,
    onShare: (File, String) -> Unit,
    onSave: (File, String) -> Unit,
    onOptionsChanged: () -> Unit = {},
    hasWords: Boolean = false,
) {
    val kinds = ExportKind.entries.filter { hasSubtitles || it == ExportKind.VIDEO }
    var kind by rememberSaveable { mutableStateOf(kinds.first()) }
    var look by rememberSaveable { mutableStateOf(CaptionLook.BOX) }
    var size by rememberSaveable { mutableStateOf<Int?>(null) }
    val activeLook = if (hasWords || !look.byWord) look else CaptionLook.BOX
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Heading("SAVE AS")
        Chips(kinds, kind, { it.label }) { chosen ->
            if (chosen != kind) {
                kind = chosen
                onOptionsChanged()
            }
        }
        if (kind == ExportKind.WITH_SUBTITLES) {
            Heading("STYLE")
            val looks = if (hasWords) CaptionLook.entries else CaptionLook.staticLooks
            Chips(looks, activeLook, { it.label }) { chosen ->
                if (chosen != activeLook) {
                    look = chosen
                    onOptionsChanged()
                }
            }
            if (!hasWords) {
                Text(
                    "Word styles need subtitles made by Chaya.",
                    color = NightMuted,
                    style = TextStyle(fontSize = 12.sp),
                )
            }
        }
        if (kind != ExportKind.SRT) {
            Chips(ClipExport.SIZES, size, ::sizeLabel) { chosen ->
                if (chosen != size) {
                    size = chosen
                    onOptionsChanged()
                }
            }
        }
        when (state) {
            is Exporting.Running -> {
                Text("Making the clip · ${(state.progress * 100).toInt()}%", color = NightInk, style = TextStyle(fontSize = 15.sp))
                LinearProgressIndicator(progress = { state.progress }, color = StageAmber, trackColor = NightContainer, modifier = Modifier.fillMaxWidth())
                TextButton(onClick = onStop) { Text("Stop", color = NightInk, style = TextStyle(fontWeight = FontWeight.SemiBold)) }
            }
            is Exporting.Done -> {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Surface(onClick = { onShare(state.file, state.mimeType) }, shape = CircleShape, color = NightInk) {
                        Text("Share", color = NightGround, style = TextStyle(fontSize = 15.sp, fontWeight = FontWeight.SemiBold), modifier = Modifier.padding(horizontal = 18.dp, vertical = 11.dp))
                    }
                    TextButton(onClick = { onSave(state.file, state.mimeType) }) { Text("Save to phone", color = NightInk) }
                }
                Text(state.file.name, color = NightMuted, style = TextStyle(fontSize = 13.sp))
            }
            Exporting.Idle, is Exporting.Failed -> {
                if (state is Exporting.Failed) Text(state.message, color = NightInk, style = TextStyle(fontSize = 14.sp), modifier = Modifier.assertiveLiveRegion())
                Surface(
                    onClick = { onExport(kind, size.takeIf { kind != ExportKind.SRT }, activeLook) },
                    shape = CircleShape,
                    color = NightInk,
                ) {
                    Text("Save clip", color = NightGround, style = TextStyle(fontSize = 15.sp, fontWeight = FontWeight.SemiBold), modifier = Modifier.padding(horizontal = 18.dp, vertical = 11.dp))
                }
            }
        }
    }
}

@Composable
private fun <T> Chips(options: List<T>, chosen: T, label: (T) -> String, onChoose: (T) -> Unit) {
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach { option ->
            val on = option == chosen
            Surface(
                onClick = { onChoose(option) },
                shape = RoundedCornerShape(12.dp),
                color = if (on) NightInk else NightContainer,
                modifier = Modifier.semantics { selected = on },
            ) {
                Text(
                    label(option),
                    color = if (on) NightGround else NightInk,
                    style = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
                )
            }
        }
    }
}
