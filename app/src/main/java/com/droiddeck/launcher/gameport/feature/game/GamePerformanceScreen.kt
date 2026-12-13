package com.droiddeck.launcher.gameport.feature.game

import com.droiddeck.launcher.R

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): feature/game/app/gameport/feature/game/GamePerformanceScreen.kt

import androidx.compose.foundation.layout.Arrangement
import com.droiddeck.launcher.gameport.core.settings.DisplayRates
import com.droiddeck.launcher.gameport.core.designsystem.BackdropDialog
import androidx.compose.material3.Button
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import com.droiddeck.launcher.gameport.core.designsystem.GlassButton
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Spacer
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Delete
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.clip
import androidx.compose.material3.OutlinedIconButton
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.border
import androidx.compose.foundation.background
import androidx.compose.foundation.BorderStroke
import com.droiddeck.launcher.gameport.core.designsystem.CompatOrange
import com.droiddeck.launcher.gameport.core.designsystem.glass
import com.droiddeck.launcher.gameport.core.designsystem.PerformanceOrange
import com.droiddeck.launcher.gameport.core.designsystem.PerformanceViolet
import androidx.compose.material.icons.filled.AspectRatio
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Memory
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.Alignment
import androidx.compose.material3.Text
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Deblur
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.droiddeck.launcher.gameport.di.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.droiddeck.launcher.gameport.core.designsystem.PageHeader
import com.droiddeck.launcher.gameport.core.designsystem.PerformanceTeal
import com.droiddeck.launcher.gameport.core.model.GameSettings
import com.droiddeck.launcher.gameport.core.model.PerformanceTuning
import com.droiddeck.launcher.gameport.core.settings.EyeSides
import com.droiddeck.launcher.gameport.core.settings.OptimizerState

/**
 * What the player asks of the device's graphics for one game: the size of the image the game draws, the frame rate, and how much the processor and the graphics chip may work.
 * Every choice starts on the one that leaves things as they are, and applies the next time the game starts.
 */
@Composable
fun GamePerformanceScreen(onBack: () -> Unit, viewModel: GamePerformanceViewModel = hiltViewModel()) {
    val settings by viewModel.gameSettings.collectAsStateWithLifecycle()
    val gameName by viewModel.gameName.collectAsStateWithLifecycle()
    val refreshNeedsPatch by viewModel.refreshNeedsPatch.collectAsStateWithLifecycle()
    val refreshOutcome by viewModel.refreshOutcome.collectAsStateWithLifecycle()
    val lastRun by viewModel.lastRun.collectAsStateWithLifecycle()
    val resolutionNotice by viewModel.resolutionNotice.collectAsStateWithLifecycle()
    val defaults by viewModel.defaults.collectAsStateWithLifecycle()
    val sharpeningStopped by viewModel.sharpeningStopped.collectAsStateWithLifecycle()
    val sharpeningUnavailable by viewModel.sharpeningUnavailable.collectAsStateWithLifecycle()
    GamePerformanceContent(
        settings, gameName, viewModel.eyeSides, viewModel.optimizerState, viewModel.refreshRates, viewModel.displayRates, refreshNeedsPatch, viewModel::onPatchAgain, onBack,
        viewModel::onResolutionChosen, viewModel::onRefreshRateChosen, viewModel::onCpuLevelChosen, viewModel::onGpuLevelChosen, refreshOutcome, lastRun,
                resolutionNotice = resolutionNotice, resolutionCarried = viewModel.resolutionCarried, onResolutionNoticeSeen = viewModel::onResolutionNoticeSeen,
        defaults = defaults, platformId = viewModel.platformId, sharpeningStopped = sharpeningStopped, sharpeningUnavailable = sharpeningUnavailable, onSharpeningForced = viewModel::onSharpeningForced, onSharpenArea = viewModel::onSharpenArea, onSharpeningChosen = viewModel::onSharpeningChosen,
    )
}

