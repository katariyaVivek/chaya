package com.chaya.app.filesearch

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.chaya.app.ui.components.ChayaSheet
import com.chaya.app.ui.components.MinTouchTarget
import com.chaya.app.ui.theme.ChayaIcons
import com.chaya.app.ui.theme.tabular

/** The person's own sites: how much of each is known, and a field to add another. */
@Composable
internal fun MySitesSheet(
    addresses: List<String>,
    states: Map<String, SiteState>,
    onAdd: (String) -> Unit,
    onRemove: (String) -> Unit,
    onDismiss: () -> Unit,
) = ChayaSheet(onDismiss = onDismiss, title = "Your sites", spacing = 8.dp) {
    MySitesContent(addresses, states, onAdd, onRemove)
}

@Composable
internal fun ColumnScope.MySitesContent(
    addresses: List<String>,
    states: Map<String, SiteState>,
    onAdd: (String) -> Unit,
    onRemove: (String) -> Unit,
) {
    var typed by rememberSaveable { mutableStateOf("") }
    // Why it was not added, or what is asked before it is: Add pressed again under the warning is the answer
    var said by rememberSaveable { mutableStateOf<String?>(null) }

    fun add() {
        if (typed.isBlank()) return
        val address = MySites.addressOf(typed)
        said = when {
            address == null -> "That is not a site's address."
            address in addresses -> "That site is listed already."
            addresses.size >= MySites.MOST -> "Chaya reads ${MySites.MOST} sites at most. Remove one first."
            MySites.isPlugin(address) && said != PLUGIN_WARNING -> PLUGIN_WARNING
            else -> null
        }
        if (address != null && said == null) {
            onAdd(address)
            typed = ""
        }
    }

    Text(
        text = "Every search goes through these too: a whole site, one album or folder, a YouTube channel, or a qBittorrent search plugin's .py file on GitHub. Chaya reads them " +
            "from this phone and remembers what is on them here, a little more at every search.",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    OutlinedTextField(
        value = typed,
        onValueChange = {
            typed = it
            said = null
        },
        label = { Text("A site's address") },
        placeholder = { Text("example.org/films") },
        isError = said != null && said != PLUGIN_WARNING,
        supportingText = said?.let { { Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }) } },
        trailingIcon = {
            IconButton(onClick = ::add, enabled = typed.isNotBlank()) { Icon(ChayaIcons.Add, contentDescription = "Add this site") }
        },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { add() }),
        modifier = Modifier.fillMaxWidth(),
    )
    MySites.SUGGESTED.filterValues { it !in addresses }.forEach { (name, address) ->
        TextButton(
            onClick = {
                typed = address
                said = null
                add()
            },
            contentPadding = PaddingValues(0.dp),
        ) { Text("Suggested plugin: $name") }
    }
    addresses.forEach { address ->
        Row(
            modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = MinTouchTarget),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f).padding(vertical = 4.dp)) {
                Text(
                    text = nameOf(address),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = (states[address] ?: SiteState.Reading).words,
                    style = MaterialTheme.typography.bodyMedium.tabular,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(onClick = { onRemove(address) }) {
                Icon(ChayaIcons.Close, contentDescription = "Remove ${nameOf(address)}", modifier = Modifier.size(20.dp))
            }
        }
    }
}

/** Said before a plugin is added. True to the word: `plugins/PluginBox.kt`. */
private const val PLUGIN_WARNING = "This is a search plugin: a program somebody else wrote. Chaya runs it sealed off from your files, downloads and sign-ins. " +
    "It does see the words you search for, and can send them to any site. Press add again to add it."

/** A site's address as people say it: "example.org/films"; a plugin by its name and who wrote it: "moonsite, by someone". */
internal fun nameOf(address: String): String {
    if (MySites.isPlugin(address)) {
        val steps = address.substringAfter("://").split('/')
        return MySites.SUGGESTED.entries.firstOrNull { it.value == address }?.key
            ?: "${steps.last().substringBefore(".py")}, by ${steps[1]}"
    }
    return address.substringAfter("://").removePrefix("www.").removeSuffix("/")
}
