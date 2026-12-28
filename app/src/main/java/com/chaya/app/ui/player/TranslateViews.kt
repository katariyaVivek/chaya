package com.chaya.app.ui.player

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.chaya.app.subtitles.Translating
import com.chaya.app.subtitles.TranslationPlace
import com.chaya.app.subtitles.VideoTranslations
import com.chaya.app.ui.components.MinTouchTarget
import com.chaya.app.ui.components.RadioChoiceChip
import com.chaya.app.ui.components.assertiveLiveRegion
import com.chaya.app.ui.components.politeLiveRegion
import com.chaya.app.ui.theme.ChayaIcons
import com.chaya.app.ui.theme.NightContainer
import com.chaya.app.ui.theme.NightGround
import com.chaya.app.ui.theme.NightInk
import com.chaya.app.ui.theme.NightMuted
import com.chaya.app.ui.theme.NightOutlineVariant
import com.chaya.app.ui.theme.StageAmber
import com.chaya.app.ui.theme.isLargeText
import java.util.Locale

/** The languages offered to translate into: the phone's own first, then the most spoken, each once. */
fun translateTargets(phone: Locale = Locale.getDefault(), from: String? = null): List<String> =
    (listOf(phone.language) + COMMON_LANGUAGES).distinct().filter { it.isNotEmpty() && it != from?.substringBefore('-') }

private val COMMON_LANGUAGES = listOf(
    "en", "es", "hi", "ar", "fr", "pt", "bn", "ru", "ja", "de", "zh", "ko", "it", "tr", "vi", "id", "ur", "fa", "pl",
    "nl", "uk", "th", "sv", "el", "he", "ro", "cs", "hu", "ta", "te", "mr", "gu", "pa", "ml", "kn", "sw",
)