@Composable
internal fun GamePerformanceContent(
    settings: GameSettings,
    gameName: String,
    eyeSides: EyeSides,
    optimizerState: OptimizerState,
    refreshRates: List<Int>,
    displayRates: DisplayRates,
    refreshNeedsPatch: Boolean,
    onPatchAgain: () -> Unit,
    onBack: () -> Unit,
    onResolutionChosen: (Int) -> Unit,
    onRefreshRateChosen: (Int, Int?) -> Unit,
    onCpuLevelChosen: (Int) -> Unit,
    onGpuLevelChosen: (Int) -> Unit,
    refreshOutcome: com.droiddeck.launcher.gameport.core.model.RefreshOutcome? = null,
    lastRun: LastRun? = null,
    resolutionNotice: Boolean = false,
    resolutionCarried: ResolutionCarried? = null,
    onResolutionNoticeSeen: () -> Unit = {},
    defaults: com.droiddeck.launcher.gameport.core.model.PlayerDefaults = com.droiddeck.launcher.gameport.core.model.PlayerDefaults(),
    platformId: String? = null,
    sharpeningStopped: Boolean = false,
    sharpeningUnavailable: Boolean = false,
    onSharpeningForced: (Boolean) -> Unit = {},
    onSharpenArea: (Int?) -> Unit = {},
    onSharpeningChosen: (com.droiddeck.launcher.gameport.core.model.Sharpness?) -> Unit = {},
) {
    val performance = PerformanceTuning
    var pendingRate by remember { mutableStateOf<Int?>(null) }
    pendingRate?.let { rate ->
        val at = displayRates.lowerResolutionAt(rate)
        val best = displayRates.best
        if (at != null && best != null) {
            // The image size held to what the mode shows: lowered now when it is above, and the slider then stops there.
            val cap = PerformanceTuning.capForMode(at, eyeSides.screen)
            val now = currentPercent(settings.resolutionPercent, eyeSides, lastRun?.stats?.ownImage)
            val lowered = cap?.takeIf { now > it }
            BackdropDialog(
                onDismissRequest = { pendingRate = null },
                title = { Text(stringResource(R.string.gp_gameperf_refresh_lower_title, rate)) },
                text = {
                    Text(
                        if (lowered != null) stringResource(R.string.gp_gameperf_refresh_lower_text_cap, rate, at.first, at.second, best.first, best.second, lowered)
                        else stringResource(R.string.gp_gameperf_refresh_lower_text, rate, at.first, at.second, best.first, best.second),
                    )
                },
                confirmButton = { Button(onClick = { onRefreshRateChosen(rate, lowered); pendingRate = null }) { Text(stringResource(R.string.gp_gameperf_refresh_lower_confirm, rate)) } },
                dismissButton = { GlassButton(onClick = { pendingRate = null }) { Text(stringResource(R.string.gp_gameperf_refresh_lower_cancel)) } },
            )
        }
    }
    val levelLabels = listOf(R.string.gp_gamecompat_mode_auto, R.string.gp_gameperf_level_saving, R.string.gp_gameperf_level_low, R.string.gp_gameperf_level_high, R.string.gp_gameperf_level_boost).map { stringResource(it) }
    Scaffold { padding ->
        Column(Modifier.fillMaxSize().padding(padding).padding(horizontal = 32.dp)) {
            PageHeader(onBack, stringResource(R.string.gp_gameperf_title), gameName) {
                Icon(Icons.Filled.Speed, contentDescription = null, tint = com.droiddeck.launcher.gameport.core.designsystem.KindBlue, modifier = Modifier.size(52.dp))
            }
            // The page keeps a margin at its bottom like the one at its top.
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                // What the last run of the game made of these choices comes first.
                lastRun?.let { LastRunPerformanceRow(it, Modifier.fillMaxWidth()) }
                // The sharpening is not something an optimizer sets: it stays whatever sets the rest.
                if (com.droiddeck.launcher.gameport.core.model.Sharpening.offeredOn(platformId)) {
                    val asked = (settings.sharpening ?: defaults.sharpening) != com.droiddeck.launcher.gameport.core.model.Sharpness.OFF
                    val own = asked && com.droiddeck.launcher.gameport.core.model.Sharpening.byGamePort(platformId)
                    // What only GamePort's own sharpening has stays inside the card of the sharpening.
                    SharpnessChoice(settings.sharpening, defaults.sharpening, platformId, onSharpeningChosen, extra = if (!own) null else { {
                        // GamePort stops its sharpening in a game it slows down; the player may keep it all the same.
                        if (sharpeningUnavailable) {
                            Text(stringResource(R.string.gp_gameperf_sharpening_unavailable), color = CompatOrange, style = MaterialTheme.typography.bodySmall)
                        } else {
                            com.droiddeck.launcher.gameport.core.designsystem.PercentSlider(
                                title = stringResource(R.string.gp_gameperf_sharpening_area),
                                percent = settings.sharpenArea ?: defaults.sharpenArea,
                                range = com.droiddeck.launcher.gameport.core.model.Sharpening.AREA_RANGE,
                                onChosen = { onSharpenArea(com.droiddeck.launcher.gameport.core.model.Sharpening.area(it).takeIf { area -> area != defaults.sharpenArea }) },
                                color = com.droiddeck.launcher.gameport.core.designsystem.SharpnessPink,
                            )
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                Column(Modifier.weight(1f)) {
                                    Text(stringResource(R.string.gp_gameperf_sharpening_force), style = MaterialTheme.typography.bodyMedium)
                                    Text(stringResource(R.string.gp_gameperf_sharpening_force_legend), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                                }
                                androidx.compose.material3.Switch(checked = settings.sharpeningForced, onCheckedChange = onSharpeningForced)
                            }
                            if (sharpeningStopped && !settings.sharpeningForced) Text(stringResource(R.string.gp_gameperf_sharpening_stopped), color = CompatOrange, style = MaterialTheme.typography.bodySmall)
                        }
                    } })
                }
                if (optimizerState != OptimizerState.NONE) {
                    // Something else sets the graphics of this game: its choices are the ones that count, and these would only be a second setting.
                    OptimizerNotice(optimizerState)
                    return@Column
                }
                // At a rate that only comes with a smaller picture, the slider stops at the largest image that picture can show.
                val resolutionCap = settings.refreshRate.takeIf { it != 0 }?.let { displayRates.lowerResolutionAt(it) }?.let { PerformanceTuning.capForMode(it, eyeSides.screen) }
                if (resolutionNotice && settings.resolutionPercent != PerformanceTuning.DEFAULT_RESOLUTION) ResolutionChangedNotice(resolutionCarried, onResolutionNoticeSeen)
                ResolutionBox(settings.resolutionPercent, eyeSides, onResolutionChosen, resolutionCap, settings.refreshRate, lastRun)
                ChoiceBox(
                    title = stringResource(R.string.gp_gameperf_refresh),
                    legend = stringResource(R.string.gp_gameperf_refresh_legend),
                    labels = refreshRates.map { if (it == 0) stringResource(R.string.gp_gameperf_refresh_game) else "$it Hz" },
                    selected = refreshRates.indexOf(settings.refreshRate).coerceAtLeast(0),
                    onSelect = {
                        // A rate that only comes with a smaller picture than the screen's own is confirmed first.
                        val rate = refreshRates[it]
                        if (rate != 0 && displayRates.lowerResolutionAt(rate) != null) pendingRate = rate else onRefreshRateChosen(rate, null)
                    },
                    accent = PerformanceTeal,
                    fitLabels = true,
                    icon = Icons.Filled.Speed,
                    iconTint = com.droiddeck.launcher.gameport.core.designsystem.PerformanceGreen,
                )
                refreshOutcome?.let { RefreshOutcomeNotice(it) }
                if (refreshNeedsPatch) PatchAgainRow(onPatchAgain)
                ChoiceBox(
                    title = stringResource(R.string.gp_gameperf_cpu_level),
                    legend = stringResource(R.string.gp_gameperf_cpu_level_legend),
                    labels = levelLabels,
                    selected = performance.LEVELS.indexOf(settings.cpuLevel).coerceAtLeast(0),
                    onSelect = { onCpuLevelChosen(performance.LEVELS[it]) },
                    accent = PerformanceTeal,
                    icon = Icons.Filled.Memory,
                )
                ChoiceBox(
                    title = stringResource(R.string.gp_gameperf_gpu_level),
                    legend = stringResource(R.string.gp_gameperf_gpu_level_legend),
                    labels = levelLabels,
                    selected = performance.LEVELS.indexOf(settings.gpuLevel).coerceAtLeast(0),
                    onSelect = { onGpuLevelChosen(performance.LEVELS[it]) },
                    accent = PerformanceTeal,
                    icon = Icons.Filled.GraphicEq,
                )
            }
        }
    }
}

