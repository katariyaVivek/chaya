package com.chaya.app.home

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import com.chaya.app.ui.theme.ChayaIcons
import com.chaya.app.ui.theme.LocalChayaColors
import com.chaya.app.ui.theme.pressScale
import kotlin.math.roundToInt

/** What the bar's middle holds: the way into Browse, or, while browsing, the page's own controls. */
sealed interface BarMiddle {
    /** On Home and in the Library: Browse, a place like the other two. */
    data object Browse : BarMiddle

    /** While browsing: Back, Forward and the tabs. [tabsShown] while the tab grid is open, which Tabs closes. */
    data class Page(
        val canGoBack: Boolean,
        val canGoForward: Boolean,
        val tabCount: Int,
        val tabsShown: Boolean = false,
    ) : BarMiddle
}

/** The ink circle at the bar's end: always the one main thing to do where the person is. */
sealed interface BarAction {
    val label: String

    /**
     * Home and the Library: paste a link, the one thing Browse in the bar's middle doesn't already do. A video's link
     * opens its sheet, any other link loads in a new tab, and with nothing copied a new tab's field is ready to type in.
     */
    data object Paste : BarAction {
        override val label = "Paste a link"
    }

    /** Browsing with nothing found to save: a new tab. */
    data object NewTab : BarAction {
        override val label = "New tab"
    }

    /** The page is a video on a site Chaya knows, still being looked up; a tap shows how that is going. */
    data class Looking(override val label: String) : BarAction

    /** The page has something to save, named in [label]; a tap opens its sheet. */
    data class Save(override val label: String) : BarAction
}

/** How far above the phone's navigation the bar reaches (62dp tall, 12dp either side), and a little room. */
val ChayaBarClearance = 92.dp

/** The room around the slots inside the pill, the same on every side, so the lit place sits evenly in it. */
private val PillInset = 4.dp
private val SlotGap = 1.dp
private val NarrowestEdgeSlot = 56.dp
private val WidestEdgeSlot = 80.dp

/** Back, Forward and Tabs share the middle while browsing, and each stays wide enough to tap. */
private val PageControlsWidth = 48.dp * 3

/** How much of its slot a name may take: the lit place's ends are round, and a wider name would run into the curve. */
private const val NAME_SHARE = 0.72f

/** Room for digits inside the tab count badge within [IconBox] (28dp minus border and padding on each side). */
private val TabBadgeMaxInterior = 22.dp

/**
 * How wide Home and the Library are in a pill of [pillWidth]: as wide as leaves the page's three controls their room,
 * whatever the middle holds now, so neither place moves when the person starts browsing.
 */
internal fun edgeSlotWidth(pillWidth: Dp): Dp =
    ((pillWidth - PillInset * 2 - SlotGap * 2 - PageControlsWidth) / 2).coerceIn(NarrowestEdgeSlot, WidestEdgeSlot)

/**
 * The names' style: labelMedium, following the phone's text size until the longest of Home's and the Library's names
 * fills its share of an [edgeSlot]. One size for every name, so the Library's is never smaller than the ones beside it.
 */
@Composable
private fun placeNameStyle(edgeSlot: Dp): TextStyle {
    val style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold)
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    return remember(style, measurer, density, edgeSlot) {
        val widest = listOf(Place.HOME, Place.LIBRARY).maxOf { measurer.measure(it.label, style, maxLines = 1).size.width }
        with(density) {
            val fit = (edgeSlot.toPx() * NAME_SHARE / widest).coerceAtMost(1f)
            // Through pixels: from Android 14 large text is not scaled in proportion, so a share of the sp is not one of the width
            fun TextUnit.fitted(): TextUnit = (toPx() * fit).toSp()
            style.copy(
                fontSize = style.fontSize.fitted(),
                lineHeight = style.lineHeight.fitted(),
                letterSpacing = style.letterSpacing.fitted(),
            )
        }
    }
}

/**
 * The tab count's style: labelSmall Bold, following the phone's text size until [text] fills [TabBadgeMaxInterior],
 * so one-digit and two-digit counts up to 50 stay unclipped inside the 28dp [IconBox] budget.
 */
@Composable
private fun tabCountStyle(text: String): TextStyle {
    val style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold)
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    return remember(style, measurer, density, text) {
        val measured = measurer.measure(text, style, maxLines = 1).size
        with(density) {
            val maxInterior = TabBadgeMaxInterior.toPx()
            val fitW = if (measured.width > 0) maxInterior / measured.width else 1f
            val fitH = if (measured.height > 0) maxInterior / measured.height else 1f
            val fit = minOf(fitW, fitH, 1f)
            fun TextUnit.fitted(): TextUnit = (toPx() * fit).toSp()
            style.copy(
                fontSize = style.fontSize.fitted(),
                lineHeight = style.lineHeight.fitted(),
                letterSpacing = style.letterSpacing.fitted(),
            )
        }
    }
}

