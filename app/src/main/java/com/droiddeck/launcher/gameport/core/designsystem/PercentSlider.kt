package com.droiddeck.launcher.gameport.core.designsystem

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/designsystem/app/gameport/core/designsystem/PercentSlider.kt

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/** A percentage set with a slider, on one line: its name, the slider, the value. */
@Composable
fun PercentSlider(title: String, percent: Int, range: IntRange, onChosen: (Int) -> Unit, modifier: Modifier = Modifier, color: Color = KindBlue) {
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(title, style = MaterialTheme.typography.bodyMedium)
        Slider(
            value = percent.toFloat(),
            onValueChange = { onChosen(it.roundToInt()) },
            valueRange = range.first.toFloat()..range.last.toFloat(),
            modifier = Modifier.weight(1f),
            colors = SliderDefaults.colors(thumbColor = color, activeTrackColor = color, inactiveTrackColor = Color.White.copy(alpha = 0.25f)),
        )
        Text("$percent %", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.widthIn(min = 52.dp))
    }
}
