package com.droiddeck.launcher.gameport.feature.game

import com.droiddeck.launcher.R

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): feature/game/app/gameport/feature/game/ChannelNotice.kt

import android.text.format.DateFormat
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.droiddeck.launcher.gameport.core.designsystem.BackdropDialog
import com.droiddeck.launcher.gameport.core.designsystem.BackdropMenu
import com.droiddeck.launcher.gameport.core.designsystem.GlassButton
import com.droiddeck.launcher.gameport.core.designsystem.KindBlue
import com.droiddeck.launcher.gameport.core.model.Game
import com.droiddeck.launcher.gameport.core.model.UpdateChannel
import com.droiddeck.launcher.gameport.core.model.UpdateChannels
import java.util.Date

/**
 * Asked when a game with nothing on the normal channel is installed: there is no Android version on it, there is one on these channels, and the player picks which to install. The most
 * recently updated one is picked at first.
 */
@Composable
internal fun ChannelChoiceDialog(channels: List<UpdateChannel>, onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    val context = LocalContext.current
    var picked by rememberSaveable { mutableStateOf(channels.maxByOrNull { it.updatedSeconds }?.name) }
    var open by remember { mutableStateOf(false) }
    BackdropDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.gp_game_channel_dialog_title)) },
        text = {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(stringResource(R.string.gp_game_channel_dialog_text))
                Box {
                    GlassButton(onClick = { open = true }) {
                        Text(stringResource(R.string.gp_game_channel_dialog_pick, picked.orEmpty()))
                        Icon(Icons.Filled.ArrowDropDown, contentDescription = null, modifier = Modifier.size(24.dp))
                    }
                    BackdropMenu(expanded = open, onDismissRequest = { open = false }) {
                        channels.forEach { channel ->
                            val on = channel.name == picked
                            Row(
                                Modifier.fillMaxWidth().clickable { picked = channel.name; open = false }.padding(horizontal = 16.dp, vertical = 12.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(Icons.Filled.Check, contentDescription = null, tint = if (on) KindBlue else Color.Transparent, modifier = Modifier.size(18.dp))
                                Column {
                                    Text(channel.name, color = if (on) KindBlue else MaterialTheme.colorScheme.onSurface)
                                    if (channel.updatedSeconds > 0) {
                                        val date = DateFormat.getMediumDateFormat(context).format(Date(channel.updatedSeconds * 1000))
                                        Text(date, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { GlassButton(enabled = picked != null, onClick = { picked?.let(onConfirm) }) { Text(stringResource(R.string.gp_game_install)) } },
        dismissButton = { GlassButton(onClick = onDismiss) { Text(stringResource(R.string.gp_game_settings_cancel)) } },
    )
}