/**
 * Chaya's one bar, on every screen (DESIGN.md, Bottom bar). Home is always the far-left slot and the Library the
 * far-right one, its amber ring the one sign that something is saving; the middle is Browse, or the page's own
 * controls while browsing; the ink circle is the main thing to do here ([BarAction]). The place shown is lit.
 * A solid sheet: blurring what is behind it needs Android 12, and the phone's oldest is 8.
 */
@Composable
fun ChayaBar(
    place: Place,
    middle: BarMiddle,
    action: BarAction,
    progress: Saving?,
    onPlace: (Place) -> Unit,
    onAction: () -> Unit,
    modifier: Modifier = Modifier,
    onBack: () -> Unit = {},
    onForward: () -> Unit = {},
    onTabs: () -> Unit = {},
    /** On the pill itself, for a gesture along the bar (the browser's swipe between tabs). */
    pillModifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 12.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainer,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            shadowElevation = 2.dp,
            modifier = Modifier.weight(1f).height(62.dp).then(pillModifier),
        ) {
            BoxWithConstraints {
                val edgeSlot = edgeSlotWidth(maxWidth)
                val nameStyle = placeNameStyle(edgeSlot)
                Row(modifier = Modifier.padding(PillInset), horizontalArrangement = Arrangement.spacedBy(SlotGap)) {
                    PlaceSlot(
                        Place.HOME,
                        if (place == Place.HOME) ChayaIcons.HomeFilled else ChayaIcons.Home,
                        lit = place == Place.HOME,
                        onPlace = onPlace,
                        nameStyle = nameStyle,
                        modifier = Modifier.width(edgeSlot),
                    )
                    when (middle) {
                        BarMiddle.Browse -> PlaceSlot(
                            Place.BROWSE,
                            ChayaIcons.Globe,
                            lit = place == Place.BROWSE,
                            onPlace = onPlace,
                            nameStyle = nameStyle,
                            modifier = Modifier.weight(1f),
                        )
                        is BarMiddle.Page -> PageControls(middle, onBack, onForward, onTabs)
                    }
                    LibrarySlot(
                        lit = place == Place.LIBRARY,
                        progress = progress,
                        onPlace = onPlace,
                        nameStyle = nameStyle,
                        modifier = Modifier.width(edgeSlot),
                    )
                }
            }
        }
        ActionCircle(action, onAction)
    }
}

@Composable
private fun PlaceSlot(
    place: Place,
    icon: ImageVector,
    lit: Boolean,
    onPlace: (Place) -> Unit,
    nameStyle: TextStyle,
    /** The middle slot takes the room between the ends; Home and the Library are the same width as each other. */
    modifier: Modifier,
    iconContent: @Composable () -> Unit = { Icon(icon, contentDescription = null, modifier = Modifier.size(22.dp)) },
) {
    val content = if (lit) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant
    Column(
        modifier = modifier
            .fillMaxHeight()
            .pressScale()
            .clip(CircleShape)
            .background(if (lit) MaterialTheme.colorScheme.primaryContainer else Color.Transparent)
            .clickable { if (!lit) onPlace(place) }
            .semantics(mergeDescendants = true) {
                role = Role.Tab
                selected = lit
                contentDescription = place.label
            },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        CompositionLocalProvider(LocalContentColor provides content) {
            IconBox { iconContent() }
            Text(
                place.label,
                style = nameStyle,
                color = content,
                maxLines = 1,
            )
        }
    }
}

/** Every slot's icon in the same box, the Library's ring the tallest, so the names under them share a line. */
@Composable
private fun IconBox(content: @Composable () -> Unit) {
    Box(modifier = Modifier.size(28.dp), contentAlignment = Alignment.Center) { content() }
}

/** The Library, with an amber ring around its icon while anything is saving: how far, when it is known. */
@Composable
private fun LibrarySlot(
    lit: Boolean,
    progress: Saving?,
    onPlace: (Place) -> Unit,
    nameStyle: TextStyle,
    modifier: Modifier,
) {
    val icon = if (lit) ChayaIcons.LibraryFilled else ChayaIcons.Library
    PlaceSlot(Place.LIBRARY, icon, lit = lit, onPlace = onPlace, nameStyle = nameStyle, modifier = modifier) {
        if (progress == null) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(22.dp))
        } else {
            val fraction = progress.fraction
            Box(
                modifier = Modifier.size(28.dp).semantics {
                    contentDescription = if (fraction != null) "${(fraction * 100).roundToInt()}% saved"
                    else if (progress.running == 1) "1 saving" else "${progress.running} saving"
                },
                contentAlignment = Alignment.Center,
            ) {
                val signal = LocalChayaColors.current.signal
                val track = MaterialTheme.colorScheme.outlineVariant
                if (fraction != null) {
                    CircularProgressIndicator(
                        progress = { fraction },
                        modifier = Modifier.size(28.dp),
                        color = signal,
                        trackColor = track,
                        strokeWidth = 2.5.dp,
                    )
                } else {
                    CircularProgressIndicator(modifier = Modifier.size(28.dp), color = signal, trackColor = track, strokeWidth = 2.5.dp)
                }
                Icon(icon, contentDescription = null, modifier = Modifier.size(15.dp))
            }
        }
    }
}

