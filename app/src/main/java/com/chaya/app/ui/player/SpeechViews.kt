package com.chaya.app.ui.player

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.chaya.app.settings.Directions
import com.chaya.app.speech.CloudSpeech
import com.chaya.app.speech.Engine
import com.chaya.app.speech.Making
import com.chaya.app.speech.OwnSpeech
import com.chaya.app.speech.Partial
import com.chaya.app.speech.SpeechModel
import com.chaya.app.speech.TinyAsr
import com.chaya.app.ui.components.MinTouchTarget
import com.chaya.app.ui.components.RadioChoiceSurface
import com.chaya.app.ui.components.SheetHeading
import com.chaya.app.ui.components.assertiveLiveRegion
import com.chaya.app.ui.components.politeLiveRegion
import com.chaya.app.ui.theme.ChayaIcons
import com.chaya.app.ui.theme.NightContainer
import com.chaya.app.ui.theme.NightGround
import com.chaya.app.ui.theme.NightInk
import com.chaya.app.ui.theme.NightMuted
import com.chaya.app.ui.theme.NightOutlineVariant
import com.chaya.app.ui.theme.PageMargin
import com.chaya.app.ui.theme.StageAmber
import java.text.Collator

/** An engine as the card names it, and back, so the choice survives the phone turning. */
internal fun engineKey(engine: Engine): String = engine.key

internal fun engineOf(key: String): Engine? = Engine.of(key)

/** An engine's name on the card: the model's, or the service's. */
internal fun engineName(engine: Engine): String = when (engine) {
    is Engine.OnPhone -> engine.model.label + engine.language?.let { " in ${languageName(it)}" }.orEmpty()
    is Engine.Cloud -> engine.speech.label
}

/**
 * Where the transcript would be, for a video saved without subtitles: *Make subtitles*, listened to on the phone, or,
 * with a key saved for one under AI model, by Groq, OpenAI or Gemini, or by the person's own service, which hear far
 * better and take seconds but are sent the sound. Each choice says its size, or where the sound goes and what it costs;
 * then how far, with *Stop*.
 */
