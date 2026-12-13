package com.droiddeck.launcher.gameport.feature.settings

import com.droiddeck.launcher.R

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): feature/settings/app/gameport/feature/settings/AlertsSetting.kt

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.droiddeck.launcher.gameport.di.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.droiddeck.launcher.gameport.core.model.AlertDisplay
import com.droiddeck.launcher.gameport.core.settings.AndroidAlertStore
import com.droiddeck.launcher.gameport.di.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.StateFlow

@HiltViewModel
class AlertsSettingViewModel @Inject constructor(private val store: AndroidAlertStore) : ViewModel() {
    val display: StateFlow<AlertDisplay> = store.display

    fun onDisplay(value: AlertDisplay) {
        store.setDisplay(value)
        // A choice made again brings the card back, folded or not.
        if (value == AlertDisplay.BELL_AND_CARD) store.setFolded(false)
    }
}

private fun label(value: AlertDisplay): Int = when (value) {
    AlertDisplay.BELL -> R.string.gp_settings_alerts_bell
    AlertDisplay.BELL_AND_CARD -> R.string.gp_settings_alerts_bell_card
    AlertDisplay.OFF -> R.string.gp_settings_alerts_off
}

/** How the alerts about games that get an Android version show: the bell alone, the bell and a card on the home, or nothing. */
@Composable
fun AlertsSettingRow(viewModel: AlertsSettingViewModel = hiltViewModel()) {
    val display by viewModel.display.collectAsStateWithLifecycle()
    var choosing by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().widthIn(max = 720.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.gp_settings_alerts), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.gp_settings_alerts_description), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Box {
            OutlinedButton(onClick = { choosing = true }, contentPadding = PaddingValues(start = 16.dp, end = 8.dp)) {
                Text(stringResource(label(display)))
                Icon(Icons.Filled.ArrowDropDown, contentDescription = null, modifier = Modifier.size(24.dp))
            }
            DropdownMenu(expanded = choosing, onDismissRequest = { choosing = false }) {
                AlertDisplay.entries.forEach { value ->
                    DropdownMenuItem(
                        text = { Text(stringResource(label(value))) },
                        leadingIcon = { if (value == display) Icon(Icons.Filled.Check, contentDescription = null) },
                        onClick = { viewModel.onDisplay(value); choosing = false },
                    )
                }
            }
        }
    }
}
