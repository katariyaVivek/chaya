package com.chaya.app.ui.player

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.chaya.app.ui.components.headingSemantics
import com.chaya.app.ui.theme.ChayaTheme
import com.chaya.app.ui.theme.NightGround
import com.chaya.app.ui.theme.NightInk
import com.chaya.app.ui.theme.NightMuted
import com.chaya.app.ui.theme.NightOutline

/**
 * The player's modal bottom sheet: dark stage surface, expanded immediately, and vertically scrollable
 * above the keyboard and navigation bar so no control clips in landscape or at large font scales.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PlayerSheet(
    onDismiss: () -> Unit,
    heading: String? = null,
    horizontalPadding: Dp = 20.dp,
    bottomPadding: Dp = 20.dp,
    spacing: Dp = 12.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    ChayaTheme(darkTheme = true) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = onDismiss,
            sheetState = sheetState,
            containerColor = NightGround,
            contentColor = NightInk,
            dragHandle = { BottomSheetDefaults.DragHandle(color = NightOutline) },
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .imePadding()
                    .verticalScroll(rememberScrollState())
                    .navigationBarsPadding()
                    .padding(start = horizontalPadding, end = horizontalPadding, bottom = bottomPadding),
                verticalArrangement = Arrangement.spacedBy(spacing),
            ) {
                if (heading != null) {
                    Heading(heading)
                }
                content()
            }
        }
    }
}

/** Section heading inside a dark-stage player sheet, exposed as an accessibility heading landmark. */
@Composable
internal fun Heading(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        color = NightMuted,
        style = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.8.sp),
        modifier = modifier.headingSemantics(),
    )
}
