package com.chaya.app.ui.components

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.chaya.app.ui.theme.pressScale

/**
 * One-sentence rationale before the system notification permission dialog
 * (Phase 0.5). Matches DetectedMediaSheet's ModalBottomSheet register.
 * "Not now" still downloads — the sheet is an explanation, not a gate.
 */
@Composable
fun NotificationRationaleSheet(
    fileName: String,
    onAllow: () -> Unit,
    onNotNow: () -> Unit,
) {
    ChayaSheet(
        onDismiss = onNotNow,
        title = "Track this download?",
        topPadding = 0.dp,
        bottomPadding = 24.dp,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(Modifier.height(8.dp))
        Text(
            text = "Chaya shows progress for \"$fileName\" in a notification so you can follow it outside the app.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(18.dp))
        Button(
            onClick = onAllow,
            shape = CircleShape,
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.primary,
            ),
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).pressScale(0.98f),
        ) {
            Text("Allow", style = MaterialTheme.typography.labelLarge)
        }
        Spacer(Modifier.height(4.dp))
        TextButton(onClick = onNotNow, modifier = Modifier.pressScale()) {
            Text("Not now", style = MaterialTheme.typography.labelLarge)
        }
    }
}
