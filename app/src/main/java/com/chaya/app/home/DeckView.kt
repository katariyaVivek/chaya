package com.chaya.app.home

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import coil3.compose.AsyncImage
import com.chaya.app.library.FileKind
import com.chaya.app.library.LibraryFiles
import com.chaya.app.library.LibraryItem
import com.chaya.app.library.SavedOpenTarget
import com.chaya.app.library.iconFor
import com.chaya.app.library.kindOf
import com.chaya.app.library.openTargetOf
import com.chaya.app.library.rememberCover
import com.chaya.app.ui.components.headingSemantics
import com.chaya.app.ui.navigation.sharedCover
import com.chaya.app.ui.player.Watched
import com.chaya.app.ui.theme.ChayaIcons
import com.chaya.app.ui.theme.ChayaMotion
import com.chaya.app.ui.theme.LocalReducedMotion
import com.chaya.app.ui.theme.PageMargin
import com.chaya.app.ui.theme.isLargeText
import com.chaya.app.ui.theme.tabular
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.launch

/** How far each card behind shows over the one before it, and how much smaller it is. */
private val PEEK = 16.dp
private const val SMALLER = 0.055f

/** Cards seen behind the one in hand. */
private const val BEHIND = 2

private val CardCorners = 28.dp
private val CardShape = RoundedCornerShape(CardCorners)

/**
 * Home's deck: the card in hand fills the page between the suns and Chaya's bar, the next ones showing over its top edge.
 * Swiped left it goes, and right brings the last one back; a tap opens it. Something saved while it is shown comes out of
 * the suns onto it.
 */
