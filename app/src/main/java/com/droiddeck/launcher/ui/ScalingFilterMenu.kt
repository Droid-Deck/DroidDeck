package com.droiddeck.launcher.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.droiddeck.launcher.R

@Composable
internal fun ScalingFilterMenu(
    mode: Int,
    options: List<Pair<Int, String>>,
    hasGameOverride: Boolean,
    onPick: (Int) -> Unit,
    onResetGame: () -> Unit,
    gameName: String? = null,
) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().padding(start = 10.dp, end = 10.dp, bottom = 8.dp)) {
        val selectedLabel = options.firstOrNull { it.first == mode }?.second ?: mode.toString()
        Text(
            stringResource(
                if (hasGameOverride) R.string.display_filter_game_profile else R.string.display_filter_default_profile,
                if (hasGameOverride) gameName.orEmpty() else selectedLabel,
                selectedLabel,
            ),
            color = colors.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(bottom = 6.dp),
        )
        options.forEachIndexed { index, (option, label) ->
            val selected = mode == option
            val pick = { onPick(option) }
            OutlinedButton(
                onClick = pick,
                modifier = Modifier.fillMaxWidth()
                    .padding(top = if (index == 0) 0.dp else 6.dp)
                    .controllerConfirm(onClick = pick),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                colors = ButtonDefaults.outlinedButtonColors(
                    containerColor = if (selected) colors.primary.copy(alpha = 0.16f) else colors.surface,
                    contentColor = if (selected) colors.primary else colors.onSurface,
                ),
            ) { Text(label) }
        }
        Text(
            stringResource(R.string.display_filter_note),
            color = colors.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(top = 6.dp),
        )
        OutlinedButton(
            onClick = onResetGame,
            modifier = Modifier.fillMaxWidth().padding(top = 6.dp)
                .controllerConfirm(onClick = onResetGame),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        ) {
            Text(stringResource(R.string.comp_game_use_general) + if (hasGameOverride) "" else " ✓")
        }
    }
}
