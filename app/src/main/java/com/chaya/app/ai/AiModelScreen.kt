package com.chaya.app.ai

import android.content.Intent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import com.chaya.app.ChayaApplication
import com.chaya.app.speech.CloudListener
import com.chaya.app.speech.CloudSpeech
import com.chaya.app.speech.OwnSpeech
import com.chaya.app.speech.Sound16k
import com.chaya.app.ui.components.MinTouchTarget
import com.chaya.app.ui.components.ScreenHeader
import com.chaya.app.ui.components.assertiveLiveRegion
import com.chaya.app.ui.components.headingSemantics
import com.chaya.app.ui.components.politeLiveRegion
import com.chaya.app.ui.theme.PageMargin
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What *Test* or the model list last said: nothing yet, asking, or its answer in words. */
sealed class Checking {
    data object Idle : Checking()
    data object Asking : Checking()
    data class Said(val words: String, val worked: Boolean) : Checking()
}

/** What [AiModelContent] does when the person acts; [AiModelScreen] gives the real ones. */
class AiModelActions(
    val choose: (AiSettings) -> Unit = {},
    /** Keeps the key; why not, in words. */
    val saveKey: (service: String, key: String) -> String? = { _, _ -> null },
    val forgetKey: (service: String) -> Unit = {},
    val listModels: () -> Unit = {},
    val test: () -> Unit = {},
    val openPage: (String) -> Unit = {},
    /** The person's own subtitle service, as they type it. */
    val chooseOwn: (OwnSpeech) -> Unit = {},
    /** Sends it a second of silence, to see it answers. */
    val testOwn: () -> Unit = {},
)

/** Settings › AI model, reached from Home's Settings, and from the player's Translate, Highlights and subtitles. */
@Composable
fun AiModelScreen(onNavigateBack: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext as ChayaApplication
    val keys = app.aiKeys
    val client = app.aiClient
    val scope = rememberCoroutineScope()
    var settings by remember { mutableStateOf(keys.settings) }
    var keySaved by remember { mutableStateOf(settings.service?.let(keys::hasKey) ?: false) }
    // Which services a key is kept for, marked in the list
    var savedKeys by remember { mutableStateOf(AiService.ALL.filter { it.key && keys.hasKey(it.id) }.map { it.id }.toSet()) }
    var models by remember { mutableStateOf(emptyList<String>()) }
    var checking by remember { mutableStateOf<Checking>(Checking.Idle) }
    var own by remember { mutableStateOf(keys.ownSpeech) }
    var ownKeySaved by remember { mutableStateOf(keys.hasKey(OwnSpeech.ID)) }
    var ownChecking by remember { mutableStateOf<Checking>(Checking.Idle) }
    // Its own, so a test never takes the place of a making's upload, which Stop cancels
    val listener = remember { CloudListener() }

    fun spoken() = settings.service()?.spoken ?: "The service"

    AiModelContent(
        settings = settings,
        keySaved = keySaved,
        savedKeys = savedKeys,
        models = models,
        checking = checking,
        onNavigateBack = onNavigateBack,
        own = own,
        ownKeySaved = ownKeySaved,
        ownChecking = ownChecking,
        actions = AiModelActions(
            choose = { asked ->
                var chosen = asked
                if (asked.service != settings.service) {
                    models = emptyList()
                    keySaved = asked.service?.let(keys::hasKey) ?: false
                    // Back to a service used before: its model as it was
                    chosen = asked.service?.let(keys::settingsFor) ?: asked
                }
                settings = chosen
                keys.settings = chosen
                checking = Checking.Idle
            },
            saveKey = { service, key ->
                keys.setKey(service, key).also {
                    if (it == null && service == OwnSpeech.ID) {
                        ownKeySaved = true
                        ownChecking = Checking.Idle
                    } else if (it == null) {
                        keySaved = true
                        savedKeys = savedKeys + service
                    }
                }
            },
            forgetKey = { service ->
                keys.forgetKey(service)
                if (service == OwnSpeech.ID) {
                    ownKeySaved = false
                } else {
                    keySaved = false
                    savedKeys = savedKeys - service
                }
            },
            listModels = {
                checking = Checking.Asking
                scope.launch {
                    checking = when (val endpoint = keys.endpoint(settings)) {
                        is AiResult.Failed -> Checking.Said(endpoint.error.message(spoken()), worked = false)
                        is AiResult.Done -> when (val listed = client.models(endpoint.value)) {
                            is AiResult.Failed -> Checking.Said(listed.error.message(spoken()), worked = false)
                            is AiResult.Done -> {
                                models = listed.value
                                if (listed.value.isEmpty()) Checking.Said("${spoken()} lists no models. Type the model's name.", worked = true)
                                else Checking.Idle
                            }
                        }
                    }
                }
            },
            test = {
                checking = Checking.Asking
                scope.launch {
                    val model = settings.model?.trim().orEmpty()
                    checking = when (val endpoint = keys.endpoint(settings)) {
                        is AiResult.Failed -> Checking.Said(endpoint.error.message(spoken()), worked = false)
                        is AiResult.Done -> when (val tested = client.test(endpoint.value, model)) {
                            is AiResult.Failed -> Checking.Said(tested.error.message(spoken()), worked = false)
                            is AiResult.Done -> Checking.Said("$model answered in ${seconds(tested.value)}.", worked = true)
                        }
                    }
                }
            },
            openPage = { url ->
                runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, url.toUri()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            },
            chooseOwn = { changed ->
                own = changed
                keys.ownSpeech = changed
                ownChecking = Checking.Idle
            },
            testOwn = {
                ownChecking = Checking.Asking
                scope.launch {
                    val tried = own
                    val name = tried.host ?: "The service"
                    ownChecking = when (val endpoint = keys.ownSpeechEndpoint(tried)) {
                        is AiResult.Failed -> Checking.Said(endpoint.error.message(name), worked = false)
                        is AiResult.Done -> {
                            val started = System.nanoTime()
                            val heard = withContext(Dispatchers.IO) {
                                listener.transcribe(endpoint.value, CloudSpeech.OWN, FloatArray(Sound16k.RATE), null, tried.model.orEmpty().trim())
                            }
                            when (heard) {
                                is AiResult.Failed -> Checking.Said(heard.error.message(name), worked = false)
                                is AiResult.Done -> Checking.Said(
                                    "$name answered in ${seconds((System.nanoTime() - started) / 1_000_000)}.",
                                    worked = true,
                                )
                            }
                        }
                    }
                }
            },
        ),
    )
}