@OptIn(ExperimentalLayoutApi::class) // FlowRow, so a second choice wraps instead of being cut off at the edge
@Composable
fun MakeSubtitlesCard(
    state: Making,
    fetched: (SpeechModel) -> Boolean,
    onMake: (Engine) -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
    /** The services a key is saved for, which can be chosen, and the person's own once it is set up. */
    clouds: List<CloudSpeech> = emptyList(),
    /** The person's own service, named on the card by its host. */
    own: OwnSpeech = OwnSpeech(),
    /** The models this phone can run (Parakeet needs sherpa-onnx's library), the first chosen until another is. */
    models: List<SpeechModel> = SpeechModel.withoutLanguage,
    /** TinyASR, in the language it would listen in; null where it can't run. */
    tinyAsr: Engine.OnPhone? = null,
    /** Another language was chosen for TinyASR: [tinyAsr] becomes the engine for it. */
    onLanguage: (String) -> Unit = {},
    /** How far an earlier making got, stopped or ended with the app: offered to carry on from. */
    partial: Partial? = null,
    onStartOver: () -> Unit = {},
    /** Opens Settings › AI model, where a key for a service that listens is saved. */
    onSetUp: () -> Unit = {},
) {
    val first = Engine.OnPhone(models.firstOrNull() ?: SpeechModel.TINY)
    var chosenKey by rememberSaveable { mutableStateOf(engineKey(first)) }
    val onPhone = models.map { Engine.OnPhone(it) }.toMutableList()
    if (tinyAsr != null) onPhone.add(minOf(1, onPhone.size), tinyAsr) // after Parakeet, the most accurate
    val options = onPhone + clouds.map { Engine.Cloud(it) }
    val chosen = engineOf(chosenKey)?.takeIf { it in options } ?: first
    var choosingLanguage by rememberSaveable { mutableStateOf(false) }
    if (choosingLanguage && tinyAsr != null) {
        SpokenLanguageSheet(
            chosen = tinyAsr.language.orEmpty(),
            onChoose = { language ->
                choosingLanguage = false
                TinyAsr.engineFor(language)?.let { chosenKey = engineKey(it) }
                onLanguage(language)
            },
            onDismiss = { choosingLanguage = false },
        )
    }
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = NightContainer,
        border = BorderStroke(1.dp, NightOutlineVariant),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Heading("No subtitles")
            when (state) {
                Making.Waiting -> {
                    Text(
                        "Waiting for the video before it",
                        color = NightInk,
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.politeLiveRegion(),
                    )
                    Text(
                        "The phone and a service each make one video's subtitles at a time, both at once. This one starts when its turn comes, even if you leave Chaya.",
                        color = NightMuted,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    TextButton(onClick = onStop) { Text("Stop", color = NightInk, style = MaterialTheme.typography.titleSmall) }
                }
                is Making.Fetching -> {
                    FlowRow {
                        Text(
                            "Fetching the ${state.model.label} model",
                            color = NightInk,
                            style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier.politeLiveRegion(),
                        )
                        Text(
                            " · ${state.done / 1_000_000} of ${state.total / 1_000_000} MB",
                            color = NightInk,
                            style = MaterialTheme.typography.bodyLarge,
                        )
                    }
                    LinearProgressIndicator(
                        progress = { if (state.total > 0) state.done / state.total.toFloat() else 0f },
                        color = StageAmber,
                        trackColor = NightGround,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    TextButton(onClick = onStop) { Text("Stop", color = NightInk, style = MaterialTheme.typography.titleSmall) }
                }
                is Making.Listening -> {
                    FlowRow {
                        Text(
                            if (state.service == null) "Listening" else "${state.service} is listening",
                            color = NightInk,
                            style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier.politeLiveRegion(),
                        )
                        Text(
                            " · ${state.percent}%",
                            color = NightInk,
                            style = MaterialTheme.typography.bodyLarge,
                        )
                    }
                    LinearProgressIndicator(progress = { state.percent / 100f }, color = StageAmber, trackColor = NightGround, modifier = Modifier.fillMaxWidth())
                    Text(
                        if (state.service == null) "On this phone, nothing sent. A long video takes a while; you can leave Chaya, it carries on with a notification."
                        else "The sound is sent to ${state.service} five minutes at a time. You can leave Chaya; it carries on with a notification.",
                        color = NightMuted,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    TextButton(onClick = onStop) { Text("Stop", color = NightInk, style = MaterialTheme.typography.titleSmall) }
                }
                else -> {
                    Text(
                        "Chaya can listen to this video and write its subtitles: on your phone, or with your own Groq or OpenAI key.",
                        color = NightInk,
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    if (state is Making.Failed) Text(state.message, color = NightInk, style = MaterialTheme.typography.titleSmall, modifier = Modifier.assertiveLiveRegion())
                    if (partial != null) {
                        // Stopped, or ended with the app: carry on where it got to, or start again with another engine
                        Text(
                            "${partial.percent}% was heard with ${engineName(partial.engine)} before it stopped.",
                            color = NightMuted,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Surface(
                                onClick = { onMake(partial.engine) },
                                shape = CircleShape,
                                color = NightInk,
                                modifier = Modifier.align(Alignment.CenterVertically),
                            ) {
                                Text(
                                    "Resume · ${partial.percent}%",
                                    color = NightGround,
                                    style = MaterialTheme.typography.titleMedium,
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                                )
                            }
                            TextButton(
                                onClick = onStartOver,
                                modifier = Modifier.align(Alignment.CenterVertically).defaultMinSize(minHeight = MinTouchTarget),
                            ) { Text("Start over", color = NightInk, style = MaterialTheme.typography.titleSmall) }
                        }
                        return@Column
                    }
                    // Wrapped, not scrolled: a second choice cut off at the screen's edge read as one choice
                    FlowRow(
                        modifier = Modifier.selectableGroup(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        options.forEach { option ->
                            val on = option == chosen
                            RadioChoiceSurface(
                                selected = on,
                                onClick = { chosenKey = engineKey(option) },
                                shape = RoundedCornerShape(12.dp),
                                containerColor = if (on) NightInk else NightGround,
                                contentColor = if (on) NightGround else NightInk,
                            ) {
                                Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                                    val (title, note) = when (option) {
                                        is Engine.OnPhone -> option.model.label to
                                            "${option.model.note} · " + if (fetched(option.model)) "on the phone" else option.model.megabytes
                                        is Engine.Cloud -> option.speech.label to
                                            if (option.speech == CloudSpeech.OWN) "${own.host ?: "Your address"} · seconds" else "Most accurate · seconds"
                                    }
                                    Text(title, color = if (on) NightGround else NightInk, style = MaterialTheme.typography.titleSmall)
                                    Text(note, color = if (on) NightGround else NightMuted, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                    when (val pick = chosen) {
                        is Engine.Cloud -> Text(
                            if (pick.speech == CloudSpeech.OWN) "The video's sound is sent to ${own.host ?: "your service"} (${own.model.orEmpty()})."
                            else "The video's sound is sent to ${pick.speech.label} with your key (${pick.speech.model}, ${pick.speech.price}).",
                            color = NightMuted,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        is Engine.OnPhone -> Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            pick.language?.let { SpokenLanguageRow(it, onClick = { choosingLanguage = true }) }
                            if (clouds.isEmpty()) Column {
                                Text(
                                    "Save a Groq, OpenAI or Gemini key under ${Directions.AI_MODEL} to have them listen instead: far more accurate, in seconds, for a few cents.",
                                    color = NightMuted,
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                                TextButton(onClick = onSetUp) { Text("Set up AI model", color = NightInk) }
                            }
                        }
                    }
                    Surface(onClick = { onMake(chosen) }, shape = CircleShape, color = NightInk) {
                        Text(
                            when (chosen) {
                                is Engine.Cloud -> "Send to ${if (chosen.speech == CloudSpeech.OWN) own.host ?: "your service" else chosen.speech.label} and make subtitles"
                                is Engine.OnPhone -> if (fetched(chosen.model)) "Make subtitles" else "Fetch ${chosen.model.megabytes} and make subtitles"
                            },
                            color = NightGround,
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                        )
                    }
                }
            }
        }
    }
}

/** The language TinyASR listens in, and the way to another: it hears only the one chosen. */
@Composable
private fun SpokenLanguageRow(language: String, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(12.dp),
        color = NightGround,
        border = BorderStroke(1.dp, NightOutlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.defaultMinSize(minHeight = MinTouchTarget).padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("Spoken language", color = NightMuted, style = MaterialTheme.typography.bodySmall)
                Text(languageName(language), color = NightInk, style = MaterialTheme.typography.titleSmall)
            }
            Icon(ChayaIcons.ChevronRight, contentDescription = null, tint = NightMuted)
        }
    }
}

/** *Spoken language*: every language TinyASR hears, by name, the one chosen first. */
@Composable
internal fun SpokenLanguageSheet(chosen: String, onChoose: (String) -> Unit, onDismiss: () -> Unit) {
    val languages = remember(chosen) {
        val byName = Collator.getInstance()
        TinyAsr.languages.sortedWith(compareBy<String> { it != chosen }.thenBy(byName) { languageName(it) })
    }
    PlayerSheet(onDismiss = onDismiss, heading = "Spoken language", spacing = 0.dp) {
        Column(Modifier.fillMaxWidth().selectableGroup()) {
            languages.forEach { language ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = MinTouchTarget)
                        .selectable(selected = language == chosen, role = Role.RadioButton) { onChoose(language) },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(languageName(language), color = NightInk, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                    if (language == chosen) Icon(ChayaIcons.Check, contentDescription = null, tint = StageAmber)
                }
            }
        }
    }
}

/**
 * Settings › *Speech models*: the models fetched for *Make subtitles*, each with the room it takes and *Delete*, to
 * free it (it is fetched again the next time it is chosen). Subtitles made with one stay.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SpeechModelsDialog(fetched: List<SpeechModel>, onDelete: (SpeechModel) -> Unit, onDismiss: () -> Unit) {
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
                .verticalScroll(rememberScrollState())
                .padding(start = PageMargin, end = PageMargin, bottom = 24.dp, top = 4.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SheetHeading(text = "Speech models")
            if (fetched.isEmpty()) {
                Text(
                    text = "No speech model is on this phone. One is fetched the first time you make subtitles with it.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Text(
                    text = "Fetched for Make subtitles. Deleting one frees its room; subtitles made with it stay.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                fetched.forEach { model ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = MinTouchTarget),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                model.label,
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                "${if (model.languages.isEmpty()) model.note else model.languages.joinToString(", ") { languageName(it) }} · ${model.megabytes}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        TextButton(
                            onClick = { onDelete(model) },
                            modifier = Modifier.defaultMinSize(minWidth = MinTouchTarget, minHeight = MinTouchTarget),
                        ) {
                            Text("Delete")
                        }
                    }
                }
            }
        }
    }
}
