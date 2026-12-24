package com.chaya.app.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.chaya.app.ui.theme.ChayaIcons
import com.chaya.app.ui.theme.PageMargin

/**
 * The header every screen has (DESIGN.md, Header): what is here in headlineMedium, on the page's margin, and the screen's
 * actions as plain icons at its end. A place (the Library, the tabs) has no Back; a screen opened from one (History,
 * Settings) has Back before its name. Home has Chaya's name there instead ([ChayaName]).
 */
@Composable
fun ScreenHeader(
    title: String,
    modifier: Modifier = Modifier,
    onBack: (() -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {},
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .heightIn(min = 56.dp)
            .padding(start = if (onBack != null) IconEdge else PageMargin, end = IconEdge),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (onBack != null) {
            IconButton(onClick = onBack, modifier = Modifier.size(MinTouchTarget)) {
                Icon(ChayaIcons.ArrowBack, contentDescription = "Back")
            }
        }
        Text(
            text = title,
            style = MaterialTheme.typography.headlineMedium,
            color = MaterialTheme.colorScheme.onBackground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).headingSemantics(),
        )
        actions()
    }
}

/** How far a 48dp icon button stands from the side for its 24dp icon to sit on the page's margin. */
internal val IconEdge = PageMargin - (MinTouchTarget - 24.dp) / 2

/** One of a header's actions: an icon alone, 24dp in a 48dp touch target, so the page's name is what is read first. */
@Composable
fun HeaderButton(icon: ImageVector, description: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    IconButton(onClick = onClick, modifier = modifier.size(MinTouchTarget)) {
        Icon(icon, contentDescription = description, tint = MaterialTheme.colorScheme.onSurface, modifier = Modifier.size(24.dp))
    }
}

/** What a run of rows or cards has in common, over them: a day, "In progress", "More on this page". */
@Composable
fun SectionLabel(text: String, modifier: Modifier = Modifier, below: Dp = 8.dp) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.padding(top = 20.dp, bottom = below).headingSemantics(),
    )
}
