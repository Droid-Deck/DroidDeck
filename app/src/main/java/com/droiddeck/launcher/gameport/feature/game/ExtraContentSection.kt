package com.droiddeck.launcher.gameport.feature.game

import com.droiddeck.launcher.R

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): feature/game/app/gameport/feature/game/ExtraContentSection.kt

import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.droiddeck.launcher.gameport.core.designsystem.DangerButton
import com.droiddeck.launcher.gameport.core.designsystem.GlassButton
import com.droiddeck.launcher.gameport.core.model.ExtraContent
import com.droiddeck.launcher.gameport.core.model.ExtraContentItem

/**
 * The extra content (DLC) of an installed game that the account has, in the game's settings: each with its size, whether it is on the device, and what can be done with
 * it (install, take off). One thing is done at a time: while it runs, its row shows the progress and every button waits.
 */
@Composable
internal fun ExtraContentSection(
    extra: ExtraContent,
    onInstall: (Int) -> Unit,
    onRemove: (Int) -> Unit,
    onDismissError: () -> Unit,
) {
    val context = LocalContext.current
    val work = extra.work
    val busy = work != null && work.error == null
    Text(stringResource(R.string.gp_extra_title), style = MaterialTheme.typography.headlineSmall)
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.gp_extra_legend), color = MaterialTheme.colorScheme.onSurfaceVariant)
        extra.items.forEach { item -> ExtraContentRow(item, extra, busy, context, onInstall, onRemove) }
        work?.error?.let { error ->
            Text(stringResource(R.string.gp_extra_failed, error), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            GlassButton(onClick = onDismissError) { Text(stringResource(R.string.gp_issue_dismiss)) }
        }
    }
}

@Composable
private fun ExtraContentRow(
    item: ExtraContentItem,
    extra: ExtraContent,
    busy: Boolean,
    context: android.content.Context,
    onInstall: (Int) -> Unit,
    onRemove: (Int) -> Unit,
) {
    val working = extra.work?.takeIf { it.dlcAppId == item.appId && it.error == null }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Column(Modifier.weight(1f)) {
                Text(item.name, style = MaterialTheme.typography.titleMedium)
                Text(
                    when {
                        working?.removing == true -> stringResource(R.string.gp_extra_removing)
                        working != null -> stringResource(R.string.gp_extra_downloading, (working.progress * 100).toInt())
                        item.installed -> stringResource(R.string.gp_extra_installed)
                        else -> stringResource(R.string.gp_extra_not_installed, Formatter.formatFileSize(context, item.downloadBytes))
                    },
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            when {
                item.installed && item.removable -> DangerButton(onClick = { onRemove(item.appId) }, enabled = !busy) {
                    Icon(Icons.Filled.Delete, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.gp_extra_remove))
                }
                item.installed -> Icon(Icons.Filled.Check, contentDescription = stringResource(R.string.gp_extra_installed), modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
                else -> GlassButton(onClick = { onInstall(item.appId) }, enabled = !busy) {
                    Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.gp_extra_install))
                }
            }
        }
        if (working != null && !working.removing) LinearProgressIndicator(progress = { working.progress }, modifier = Modifier.fillMaxWidth())
        if (item.installed && !item.removable) {
            Text(stringResource(R.string.gp_extra_with_game), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
