package com.droiddeck.launcher.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.droiddeck.launcher.R
import com.droiddeck.launcher.gpu.FrameGen
import com.droiddeck.launcher.gpu.Lossless

@Composable
internal fun FrameGenMenu(
    mode: FrameGen.Mode,
    lossless: Lossless.State,
    onPick: (FrameGen.Mode) -> Unit,
    gameProfileId: String? = null,
    hasGameOverride: Boolean = false,
    onResetGame: () -> Unit = {},
    onLsfgFlowScale: () -> Unit = {},
    focusModifier: Modifier = Modifier,
    legacyButtons: Boolean = false,
    listLayout: Boolean = false,
    sessionHost: MenuHost? = null,
) {
    val sessionEngineAnchor = remember { FocusRequester() }
    val need = stringResource(R.string.lsfg_needs_steam)
    val selectedEngine = mode.engine.takeIf { it != FrameGen.ENGINE_OFF }
    val context = LocalContext.current
    val offLabel = FrameGen.label(context, FrameGen.Mode.OFF)
    val colors = MaterialTheme.colorScheme
    var pacerEnabled by remember { mutableStateOf(FrameGen.pacerEnabled(context)) }
    var flowPercent by remember(context) { mutableStateOf(FrameGen.lsfgFlowPercent(context)) }
    val flowHint = stringResource(R.string.lsfg_flow_scale_hint)
    val pickFlow: (Int) -> Unit = { percent ->
        FrameGen.setLsfgFlowPercent(context, percent)
        flowPercent = percent
        onLsfgFlowScale()
    }
    val engines = listOf(FrameGen.ENGINE_LSFG to "LSFG", FrameGen.ENGINE_DDFG to "DDFG", FrameGen.ENGINE_ZEROFG to "ZeroFG")

    if (legacyButtons) {
        val options = buildList {
            add(FrameGen.Mode.OFF.copy(multiplier = mode.multiplier))
            (2..4).forEach { add(FrameGen.Mode(FrameGen.ENGINE_DDFG, it)) }
            (2..4).forEach { add(FrameGen.Mode(FrameGen.ENGINE_ZEROFG, it)) }
            (2..4).forEach { add(FrameGen.Mode(FrameGen.ENGINE_LSFG, it)) }
            FrameGen.ADAPTIVE_TARGETS.forEach { add(FrameGen.Mode(FrameGen.ENGINE_LSFG, target = it)) }
        }
        Column(Modifier.fillMaxWidth().padding(start = 10.dp, end = 10.dp, bottom = 8.dp)) {
            options.forEachIndexed { index, option ->
                val selected = mode == option ||
                    (option.engine == FrameGen.ENGINE_OFF && selectedEngine == null)
                val enabled = option.engine != FrameGen.ENGINE_LSFG || lossless.ready || selected
                val pick = { onPick(option) }
                OutlinedButton(
                    onClick = pick,
                    enabled = enabled,
                    modifier = (if (index == 0) focusModifier else Modifier).fillMaxWidth()
                        .padding(top = if (index == 0) 0.dp else 6.dp)
                        .controllerConfirm(enabled = enabled, onClick = pick),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    colors = ButtonDefaults.outlinedButtonColors(
                        containerColor = if (selected) colors.primary.copy(alpha = 0.16f) else colors.surface,
                        contentColor = if (selected) colors.primary else colors.onSurface,
                    ),
                ) { Text(FrameGen.label(context, option)) }
            }
            FrameGen.LSFG_FLOW_PERCENTS.forEach { percent ->
                LsfgFlowScaleButton(
                    percent = percent,
                    selected = flowPercent == percent,
                    enabled = lossless.ready,
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    onClick = { pickFlow(percent) },
                )
            }
            Text(
                flowHint,
                color = colors.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(top = 6.dp),
            )
            if (selectedEngine == FrameGen.ENGINE_LSFG && !lossless.ready) {
                Text(
                    need,
                    color = colors.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
            if (gameProfileId != null) {
                val resetGame = onResetGame
                OutlinedButton(
                    onClick = resetGame,
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp)
                        .controllerConfirm(onClick = resetGame),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    Text(stringResource(R.string.comp_game_use_general) + if (hasGameOverride) "" else " ✓")
                }
            }
        }
        return
    }

    Column(Modifier.fillMaxWidth().padding(start = 10.dp, end = 10.dp, top = 0.dp, bottom = 8.dp)) {
        if (sessionHost != null) {
            SessionFrameGenEngine(
                sessionHost, mode, listOf(FrameGen.ENGINE_OFF to offLabel) + engines,
                lossless.ready, need, focusModifier, sessionEngineAnchor, onPick,
            )
        } else {
            OutlinedButton(
                onClick = { onPick(FrameGen.Mode.OFF.copy(multiplier = mode.multiplier)) },
                modifier = Modifier.fillMaxWidth().controllerConfirm(
                    onClick = { onPick(FrameGen.Mode.OFF.copy(multiplier = mode.multiplier)) },
                ),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                colors = ButtonDefaults.outlinedButtonColors(
                    containerColor = if (selectedEngine == null) colors.primary.copy(alpha = 0.16f) else colors.surface,
                    contentColor = if (selectedEngine == null) colors.primary else colors.onSurface,
                ),
            ) { Text(offLabel) }

            if (listLayout) {
                Column(Modifier.fillMaxWidth().padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    engines.forEach { (engine, label) ->
                        val selected = selectedEngine == engine
                        val enabled = selected || engine != FrameGen.ENGINE_LSFG || lossless.ready
                        val pick = {
                            onPick(if (selected) FrameGen.Mode.OFF.copy(multiplier = mode.multiplier) else FrameGen.Mode(engine, mode.multiplier.coerceIn(2, 4)))
                        }
                        OutlinedButton(
                            onClick = pick,
                            enabled = enabled,
                            modifier = Modifier.fillMaxWidth().controllerConfirm(enabled = enabled, onClick = pick),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                            colors = ButtonDefaults.outlinedButtonColors(
                                containerColor = if (selected) colors.primary.copy(alpha = 0.16f) else colors.surface,
                                contentColor = if (selected) colors.primary else colors.onSurface,
                            ),
                        ) { Text(label) }
                    }
                }
            } else {
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val focusIndex = engines.indexOfFirst { (engine, _) ->
                        selectedEngine == engine || engine != FrameGen.ENGINE_LSFG || lossless.ready
                    }
                    engines.forEachIndexed { index, (engine, label) ->
                        val selected = selectedEngine == engine
                        val enabled = selected || engine != FrameGen.ENGINE_LSFG || lossless.ready
                        val pick = {
                            onPick(if (selected) FrameGen.Mode.OFF.copy(multiplier = mode.multiplier) else FrameGen.Mode(engine, mode.multiplier.coerceIn(2, 4)))
                        }
                        OutlinedButton(
                            onClick = pick,
                            enabled = enabled,
                            modifier = (if (index == focusIndex) focusModifier else Modifier)
                                .weight(1f).controllerConfirm(enabled = enabled, onClick = pick),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                            colors = ButtonDefaults.outlinedButtonColors(
                                containerColor = if (selected) colors.primary.copy(alpha = 0.16f) else colors.surface,
                                contentColor = if (selected) colors.primary else colors.onSurface,
                            ),
                        ) { Text(label) }
                    }
                }
            }
        }

        val multiplierEnabled = mode.engine != FrameGen.ENGINE_LSFG || lossless.ready
        if (listLayout) {
            Column(
                Modifier.fillMaxWidth().padding(top = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                (2..4).forEach { multiplier ->
                    val selected = mode.multiplier == multiplier && mode.target == 0
                    val pickMultiplier = { onPick(mode.copy(multiplier = multiplier, target = 0)) }
                    OutlinedButton(
                        onClick = pickMultiplier,
                        enabled = multiplierEnabled,
                        modifier = Modifier.fillMaxWidth().controllerConfirm(enabled = multiplierEnabled, onClick = pickMultiplier)
                            .frameGenFocus(sessionHost),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        colors = ButtonDefaults.outlinedButtonColors(
                            containerColor = if (selected) colors.secondary.copy(alpha = 0.18f) else colors.surface,
                            contentColor = if (selected) colors.secondary else colors.onSurface,
                        ),
                    ) { Text("${multiplier}×") }
                }
            }
        } else {
            Row(
                Modifier.fillMaxWidth().padding(top = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                (2..4).forEach { multiplier ->
                    val selected = mode.multiplier == multiplier && mode.target == 0
                    val pickMultiplier = { onPick(mode.copy(multiplier = multiplier, target = 0)) }
                    OutlinedButton(
                        onClick = pickMultiplier,
                        enabled = multiplierEnabled,
                        modifier = Modifier.weight(1f).controllerConfirm(enabled = multiplierEnabled, onClick = pickMultiplier)
                            .frameGenFocus(sessionHost),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        colors = ButtonDefaults.outlinedButtonColors(
                            containerColor = if (selected) colors.secondary.copy(alpha = 0.18f) else colors.surface,
                            contentColor = if (selected) colors.secondary else colors.onSurface,
                        ),
                    ) { Text("${multiplier}×") }
                }
            }
        }

        val togglePacer = {
            val enabled = !pacerEnabled
            FrameGen.setPacer(context, enabled)
            pacerEnabled = enabled
        }
        OutlinedButton(
            onClick = togglePacer,
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                .controllerConfirm(onClick = togglePacer).frameGenFocus(sessionHost),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
            colors = ButtonDefaults.outlinedButtonColors(
                containerColor = if (pacerEnabled) colors.primary.copy(alpha = 0.16f) else colors.surface,
                contentColor = if (pacerEnabled) colors.primary else colors.onSurface,
            ),
        ) {
            Text("ZeroPacer" + if (pacerEnabled) " ✓" else "")
        }


        if (selectedEngine == FrameGen.ENGINE_LSFG) {
            Row(
                Modifier.fillMaxWidth().padding(top = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FrameGen.ADAPTIVE_TARGETS.forEach { target ->
                    val adaptiveMode = FrameGen.Mode(FrameGen.ENGINE_LSFG, target = target)
                    val selected = mode.target == target
                    val pickTarget = { onPick(adaptiveMode) }
                    OutlinedButton(
                        onClick = pickTarget,
                        enabled = lossless.ready,
                        modifier = Modifier.weight(1f).controllerConfirm(
                            enabled = lossless.ready,
                            onClick = pickTarget,
                        ).frameGenFocus(sessionHost),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                        colors = ButtonDefaults.outlinedButtonColors(
                            containerColor = if (selected) colors.secondary.copy(alpha = 0.18f) else colors.surface,
                            contentColor = if (selected) colors.secondary else colors.onSurface,
                        ),
                    ) {
                        Text(FrameGen.label(LocalContext.current, adaptiveMode))
                    }
                }
            }
            if (listLayout) {
                Column(
                    Modifier.fillMaxWidth().padding(top = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    FrameGen.LSFG_FLOW_PERCENTS.forEach { percent ->
                        LsfgFlowScaleButton(
                            percent = percent,
                            selected = flowPercent == percent,
                            enabled = lossless.ready,
                            modifier = Modifier.fillMaxWidth(),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                            onClick = { pickFlow(percent) },
                        )
                    }
                }
            } else {
                Row(
                    Modifier.fillMaxWidth().padding(top = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FrameGen.LSFG_FLOW_PERCENTS.forEach { percent ->
                        LsfgFlowScaleButton(
                            percent = percent,
                            selected = flowPercent == percent,
                            enabled = lossless.ready,
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                            onClick = { pickFlow(percent) },
                        )
                    }
                }
            }
            Text(
                flowHint,
                color = colors.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(top = 6.dp),
            )
        }

        if (sessionHost == null && selectedEngine == FrameGen.ENGINE_LSFG && !lossless.ready) {
            Text(need, color = colors.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(top = 6.dp))
        }

        if (gameProfileId != null && (sessionHost == null || hasGameOverride)) {
            val input = LocalInputModeManager.current
            val resetGame = {
                if (sessionHost != null && input.inputMode == InputMode.Keyboard) {
                    sessionEngineAnchor.requestFocus()
                }
                onResetGame()
            }
            OutlinedButton(
                onClick = resetGame,
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                    .testTag("framegen-use-global").controllerConfirm(onClick = resetGame)
                    .frameGenFocus(sessionHost),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
            ) {
                Text(if (sessionHost != null) stringResource(R.string.frame_gen_use_global)
                else stringResource(R.string.comp_game_use_general) + if (hasGameOverride) "" else " ✓")
            }
        }
    }
}

@Composable
private fun Modifier.frameGenFocus(sessionHost: MenuHost?): Modifier =
    if (sessionHost != null) focusGlide(RoundedCornerShape(percent = 50)) else this

@Composable
private fun SessionFrameGenEngine(
    host: MenuHost,
    mode: FrameGen.Mode,
    options: List<Pair<String, String>>,
    losslessReady: Boolean,
    losslessNote: String,
    focusModifier: Modifier,
    anchor: FocusRequester,
    onPick: (FrameGen.Mode) -> Unit,
) {
    val label = stringResource(R.string.frame_gen_engine)
    val selectedLabel = options.firstOrNull { (engine, _) -> engine == mode.engine }?.second
        ?: options.first().second
    val key = "frame-generation-engine"
    val open = host.open == key
    val input = LocalInputModeManager.current
    var anchorFocused by remember { mutableStateOf(false) }
    val selectedOption = remember { FocusRequester() }
    var keyboardOpened by remember { mutableStateOf(false) }
    val initial = options.firstOrNull { (engine, _) -> engine == mode.engine }?.first
        ?: FrameGen.ENGINE_OFF
    val close = { if (host.open == key) host.open = null }

    // Keep the options in the drawer's focus tree. A separate popup window can
    // steal focus from the controller before Compose can focus the selected row.
    LaunchedEffect(open) {
        if (!keyboardOpened || (!open && host.open != null)) return@LaunchedEffect
        val target = if (open) selectedOption else anchor
        withFrameNanos { }
        target.requestFocus()
        if (!open) keyboardOpened = false
    }

    val blockedSelection = !losslessReady && mode.engine == FrameGen.ENGINE_LSFG
    SettingsRow(label, losslessNote.takeIf { blockedSelection && !open }, highlighted = open) {
        ValueChip(
            selectedLabel, open,
            modifier = focusModifier.focusRequester(anchor).onFocusChanged { anchorFocused = it.isFocused }
                .heightIn(min = 48.dp).testTag("setting-$key")
                .semantics { contentDescription = label; stateDescription = selectedLabel },
        ) {
            if (open) close()
            else {
                keyboardOpened = anchorFocused || input.inputMode == InputMode.Keyboard
                host.open = key
            }
        }
    }
    if (open) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp).controllerBack(close)) {
            options.forEach { (engine, text) ->
                val selected = engine == mode.engine
                val enabled = selected || engine != FrameGen.ENGINE_LSFG || losslessReady
                MenuItem(
                    label = text, checked = selected, enabled = enabled,
                    detail = losslessNote.takeIf { engine == FrameGen.ENGINE_LSFG && !losslessReady },
                    focusRequester = selectedOption.takeIf { engine == initial },
                    modifier = Modifier.heightIn(min = 48.dp).testTag("framegen-engine:$engine"),
                ) {
                    close()
                    if (!selected) {
                        onPick(if (engine == FrameGen.ENGINE_OFF) FrameGen.Mode.OFF.copy(multiplier = mode.multiplier)
                        else FrameGen.Mode(engine, mode.multiplier.coerceIn(2, 4)))
                    }
                }
            }
        }
    }
}

@Composable
private fun LsfgFlowScaleButton(
    percent: Int,
    selected: Boolean,
    enabled: Boolean,
    modifier: Modifier,
    contentPadding: PaddingValues,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.controllerConfirm(enabled = enabled, onClick = onClick),
        contentPadding = contentPadding,
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = if (selected) colors.secondary.copy(alpha = 0.18f) else colors.surface,
            contentColor = if (selected) colors.secondary else colors.onSurface,
        ),
    ) { Text(stringResource(R.string.lsfg_flow_scale, percent)) }
}