@Composable
internal fun DeckView(
    deck: Deck,
    items: List<LibraryItem>,
    watched: Map<Long, Watched>,
    today: LocalDate,
    zone: ZoneId,
    files: LibraryFiles?,
    onDeck: (Deck) -> Unit,
    onOpen: (LibraryItem) -> Unit,
    onOpenLibrary: () -> Unit,
) {
    val still = LocalReducedMotion.current
    val scope = rememberCoroutineScope()
    val held by rememberUpdatedState(deck)
    val cards = remember(deck.keys, items) { deck.cards(items) }
    // A deck of one has nothing to go on to, and so no end either
    val last = if (cards.size > 1) cards.size else 0
    val place = remember { Animatable(deck.at.toFloat()) }
    var dragging by remember { mutableStateOf(false) }
    var width by remember { mutableIntStateOf(1) }

    // Never under a finger: the cards would change in the hand
    LaunchedEffect(items, today, dragging) {
        if (dragging) return@LaunchedEffect
        val next = held.takeIf { it.day == today.toEpochDay() }?.keepUp(items)?.takeIf { it.keys.isNotEmpty() }
            ?: Deck.deal(items, watched, today, zone)
        if (next != held) {
            onDeck(next)
            if (next.keys != held.keys || next.at != held.at) place.snapTo(next.at.toFloat())
        }
    }
    val landing = remember(deck.landed) { Animatable(if (deck.landed != null && !still) 0f else 1f) }
    LaunchedEffect(landing) { if (landing.value < 1f) landing.animateTo(1f, tween(LANDING_MS, easing = ChayaMotion.EasingTravel)) }

    /** Goes to [card] of [from], leaving a finger at its own speed. */
    fun goTo(card: Int, from: Deck = held, velocity: Float = 0f) {
        val to = card.coerceIn(0, last)
        onDeck(from.copy(at = to, landed = null))
        scope.launch {
            if (still) place.snapTo(to.toFloat()) else place.animateTo(to.toFloat(), ChayaMotion.springSmooth(), -velocity / width)
        }
    }

    // The first thing ever saved is laid on the deck in a moment, by the effect above
    if (cards.isEmpty()) return

    BoxWithConstraints(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
        val clear = maxHeight - HomeFloatClearance - PEEK * BEHIND - ChayaBarClearance - 16.dp
        // On its side, or with large text, a phone is too short for a card: the page scrolls instead
        val tall = maxOf(clear, if (isLargeText()) 420.dp else 300.dp)
        Column(
            modifier = Modifier.fillMaxSize().then(if (tall > clear) Modifier.verticalScroll(rememberScrollState()) else Modifier),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(
                modifier = Modifier
                    .padding(top = HomeFloatClearance + PEEK * BEHIND, bottom = ChayaBarClearance + 16.dp)
                    .padding(horizontal = PageMargin)
                    .widthIn(max = 480.dp)
                    .fillMaxWidth()
                    .height(tall)
                    .onSizeChanged { width = it.width.coerceAtLeast(1) }
                    .draggable(
                        orientation = Orientation.Horizontal,
                        enabled = last > 0,
                        state = rememberDraggableState { dx ->
                            // Past either end it gives a little, and comes back
                            val pull = if ((place.value <= 0f && dx > 0) || (place.value >= last && dx < 0)) 0.25f else 1f
                            scope.launch { place.snapTo(place.value - pull * dx / width) }
                        },
                        onDragStarted = { dragging = true },
                        onDragStopped = { velocity ->
                            val moved = place.value - held.at
                            val flung = abs(velocity) > width && velocity * moved < 0
                            goTo(held.at + if (flung || abs(moved) > 0.25f) (if (moved > 0) 1 else -1) else 0, velocity = velocity)
                            dragging = false
                        },
                    ),
            ) {
                val near by remember(last) {
                    derivedStateOf { (place.value.toInt() - 1).coerceAtLeast(0)..(place.value.toInt() + BEHIND + 1).coerceAtMost(last) }
                }
                near.forEach { index ->
                    val item = cards.getOrNull(index)
                    key(item?.card ?: "end") {
                        val inHand = index == deck.at.coerceAtMost(last)
                        val cardModifier = Modifier
                            .fillMaxSize()
                            .zIndex(-index.toFloat())
                            .graphicsLayer { lay(index, place.value, landing.value, deck.at, still) }
                            .shadow(2.dp, CardShape)
                            .clip(CardShape)
                        if (item == null) {
                            EndCard(
                                all = cards.size >= items.size,
                                inHand = inHand,
                                onAgain = { goTo(0, from = Deck.deal(items, watched, today, zone)) },
                                onOpenLibrary = onOpenLibrary,
                                modifier = cardModifier.then(
                                    when {
                                        !inHand -> Modifier.clearAndSetSemantics {}
                                        index > 0 -> Modifier.semantics {
                                            customActions = listOf(CustomAccessibilityAction("Card before") { goTo(index - 1); true })
                                        }
                                        else -> Modifier
                                    },
                                ),
                            )
                        } else {
                            val why = whyOf(item, watched, today, zone)
                            val opens = when (openTargetOf(item)) {
                                is SavedOpenTarget.Player -> "Play"
                                is SavedOpenTarget.Pictures, is SavedOpenTarget.Zip -> "View"
                                is SavedOpenTarget.External -> "Open"
                            }
                            DeckCard(
                                item = item,
                                why = why,
                                watched = (item as? LibraryItem.Single)?.let { watched[it.task.id] }?.takeIf { it.partWay },
                                files = files,
                                modifier = cardModifier
                                    .then(if (inHand) Modifier.clickable { onOpen(item) } else Modifier)
                                    .clearAndSetSemantics {
                                        if (!inHand) return@clearAndSetSemantics
                                        role = Role.Button
                                        contentDescription = "${item.title}. $why. ${index + 1} of ${cards.size}"
                                        onClick(opens) {
                                            onOpen(item)
                                            true
                                        }
                                        // The swipes, for whoever cannot make them
                                        customActions = listOfNotNull(
                                            CustomAccessibilityAction("Next card") { goTo(index + 1); true }.takeIf { index < last },
                                            CustomAccessibilityAction("Card before") { goTo(index - 1); true }.takeIf { index > 0 },
                                        )
                                    },
                            )
                        }
                    }
                }
            }
        }
    }
}

private const val LANDING_MS = 560

/**
 * Where the card at [index] lies with the deck at [place]: gone to the left once passed, else under the ones before it,
 * a little higher and smaller each. A card [landing] at [on] (0 to 1) grows out of the suns, and the rest make room.
 */
