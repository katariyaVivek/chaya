package com.chaya.app.ask

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.chaya.app.ui.components.MinTouchTarget
import com.chaya.app.ui.components.politeLiveRegion
import com.chaya.app.ui.player.clockOf
import com.chaya.app.ui.theme.ChayaIcons
import com.chaya.app.ui.theme.LocalChayaColors
import com.chaya.app.ui.theme.PageMargin
import com.chaya.app.ui.theme.isLargeText
import com.chaya.app.ui.theme.pressScale
import com.chaya.app.ui.theme.tabular

/** State of the inline Library question-answering panel. */
sealed interface AskUiState {
    data object Idle : AskUiState
    data object Searching : AskUiState
    data object NoMatch : AskUiState
    data class Moments(
        val moments: List<SpokenMoment>,
        val answerState: AnswerState = AnswerState.None,
    ) : AskUiState
}

/** State of the optional AI-synthesized grounded answer shown above ranked moments. */
sealed interface AnswerState {
    data object None : AnswerState
    data object Loading : AnswerState
    data class Ready(val answer: GroundedAnswer) : AnswerState
}

/**
 * Library search pill with keyboard Search submission (so optional AI synthesis only runs when
 * the user presses Search, never while typing) and a Clear button.
 */
@Composable
fun LibrarySearchField(
    query: String,
    onChange: (String) -> Unit,
    onSearch: () -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(24.dp)
    TextField(
        value = query,
        onValueChange = onChange,
        placeholder = { Text(placeholder, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        leadingIcon = { Icon(ChayaIcons.Search, contentDescription = null) },
        trailingIcon = if (query.isNotEmpty()) {
            {
                IconButton(onClick = { onChange("") }) {
                    Icon(ChayaIcons.Close, contentDescription = "Clear search")
                }
            }
        } else {
            null
        },
        singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { onSearch() }),
        shape = shape,
        colors = TextFieldDefaults.colors(
            focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            focusedIndicatorColor = Color.Transparent,
            unfocusedIndicatorColor = Color.Transparent,
        ),
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = PageMargin, vertical = 8.dp)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, shape),
    )
}

/**
 * Inline Library answer & ranked spoken moments panel rendered directly under the search field.
 * Follows DESIGN.md Stage palette, Onest type scale, 16dp card corners, hairline borders,
 * tabular timestamps, MinTouchTarget sizing, and large-text vertical stacking.
 */
@Composable
fun AskPanel(
    state: AskUiState,
    onPlayMoment: (SpokenMoment) -> Unit,
    modifier: Modifier = Modifier,
) {
    when (state) {
        AskUiState.Idle, AskUiState.Searching -> Unit
        AskUiState.NoMatch -> EmptyAskCard(modifier = modifier.padding(horizontal = PageMargin, vertical = 8.dp))
        is AskUiState.Moments -> {
            Column(
                modifier = modifier
                    .fillMaxWidth()
                    .padding(horizontal = PageMargin, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                when (val ans = state.answerState) {
                    is AnswerState.Ready -> GroundedAnswerCard(
                        answer = ans.answer,
                        momentCount = state.moments.size,
                    )
                    AnswerState.Loading -> AnsweringCard(momentCount = state.moments.size)
                    AnswerState.None -> Text(
                        text = momentCountLabel(state.moments.size),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.politeLiveRegion(),
                    )
                }
                state.moments.forEach { moment ->
                    MomentCard(
                        moment = moment,
                        onClick = { onPlayMoment(moment) },
                    )
                }
            }
        }
    }
}

@Composable
private fun GroundedAnswerCard(
    answer: GroundedAnswer,
    momentCount: Int,
) {
    val badgeBg = MaterialTheme.colorScheme.secondaryContainer
    val badgeFg = MaterialTheme.colorScheme.onSecondaryContainer
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(LocalChayaColors.current.signal),
                )
                Text(
                    text = "Answer · ${momentCountLabel(momentCount)}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                text = formatGroundedAnswer(answer, badgeBg, badgeFg),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.politeLiveRegion(),
            )
        }
    }
}

@Composable
private fun AnsweringCard(momentCount: Int) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(LocalChayaColors.current.signal),
            )
            Text(
                text = "Answering… · ${momentCountLabel(momentCount)}",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.politeLiveRegion(),
            )
        }
    }
}

@Composable
private fun MomentCard(
    moment: SpokenMoment,
    onClick: () -> Unit,
) {
    val largeText = isLargeText()
    val timestamp = clockOf(moment.playAtMs)
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = MinTouchTarget)
            .pressScale()
            .semantics {
                contentDescription = "Moment ${moment.rank}, ${moment.videoTitle}, play at $timestamp"
            },
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (largeText) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        MomentBadge(moment.rank)
                        Text(
                            text = moment.videoTitle,
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    TimestampChip(timestamp)
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    MomentBadge(moment.rank)
                    Text(
                        text = moment.videoTitle,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    TimestampChip(timestamp)
                }
            }
            Text(
                text = "“${moment.excerpt}”",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = if (largeText) 4 else 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun MomentBadge(rank: Int) {
    Box(
        modifier = Modifier
            .size(20.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.primary),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = rank.toString(),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onPrimary,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
private fun TimestampChip(timestamp: String) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = ChayaIcons.Play,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(16.dp),
        )
        Text(
            text = timestamp,
            style = MaterialTheme.typography.labelMedium.tabular,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
private fun EmptyAskCard(modifier: Modifier = Modifier) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = "No saved video answers this question",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.politeLiveRegion(),
            )
            Text(
                text = "Try different words, or make subtitles for more videos.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

internal fun momentCountLabel(count: Int): String = if (count == 1) "1 moment" else "$count moments"

internal fun formatGroundedAnswer(
    answer: GroundedAnswer,
    badgeBackground: Color,
    badgeForeground: Color,
): AnnotatedString = buildAnnotatedString {
    answer.sentences.forEachIndexed { idx, sentence ->
        if (idx > 0) append(' ')
        val punctuation = sentence.text.lastOrNull()?.takeIf { it == '.' || it == '!' || it == '?' }
        val body = if (punctuation != null) sentence.text.dropLast(1) else sentence.text
        append(body)
        for (citation in sentence.citations) {
            append(' ')
            withStyle(
                SpanStyle(
                    background = badgeBackground,
                    color = badgeForeground,
                    fontWeight = FontWeight.SemiBold,
                ),
            ) {
                append("\u00A0$citation\u00A0")
            }
        }
        if (punctuation != null) append(punctuation)
    }
}