/** "1.2 s" for 1234 ms. */
internal fun seconds(ms: Long): String = String.format(Locale.US, "%.1f s", ms / 1000.0)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AiModelContent(
    settings: AiSettings,
    keySaved: Boolean,
    models: List<String>,
    checking: Checking,
    onNavigateBack: () -> Unit,
    actions: AiModelActions,
    /** The services a key is kept for. */
    savedKeys: Set<String> = emptySet(),
    /** The person's own subtitle service, whether a key is kept for it, and its test. */
    own: OwnSpeech = OwnSpeech(),
    ownKeySaved: Boolean = false,
    ownChecking: Checking = Checking.Idle,
) {
    val service = settings.service()
    Scaffold(
        topBar = {
            ScreenHeader("AI model", onBack = onNavigateBack)
        },
        containerColor = MaterialTheme.colorScheme.background,
    ) { padding ->
        Column(
            Modifier
                .padding(padding)
                .consumeWindowInsets(padding)
                // Above the keyboard, so the field being typed in scrolls into view instead of under it
                .imePadding()
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = PageMargin, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            InUse(settings, keySaved, savedKeys, own)
            Text(
                "Translation, highlights and answers in the Library use the service chosen here, with its model: one you " +
                    "have a key for, or a model on a PC in your home. Chaya sends a video's subtitles to it, or for an " +
                    "answer parts of several videos' subtitles, only when you ask for one of them. " +
                    "Keys are kept for each service, so you can switch between them.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "Service for translation and highlights",
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.headingSemantics(),
            )
            Column(Modifier.selectableGroup()) {
                AiService.ALL.forEach { option ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = MinTouchTarget)
                            .selectable(
                                selected = option.id == settings.service,
                                onClick = { actions.choose(AiSettings(service = option.id)) },
                                role = Role.RadioButton,
                            )
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = option.id == settings.service, onClick = null)
                        Column(Modifier.padding(start = 16.dp)) {
                            Text(option.name, style = MaterialTheme.typography.bodyLarge)
                            val note = listOfNotNull(
                                "Key saved".takeIf { option.id in savedKeys },
                                CloudSpeech.entries.firstOrNull { it.service == option.id }?.let { "also makes subtitles" },
                            )
                            if (note.isNotEmpty()) {
                                Text(
                                    note.joinToString(" · ").replaceFirstChar { it.uppercase() },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
            if (service != null) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                ServiceFields(service, settings, keySaved, models, checking, actions)
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            OwnSpeechFields(own, ownKeySaved, ownChecking, actions)
        }
    }
}

/**
 * What is in use, at the head of the screen: the service and model translation and highlights go to, and whether they
 * can (a key, a model); then what *Make subtitles* can use, which is chosen on each video.
 */
@Composable
private fun InUse(settings: AiSettings, keySaved: Boolean, savedKeys: Set<String>, own: OwnSpeech) {
    val service = settings.service()
    androidx.compose.material3.Surface(
        shape = androidx.compose.foundation.shape.RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("In use", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("Translation and highlights", style = MaterialTheme.typography.titleSmall)
            Text(
                when {
                    service == null -> "None chosen yet. Choose a service below."
                    service.key && !keySaved -> "${service.name} · needs its key"
                    settings.model.isNullOrBlank() -> "${service.name} · choose a model below"
                    else -> "${service.name} · ${settings.model}"
                },
                style = MaterialTheme.typography.bodyLarge,
            )
            Text("Make subtitles", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp))
            val clouds = CloudSpeech.entries.filter { it.service in savedKeys }.map { "${it.label} (${it.model})" } +
                listOfNotNull(own.takeIf { it.ready }?.let { "${it.host ?: "your service"} (${it.model})" })
            Text(
                if (clouds.isEmpty()) "On the phone. Save a Groq, OpenAI or Gemini key, or set up your own service below, to have them listen instead."
                else "On the phone, or " + clouds.joinToString(" or ") + ": chosen on each video.",
                style = MaterialTheme.typography.bodyLarge,
            )
        }
    }
}

@Composable
private fun ServiceFields(
    service: AiService,
    settings: AiSettings,
    keySaved: Boolean,
    models: List<String>,
    checking: Checking,
    actions: AiModelActions,
) {
    if (service.local || service.id == AiService.CUSTOM) {
        var address by remember(service.id) { mutableStateOf(settings.address.orEmpty()) }
        OutlinedTextField(
            value = address,
            onValueChange = {
                address = it
                actions.choose(settings.copy(address = it.trim().ifEmpty { null }))
            },
            label = { Text("Address") },
            placeholder = { Text(service.address.ifEmpty { "https://…/v1" }) },
            supportingText = {
                Text(
                    if (service.local) "The PC's address on your Wi-Fi, with ${service.name.substringBefore(" on")}'s port."
                    else "Where it answers OpenAI's chat completions, ending before /chat/completions.",
                )
            },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            modifier = Modifier.fillMaxWidth(),
        )
    }
    if (service.key) KeyField(service, keySaved, actions)
    CloudSpeech.entries.firstOrNull { it.service == service.id }?.let { speech ->
        Text(
            "This key also lets Make subtitles send a video's sound to ${speech.label}'s ${speech.model}. It only turns " +
                "speech into text, so it is not in the list of models below, which are for translation and highlights.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

    var model by remember(service.id) { mutableStateOf(settings.model.orEmpty()) }
    OutlinedTextField(
        value = model,
        onValueChange = {
            model = it
            actions.choose(settings.copy(model = it.trim().ifEmpty { null }))
        },
        label = { Text("Model") },
        placeholder = { Text(if (models.isEmpty()) "Its name, or list them" else "Pick one below, or type one") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    if (models.isNotEmpty()) {
        Column {
            models.forEach { name ->
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = MinTouchTarget)
                        .clickable(role = Role.Button) {
                            model = name
                            actions.choose(settings.copy(model = name))
                        }
                        .padding(vertical = 12.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    Text(
                        name,
                        style = MaterialTheme.typography.bodyLarge,
                        color = if (name == settings.model) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedButton(onClick = actions.listModels, enabled = checking != Checking.Asking) { Text("List models") }
        Button(onClick = actions.test, enabled = checking != Checking.Asking && !settings.model.isNullOrBlank()) { Text("Test") }
    }
    when (checking) {
        Checking.Idle -> Unit
        Checking.Asking -> Text(
            "Asking ${service.spoken}…",
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.politeLiveRegion(),
        )
        is Checking.Said -> Text(
            checking.words,
            style = MaterialTheme.typography.bodyMedium,
            color = if (checking.worked) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error,
            modifier = if (checking.worked) Modifier.politeLiveRegion() else Modifier.assertiveLiveRegion(),
        )
    }
}

/** The key field's service, for the person's own subtitle service. */
private val OWN_SPEECH_KEY = AiService(OwnSpeech.ID, "your subtitle service", Protocol.OPENAI, "")

/**
 * *Subtitles from another service*: an address that answers OpenAI's `/audio/transcriptions`, the model to ask for, a
 * key if it takes one, and *Test*, which sends it a second of silence.
 */
@Composable
private fun OwnSpeechFields(own: OwnSpeech, keySaved: Boolean, checking: Checking, actions: AiModelActions) {
    Text(
        "Subtitles from another service",
        style = MaterialTheme.typography.titleMedium,
        modifier = Modifier.headingSemantics(),
    )
    Text(
        "Make subtitles can also send a video's sound to a service you name: any that answers OpenAI's " +
            "/audio/transcriptions, such as a Whisper server on your PC. Groq, OpenAI and Gemini need only their key above.",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    var address by remember { mutableStateOf(own.address.orEmpty()) }
    OutlinedTextField(
        value = address,
        onValueChange = {
            address = it
            actions.chooseOwn(own.copy(address = it.trim().ifEmpty { null }))
        },
        label = { Text("Subtitle service address") },
        placeholder = { Text("https://…/v1") },
        supportingText = { Text("Where it answers /audio/transcriptions, ending before it. http:// only on your home network.") },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
        modifier = Modifier.fillMaxWidth(),
    )
    var model by remember { mutableStateOf(own.model.orEmpty()) }
    OutlinedTextField(
        value = model,
        onValueChange = {
            model = it
            actions.chooseOwn(own.copy(model = it.trim().ifEmpty { null }))
        },
        label = { Text("Subtitle model") },
        placeholder = { Text("whisper-large-v3") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    KeyField(OWN_SPEECH_KEY, keySaved, actions, save = "Save subtitle service key")
    Button(onClick = actions.testOwn, enabled = checking != Checking.Asking && own.ready) { Text("Test subtitle service") }
    when (checking) {
        Checking.Idle -> Unit
        Checking.Asking -> Text(
            "Sending a second of silence…",
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.politeLiveRegion(),
        )
        is Checking.Said -> Text(
            checking.words,
            style = MaterialTheme.typography.bodyMedium,
            color = if (checking.worked) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error,
            modifier = if (checking.worked) Modifier.politeLiveRegion() else Modifier.assertiveLiveRegion(),
        )
    }
}

@Composable
private fun KeyField(service: AiService, keySaved: Boolean, actions: AiModelActions, save: String = "Save key") {
    if (keySaved) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "Key saved, encrypted on this phone",
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = { actions.forgetKey(service.id) }) { Text("Forget") }
        }
        return
    }
    var key by remember(service.id) { mutableStateOf("") }
    var refused by remember(service.id) { mutableStateOf<String?>(null) }
    OutlinedTextField(
        value = key,
        onValueChange = {
            key = it
            refused = null
        },
        label = { Text("${service.spoken.removePrefix("The ")} key".replaceFirstChar { it.uppercase() }) },
        singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
        isError = refused != null,
        supportingText = { Text(refused ?: "Kept encrypted on this phone, never backed up, sent only to ${service.spoken}.") },
        modifier = Modifier.fillMaxWidth(),
    )
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Button(onClick = { refused = actions.saveKey(service.id, key) }, enabled = key.isNotBlank()) { Text(save) }
        if (service.keysAt.isNotEmpty()) {
            TextButton(onClick = { actions.openPage(service.keysAt) }) { Text("Get a key") }
        }
    }
}