/**
 * *Translate*: the language to translate into and *Translate*, how it is going (with *Stop*), and every version kept
 * (a language and a model each), one shown with the video or none. The one shown goes under the original or in its
 * place, and a whole one can become the video's subtitles (*Keep only English*), which the player asks first.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TranslateSheet(
    from: String,
    translations: VideoTranslations,
    state: Translating,
    onTranslate: (String) -> Unit,
    onStop: () -> Unit,
    onShow: (Int?) -> Unit,
    /** Deletes version [Int] (a language and model) for good. */
    onDelete: (Int) -> Unit = {},
    /** Puts the version shown under the original or in its place. */
    onPlace: (TranslationPlace) -> Unit = {},
    /** Makes version [Int] the video's subtitles, the original deleted. */
    onKeepOnly: (Int) -> Unit = {},
    onSetUp: () -> Unit,
    onDismiss: () -> Unit,
) {
    val targets = translateTargets(from = from)
    var to by rememberSaveable { mutableStateOf(targets.first()) }
    PlayerSheet(onDismiss = onDismiss) {
        Heading("Translate from ${languageName(from)} into")
        Row(Modifier.selectableGroup().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            targets.forEach { tag ->
                val chosen = tag == to
                RadioChoiceChip(
                    label = languageName(tag),
                    selected = chosen,
                    onClick = { to = tag },
                    containerColor = if (chosen) NightInk else NightContainer,
                    contentColor = if (chosen) NightGround else NightInk,
                )
            }
        }
        when (state) {
            is Translating.Running -> {
                FlowRow {
                    Text(
                        "Translating into ${languageName(state.to)}",
                        color = NightInk,
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.politeLiveRegion(),
                    )
                    Text(
                        " · ${state.done} of ${state.total} lines",
                        color = NightInk,
                        style = MaterialTheme.typography.bodyLarge,
                    )
                }
                LinearProgressIndicator(
                    progress = { if (state.total == 0) 0f else state.done / state.total.toFloat() },
                    color = StageAmber,
                    trackColor = NightContainer,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(state.model, color = NightMuted, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    TextButton(onClick = onStop) { Text("Stop", color = NightInk, style = MaterialTheme.typography.titleSmall) }
                }
            }
            else -> {
                if (state is Translating.Failed) Text(state.message, color = NightInk, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.assertiveLiveRegion())
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Surface(
                        onClick = { onTranslate(to) },
                        shape = CircleShape,
                        color = NightInk,
                        modifier = Modifier.align(Alignment.CenterVertically),
                    ) {
                        Text(
                            "Translate",
                            color = NightGround,
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                        )
                    }
                    TextButton(
                        onClick = onSetUp,
                        modifier = Modifier.align(Alignment.CenterVertically).defaultMinSize(minHeight = MinTouchTarget),
                    ) { Text("AI model", color = NightMuted) }
                }
                Text(
                    "Your own AI model translates it, with the title and the whole transcript for names and terms. " +
                        "What's translated is kept, so a stopped translation carries on.",
                    color = NightMuted,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }

        if (translations.versions.isNotEmpty()) {
            Heading("Shown with the video")
            Column(
                modifier = Modifier.selectableGroup(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                VersionRow("Original only", "", chosen = translations.shown == null, onClick = { onShow(null) })
                translations.versions.forEachIndexed { index, version ->
                    VersionRow(
                        title = languageName(version.to),
                        facts = version.model + if (version.whole) "" else " · ${version.done} of ${version.lines.size} lines",
                        chosen = translations.shown == index,
                        onClick = { onShow(index) },
                        onDelete = { onDelete(index) },
                    )
                }
            }
            val shownAt = translations.shown
            val shown = shownAt?.let { translations.versions.getOrNull(it) }
            if (shownAt != null && shown != null) {
                val original = languageName(from)
                val translated = languageName(shown.to)
                FlowRow(
                    modifier = Modifier.selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    PlaceChip("$original and $translated", translations.place == TranslationPlace.UNDER) { onPlace(TranslationPlace.UNDER) }
                    PlaceChip("$translated only", translations.place == TranslationPlace.INSTEAD) { onPlace(TranslationPlace.INSTEAD) }
                }
                // Only a whole version, and not while a translation runs: the lines it would replace could change
                if (shown.whole && state !is Translating.Running) {
                    TextButton(onClick = { onKeepOnly(shownAt) }) {
                        Text("Keep only $translated", color = NightInk, style = MaterialTheme.typography.titleSmall)
                    }
                    Text(
                        "Makes $translated the video's subtitles and deletes the $original ones.",
                        color = NightMuted,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }
    }
}

@Composable
private fun PlaceChip(label: String, chosen: Boolean, onClick: () -> Unit) {
    RadioChoiceChip(
        label = label,
        selected = chosen,
        onClick = onClick,
        containerColor = if (chosen) NightInk else NightContainer,
        contentColor = if (chosen) NightGround else NightInk,
        modifier = if (isLargeText()) Modifier.defaultMinSize(minHeight = MinTouchTarget) else Modifier,
    )
}

@Composable
private fun VersionRow(title: String, facts: String, chosen: Boolean, onClick: () -> Unit, onDelete: (() -> Unit)? = null) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = if (chosen) NightContainer else NightGround,
        border = BorderStroke(1.dp, if (chosen) NightInk else NightOutlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .defaultMinSize(minHeight = MinTouchTarget)
                    .selectable(selected = chosen, role = Role.RadioButton, onClick = onClick)
                    .padding(horizontal = 12.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.Center,
            ) {
                Text(title, color = NightInk, style = MaterialTheme.typography.titleMedium)
                if (facts.isNotEmpty()) Text(facts, color = NightMuted, style = MaterialTheme.typography.bodyMedium)
            }
            if (onDelete != null) {
                IconButton(onClick = onDelete) {
                    Icon(ChayaIcons.Close, contentDescription = "Delete the $title translation", tint = NightMuted)
                }
            }
        }
    }
}
