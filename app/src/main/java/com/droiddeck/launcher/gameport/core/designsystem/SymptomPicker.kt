package com.droiddeck.launcher.gameport.core.designsystem

import com.droiddeck.launcher.R

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/designsystem/app/gameport/core/designsystem/SymptomPicker.kt

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.ArrowDropUp
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.droiddeck.launcher.gameport.core.model.Symptom

/** The words of a symptom, the way the player reads them in a report. */
@Composable
fun symptomLabel(symptom: Symptom): String = stringResource(
    when (symptom) {
        Symptom.NO_IMAGE -> R.string.gp_symptom_no_image
        Symptom.FLAT_WINDOW -> R.string.gp_symptom_flat_window
        Symptom.CLOSES -> R.string.gp_symptom_closes
        Symptom.STUCK_LOADING -> R.string.gp_symptom_stuck_loading
        Symptom.NO_CONTROLS -> R.string.gp_symptom_no_controls
        Symptom.CONTROLS_NOTHING -> R.string.gp_symptom_controls_nothing
        Symptom.CONTROLS_BUTTON -> R.string.gp_symptom_controls_button
        Symptom.CONTROLS_HANDS -> R.string.gp_symptom_controls_hands
        Symptom.NO_SOUND -> R.string.gp_symptom_no_sound
        Symptom.NO_ONLINE -> R.string.gp_symptom_no_online
        Symptom.SLOW -> R.string.gp_symptom_slow
        Symptom.NO_PASSTHROUGH -> R.string.gp_symptom_no_passthrough
        Symptom.VISUAL -> R.string.gp_symptom_visual
        Symptom.OTHER -> R.string.gp_symptom_other
    },
)

/**
 * What went wrong, to tick: one rounded glass field that opens a list where several can be ticked, and shows what was chosen. The list is on the player's
 * background, like the other menus. They are written in the report as fixed codes, so they can be counted and shown as they are.
 */
@Composable
fun SymptomPicker(selected: Set<Symptom>, onToggle: (Symptom) -> Unit, modifier: Modifier = Modifier) {
    var open by remember { mutableStateOf(false) }
    val labels = Symptom.entries.map { it to symptomLabel(it) }
    val summary = labels.filter { it.first in selected }.joinToString(", ") { it.second }
    val shape = RoundedCornerShape(50)
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(stringResource(R.string.gp_symptom_picker_label), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Box {
            Row(
                Modifier.fillMaxWidth().height(48.dp).glass(shape).clickable { open = true }.padding(start = 18.dp, end = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    summary.ifEmpty { stringResource(R.string.gp_symptom_picker_hint) },
                    color = if (summary.isEmpty()) Color.White.copy(alpha = 0.6f) else Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Icon(if (open) Icons.Filled.ArrowDropUp else Icons.Filled.ArrowDropDown, contentDescription = null, tint = Color.White.copy(alpha = 0.8f))
            }
            // The list stays open while several are ticked.
            BackdropMenu(expanded = open, onDismissRequest = { open = false }) {
                // What says more about a symptom is listed under it, once it is ticked.
                labels.filter { (symptom, _) -> symptom.parent?.let { it in selected } != false }.forEach { (symptom, label) ->
                    val on = symptom in selected
                    Row(
                        Modifier.fillMaxWidth().clickable { onToggle(symptom) }.padding(start = if (symptom.parent == null) 16.dp else 44.dp, end = 16.dp, top = 10.dp, bottom = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(Icons.Filled.Check, contentDescription = null, tint = if (on) KindBlue else Color.Transparent, modifier = Modifier.size(18.dp))
                        Text(label, color = if (on) KindBlue else MaterialTheme.colorScheme.onSurface)
                    }
                }
            }
        }
    }
}