private fun GraphicsLayerScope.lay(index: Int, place: Float, landing: Float, on: Int, still: Boolean) {
    transformOrigin = TransformOrigin(0.5f, 0f)
    if (landing < 1f && index == on) {
        val size = 0.12f + 0.88f * landing
        scaleX = size
        scaleY = size
        translationY = -(PEEK * BEHIND + HomeFloatClearance / 2).toPx() * (1 - landing)
        alpha = (landing * 4).coerceAtMost(1f)
        return
    }
    val depth = index - place - if (index > on) 1 - landing else 0f
    if (depth < 0) {
        translationX = depth * 1.25f * size.width
        rotationZ = if (still) 0f else depth * 5
        alpha = if (depth <= -1) 0f else 1f
    } else {
        // One more waits behind the last seen, and comes out of nothing there
        val under = depth.coerceAtMost(BEHIND.toFloat())
        translationY = -PEEK.toPx() * under
        scaleX = 1 - SMALLER * under
        scaleY = 1 - SMALLER * under
        alpha = (BEHIND + 1 - depth).coerceIn(0f, 1f)
    }
}

/** A card's words are white on its picture's own colour, made this dark; before the picture is there, on this. */
internal val CardGround = Color(0xFF2A2830)
internal val CardWords = Color.White
internal val CardQuiet = Color.White.copy(alpha = 0.8f)
internal const val DECK_TEXT_SCRIM_ALPHA = 1f
internal val DeckProgressTrack = Color(0xFF939393)
internal const val DECK_TEXT_FEATHER_TAG = "deck-text-feather"
internal const val DECK_TEXT_BAND_TAG = "deck-text-band"
internal const val DECK_PROGRESS_TRACK_TAG = "deck-progress-track"

/** A saved thing's card: its picture, going over into its own colour at the foot, why it is here, its name and Play. */
@Composable
private fun DeckCard(item: LibraryItem, why: String, watched: Watched?, files: LibraryFiles?, modifier: Modifier) {
    val cover = item.cover
    val kind = kindOf(cover)
    val picture = rememberCover(cover, files, large = true)
    val look = rememberLook(picture)
    val ground by animateColorAsState(look?.ground ?: soundGround(cover.id).takeIf { kind == FileKind.AUDIO } ?: CardGround, ChayaMotion.tweenStandard(), label = "ground")
    Box(modifier.background(ground)) {
        Box(
            modifier = Modifier
                .then(if (item is LibraryItem.Single && kind == FileKind.VIDEO) Modifier.sharedCover(cover.id, corners = CardCorners) else Modifier)
                .fillMaxWidth()
                // A Reel fills the card; anything wider is cropped to its middle and gives the words the foot
                .fillMaxHeight(if (look?.tall == true) 1f else 0.7f),
        ) {
            when {
                picture != null -> {
                    AsyncImage(model = picture, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0.5f to ground.copy(alpha = 0f), 1f to ground)))
                }
                kind == FileKind.AUDIO -> SoundBars(cover.id, Modifier.align(Alignment.Center))
                else -> Icon(iconFor(kind), contentDescription = null, tint = CardQuiet, modifier = Modifier.align(Alignment.Center).size(56.dp))
            }
        }
        val titleBlock: @Composable (Modifier) -> Unit = { blockModifier ->
            Column(blockModifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(why, style = MaterialTheme.typography.bodyMedium.tabular, color = CardQuiet)
                Text(
                    item.title,
                    style = MaterialTheme.typography.displaySmall,
                    color = CardWords,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        val playCircle: @Composable () -> Unit = {
            // What a tap anywhere on the card does
            Box(Modifier.size(56.dp).background(CardWords, CircleShape), contentAlignment = Alignment.Center) {
                val icon = when {
                    item is LibraryItem.Post || kind == FileKind.PICTURE -> ChayaIcons.Pictures
                    kind == FileKind.VIDEO || kind == FileKind.AUDIO -> ChayaIcons.Play
                    else -> iconFor(kind)
                }
                Icon(icon, contentDescription = null, tint = CardGround, modifier = Modifier.size(28.dp))
            }
        }
        Column(Modifier.align(Alignment.BottomStart).fillMaxWidth()) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag(DECK_TEXT_FEATHER_TAG)
                    .background(Brush.verticalGradient(0f to ground.copy(alpha = 0f), 1f to ground.copy(alpha = DECK_TEXT_SCRIM_ALPHA))),
            )
            if (isLargeText()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag(DECK_TEXT_BAND_TAG)
                        .background(ground.copy(alpha = DECK_TEXT_SCRIM_ALPHA))
                        .padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    titleBlock(Modifier.fillMaxWidth())
                    playCircle()
                }
            } else {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag(DECK_TEXT_BAND_TAG)
                        .background(ground.copy(alpha = DECK_TEXT_SCRIM_ALPHA))
                        .padding(20.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.Bottom,
                ) {
                    titleBlock(Modifier.weight(1f))
                    playCircle()
                }
            }
        }
        if (watched != null && watched.lengthMs > 0) {
            Box(
                Modifier
                    .align(Alignment.BottomStart)
                    .fillMaxWidth()
                    .height(4.dp)
                    .testTag(DECK_PROGRESS_TRACK_TAG)
                    .background(DeckProgressTrack),
            ) {
                Box(Modifier.fillMaxWidth((watched.atMs.toFloat() / watched.lengthMs).coerceIn(0f, 1f)).fillMaxHeight().background(CardWords))
            }
        }
    }
}

