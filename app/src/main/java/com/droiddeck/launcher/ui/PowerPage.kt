package com.droiddeck.launcher.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.droiddeck.launcher.R
import com.droiddeck.launcher.power.AutoStatus
import com.droiddeck.launcher.power.Bias
import com.droiddeck.launcher.power.FanCurve
import com.droiddeck.launcher.power.FanMode
import com.droiddeck.launcher.power.ForeignChoice
import com.droiddeck.launcher.power.ForeignLimit
import com.droiddeck.launcher.power.PowerAccess
import com.droiddeck.launcher.power.PowerConfig
import com.droiddeck.launcher.power.PowerManager
import com.droiddeck.launcher.power.PowerMode
import com.droiddeck.launcher.power.PowerPause
import com.droiddeck.launcher.power.PowerUiState
import java.util.Locale

/** The Power page of the in-session drawer. Everything it shows comes from [PowerManager.ui]. */
@Composable
internal fun DrawerPowerPage(host: MenuHost, a: DrawerActions, track: (String) -> Modifier) {
    val context = LocalContext.current
    val ui = PowerManager.ui
    DisposableEffect(Unit) {
        PowerManager.setPageVisible(context, true)
        onDispose { PowerManager.setPageVisible(context, false) }
    }
    val hw = ui.hardware
    val config = ui.config
    val writable = hw?.supported == true && ui.access != PowerAccess.NONE
    val save: (PowerConfig) -> Unit = { PowerManager.update(context, it) }

    // REDMAGIC phones give apps no clock access, so the phone's own modes are the power control there.
    if (com.droiddeck.launcher.core.RedmagicPerformance.supported(context)) RedmagicLiveGroup(host, track("redmagic-mode"), a.onRedmagicMode)
    ManageGroup(host, ui, config, writable, a.frameGenTargetGameName, track, save)
    if (hw == null || !hw.supported || ui.access == PowerAccess.NONE) {
        NoAccessGroups(ui)
        return
    }
    if (ui.foreign.isNotEmpty() && (ui.foreignPending || config.enabled)) ForeignGroup(host, ui, track)
    if (!config.enabled) return
    ui.paused?.let { PausedGroup(it, track) }
    ModeGroup(host, ui, config, track, save)
    NowGroup(ui, config)
    if (config.mode == PowerMode.CUSTOM) CustomGroup(host, ui, config, track, save)
    FanGroup(host, ui, config, track, save)
    Text(
        stringResource(R.string.power_credits), fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
    )
}

