package com.chaya.app.ui.components

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.chaya.app.ui.theme.PageMargin

/**
 * Under a search box, when nothing holds the words as typed and what is listed is only the nearest to them
 * ([com.chaya.app.find.Kept.closest]): a guess always says it is one.
 */
@Composable
fun ClosestNote(modifier: Modifier = Modifier) {
    Text(
        text = "No exact match. These are the closest.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.fillMaxWidth().padding(horizontal = PageMargin, vertical = 4.dp).politeLiveRegion(),
    )
}
