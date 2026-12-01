package com.droiddeck.launcher.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.droiddeck.launcher.R
import com.droiddeck.launcher.gpu.FrameGen
import com.droiddeck.launcher.gpu.Lossless

@Composable
internal fun FrameGenMenu(
    host: MenuHost,
    mode: FrameGen.Mode,
    lossless: Lossless.State,
    onPick: (FrameGen.Mode) -> Unit,
    onImportLossless: () -> Unit,
    gameProfileId: String? = null,
    hasGameOverride: Boolean = false,
    onResetGame: () -> Unit = {},
) {
    AnchoredMenu(
        host.open == "fg",
        onDismiss = { if (host.open == "fg") host.open = null },
        title = stringResource(R.string.frame_gen_title),
    ) { firstItemFocus ->
        val need = when {
            lossless.ready -> null
            lossless.owned -> stringResource(R.string.lsfg_needs_install)
            else -> stringResource(R.string.lsfg_needs_steam)
        }
        val selectedEngine = mode.engine.takeIf { it != FrameGen.ENGINE_OFF }
        val colors = MaterialTheme.colorScheme
        val engines = listOf(FrameGen.ENGINE_LSFG to "LSFG", FrameGen.ENGINE_DDFG to "DDFG")

        Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val focusIndex = engines.indexOfFirst { (engine, _) ->
                    selectedEngine == engine || engine != FrameGen.ENGINE_LSFG || lossless.ready
                }
                engines.forEachIndexed { index, (engine, label) ->
                    val selected = selectedEngine == engine
                    val enabled = selected || engine != FrameGen.ENGINE_LSFG || lossless.ready
                    val pick = {
                        onPick(if (selected) FrameGen.Mode.OFF else FrameGen.Mode(engine, mode.multiplier.coerceIn(2, 4)))
                    }
                    OutlinedButton(
                        onClick = pick,
                        enabled = enabled,
                        modifier = (if (index == focusIndex) Modifier.focusRequester(firstItemFocus) else Modifier)
                            .weight(1f)
                            .controllerConfirm(enabled = enabled, onClick = pick),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        colors = ButtonDefaults.outlinedButtonColors(
                            containerColor = if (selected) colors.primary.copy(alpha = 0.16f) else colors.surface,
                            contentColor = if (selected) colors.primary else colors.onSurface,
                        ),
                    ) { Text(label) }
                }
            }

            if (selectedEngine != null) {
                Row(
                    Modifier.fillMaxWidth().padding(top = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    (2..4).forEach { multiplier ->
                        val selected = mode.multiplier == multiplier && mode.target == 0
                        val pickMultiplier = {
                            onPick(FrameGen.Mode(selectedEngine, multiplier))
                            host.open = null
                        }
                        OutlinedButton(
                            onClick = pickMultiplier,
                            modifier = Modifier.weight(1f)
                                .controllerConfirm(onClick = pickMultiplier),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                            colors = ButtonDefaults.outlinedButtonColors(
                                containerColor = if (selected) colors.secondary.copy(alpha = 0.18f) else colors.surface,
                                contentColor = if (selected) colors.secondary else colors.onSurface,
                            ),
                        ) { Text("${multiplier}×") }
                    }
                }
            }

            if (selectedEngine == FrameGen.ENGINE_LSFG && !lossless.ready) {
                Text(need.orEmpty(), color = colors.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(top = 6.dp))
            }

            if (gameProfileId != null) {
                val resetGame = { onResetGame(); host.open = null }
                OutlinedButton(
                    onClick = resetGame,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                        .controllerConfirm(onClick = resetGame),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    Text(stringResource(R.string.comp_game_use_general) + if (hasGameOverride) "" else " ✓")
                }
            }

            if (lossless.owned) {
                val using = when (lossless.source) {
                    Lossless.Source.STEAM -> stringResource(R.string.lsfg_using_steam)
                    Lossless.Source.IMPORT -> stringResource(R.string.lsfg_using_import)
                    Lossless.Source.NONE -> null
                }
                val importLossless = { host.open = null; onImportLossless() }
                OutlinedButton(
                    onClick = importLossless,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                        .controllerConfirm(onClick = importLossless),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    Text(stringResource(R.string.lsfg_import) + (using?.let { " · $it" } ?: ""))
                }
            }
        }
    }
}
