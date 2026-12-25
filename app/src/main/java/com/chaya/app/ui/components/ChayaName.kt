package com.chaya.app.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.chaya.app.R

/**
 * Chaya's name: the two suns (res/drawable/chaya_mark.xml, written from the mark's constants) and the word beside them,
 * always this size and this close; the suns grow with the word when the phone's text is larger. At the foot of Settings; on Home the suns stand alone ([ChayaMark]).
 */
@Composable
fun ChayaName(modifier: Modifier = Modifier) {
    val grown = LocalDensity.current.fontScale.coerceIn(1f, 1.5f)
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        // The word says it
        Image(painterResource(R.drawable.chaya_mark), contentDescription = null, modifier = Modifier.size(28.dp * grown))
        Text("Chaya", style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onBackground)
    }
}