/** The amber of the mark that shows the default on the slider. */
private val DefaultMark = Color(0xFFFFC107)

/**
 * The image size, in two modes. Default asks for no size at all: the game draws what it draws, and the page says so and shows no size. Custom is a slider from 70 % of the screen's resolution for one eye to the largest step that fits (see [PerformanceTuning.maxPercent]): the
 * size chosen is the size drawn. Under them, the screen's resolution and the one of the image, and in orange what the last session showed when the game drew another size than chosen.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ResolutionBox(percent: Int, eyeSides: EyeSides, onChosen: (Int) -> Unit, cap: Int? = null, rate: Int = 0, lastRun: LastRun? = null) {
    val custom = percent != PerformanceTuning.DEFAULT_RESOLUTION
    val screen = eyeSides.screen
    val shown = if (custom) screen?.let { PerformanceTuning.scaledSizes(it.first, it.second, percent) } else null
    val min = PerformanceTuning.MIN_RESOLUTION.toFloat()
    val maxStep = minOf(cap ?: PerformanceTuning.MAX_RESOLUTION, PerformanceTuning.maxPercent(screen))
    val max = maxStep.toFloat()
    Column(
        Modifier.fillMaxWidth().glass(RoundedCornerShape(16.dp)).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(Icons.Filled.AspectRatio, contentDescription = null, tint = com.droiddeck.launcher.gameport.core.designsystem.KindBlue, modifier = Modifier.size(22.dp))
            Text(stringResource(R.string.gp_gameperf_resolution), style = MaterialTheme.typography.titleMedium)
        }
        Text(
            if (screen != null) stringResource(R.string.gp_gameperf_resolution_legend, PerformanceTuning.CUSTOM_START, screen.first, screen.second)
            else stringResource(R.string.gp_gameperf_resolution_legend_no_screen, PerformanceTuning.CUSTOM_START),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            FilterChip(selected = !custom, onClick = { if (custom) onChosen(PerformanceTuning.DEFAULT_RESOLUTION) }, label = { Text(stringResource(R.string.gp_gameperf_resolution_default)) })
            FilterChip(
                selected = custom,
                onClick = { if (!custom) onChosen(minOf(PerformanceTuning.CUSTOM_START, maxStep)) },
                label = { Text(stringResource(R.string.gp_gameperf_resolution_custom)) },
            )
        }
        if (custom) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Slider(
                    value = percent.toFloat().coerceIn(min, max),
                    // The value goes to the nearest step of 5 %.
                    onValueChange = { onChosen(PerformanceTuning.sliderChoice(it, max.toInt())) },
                    valueRange = min..max,
                    modifier = Modifier.weight(1f),
                    colors = SliderDefaults.colors(
                        thumbColor = com.droiddeck.launcher.gameport.core.designsystem.KindBlue,
                        activeTrackColor = com.droiddeck.launcher.gameport.core.designsystem.KindBlue,
                        inactiveTrackColor = Color.White.copy(alpha = 0.25f),
                    ),
                )
                Text("$percent %", style = MaterialTheme.typography.titleMedium, modifier = Modifier.widthIn(min = 72.dp))
            }
        } else {
            Text(stringResource(R.string.gp_gameperf_resolution_default_note), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
        // Sizes are only shown for a size chosen: with the default none is asked, and none is told.
        if (custom) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                SizeTile(Modifier.weight(1f), stringResource(R.string.gp_gameperf_resolution_screen), screen, emphasised = false)
                Icon(Icons.AutoMirrored.Filled.ArrowForward, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
                SizeTile(Modifier.weight(1f), stringResource(R.string.gp_gameperf_resolution_shown), shown, emphasised = true)
            }
            Text(stringResource(R.string.gp_gameperf_resolution_per_eye), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelSmall)
        }
        if (cap != null) Text(stringResource(R.string.gp_gameperf_resolution_capped, rate, cap), color = CompatOrange, style = MaterialTheme.typography.bodySmall)
        // Only on a fact: the last session, with the same size chosen as now, drew another one.
        lastRun?.drewOther?.takeIf { custom && it.second == shown }?.let { (drawn, chosen) ->
            Text(stringResource(R.string.gp_gameperf_resolution_drew_other, drawn.first, drawn.second, chosen.first, chosen.second), color = CompatOrange, style = MaterialTheme.typography.bodySmall)
        }
    }
}

/**
 * The image size now, as a percentage of the screen's: the choice, or with the default the size the game drew by itself in its last measured session ([own]), or the size the
 * system recommends when that was never measured (only to judge whether a smaller screen mode needs a smaller image, never shown as a size drawn).
 */
