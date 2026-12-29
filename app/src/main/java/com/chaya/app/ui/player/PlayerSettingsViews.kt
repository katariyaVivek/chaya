package com.chaya.app.ui.player

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.chaya.app.R
import com.chaya.app.ui.components.MinTouchTarget
import com.chaya.app.ui.components.RadioChoiceChip
import com.chaya.app.ui.components.headingSemantics
import com.chaya.app.ui.theme.ChayaIcons
import com.chaya.app.ui.theme.NightContainer
import com.chaya.app.ui.theme.NightGround
import com.chaya.app.ui.theme.NightInk
import com.chaya.app.ui.theme.NightMuted
import com.chaya.app.ui.theme.NightOutlineVariant
import com.chaya.app.ui.theme.isLargeText

/**
 * The player's settings, as YouTube's that suit a saved video: the playback speed, Loop video, the sleep timer and
 * Lock screen. Captions keep their own button beside the picture.
 */
@Composable
internal fun PlayerSettingsSheet(
    speed: Float,
    onSpeed: (Float) -> Unit,
    loop: Boolean,
    onLoop: (Boolean) -> Unit,
    sleep: SleepTimer,
    nowMs: Long,
    onSleep: (SleepTimer) -> Unit,
    onLock: () -> Unit,
    onDismiss: () -> Unit,
    onPictureInPicture: (() -> Unit)? = null,
) {
    PlayerSheet(onDismiss = onDismiss, horizontalPadding = 12.dp, bottomPadding = 16.dp, spacing = 4.dp) {
        SettingHeading(ChayaIcons.Speed, "Playback speed", speedLabel(speed))
        ChoiceRow(
            choices = PLAYBACK_SPEEDS.map { it to speedLabel(it) },
            chosen = speed,
            onChoose = onSpeed,
        )
        SettingSwitchRow(
            icon = ChayaIcons.Repeat,
            title = "Loop video",
            checked = loop,
            onCheckedChange = onLoop,
        )
        SettingHeading(ChayaIcons.Bedtime, "Sleep timer", sleep.label(nowMs))
        ChoiceRow(
            choices = listOf<Pair<SleepTimer, String>>(SleepTimer.Off to "Off") +
                SleepTimer.MINUTES.map { m -> SleepTimer.after(m, nowMs) to "$m min" } +
                (SleepTimer.EndOfVideo to "End of video"),
            chosen = sleep,
            // A timer running is the chip of its own length
            isChosen = { choice, chosen ->
                choice == chosen || (choice is SleepTimer.At && chosen is SleepTimer.At && choice.minutes == chosen.minutes)
            },
            onChoose = onSleep,
        )
        if (onPictureInPicture != null) {
            SettingRow(
                ChayaIcons.FullscreenExit,
                stringResource(R.string.player_picture_in_picture),
                onClick = onPictureInPicture,
            ) {
                Text(
                    stringResource(R.string.player_picture_in_picture_hint),
                    color = NightMuted,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
        SettingRow(ChayaIcons.Lock, "Lock screen", onClick = onLock) {
            Text("Touches do nothing until unlocked", color = NightMuted, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun SettingHeading(icon: ImageVector, title: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 12.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = NightInk, modifier = Modifier.size(22.dp))
        Text(title, color = NightInk, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(start = 16.dp).weight(1f).headingSemantics())
        Text(value, color = NightMuted, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun SettingSwitchRow(
    icon: ImageVector,
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = MinTouchTarget)
            .clip(RoundedCornerShape(12.dp))
            .toggleable(value = checked, role = Role.Switch, onValueChange = onCheckedChange)
            .padding(horizontal = 12.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = NightInk, modifier = Modifier.size(22.dp))
        Text(title, color = NightInk, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(start = 16.dp).weight(1f))
        Switch(
            checked = checked,
            onCheckedChange = null,
            colors = SwitchDefaults.colors(checkedTrackColor = NightInk, checkedThumbColor = NightGround),
        )
    }
}

@Composable
private fun SettingRow(icon: ImageVector, title: String, onClick: (() -> Unit)? = null, end: @Composable () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = MinTouchTarget)
            .clip(RoundedCornerShape(12.dp))
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .padding(horizontal = 12.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = NightInk, modifier = Modifier.size(22.dp))
        if (isLargeText()) {
            Column(
                modifier = Modifier.padding(start = 16.dp).weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(title, color = NightInk, style = MaterialTheme.typography.titleMedium)
                end()
            }
        } else {
            Text(title, color = NightInk, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(start = 16.dp).weight(1f))
            end()
        }
    }
}

/** A sideways row of chips, the chosen one in ink, as the Translate sheet's languages. */
@Composable
private fun <T> ChoiceRow(
    choices: List<Pair<T, String>>,
    chosen: T,
    onChoose: (T) -> Unit,
    isChosen: (T, T) -> Boolean = { a, b -> a == b },
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .selectableGroup()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        choices.forEach { (value, label) ->
            val on = isChosen(value, chosen)
            RadioChoiceChip(
                label = label,
                selected = on,
                onClick = { onChoose(value) },
                containerColor = if (on) NightInk else NightContainer,
                contentColor = if (on) NightGround else NightInk,
                border = if (on) null else BorderStroke(1.dp, NightOutlineVariant),
            )
        }
    }
}

/**
 * Over its side of the picture while double taps add up: a curved shade and "20 seconds" with the arrows, as
 * YouTube shows it.
 */
@Composable
internal fun SeekStreakBubble(streak: SeekStreak, modifier: Modifier = Modifier) {
    val back = streak.side == SeekSide.BACK
    Box(
        modifier = modifier
            .fillMaxHeight()
            .width(160.dp)
            .clip(if (back) RoundedCornerShape(topEndPercent = 50, bottomEndPercent = 50) else RoundedCornerShape(topStartPercent = 50, bottomStartPercent = 50))
            .background(PlayerOverlayTokens.gestureOverlayScrim),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(
                if (back) ChayaIcons.FastRewind else ChayaIcons.FastForward,
                contentDescription = null,
                tint = NightInk,
                modifier = Modifier.size(28.dp),
            )
            Text("${streak.seconds} seconds", color = NightInk, style = MaterialTheme.typography.titleSmall)
        }
    }
}

/** At the top of the picture while it is held: the video plays at 2×. */
@Composable
internal fun HoldPill(modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .background(PlayerOverlayTokens.gestureOverlayScrim)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("${speedLabel(HOLD_SPEED)} ", color = NightInk, style = MaterialTheme.typography.titleSmall)
        Icon(ChayaIcons.FastForward, contentDescription = null, tint = NightInk, modifier = Modifier.size(18.dp))
    }
}

/**
 * Lock screen: over everything, touches do nothing but bring up the unlock button for a moment ([hintShown]); a tap on
 * it unlocks.
 */
@Composable
internal fun LockLayer(hintShown: Boolean, onTouch: () -> Unit, onUnlock: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(Unit) { detectTapGestures { onTouch() } }
            .semantics {
                contentDescription = "Screen locked"
                if (!hintShown) {
                    onClick(label = "Show unlock button") {
                        onTouch()
                        true
                    }
                }
                customActions = listOf(
                    CustomAccessibilityAction("Unlock screen") {
                        onUnlock()
                        true
                    },
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        if (hintShown) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Box(
                    modifier = Modifier
                        .size(64.dp)
                        .clip(CircleShape)
                        .background(NightInk)
                        .clickable(onClickLabel = "Unlock", role = Role.Button) { onUnlock() }
                        .semantics { contentDescription = "Unlock screen" },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(ChayaIcons.LockOpen, contentDescription = null, tint = NightGround, modifier = Modifier.size(28.dp))
                }
                Text("Tap to unlock", color = NightInk, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 8.dp))
            }
        }
    }
}
