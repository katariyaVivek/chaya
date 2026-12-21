package com.chaya.app.ui.components

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow

/** Marks a title or section label as a heading landmark for TalkBack heading navigation. */
fun Modifier.headingSemantics(): Modifier = semantics { heading() }

/** Announces non-urgent dynamic status updates (loading, empty state, page count) when they change. */
fun Modifier.politeLiveRegion(): Modifier = semantics { liveRegion = LiveRegionMode.Polite }

/** Announces urgent async failure messages immediately without moving accessibility focus. */
fun Modifier.assertiveLiveRegion(): Modifier = semantics { liveRegion = LiveRegionMode.Assertive }

/**
 * Standard modal bottom sheet title with heading semantics so TalkBack users can jump straight to a sheet's title.
 */
@Composable
fun SheetHeading(
    text: String,
    modifier: Modifier = Modifier,
    style: TextStyle = MaterialTheme.typography.titleMedium,
    color: Color = MaterialTheme.colorScheme.onSurface,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = TextOverflow.Clip,
) {
    Text(
        text = text,
        style = style,
        color = color,
        maxLines = maxLines,
        overflow = overflow,
        modifier = modifier.headingSemantics(),
    )
}
