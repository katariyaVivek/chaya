package com.chaya.app.settings

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import com.chaya.app.BuildConfig
import com.chaya.app.ChayaApplication
import com.chaya.app.speech.SpeechModel
import com.chaya.app.ui.components.AppearanceDialog
import com.chaya.app.ui.components.ChayaName
import com.chaya.app.ui.components.MinTouchTarget
import com.chaya.app.ui.components.ScreenHeader
import com.chaya.app.ui.player.SpeechModelsDialog
import com.chaya.app.ui.theme.ChayaIcons
import com.chaya.app.ui.theme.PageMargin
import com.chaya.app.ui.theme.ThemeMode
import com.chaya.app.update.AppUpdateChecker
import com.chaya.app.update.AppUpdateState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Chaya's settings, in one place, opened from Home's top row: how it looks, the AI model for translation and
 * highlights, the speech models on the phone, and Diagnostics. The Library is only for what was saved.
 */
@Composable
fun SettingsScreen(
    onNavigateBack: () -> Unit,
    onOpenAiModel: () -> Unit,
    onOpenDiagnostics: () -> Unit,
    themeMode: ThemeMode,
    onThemeModeChange: (ThemeMode) -> Unit,
) {
    val context = LocalContext.current
    val app = context.applicationContext as ChayaApplication
    val updateState by app.appUpdateState.collectAsState()
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var appearanceOpen by remember { mutableStateOf(false) }
    var speechModelsOpen by remember { mutableStateOf(false) }

    SettingsContent(
        themeMode = themeMode,
        snackbarHostState = snackbarHostState,
        onNavigateBack = onNavigateBack,
        onAppearance = { appearanceOpen = true },
        onAiModel = onOpenAiModel,
        onSpeechModels = { speechModelsOpen = true },
        onDiagnostics = onOpenDiagnostics,
        updateState = updateState,
        onOpenUpdate = { releaseUrl ->
            openUpdateRelease(context, releaseUrl) {
                scope.launch {
                    snackbarHostState.showSnackbar(NO_BROWSER_FOR_UPDATE_MESSAGE)
                }
            }
        },
    )

    if (appearanceOpen) {
        AppearanceDialog(current = themeMode, onSelect = onThemeModeChange, onDismiss = { appearanceOpen = false })
    }

    if (speechModelsOpen) {
        var fetched by remember { mutableStateOf(SpeechModel.entries.filter(app.speechModels::isFetched)) }
        SpeechModelsDialog(
            fetched = fetched,
            onDelete = { model ->
                scope.launch {
                    withContext(Dispatchers.IO) { app.speechModels.delete(model) }
                    fetched = fetched - model
                    snackbarHostState.showSnackbar("Deleted the ${model.label} model (${model.megabytes})")
                }
            },
            onDismiss = { speechModelsOpen = false },
        )
    }
}

/** The settings as rows, each its icon, its name, and what it is for; Chaya's name and version at the foot. */
@Composable
internal fun SettingsContent(
    themeMode: ThemeMode,
    snackbarHostState: SnackbarHostState,
    onNavigateBack: () -> Unit,
    onAppearance: () -> Unit,
    onAiModel: () -> Unit,
    onSpeechModels: () -> Unit,
    onDiagnostics: () -> Unit,
    updateState: AppUpdateState = AppUpdateState.Unknown,
    onOpenUpdate: (String) -> Unit = {},
) {
    Scaffold(
        topBar = { ScreenHeader("Settings", onBack = onNavigateBack) },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        containerColor = MaterialTheme.colorScheme.background,
    ) { padding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(vertical = 8.dp),
        ) {
            if (updateState is AppUpdateState.Available) {
                SettingRow(
                    icon = ChayaIcons.Download,
                    title = "Chaya ${updateState.version} is available",
                    detail = "Open the release page on GitHub",
                    onClick = { onOpenUpdate(updateState.releaseUrl) },
                )
            }
            SettingRow(ChayaIcons.Appearance, "Appearance", themeMode.label, onAppearance)
            SettingRow(ChayaIcons.Sparkle, "AI model", "Your own model, for translation and highlights", onAiModel)
            SettingRow(ChayaIcons.Sound, "Speech models", "The models on this phone that make subtitles", onSpeechModels)
            SettingRow(ChayaIcons.Document, "Diagnostics", "What Chaya noted, to share when something goes wrong", onDiagnostics)
            Column(
                modifier = Modifier.padding(horizontal = PageMargin).padding(top = 32.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                // The mark's drawing starts a little way in: moved out by that, the sun stands on the page's margin
                ChayaName(Modifier.offset(x = (-3).dp))
                Text(
                    "Version ${BuildConfig.VERSION_NAME}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun SettingRow(icon: ImageVector, title: String, detail: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = MinTouchTarget)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = PageMargin, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurface, modifier = Modifier.size(24.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
            Text(detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

internal const val NO_BROWSER_FOR_UPDATE_MESSAGE = "No browser on this phone can open the release page"

internal fun openUpdateRelease(
    context: Context,
    releaseUrl: String,
    onNoBrowser: () -> Unit,
) {
    val validatedUrl = AppUpdateChecker.validateReleaseUrl(releaseUrl)
    val intent = Intent(Intent.ACTION_VIEW, validatedUrl.toUri()).apply {
        if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    try {
        context.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        onNoBrowser()
    } catch (_: SecurityException) {
        onNoBrowser()
    }
}