/** Back, Forward and Tabs, as icons, lit together as the place shown while browsing. */
@Composable
private fun RowScope.PageControls(page: BarMiddle.Page, onBack: () -> Unit, onForward: () -> Unit, onTabs: () -> Unit) {
    Row(
        modifier = Modifier
            .weight(1f)
            .fillMaxHeight()
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.primaryContainer)
            .semantics { selected = true },
    ) {
        PageButton(ChayaIcons.ArrowBack, "Back", enabled = page.canGoBack && !page.tabsShown, onClick = onBack)
        PageButton(ChayaIcons.ArrowForward, "Forward", enabled = page.canGoForward && !page.tabsShown, onClick = onForward)
        PageButton(
            icon = null,
            label = "Tabs",
            enabled = true,
            onClick = onTabs,
            // Back to the page, not "Close tabs", which sounded like it closed them
            description = if (page.tabsShown) "Back to the page" else "Tabs (${page.tabCount})",
        ) { tint ->
            // The tab count in a rounded square, as browsers show it; filled while the tabs are shown.
            val countText = "${page.tabCount}"
            Box(
                modifier = Modifier
                    .defaultMinSize(minWidth = 22.dp, minHeight = 22.dp)
                    .then(
                        if (page.tabsShown) Modifier.background(tint, RoundedCornerShape(6.dp))
                        else Modifier.border(1.75.dp, tint, RoundedCornerShape(6.dp)),
                    )
                    .padding(horizontal = 2.dp, vertical = 2.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = countText,
                    style = tabCountStyle(countText),
                    color = if (page.tabsShown) MaterialTheme.colorScheme.primaryContainer else tint,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}

@Composable
private fun RowScope.PageButton(
    icon: ImageVector?,
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
    description: String = label,
    iconContent: @Composable (tint: Color) -> Unit = { tint ->
        if (icon != null) Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(24.dp))
    },
) {
    val tint = MaterialTheme.colorScheme.onPrimaryContainer
    Column(
        modifier = Modifier
            .weight(1f)
            .fillMaxHeight()
            .pressScale()
            .clip(CircleShape)
            .clickable(enabled = enabled, onClick = onClick)
            .alpha(if (enabled) 1f else 0.35f)
            .semantics(mergeDescendants = true) {
                role = Role.Button
                contentDescription = description
            },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        // Icons only: three names do not fit between Home and the Library on a narrow phone; they are the labels read out
        IconBox { iconContent(tint) }
    }
}

/** The ink circle: paste a link, + for a new tab, or Save with an amber dot when the page has something to save. */
@Composable
private fun ActionCircle(action: BarAction, onAction: () -> Unit) {
    Surface(
        onClick = onAction,
        shape = CircleShape,
        color = MaterialTheme.colorScheme.primary,
        contentColor = MaterialTheme.colorScheme.onPrimary,
        shadowElevation = 2.dp,
        modifier = Modifier.size(62.dp).pressScale().semantics { contentDescription = action.label },
    ) {
        Box(contentAlignment = Alignment.Center) {
            when (action) {
                BarAction.Paste -> Icon(ChayaIcons.Paste, contentDescription = null, modifier = Modifier.size(24.dp))
                BarAction.NewTab -> Icon(ChayaIcons.Add, contentDescription = null, modifier = Modifier.size(26.dp))
                is BarAction.Looking -> {
                    CircularProgressIndicator(
                        modifier = Modifier.size(54.dp),
                        color = LocalChayaColors.current.signalOnPrimary,
                        trackColor = Color.Transparent,
                        strokeWidth = 2.5.dp,
                    )
                    Icon(ChayaIcons.Download, contentDescription = null, modifier = Modifier.size(26.dp).alpha(0.6f))
                }
                is BarAction.Save -> {
                    Icon(ChayaIcons.Download, contentDescription = null, modifier = Modifier.size(26.dp))
                    // The signal that something is here: amber on ink (signalOnPrimary deepens in Dark mode for contrast)
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(top = 10.dp, end = 10.dp)
                            .size(12.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primary)
                            .padding(2.dp)
                            .clip(CircleShape)
                            .background(LocalChayaColors.current.signalOnPrimary),
                    )
                }
            }
        }
    }
}