/** After the last card: the deck is short on purpose, and says so. */
@Composable
private fun EndCard(all: Boolean, inHand: Boolean, onAgain: () -> Unit, onOpenLibrary: () -> Unit, modifier: Modifier) {
    Column(
        modifier = modifier
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, CardShape)
            .verticalScroll(rememberScrollState(), enabled = inHand)
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            if (all) "That's everything" else "That's your deck",
            style = MaterialTheme.typography.displaySmall,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.headingSemantics(),
        )
        Text(
            if (all) "What you save next is laid on top." else "The rest is in the Library. There's a new deck tomorrow.",
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 8.dp, bottom = 24.dp),
        )
        InkButton(ChayaIcons.Refresh, "Start over", onAgain)
        // Its words on the card's own edge
        TextButton(onClick = onOpenLibrary, modifier = Modifier.padding(top = 8.dp).offset(x = (-12).dp)) {
            Text("Open the Library", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface)
        }
    }
}

private const val BARS = 32

/** Sound has no picture: bars, each sound its own. A sign of its kind, not a drawing of what is heard. */
@Composable
private fun SoundBars(id: Long, modifier: Modifier) {
    Row(
        modifier = modifier.fillMaxWidth().fillMaxHeight(0.45f).padding(horizontal = 24.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        repeat(BARS) { i ->
            val tall = 0.16f + 0.84f * abs(sin(i * 0.7f + id % 7) * sin(i * 0.23f + 1 + id % 5))
            Box(Modifier.weight(1f).fillMaxHeight(tall).background(CardWords.copy(alpha = 0.85f), CircleShape))
        }
    }
}

internal val SoundGrounds = listOf(Color(0xFF5A3B2E), Color(0xFF3C4A3A), Color(0xFF2F4350), Color(0xFF4B3448))
private fun soundGround(id: Long) = SoundGrounds[(id % SoundGrounds.size).toInt().let(::abs)]

/** What a card takes from its picture: the colour it goes over into, and whether it is tall enough to fill the card. */
internal data class CoverLook(val ground: Color, val tall: Boolean)

/** The looks worked out so far, so a card come back to has its colour from the first frame. */
private val looks = android.util.LruCache<String, CoverLook>(64)

@Composable
private fun rememberLook(picture: Any?): CoverLook? {
    val context = LocalContext.current
    val look by produceState(picture?.let { looks[it.toString()] }, picture) {
        value = picture?.let { looks[it.toString()] ?: lookOf(context, it)?.also { look -> looks.put(it.toString(), look) } }
    }
    return look
}
