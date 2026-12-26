package com.droiddeck.launcher.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.droiddeck.launcher.R
import com.droiddeck.launcher.gpu.FrameGen
import com.droiddeck.launcher.gpu.Lossless
import com.droiddeck.launcher.gpu.LosslessInstall
import com.droiddeck.launcher.gpu.LsfgNpu
import com.droiddeck.launcher.gpu.NpuFgGraph
import com.droiddeck.launcher.session.SessionState
import com.droiddeck.launcher.session.UpscaleComponent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
    liveProfile: FrameGen.Profile? = null,
    installLossless: Boolean = false,
) {
    val sessionEngineAnchor = remember { FocusRequester() }
    val selectedEngine = mode.engine.takeIf { it != FrameGen.ENGINE_OFF }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var installed by remember { mutableStateOf<Lossless.State?>(null) }
    LaunchedEffect(lossless) {
        installed = null
        if (lossless.ready || !installLossless) return@LaunchedEffect
        val app = context.applicationContext
        while (true) {
            val state = withContext(Dispatchers.IO) {
                LosslessInstall.request(app)
                Lossless.state(app)
            }
            installed = state
            if (state.ready) break
            delay(3_000)
        }
    }
    @Suppress("NAME_SHADOWING") val lossless = installed ?: lossless
    val lsfgPickable = lossless.ready || installLossless
    val pickMode = onPick
    @Suppress("NAME_SHADOWING") val onPick: (FrameGen.Mode) -> Unit = {
        val picksLsfg = it.engine == FrameGen.ENGINE_LSFG && (mode.engine != FrameGen.ENGINE_LSFG || it == mode)
        if (installLossless && !lossless.ready && picksLsfg) {
            val app = context.applicationContext
            scope.launch {
                installed = withContext(Dispatchers.IO) {
                    LosslessInstall.request(app, userAsked = true)
                    Lossless.state(app)
                }
            }
        }
        if (it.engine == FrameGen.ENGINE_NPU && !NpuFgGraph.ready(context.applicationContext)) {
            NpuFgGraph.ensure(context.applicationContext)
        }
        pickMode(it.copy(npu = mode.npu, npuHudHold = mode.npuHudHold))
    }
    val need = stringResource(if (lossless.installing) R.string.lsfg_installing else R.string.lsfg_needs_steam)
    val offLabel = FrameGen.label(context, FrameGen.Mode.OFF)
    val colors = MaterialTheme.colorScheme
    var pacerEnabled by remember { mutableStateOf(FrameGen.pacerEnabled(context)) }
    var flowPercent by remember(context) { mutableStateOf(FrameGen.lsfgFlowPercent(context)) }
    var lsfgModel by remember(context) { mutableIntStateOf(FrameGen.lsfgModel(context)) }
    DisposableEffect(context) {
        val stop = FrameGen.watchLsfgSettings(context) {
            lsfgModel = FrameGen.lsfgModel(context)
            flowPercent = FrameGen.lsfgFlowPercent(context)
        }
        onDispose { stop() }
    }
    val npu = if (selectedEngine == FrameGen.ENGINE_LSFG && lsfgModel != FrameGen.LSFG_MODEL_4) {
        val live = liveProfile?.matches(gameProfileId, mode, lsfgModel) == true
        rememberLsfgNpuState(mode.npu, flowPercent, gameProfileId, live)
    } else null
    val pickFlow: (Int) -> Unit = { percent ->
        FrameGen.setLsfgFlowPercent(context, percent)
        onLsfgFlowScale()
    }
    val pickModel: (Int) -> Unit = { model ->
        FrameGen.setLsfgModel(context, model)
        onLsfgFlowScale()
    }
    val npuFgApp = context.applicationContext
    val npuFgSupported = remember { runCatching { UpscaleComponent.npuArch() != null }.getOrDefault(false) }
    val npuFgState by NpuFgGraph.state.collectAsState()
    LaunchedEffect(Unit) { NpuFgGraph.refresh(npuFgApp) }
    LaunchedEffect(selectedEngine) {
        if (selectedEngine == FrameGen.ENGINE_NPU) NpuFgGraph.ensure(npuFgApp)
    }
    LaunchedEffect(npuFgState) {
        if (selectedEngine == FrameGen.ENGINE_NPU && npuFgState is NpuFgGraph.State.Ready) onPick(mode)
    }
    val engines = buildList {
        add(FrameGen.ENGINE_LSFG to "LSFG")
        add(FrameGen.ENGINE_DDFG to "DDFG")
        add(FrameGen.ENGINE_ZEROFG to "ZeroFG")
        if (npuFgSupported || mode.engine == FrameGen.ENGINE_NPU) add(FrameGen.ENGINE_NPU to stringResource(R.string.frame_gen_engine_npu))
    }

    if (legacyButtons) {
        val options = buildList {
            add(FrameGen.Mode.OFF.copy(multiplier = mode.multiplier))
            (2..4).forEach { add(FrameGen.Mode(FrameGen.ENGINE_DDFG, it)) }
            (2..4).forEach { add(FrameGen.Mode(FrameGen.ENGINE_ZEROFG, it)) }
            (2..4).forEach { add(FrameGen.Mode(FrameGen.ENGINE_LSFG, it)) }
            FrameGen.ADAPTIVE_TARGETS.forEach { add(FrameGen.Mode(FrameGen.ENGINE_LSFG, target = it)) }
            if (npuFgSupported || mode.engine == FrameGen.ENGINE_NPU) (2..4).forEach { add(FrameGen.Mode(FrameGen.ENGINE_NPU, it)) }
        }
        Column(Modifier.fillMaxWidth().padding(start = 10.dp, end = 10.dp, bottom = 8.dp)) {
            options.forEachIndexed { index, option ->
                val selected = mode.copy(npu = false, npuHudHold = false) == option ||
                    (option.engine == FrameGen.ENGINE_OFF && selectedEngine == null)
                val enabled = option.engine != FrameGen.ENGINE_LSFG || lsfgPickable || selected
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
            LsfgSettings(mode, pickMode, flowPercent, pickFlow, lossless.ready, npu, lsfgModel, pickModel, listLayout = true)
            if (selectedEngine == FrameGen.ENGINE_LSFG && !lossless.ready) {
                Text(
                    need,
                    color = colors.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
            if (selectedEngine == FrameGen.ENGINE_NPU) NpuFgStatus(npuFgState)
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
                lossless.ready, lsfgPickable, need, focusModifier, sessionEngineAnchor, onPick,
            ) {
                if (selectedEngine == FrameGen.ENGINE_LSFG) AdaptiveControls(mode, lossless.ready, onPick)
            }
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
                        val enabled = selected || engine != FrameGen.ENGINE_LSFG || lsfgPickable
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
                        selectedEngine == engine || engine != FrameGen.ENGINE_LSFG || lsfgPickable
                    }
                    engines.forEachIndexed { index, (engine, label) ->
                        val selected = selectedEngine == engine
                        val enabled = selected || engine != FrameGen.ENGINE_LSFG || lsfgPickable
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
            if (selectedEngine == FrameGen.ENGINE_LSFG) {
                AdaptiveFlow(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                    AdaptiveControls(mode, lossless.ready, onPick)
                }
            }
        }

        val adaptive = selectedEngine == FrameGen.ENGINE_LSFG && mode.target > 0
        val multiplierEnabled = mode.engine != FrameGen.ENGINE_LSFG || lossless.ready
        if (!adaptive && listLayout) {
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
        } else if (!adaptive) {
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

        if (selectedEngine == FrameGen.ENGINE_ZEROFG) {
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
        }

        if (selectedEngine == FrameGen.ENGINE_LSFG) {
            LsfgSettings(mode, pickMode, flowPercent, pickFlow, lossless.ready, npu, lsfgModel, pickModel, listLayout, sessionHost)
        }
        if (selectedEngine == FrameGen.ENGINE_NPU) NpuFgStatus(npuFgState)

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
private fun NpuFgStatus(state: NpuFgGraph.State) {
    val text = when (state) {
        NpuFgGraph.State.Ready -> return
        is NpuFgGraph.State.Downloading -> stringResource(R.string.npu_fg_downloading, (state.progress * 100).toInt())
        is NpuFgGraph.State.Failed -> stringResource(R.string.npu_fg_failed)
        NpuFgGraph.State.Missing -> stringResource(R.string.npu_fg_missing)
    }
    Text(
        text,
        color = if (state is NpuFgGraph.State.Failed) LocalPalette.current.warning
        else MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.padding(top = 6.dp),
    )
}

@Composable
private fun LsfgModelRow(model: Int, losslessReady: Boolean, onPick: (Int) -> Unit) {
    val context = LocalContext.current
    var cacheChanges by remember { mutableIntStateOf(0) }
    DisposableEffect(Unit) {
        val stop = Lossless.watchCache(context.applicationContext) { cacheChanges++ }
        onDispose { stop() }
    }
    var available by remember(losslessReady) { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(losslessReady, cacheChanges) {
        available = withContext(Dispatchers.IO) { Lossless.hasLsfg4(context.applicationContext) }
    }
    val on = model == FrameGen.LSFG_MODEL_4
    val title = stringResource(R.string.lsfg_model_title)
    val hint = stringResource(if (available == false && losslessReady) R.string.lsfg_model_needs_update else R.string.lsfg_model_hint)
    SettingsRow(title, hint) {
        ToggleSwitch(
            on, enabled = available == true || on, label = title,
            modifier = Modifier.testTag("setting-lsfg-model"),
        ) { checked -> onPick(if (checked) FrameGen.LSFG_MODEL_4 else FrameGen.LSFG_MODEL_31) }
    }
}

@Composable
private fun rememberLsfgNpuState(on: Boolean, percent: Int, game: String?, live: Boolean): LsfgNpu.State {
    val app = LocalContext.current.applicationContext
    val liveFlow = if (live && on) percent else 0
    var current by remember(on, liveFlow, game) { mutableStateOf(LsfgNpu.State.NONE) }
    LaunchedEffect(on, liveFlow, game) {
        var poll = LsfgNpu.Poll(liveFlow)
        while (true) {
            poll.next(app) { flow ->
                // Clear the live warning before a potentially slow DSP capability check.
                if (flow != liveFlow) current = poll.current
                withContext(Dispatchers.IO) { LsfgNpu.check(app, flow) }
            }
            if (poll.generation != LsfgNpu.reportGeneration) poll = LsfgNpu.Poll(liveFlow)
            current = poll.current
            if (poll.finished) break
            delay(1000)
        }
    }
    return current
}

@Composable
internal fun LsfgSettings(
    mode: FrameGen.Mode,
    onPick: (FrameGen.Mode) -> Unit,
    flowPercent: Int,
    pickFlow: (Int) -> Unit,
    enabled: Boolean,
    npu: LsfgNpu.State?,
    model: Int,
    pickModel: (Int) -> Unit,
    listLayout: Boolean = false,
    sessionHost: MenuHost? = null,
) {
    if (mode.engine == FrameGen.ENGINE_LSFG && model == FrameGen.LSFG_MODEL_4) {
        LsfgModelRow(model, enabled, pickModel)
        return
    }
    val colors = MaterialTheme.colorScheme
    val memory = mode.npu && enabled && npu?.status == LsfgNpu.FLOW_MEMORY
    val suggested = if (memory) LsfgNpu.lowerFlow(flowPercent) else null
    @Composable fun ScaleButton(percent: Int, modifier: Modifier) {
        val selected = percent == flowPercent
        val pick = { pickFlow(percent) }
        OutlinedButton(
            onClick = pick,
            enabled = enabled,
            modifier = modifier.controllerConfirm(enabled = enabled, onClick = pick).frameGenFocus(sessionHost),
            contentPadding = PaddingValues(horizontal = if (listLayout) 12.dp else 8.dp, vertical = 8.dp),
            border = if (percent == suggested) BorderStroke(1.dp, LocalPalette.current.warning)
                else ButtonDefaults.outlinedButtonBorder,
            colors = ButtonDefaults.outlinedButtonColors(
                containerColor = if (selected) colors.secondary.copy(alpha = 0.18f) else colors.surface,
                contentColor = if (selected) colors.secondary else colors.onSurface,
            ),
        ) { Text(stringResource(R.string.lsfg_flow_scale, percent)) }
    }
    if (listLayout) {
        Column(Modifier.fillMaxWidth().padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            FrameGen.LSFG_FLOW_PERCENTS.forEach { ScaleButton(it, Modifier.fillMaxWidth()) }
        }
    } else {
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FrameGen.LSFG_FLOW_PERCENTS.forEach { ScaleButton(it, Modifier.weight(1f)) }
        }
    }
    Text(
        stringResource(R.string.lsfg_flow_scale_hint),
        color = colors.onSurfaceVariant,
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.padding(top = 6.dp),
    )
    if (mode.engine == FrameGen.ENGINE_LSFG) LsfgModelRow(model, enabled, pickModel)
    if (npu == null) return
    val context = LocalContext.current
    val title = stringResource(R.string.lsfg_npu_title)
    val reason = LsfgNpu.blocked(context, npu)
    val hint = when {
        suggested != null -> stringResource(R.string.lsfg_npu_lower_flow, suggested)
        memory -> stringResource(R.string.lsfg_npu_lower_resolution)
        else -> reason ?: stringResource(R.string.lsfg_npu_hint)
    }
    SettingsRow(title, hint) {
        ToggleSwitch(
            mode.npu, enabled = reason == null || mode.npu, label = title,
            modifier = Modifier.testTag("setting-lsfg-npu"),
        ) { on -> onPick(mode.copy(npu = on)) }
    }
    if (mode.npu) {
        val hudTitle = stringResource(R.string.lsfg_npu_hud_hold_title)
        SettingsRow(hudTitle, stringResource(R.string.lsfg_npu_hud_hold_hint)) {
            ToggleSwitch(
                mode.npuHudHold, enabled = reason == null || mode.npuHudHold, label = hudTitle,
                modifier = Modifier.testTag("setting-lsfg-npu-hud-hold"),
            ) { on -> onPick(mode.copy(npuHudHold = on)) }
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
    lsfgPickable: Boolean,
    losslessNote: String,
    focusModifier: Modifier,
    anchor: FocusRequester,
    onPick: (FrameGen.Mode) -> Unit,
    trailing: @Composable () -> Unit = {},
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
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    Column(
        Modifier.searchTarget(label).fillMaxWidth()
            .background(if (open) pal.signal.copy(alpha = 0.10f) else Color.Transparent)
            .padding(horizontal = 10.dp, vertical = 6.dp),
    ) {
        AdaptiveFlow(Modifier.fillMaxWidth()) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(label, fontSize = 13.sp, lineHeight = 16.sp, fontWeight = FontWeight.SemiBold, color = colors.onBackground)
                CompositionLocalProvider(LocalChipMinWidth provides 0.dp) {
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
            }
            if (!open) trailing()
        }
        if (blockedSelection && !open) {
            Text(losslessNote, fontSize = 11.sp, lineHeight = 14.sp, color = colors.onSurfaceVariant, modifier = Modifier.padding(top = 2.dp))
        }
    }
    Box(Modifier.fillMaxWidth().height(1.dp).background(pal.line))
    if (open) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp).controllerBack(close)) {
            options.forEach { (engine, text) ->
                val selected = engine == mode.engine
                val awaitingInstall = engine == FrameGen.ENGINE_LSFG && !losslessReady
                val enabled = selected || engine != FrameGen.ENGINE_LSFG || lsfgPickable
                MenuItem(
                    label = text, checked = selected, enabled = enabled,
                    detail = losslessNote.takeIf { awaitingInstall },
                    focusRequester = selectedOption.takeIf { engine == initial },
                    modifier = Modifier.heightIn(min = 48.dp).testTag("framegen-engine:$engine"),
                ) {
                    close()
                    if (!selected || (awaitingInstall && lsfgPickable)) {
                        onPick(when {
                            selected -> mode
                            engine == FrameGen.ENGINE_OFF -> FrameGen.Mode.OFF.copy(multiplier = mode.multiplier)
                            else -> FrameGen.Mode(engine, mode.multiplier.coerceIn(2, 4))
                        })
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AdaptiveFlow(modifier: Modifier, content: @Composable () -> Unit) {
    FlowRow(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) { content() }
}

@Composable
private fun AdaptiveControls(mode: FrameGen.Mode, losslessReady: Boolean, onPick: (FrameGen.Mode) -> Unit) {
    val label = stringResource(R.string.frame_gen_adaptive)
    val on = mode.target > 0
    val panelHz = LocalView.current.display?.mode?.refreshRate ?: 60f
    val colors = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, fontSize = 13.sp, lineHeight = 16.sp, fontWeight = FontWeight.SemiBold, color = colors.onBackground)
        ToggleSwitch(on, enabled = losslessReady || on, label = label, modifier = Modifier.testTag("framegen-adaptive")) { checked ->
            onPick(
                if (checked) FrameGen.Mode(FrameGen.ENGINE_LSFG, target = adaptiveTarget(if (SessionState.running) SessionState.refreshHz else panelHz))
                else FrameGen.Mode(FrameGen.ENGINE_LSFG, multiplier = 2)
            )
        }
    }
    if (on) {
        val segment = maxOf(48.dp, (16f + 26f * LocalDensity.current.fontScale).dp)
        val targets = FrameGen.ADAPTIVE_TARGETS.sorted()
        SegmentedTabs(
            targets.map { it to it.toString() }, mode.target,
            modifier = Modifier.width(segment * targets.size + 8.dp).testTag("framegen-adaptive-targets"),
            tabModifier = { Modifier.testTag("framegen-target:$it") },
            enabled = losslessReady,
        ) { target -> if (target != mode.target) onPick(FrameGen.Mode(FrameGen.ENGINE_LSFG, target = target)) }
    }
}

internal fun adaptiveTarget(refreshHz: Float): Int {
    val targets = FrameGen.ADAPTIVE_TARGETS.sortedDescending()
    return targets.firstOrNull { it <= refreshHz + 0.5f } ?: targets.last()
}