@Composable
private fun ManageGroup(
    host: MenuHost, ui: PowerUiState, config: PowerConfig, writable: Boolean, gameName: String?, track: (String) -> Modifier,
    save: (PowerConfig) -> Unit,
) {
    val context = LocalContext.current
    val hw = ui.hardware
    val gameKnown = gameName != null
    val scope = if (ui.perGame) (gameName ?: stringResource(R.string.power_scope_this_game_unnamed)) else stringResource(R.string.power_scope_every_game)
    val detail = when {
        !writable -> stringResource(R.string.power_access_none)
        !config.enabled -> null
        ui.paused != null -> stringResource(R.string.power_status_paused)
        ui.asleep && ui.active -> stringResource(R.string.power_sleep_active)
        ui.onMenus && ui.active -> stringResource(R.string.power_menus_active)
        else -> statusText(ui.status)
    }
    SettingsGroup(stringResource(R.string.power_manage_title), key = "power-manage", detail = detail) {
        ToggleRow(
            host, "power-master", stringResource(R.string.power_master),
            when {
                !config.enabled -> stringResource(R.string.power_master_off)
                else -> stringResource(R.string.power_master_on, scope)
            },
            checked = config.enabled && writable, enabled = writable,
            chipModifier = track("power-master"),
        ) { save(config.copy(enabled = it)) }
        if (writable && gameKnown) ChoiceRow(
            host, "power-scope", stringResource(R.string.power_scope), null,
            listOf(true to stringResource(R.string.power_scope_game), false to stringResource(R.string.power_scope_all)),
            ui.perGame, chipModifier = track("power-scope"),
        ) { game -> if (game) PowerManager.update(context, config, perGame = true) else PowerManager.forgetGame(context) }
        if (writable) ToggleRow(
            host, "power-menus", stringResource(R.string.power_menus), stringResource(R.string.power_menus_hint), ui.menus,
            chipModifier = track("power-menus"),
        ) { PowerManager.setMenus(context, it) }
        if (writable) ToggleRow(
            host, "power-sleep", stringResource(R.string.power_sleep), stringResource(R.string.power_sleep_hint), ui.sleep,
            chipModifier = track("power-sleep"),
        ) { PowerManager.setSleep(context, it) }
        SettingsRow(
            stringResource(R.string.power_access),
            if (hw != null && hw.supported) stringResource(
                R.string.power_access_hint, hw.clusters.size, hw.gpu?.stepsHz?.size ?: 0,
                stringResource(if (PowerManager.ui.fanPresent) R.string.power_fan_present else R.string.power_fan_absent),
            ) else null,
        ) {
            Text(accessLabel(ui.access), fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (ui.rootOffered) SettingsRow(stringResource(R.string.power_use_root), stringResource(R.string.power_use_root_hint)) {
            DrawerOutlineButton(stringResource(R.string.power_use_root), modifier = track("power-root")) { PowerManager.allowRoot(context) }
        }
        if (writable && config.enabled) SettingsRow(stringResource(R.string.power_back_to_stock), stringResource(R.string.power_back_to_stock_hint)) {
            DrawerOutlineButton(stringResource(R.string.power_back_to_stock), modifier = track("power-stock")) { PowerManager.backToStock(context) }
        }
        if (ui.tuners.isNotEmpty()) SettingsRow(
            stringResource(R.string.power_tuners),
            stringResource(if ("PULSE" in ui.tuners) R.string.power_tuners_pulse_hint else R.string.power_tuners_hint),
        ) {
            Text(ui.tuners.joinToString(", "), fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (!config.enabled && writable) Text(
            stringResource(R.string.power_intro), fontSize = 12.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
        )
    }
}

@Composable
private fun NoAccessGroups(ui: PowerUiState) {
    SettingsGroup(stringResource(R.string.power_readonly_title), key = "power-readonly") {
        Text(
            stringResource(R.string.power_no_access_title), fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onBackground,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
        )
        Text(
            stringResource(R.string.power_no_access_hint), fontSize = 12.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 14.dp, end = 14.dp, bottom = 8.dp),
        )
        LiveRows(ui)
    }
    SettingsGroup(stringResource(R.string.power_helps_title), key = "power-helps") {
        for (id in listOf(R.string.power_helps_frame_limit, R.string.power_helps_refresh, R.string.power_helps_cores)) Text(
            stringResource(id), fontSize = 12.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
        )
    }
}

@Composable
private fun ForeignGroup(host: MenuHost, ui: PowerUiState, track: (String) -> Modifier) {
    val context = LocalContext.current
    var remember by remember { mutableStateOf(true) }
    SettingsGroup(stringResource(R.string.power_foreign_title), key = "power-foreign", pinnedOpen = ui.foreignPending) {
        if (ui.foreignPending) {
            Text(
                if (ui.tuners.isEmpty()) stringResource(R.string.power_foreign_intro)
                else stringResource(R.string.power_foreign_intro_named, ui.tuners.joinToString(" or ")), fontSize = 12.5.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
            )
            for (limit in ui.foreign) SettingsRow(foreignName(limit), stringResource(R.string.power_foreign_row, limit.shipsMhz, limit.nowMhz)) {}
            ForeignChoiceRow(R.string.power_foreign_within, R.string.power_foreign_within_hint, "power-within", track) {
                PowerManager.chooseForeign(context, ForeignChoice.WORK_WITHIN, remember)
            }
            ForeignChoiceRow(R.string.power_foreign_take, R.string.power_foreign_take_hint, "power-take", track) {
                PowerManager.chooseForeign(context, ForeignChoice.TAKE_OVER, remember)
            }
            ForeignChoiceRow(R.string.power_foreign_readonly, R.string.power_foreign_readonly_hint, "power-readonly-choice", track) {
                PowerManager.chooseForeign(context, ForeignChoice.READ_ONLY, remember)
            }
            ToggleRow(host, "power-foreign-remember", stringResource(R.string.power_foreign_remember), null, remember,
                chipModifier = track("power-foreign-remember")) { remember = it }
        } else {
            val status = when (ui.foreignChoice) {
                ForeignChoice.TAKE_OVER -> R.string.power_foreign_active_take
                ForeignChoice.READ_ONLY -> R.string.power_foreign_readonly_hint
                else -> R.string.power_foreign_active_within
            }
            SettingsRow(stringResource(status), null) {
                DrawerOutlineButton(stringResource(R.string.power_foreign_change), modifier = track("power-foreign-reset")) {
                    PowerManager.chooseForeignAgain(context)
                }
            }
        }
    }
}

@Composable
private fun ForeignChoiceRow(label: Int, hint: Int, key: String, track: (String) -> Modifier, onClick: () -> Unit) =
    SettingsRow(stringResource(label), stringResource(hint)) {
        DrawerOutlineButton(stringResource(label), modifier = track(key), onClick = onClick)
    }

@Composable
private fun PausedGroup(reason: PowerPause, track: (String) -> Modifier) {
    SettingsGroup(stringResource(R.string.power_status_paused), key = "power-paused") {
        SettingsRow(
            stringResource(if (reason == PowerPause.SOMETHING_ELSE) R.string.power_pause_other else R.string.power_pause_refused),
            stringResource(if (reason == PowerPause.SOMETHING_ELSE) R.string.power_pause_other_hint else R.string.power_pause_refused_hint),
        ) {
            DrawerOutlineButton(stringResource(R.string.power_resume), modifier = track("power-resume")) { PowerManager.resume() }
        }
    }
}

@Composable
private fun ModeGroup(host: MenuHost, ui: PowerUiState, config: PowerConfig, track: (String) -> Modifier, save: (PowerConfig) -> Unit) {
    val modes = listOf(
        "cool" to stringResource(R.string.power_mode_cool), "even" to stringResource(R.string.power_mode_even),
        "max" to stringResource(R.string.power_mode_max), "custom" to stringResource(R.string.power_mode_custom),
    )
    val selected = if (config.mode == PowerMode.CUSTOM) "custom" else config.bias.name.lowercase(Locale.ROOT)
    val hint = when (selected) {
        "cool" -> R.string.power_mode_cool_hint
        "even" -> R.string.power_mode_even_hint
        "max" -> R.string.power_mode_max_hint
        else -> R.string.power_mode_custom_hint
    }
    val targets = remember(ui.hardware) { listOf(30, 40, 45, 60, 90, 120) }
    SettingsGroup(stringResource(R.string.power_mode), key = "power-mode", detail = modes.first { it.first == selected }.second) {
        ChoiceRow(host, "power-mode", stringResource(R.string.power_mode), stringResource(hint), modes, selected,
            chipModifier = track("power-mode")) { pick ->
            save(
                when (pick) {
                    "custom" -> config.copy(mode = PowerMode.CUSTOM)
                    else -> config.copy(mode = PowerMode.AUTO, bias = Bias.valueOf(pick.uppercase(Locale.ROOT)))
                },
            )
        }
        if (config.mode == PowerMode.AUTO) ChoiceRow(
            host, "power-target", stringResource(R.string.power_target), stringResource(R.string.power_target_hint),
            targets.map { it to it.toString() }, config.targetFps.takeIf { it in targets } ?: 60,
            chipModifier = track("power-target"),
        ) { save(config.copy(targetFps = it)) }
        if (config.mode == PowerMode.AUTO) ChoiceRow(
            host, "power-battery", stringResource(R.string.power_battery_limit), stringResource(R.string.power_battery_limit_hint),
            listOf<Int?>(null, 38, 40, 42, 44).map { it to (it?.let { c -> "$c °C" } ?: stringResource(R.string.power_off)) },
            config.batteryLimitC, chipModifier = track("power-battery"),
        ) { save(config.copy(batteryLimitC = it)) }
    }
}

@Composable
private fun NowGroup(ui: PowerUiState, config: PowerConfig) {
    SettingsGroup(stringResource(R.string.power_now), key = "power-now", detail = if (ui.active) statusText(ui.status) else null) {
        LiveRows(ui)
    }
}

@Composable
private fun LiveRows(ui: PowerUiState) {
    val live = ui.live
    val unavailable = stringResource(R.string.power_unavailable)
    LiveRow(stringResource(R.string.power_live_fps), if (live.fps >= 1) String.format(Locale.ROOT, "%.0f", live.fps) else unavailable)
    LiveRow(stringResource(R.string.power_live_soc), live.displayChipC?.let { stringResource(R.string.power_celsius, it) } ?: unavailable)
    if (PowerManager.ui.fanPresent) LiveRow(
        stringResource(R.string.power_live_fan),
        live.fanPercent?.let { stringResource(R.string.power_fan_percent, it) } ?: unavailable,
    )
    live.batteryC?.let { c ->
        val temp = String.format(Locale.ROOT, "%.0f °C", c)
        val left = live.hoursLeft?.let { com.droiddeck.launcher.session.BatteryRuntimeEstimator.formatDuration(it) }
        LiveRow(stringResource(R.string.power_live_battery), if (left != null) stringResource(R.string.power_live_battery_left, temp, left) else temp)
    }
    if (live.thermalStatus >= 1) LiveRow(
        stringResource(R.string.power_live_thermal),
        stringResource(
            when (live.thermalStatus) {
                1 -> R.string.power_thermal_1
                2 -> R.string.power_thermal_2
                3 -> R.string.power_thermal_3
                else -> R.string.power_thermal_4
            },
        ),
    )
    LiveRow(
        stringResource(R.string.power_live_power),
        live.watts?.let { String.format(Locale.ROOT, "%.1f W", it) } ?: stringResource(R.string.power_live_power_plugged),
    )
    val hw = ui.hardware
    if (hw != null) for ((i, c) in hw.clusters.withIndex()) {
        val ceiling = ui.ceilings.getOrNull(i)?.let { c.stepsKhz[it.coerceIn(0, c.top)] }
            ?: ui.current?.cpu?.get(c.policy)?.maxKhz
        LiveRow(
            stringResource(R.string.power_live_cluster, i + 1),
            stringResource(
                R.string.power_live_cluster_value, ui.live.clustersMhz.getOrElse(i) { 0 },
                ceiling?.let { stringResource(R.string.power_ghz, String.format(Locale.ROOT, "%.2f", it / 1_000_000.0)) } ?: unavailable,
            ),
        )
    }
    val gpu = hw?.gpu
    if (gpu != null) {
        val index = ui.ceilings.getOrNull(hw.clusters.size)
        val mhz = if (index != null) (gpu.stepsHz[index.coerceIn(0, gpu.top)] / 1_000_000).toInt()
        else ui.current?.gpu?.let { (gpu.stepsHz[gpu.indexOf(it.maxLevel)] / 1_000_000).toInt() }
        LiveRow(stringResource(R.string.power_live_gpu), mhz?.let { stringResource(R.string.power_mhz, it) } ?: unavailable)
    }
}

@Composable
private fun LiveRow(label: String, value: String) = SettingsRow(label, null) {
    Text(value, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onBackground)
}

private fun limitsWritable(ui: PowerUiState) =
    !ui.foreignPending && ui.foreignChoice != ForeignChoice.READ_ONLY && ui.paused == null

@Composable
private fun CustomGroup(host: MenuHost, ui: PowerUiState, config: PowerConfig, track: (String) -> Modifier, save: (PowerConfig) -> Unit) {
    val hw = ui.hardware ?: return
    val labels = rememberLabels()
    val presets = listOf(100 to R.string.power_preset_stock, 85 to R.string.power_preset_light, 70 to R.string.power_preset_medium, 55 to R.string.power_preset_heavy)
        .map { (budget, label) -> budget to stringResource(label) }
    val explicit = config.clusterMax.any { it != null } || config.gpuMax != null
    val preset = if (explicit || presets.none { it.first == config.budget }) -1 else config.budget
    val live = limitsWritable(ui)
    val applied = ui.active && !ui.onMenus && !ui.asleep
    fun shown(i: Int, top: Int, saved: Int?): Int =
        (if (applied) ui.ceilings.getOrNull(i) else null) ?: saved ?: (top * config.budget / 100.0).toInt()
    SettingsGroup(stringResource(R.string.power_custom_title), key = "power-custom") {
        ChoiceRow(
            host, "power-preset", stringResource(R.string.power_preset), stringResource(R.string.power_preset_hint),
            presets + (-1 to stringResource(R.string.power_preset_custom)), preset, enabled = live, chipModifier = track("power-preset"),
        ) { if (it >= 0) save(config.copy(budget = it, clusterMax = emptyList(), gpuMax = null)) }
        if (hw.governors.size > 1) ChoiceRow(
            host, "power-governor", stringResource(R.string.power_governor), stringResource(R.string.power_governor_hint),
            listOf<String?>(null).plus(hw.governors).map { it to (it ?: stringResource(R.string.power_governor_default)) },
            config.governor, enabled = live, chipModifier = track("power-governor"),
        ) { save(config.copy(governor = it)) }
        SliderRow(
            stringResource(R.string.power_budget), stringResource(R.string.power_budget_hint), config.budget, 0..100, step = 5,
            enabled = live, format = { "$it%" }, modifier = track("power-budget"),
        ) { save(config.copy(budget = it, clusterMax = emptyList(), gpuMax = null)) }
        for ((i, c) in hw.clusters.withIndex()) {
            val value = shown(i, c.top, config.clusterMax.getOrNull(i))
            SliderRow(
                stringResource(R.string.power_cluster_max, i + 1), stringResource(R.string.power_cluster_max_hint, c.cores),
                value, 0..c.top, enabled = live, format = { labels.clock(c.stepsKhz[it] / 1000, it == c.top) },
                modifier = track("power-cmax-$i"),
            ) { v ->
                val list = MutableList(hw.clusters.size) {
                    config.clusterMax.getOrNull(it) ?: (if (applied) ui.ceilings.getOrNull(it) else null)
                }
                list[i] = v
                save(config.copy(clusterMax = list))
            }
        }
        hw.gpu?.let { g ->
            val value = shown(hw.clusters.size, g.top, config.gpuMax)
            SliderRow(
                stringResource(R.string.power_gpu_max), null, value, 0..g.top, enabled = live,
                format = { labels.clock((g.stepsHz[it] / 1_000_000).toInt(), it == g.top) }, modifier = track("power-gmax"),
            ) { save(config.copy(gpuMax = it)) }
            SliderRow(
                stringResource(R.string.power_gpu_min), stringResource(R.string.power_gpu_min_hint), config.gpuMin ?: 0, 0..g.top,
                enabled = live, format = { labels.clock((g.stepsHz[it] / 1_000_000).toInt(), false) }, modifier = track("power-gmin"),
            ) { save(config.copy(gpuMin = it.takeIf { v -> v > 0 })) }
        }
        if (ui.deviceMode != null) ChoiceRow(
            host, "power-device-mode", stringResource(R.string.power_device_mode), stringResource(R.string.power_device_mode_hint),
            listOf(
                null to stringResource(R.string.power_device_mode_leave), 0 to stringResource(R.string.power_device_mode_0),
                1 to stringResource(R.string.power_device_mode_1), 2 to stringResource(R.string.power_device_mode_2),
            ),
            config.performanceMode, enabled = live, chipModifier = track("power-device-mode"),
        ) { save(config.copy(performanceMode = it)) }
    }
}

private class Labels(
    private val ghz: String, private val mhz: String, private val stock: String, private val celsius: String, private val percent: String,
) {
    fun clock(value: Int, isStock: Boolean): String {
        val text = if (value >= 1000) String.format(Locale.ROOT, ghz, String.format(Locale.ROOT, "%.2f", value / 1000.0)) else String.format(Locale.ROOT, mhz, value)
        return if (isStock) "$text · $stock" else text
    }

    fun celsius(value: Int): String = String.format(Locale.ROOT, celsius, value)
    fun percent(value: Int): String = String.format(Locale.ROOT, percent, value)
}

@Composable
private fun rememberLabels() = Labels(
    stringResource(R.string.power_ghz), stringResource(R.string.power_mhz), stringResource(R.string.power_stock_suffix),
    stringResource(R.string.power_celsius), stringResource(R.string.power_fan_percent),
)

@Composable
private fun FanGroup(host: MenuHost, ui: PowerUiState, config: PowerConfig, track: (String) -> Modifier, save: (PowerConfig) -> Unit) {
    if (!PowerManager.ui.fanPresent) return
    val modes = listOf(
        FanMode.STOCK to stringResource(R.string.power_fan_stock), FanMode.QUIET to stringResource(R.string.power_fan_quiet),
        FanMode.SMART to stringResource(R.string.power_fan_smart), FanMode.SPORT to stringResource(R.string.power_fan_sport),
        FanMode.STEADY to stringResource(R.string.power_fan_steady), FanMode.CURVE to stringResource(R.string.power_fan_curve),
    ).filter { ui.fanScaled || it.first.vendorMode != null || it.first == FanMode.STOCK }
    // A saved Steady or Curve on a fan without a duty scale runs as Stock; show what runs, keep the saved choice.
    val fan = if (!ui.fanScaled && config.fan.vendorMode == null) FanMode.STOCK else config.fan
    val hint = when (fan) {
        FanMode.STOCK -> R.string.power_fan_stock_hint
        FanMode.QUIET, FanMode.SMART, FanMode.SPORT -> R.string.power_fan_vendor_hint
        FanMode.STEADY -> R.string.power_fan_steady_hint
        FanMode.CURVE -> R.string.power_fan_curve_hint
    }
    val labels = rememberLabels()
    SettingsGroup(stringResource(R.string.power_fan_title), key = "power-fan", detail = (modes.firstOrNull { it.first == fan } ?: modes.first()).second) {
        ChoiceRow(host, "power-fan-mode", stringResource(R.string.power_fan_mode), stringResource(hint), modes, fan,
            chipModifier = track("power-fan-mode")) { save(config.copy(fan = it)) }
        if (config.fan == FanMode.STEADY && ui.fanScaled) SliderRow(
            stringResource(R.string.power_fan_target), null, config.fanTargetC, 55..90, step = 1,
            format = { labels.celsius(it) }, modifier = track("power-fan-target"),
        ) { save(config.copy(fanTargetC = it)) }
        if (config.fan == FanMode.CURVE && ui.fanScaled) {
            FanCurveEditor(config.fanCurve, ui.live.socC, config.fanShiftC) { save(config.copy(fanCurve = it)) }
            for ((i, p) in config.fanCurve.points.withIndex()) SliderRow(
                stringResource(R.string.power_fan_point, p.first), null, p.second, 0..100, step = 5,
                format = { labels.percent(it) }, modifier = track("power-fan-point-$i"),
            ) { save(config.copy(fanCurve = config.fanCurve.with(i, it))) }
            SliderRow(
                stringResource(R.string.power_fan_shift), null, config.fanShiftC, -15..15, step = 1,
                format = { if (it > 0) "+$it °C" else "$it °C" }, modifier = track("power-fan-shift"),
            ) { save(config.copy(fanShiftC = it)) }
        }
    }
}

@Composable
private fun FanCurveEditor(curve: FanCurve, socC: Double?, shiftC: Int, onChange: (FanCurve) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    val lo = 40f
    val hi = 95f
    var width by remember { mutableStateOf(1f) }
    var height by remember { mutableStateOf(1f) }
    Canvas(
        Modifier.fillMaxWidth().height(150.dp).padding(horizontal = 14.dp, vertical = 8.dp).background(colors.surfaceVariant.copy(alpha = 0.5f))
            .pointerInput(curve) {
                var held = -1
                detectDragGestures(
                    onDragStart = { at ->
                        held = curve.points.indices.minByOrNull { i ->
                            val x = (curve.points[i].first + shiftC - lo) / (hi - lo) * size.width
                            kotlin.math.abs(x - at.x)
                        } ?: -1
                    },
                    onDragEnd = { held = -1 },
                    onDragCancel = { held = -1 },
                ) { change, _ ->
                    if (held >= 0) {
                        val duty = ((1f - change.position.y / size.height) * 100f).toInt().coerceIn(0, 100)
                        onChange(curve.with(held, (duty / 5) * 5))
                    }
                    change.consume()
                }
            },
    ) {
        width = size.width
        height = size.height
        fun x(t: Float) = (t - lo) / (hi - lo) * size.width
        fun y(d: Float) = size.height - d / 100f * size.height
        for (d in 0..100 step 25) drawLine(pal.line, Offset(0f, y(d.toFloat())), Offset(size.width, y(d.toFloat())), 1f)
        socC?.let { drawLine(Color(0xFF4CD37F), Offset(x(it.toFloat()), 0f), Offset(x(it.toFloat()), size.height), 2f) }
        val path = Path()
        curve.points.forEachIndexed { i, (t, d) ->
            val px = x(t + shiftC.toFloat())
            if (i == 0) path.moveTo(px, y(d.toFloat())) else path.lineTo(px, y(d.toFloat()))
        }
        drawPath(path, pal.signal, style = Stroke(width = 4f))
        for ((t, d) in curve.points) drawCircle(pal.signal, 9f, Offset(x(t + shiftC.toFloat()), y(d.toFloat())))
    }
}

@Composable
private fun statusText(status: AutoStatus): String = stringResource(
    when (status) {
        AutoStatus.WARMING_UP -> R.string.power_status_warming
        AutoStatus.HOLDING -> R.string.power_status_holding
        AutoStatus.RAISING -> R.string.power_status_raising
        AutoStatus.LOWERING -> R.string.power_status_lowering
        AutoStatus.UNREACHABLE -> R.string.power_status_unreachable
        AutoStatus.THERMAL -> R.string.power_status_thermal
    },
)

@Composable
private fun accessLabel(access: PowerAccess): String = stringResource(
    when (access) {
        PowerAccess.SERVICE -> R.string.power_access_service
        PowerAccess.ROOT -> R.string.power_access_root
        PowerAccess.NONE -> R.string.power_access_none
    },
)

@Composable
private fun foreignName(limit: ForeignLimit): String = when (limit.kind) {
    ForeignLimit.Kind.CPU_MAX -> stringResource(R.string.power_foreign_cpu_max, limit.cluster + 1)
    ForeignLimit.Kind.GPU_MAX -> stringResource(R.string.power_foreign_gpu_max)
}

/** The Power status for the Performance HUD's header; null while DroidDeck is not managing power. */
@Composable
internal fun powerHudLabel(): String? {
    val ui = PowerManager.ui
    if (!ui.active && ui.paused == null) return null
    val config = ui.config
    return when {
        ui.paused != null -> stringResource(R.string.power_hud_label_paused)
        config.mode == PowerMode.AUTO -> stringResource(R.string.power_hud_label_auto, config.targetFps)
        else -> stringResource(R.string.power_hud_label_custom, config.budget)
    }
}