private fun currentPercent(percent: Int, eyeSides: EyeSides, own: Pair<Int, Int>?): Int {
    if (percent != PerformanceTuning.DEFAULT_RESOLUTION) return percent
    val screen = eyeSides.screen ?: return 100
    val width = own?.first ?: eyeSides.recommended?.first ?: return 100
    return width * 100 / screen.first
}

/** A size in pixels under its name: the screen's quiet, the image drawn lit with the amber; [missing] in place of a size that is not known. */
@Composable
private fun SizeTile(modifier: Modifier, label: String, size: Pair<Int, Int>?, emphasised: Boolean, missing: String = "—") {
    val shape = RoundedCornerShape(12.dp)
    Column(
        modifier.clip(shape)
            .background(if (emphasised) DefaultMark.copy(alpha = 0.12f) else Color.White.copy(alpha = 0.06f))
            .border(1.dp, if (emphasised) DefaultMark.copy(alpha = 0.6f) else Color.White.copy(alpha = 0.16f), shape)
            .padding(horizontal = 12.dp, vertical = 3.dp),
    ) {
        Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelSmall)
        Text(size?.let { "${it.first} × ${it.second}" } ?: missing, color = if (emphasised) DefaultMark else MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.titleSmall)
    }
}

/** Something else sets the graphics of this game: it takes over, and nothing here would be applied. */
/** The frame rate chosen did not apply in the last run: the device refused it, the game sets its own, or the frames came at another rate. Doubts are told in orange under the option. */
@Composable
private fun RefreshOutcomeNotice(outcome: com.droiddeck.launcher.gameport.core.model.RefreshOutcome) {
    val text = when (outcome.verdict) {
        com.droiddeck.launcher.gameport.core.model.RefreshOutcome.Verdict.REFUSED -> stringResource(R.string.gp_gameperf_refresh_refused, outcome.asked)
        com.droiddeck.launcher.gameport.core.model.RefreshOutcome.Verdict.GAME_OWN -> stringResource(R.string.gp_gameperf_refresh_game_own, outcome.gameAsked)
        com.droiddeck.launcher.gameport.core.model.RefreshOutcome.Verdict.NOT_KEPT -> stringResource(R.string.gp_gameperf_refresh_not_kept, outcome.asked, outcome.observed)
        else -> return
    }
    Row(
        Modifier.fillMaxWidth().glass(RoundedCornerShape(16.dp)).padding(horizontal = 16.dp, vertical = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Icon(Icons.Filled.Info, contentDescription = null, tint = CompatOrange, modifier = Modifier.size(24.dp))
        Text(text, color = CompatOrange, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun OptimizerNotice(state: OptimizerState) {
    Row(
        Modifier.fillMaxWidth().glass(RoundedCornerShape(16.dp)).padding(horizontal = 16.dp, vertical = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Icon(Icons.Filled.Info, contentDescription = null, tint = CompatOrange, modifier = Modifier.size(24.dp))
        Text(
            stringResource(if (state == OptimizerState.APP) R.string.gp_gameperf_optimizer else R.string.gp_gameperf_optimizer_properties),
            color = CompatOrange,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

/** A frame rate is chosen on a Quest and the game has to be patched again for the runtime to offer it: the reason, and the button that does it. */
@Composable
private fun PatchAgainRow(onPatchAgain: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().glass(RoundedCornerShape(16.dp)).padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Top) {
            Icon(Icons.Filled.Info, contentDescription = null, tint = CompatOrange, modifier = Modifier.size(24.dp))
            Text(stringResource(R.string.gp_gameperf_refresh_patch), color = CompatOrange, style = MaterialTheme.typography.bodyMedium)
        }
        GlassButton(onClick = onPatchAgain) {
            Icon(Icons.Filled.Build, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.gp_gameperf_refresh_patch_action))
        }
    }
}

/** Said once for a size chosen with an earlier version: what the size means now, and the button that closes the card. */
@Composable
private fun ResolutionChangedNotice(carried: ResolutionCarried?, onSeen: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().glass(RoundedCornerShape(16.dp)).padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Top) {
            Icon(Icons.Filled.Info, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(22.dp))
            Text(
                if (carried == null) stringResource(R.string.gp_gameperf_resolution_changed)
                else stringResource(R.string.gp_gameperf_resolution_carried, carried.drawn.first, carried.drawn.second, carried.fromPercent, carried.asked.first, carried.asked.second, carried.toPercent, carried.now.first, carried.now.second),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        GlassButton(onClick = onSeen) {
            Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.gp_gameperf_resolution_changed_ok))
        }
    }
}


/** The sharpening of a game among the levels this device offers. Picking the level of GamePort's settings keeps the game following them. */
@Composable
internal fun SharpnessChoice(
    chosen: com.droiddeck.launcher.gameport.core.model.Sharpness?,
    default: com.droiddeck.launcher.gameport.core.model.Sharpness,
    platformId: String?,
    onChosen: (com.droiddeck.launcher.gameport.core.model.Sharpness?) -> Unit,
    extra: (@Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit)? = null,
) {
    val sharpening = com.droiddeck.launcher.gameport.core.model.Sharpening
    val own = sharpening.byGamePort(platformId)
    val levels = sharpening.offered(platformId)
    val names = levels.associateWith { stringResource(sharpnessName(it, own)) }
    val general = sharpening.shown(default, platformId)
    ChoiceBox(
        title = stringResource(R.string.gp_gameperf_sharpening),
        legend = stringResource(if (own) R.string.gp_gameperf_sharpening_legend_centre else R.string.gp_gameperf_sharpening_legend),
        labels = levels.map { names.getValue(it) },
        selected = levels.indexOf(chosen?.let { sharpening.shown(it, platformId) } ?: general),
        onSelect = { onChosen(levels[it].takeIf { level -> level != general }) },
        extra = extra,
        // The levels stand next to the name: the card stays short.
        onTitleLine = true,
        accent = PerformanceTeal,
        fitLabels = true,
        icon = Icons.Filled.Deblur,
        iconTint = com.droiddeck.launcher.gameport.core.designsystem.SharpnessPink,
    )
}

private fun sharpnessName(level: com.droiddeck.launcher.gameport.core.model.Sharpness, own: Boolean): Int = when (level) {
    com.droiddeck.launcher.gameport.core.model.Sharpness.OFF -> R.string.gp_gameperf_filter_off
    com.droiddeck.launcher.gameport.core.model.Sharpness.LOW -> R.string.gp_gameperf_sharpness_low
    com.droiddeck.launcher.gameport.core.model.Sharpness.MEDIUM -> if (own) R.string.gp_gameperf_sharpness_medium else R.string.gp_gameperf_filter_on
    com.droiddeck.launcher.gameport.core.model.Sharpness.HIGH -> R.string.gp_gameperf_sharpness_high
}
