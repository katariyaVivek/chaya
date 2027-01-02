package com.chaya.app.torrent

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.net.toUri
import com.chaya.app.ui.components.ChayaSheet
import com.chaya.app.ui.theme.pressScale
import kotlinx.coroutines.launch

/**
 * What a tap on a torrent does, on whichever screen: the first is explained before it starts, Android is asked for
 * notifications as for any download, and [onStart] starts it. Where Chaya can't download torrents, another app gets it.
 * Given the magnet link and its name, if known.
 */
@Composable
internal fun rememberTorrentStarter(
    snackbarHostState: SnackbarHostState,
    onStart: (String, String?) -> Unit,
    runsHere: Boolean = TorrentDownloader.runsOn(),
): (String, String?) -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // The link and its name, while a question about it is on screen
    var asked by rememberSaveable { mutableStateOf<ArrayList<String?>?>(null) }
    var explaining by rememberSaveable { mutableStateOf(false) }

    fun say(message: String) = scope.launch {
        snackbarHostState.currentSnackbarData?.dismiss()
        snackbarHostState.showSnackbar(message, duration = SnackbarDuration.Short)
    }

    fun start() {
        val (link, name) = asked ?: return
        asked = null
        val magnet = link ?: return
        onStart(magnet, name)
        say("Saving ${name ?: TorrentLink.nameIn(magnet) ?: "the torrent"}")
    }

    // Started whatever the answer is
    val askNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { start() }

    fun proceed() {
        val notificationsOn = Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (notificationsOn) start() else askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    fun handOver(magnet: String) {
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, magnet.toUri()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: ActivityNotFoundException) {
            scope.launch {
                val answer = snackbarHostState.showSnackbar("No app on this phone opens torrents", actionLabel = "Copy link")
                if (answer == SnackbarResult.ActionPerformed) {
                    context.getSystemService(ClipboardManager::class.java)
                        ?.setPrimaryClip(ClipData.newPlainText("Torrent", magnet))
                }
            }
        }
    }

    if (explaining) {
        TorrentsExplained(
            onDownload = {
                explaining = false
                prefs(context).edit { putBoolean(EXPLAINED, true) }
                proceed()
            },
            onDismiss = {
                explaining = false
                asked = null
            },
        )
    }

    return remember(snackbarHostState, runsHere) {
        { magnet, name ->
            if (!runsHere) {
                handOver(magnet)
            } else {
                asked = arrayListOf(magnet, name)
                if (prefs(context).getBoolean(EXPLAINED, false)) proceed() else explaining = true
            }
        }
    }
}

@Composable
internal fun TorrentsExplained(onDownload: () -> Unit, onDismiss: () -> Unit) {
    ChayaSheet(
        onDismiss = onDismiss,
        title = "Before your first torrent",
        topPadding = 0.dp,
        bottomPadding = 24.dp,
    ) {
        Spacer(Modifier.height(8.dp))
        Text(
            text = "A torrent comes from other people who have it, not from a website. While it downloads, they can see " +
                "your IP address, and Chaya gives them the parts you already have.\n\n" +
                "The sharing stops as soon as the download is done, paused or removed.\n\n" +
                "The first time, Chaya also fetches its torrent engine (about 6 MB), once, and keeps it on your phone.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(16.dp))
        Button(
            onClick = onDownload,
            shape = CircleShape,
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.primary,
            ),
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).pressScale(0.98f),
        ) {
            Text("Save", style = MaterialTheme.typography.labelLarge)
        }
        Spacer(Modifier.height(4.dp))
        TextButton(
            onClick = onDismiss,
            modifier = Modifier.align(Alignment.CenterHorizontally).heightIn(min = 48.dp).pressScale(),
        ) {
            Text("Cancel", style = MaterialTheme.typography.labelLarge)
        }
    }
}

private fun prefs(context: Context) = context.getSharedPreferences("chaya_prefs", Context.MODE_PRIVATE)

/** Whether the person has read what a torrent means and gone on. */
private const val EXPLAINED = "torrents_explained"
