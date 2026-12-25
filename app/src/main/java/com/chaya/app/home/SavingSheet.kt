package com.chaya.app.home

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.chaya.app.download.DownloadTask
import com.chaya.app.downloads.DownloadActions
import com.chaya.app.downloads.DownloadCard
import com.chaya.app.library.LibraryFiles
import com.chaya.app.ui.components.ChayaSheet
import com.chaya.app.ui.components.SectionLabel
import com.chaya.app.ui.components.SheetHeading
import com.chaya.app.ui.navigation.LocalCoverFlight
import com.chaya.app.ui.theme.PageMargin

/**
 * What the two suns on Home open: what is saving, what did not save, and what was saved today, each as the Library's own
 * row, with its Pause and Try again.
 */
@Composable
internal fun SavingSheet(
    saving: SavingNow,
    files: LibraryFiles?,
    actions: DownloadActions,
    onOpen: (DownloadTask) -> Unit,
    onOpenLibrary: () -> Unit,
    onDismiss: () -> Unit,
) {
    ChayaSheet(onDismiss = onDismiss, horizontalPadding = 0.dp) {
        // A sheet is a window of its own: no picture flies out of it to the player
        CompositionLocalProvider(LocalCoverFlight provides null) {
            SheetHeading(
                if (saving.going.isEmpty()) "Nothing is saving" else "Saving now",
                Modifier.padding(horizontal = PageMargin).padding(bottom = 8.dp),
                style = MaterialTheme.typography.headlineSmall,
            )
            if (saving.isEmpty) {
                Text(
                    "Paste a link, or save a video from a page, and it shows here until it is on your phone.",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = PageMargin).padding(bottom = 8.dp),
                )
            }
            val row = @Composable { task: DownloadTask ->
                key(task.id) {
                    DownloadCard(
                        task = task,
                        files = files,
                        ground = MaterialTheme.colorScheme.surfaceContainerLow,
                        onPause = { actions.pause(task.id) },
                        onResume = { actions.resume(task.id) },
                        onCancel = { actions.cancel(task.id) },
                        // Undo is on Home, under the sheet
                        onDelete = {
                            onDismiss()
                            actions.delete(listOf(task))
                        },
                        onOpen = { onDismiss(); actions.open(task) },
                        onView = { onDismiss(); onOpen(task) },
                        onPlay = { onDismiss(); actions.play(task.id) },
                        onSaveAsFile = { actions.saveAsFile(task.id) },
                        onShare = { actions.share(listOf(task)) },
                    )
                }
            }
            saving.going.forEach { row(it) }
            if (saving.failed.isNotEmpty()) {
                SectionLabel("Didn't save", Modifier.padding(horizontal = PageMargin))
                saving.failed.forEach { row(it) }
            }
            if (saving.saved.isNotEmpty()) {
                SectionLabel("Saved today", Modifier.padding(horizontal = PageMargin))
                saving.saved.forEach { row(it) }
            }
            TextButton(
                onClick = {
                    onDismiss()
                    onOpenLibrary()
                },
                modifier = Modifier.padding(start = 8.dp, top = 8.dp),
            ) {
                Text("Open the Library", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface)
            }
        }
    }
}
