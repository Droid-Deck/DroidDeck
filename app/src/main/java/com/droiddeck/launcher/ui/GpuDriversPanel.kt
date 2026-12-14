package com.droiddeck.launcher.ui

import com.droiddeck.launcher.R
import androidx.compose.foundation.focusGroup
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.geometry.Rect
import androidx.compose.foundation.focusable
import androidx.compose.ui.focus.focusProperties
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.icons.outlined.Monitor
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.SportsEsports
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.DesktopWindows
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.foundation.layout.ColumnScope
import com.droiddeck.launcher.session.ComponentUpdater
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import com.droiddeck.launcher.gpu.DeviceInfo
import com.droiddeck.launcher.session.SessionPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.Tune
import com.droiddeck.launcher.ui.GlideDropdownMenu as DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.focus.onFocusChanged
import kotlinx.coroutines.launch
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester

data class PairRow(
    val key: String,
    val name: String,
    val version: String,
    val detail: String,
    val recommended: Boolean,
    val suits: Boolean,
    val complete: Boolean,
    val installed: Boolean,
    val active: Boolean,
    /** A newer build of this installed pair (its build date), or null. */
    val update: String? = null,
)

const val GPU_MODE_AUTO = "auto"
const val GPU_MODE_PAIR = "pair"
const val GPU_MODE_MIX = "mix"

class DriverSlot(
    val name: String = "",
    val source: String = "",
    val pending: Boolean = false,
    val status: String = "",
)

class GpuDriversState(
    val gpuName: String = "",
    val gpuFamily: String = "",
    val soc: String = "",
    val supportText: String = "",
    val supported: Boolean = true,
    val unsupported: Boolean = false,
    val auto: Boolean = true,
    val powerVr: Boolean = false,
    /** The selected runtime supplies DXVK for PowerVR game launches. */
    val systemPowerVr: Boolean = false,
    val pairs: List<PairRow> = emptyList(),
    val busy: String? = null,
    val percent: Int = -1,
    val autoStatus: String = "",
    val releaseStatus: String = "",
    val checking: Boolean = false,
    val linuxRows: List<DriverRow> = emptyList(),
    val linuxSelected: String = "",
    val androidRows: List<DriverRow> = emptyList(),
    val androidSelected: String = "",
    val linuxDownloads: List<DownloadRow> = emptyList(),
    val androidDownloads: List<DownloadRow> = emptyList(),
    val canRestoreBundled: Boolean = false,
    val activeBundle: String? = null,
    val mode: String = GPU_MODE_AUTO,
    val display: DriverSlot = DriverSlot(),
    val runtime: DriverSlot = DriverSlot(),
    val canRestart: Boolean = true,
    val checkedAt: Long = 0L,
    val sourceKey: String = "",
    val sourceBuiltIns: List<String> = emptyList(),
) {
    val activePair: PairRow? get() = pairs.firstOrNull { it.active }
}

data class FexBuildsState(
    val mode: String = GPU_MODE_AUTO,
    val linux: DriverSlot = DriverSlot(),
    val windows: DriverSlot = DriverSlot(),
    val pairs: List<PairRow> = emptyList(),
    val linuxRows: List<DriverRow> = emptyList(),
    val linuxSelected: String = "",
    val windowsRows: List<DriverRow> = emptyList(),
    val windowsSelected: String = "",
    val auto: List<ComponentUpdater.Status> = emptyList(),
    val checking: Boolean = false,
    val status: String = "",
    val checkedAt: Long = 0L,
    val summary: String = "",
)

class FexBuildsActions(
    val onMode: (String) -> Unit = {},
    val onPair: (String) -> Unit = {},
    val onLinux: (String) -> Unit = {},
    val onWindows: (String) -> Unit = {},
    val onRefresh: () -> Unit = {},
    val onRefreshLinux: () -> Unit = onRefresh,
)

class GpuDriversActions(
    val onAuto: (Boolean) -> Unit = {},
    val onPair: (String) -> Unit = {},
    val onPairUpdate: (String) -> Unit = {},
    val onRefresh: () -> Unit = {},
    val onSelectLinux: (String) -> Unit = {},
    val onSelectAndroid: (String) -> Unit = {},
    val onRemoveLinux: (String) -> Unit = {},
    val onRemoveAndroid: (String) -> Unit = {},
    val onDownloadDriver: (String) -> Unit = {},
    val onImportLinux: () -> Unit = {},
    val onImportAndroid: () -> Unit = {},
    val onImportZip: () -> Unit = {},
    val onRestoreBundled: () -> Unit = {},
    val onMode: (String) -> Unit = {},
    val onRestart: () -> Unit = {},
    val onSourcesChanged: () -> Unit = {},
)

@Composable
internal fun DeviceDetails(first: FocusRequester) {
    val colors = MaterialTheme.colorScheme
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var details by remember { mutableStateOf<List<DeviceInfo.Section>?>(null) }
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { details = withContext(Dispatchers.IO) { DeviceInfo.collect(context) } }
    Column(
        verticalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
    ) {
        val sections = details
        if (sections == null) {
            Text(stringResource(R.string.device_info_loading), fontSize = 13.sp, color = colors.onSurfaceVariant)
            LinearProgressIndicator(Modifier.fillMaxWidth())
        } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(if (copied) R.string.device_info_copied else R.string.device_info_copy_hint),
                    fontSize = 12.sp, color = colors.onSurfaceVariant, modifier = Modifier.weight(1f),
                )
                SecondaryButton(stringResource(R.string.device_info_copy), compact = true, modifier = Modifier.focusRequester(first)) {
                    clipboard.setText(AnnotatedString(DeviceInfo.text(sections)))
                    copied = true
                }
            }
            for (section in sections) DeviceInfoSection(section)
        }
    }
}

@Composable
private fun DeviceInfoSection(section: DeviceInfo.Section) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    val src = remember { MutableInteractionSource() }
    val hot = rememberHot(src)
    Column(
        verticalArrangement = Arrangement.spacedBy(3.dp),
        modifier = Modifier.fillMaxWidth().clip(Shape12)
            .glideBorder(hot, Shape12, pal.signal)
            .focusable(interactionSource = src).padding(horizontal = 8.dp, vertical = 6.dp),
    ) {
        Text(section.title.uppercase(), fontSize = 11.5.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.2.sp, color = colors.onSurfaceVariant)
        for ((label, value) in section.rows) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(label, fontSize = 13.sp, color = colors.onSurfaceVariant, modifier = Modifier.width(150.dp))
                Text(value, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = colors.onBackground, modifier = Modifier.weight(1f))
            }
        }
    }
}

private const val STALE_MS = 6 * 3_600_000L

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
internal fun GpuDriversBody(
    gpu: GpuDriversState,
    actions: GpuDriversActions,
    single: Boolean,
    first: FocusRequester,
    slotFocus: Map<String, FocusRequester>,
    onOpenSlot: (String, Rect) -> Unit,
) {
    LaunchedEffect(Unit) {
        if (!gpu.checking && gpu.busy == null && System.currentTimeMillis() - gpu.checkedAt > STALE_MS) actions.onRefresh()
    }
    ModePanel(
        stringResource(R.string.gpu_mode_title),
        listOf(
            Triple(GPU_MODE_AUTO, R.string.common_auto, R.string.gpu_mode_auto_detail),
            Triple(GPU_MODE_PAIR, R.string.gpu_mode_pair, R.string.gpu_mode_pair_detail),
            Triple(GPU_MODE_MIX, R.string.gpu_mode_mix, R.string.gpu_mode_mix_detail),
        ),
        gpu.mode, single, first, actions.onMode,
        inUse = { InUseCard(gpu, actions, first, onTile = if (gpu.mode == GPU_MODE_MIX) onOpenSlot else null) },
    ) { mode ->
        when (mode) {
            GPU_MODE_AUTO -> AutoBody(gpu, actions)
            GPU_MODE_PAIR -> PairBody(gpu, actions)
            else -> MixBody(single, actions, slotFocus, onOpenSlot)
        }
    }
}

@Composable
internal fun FexBuildsBody(
    fex: FexBuildsState,
    actions: FexBuildsActions,
    single: Boolean,
    first: FocusRequester,
    slotFocus: Map<String, FocusRequester>,
    onOpenSlot: (String, Rect) -> Unit,
) {
    LaunchedEffect(Unit) {
        if (!fex.checking && System.currentTimeMillis() - fex.checkedAt > STALE_MS) actions.onRefresh()
    }
    ModePanel(
        stringResource(R.string.fex_mode_title),
        listOf(
            Triple(GPU_MODE_AUTO, R.string.common_auto, R.string.fex_mode_auto_detail),
            Triple(GPU_MODE_PAIR, R.string.gpu_mode_pair, R.string.fex_mode_pair_detail),
            Triple(GPU_MODE_MIX, R.string.gpu_mode_mix, R.string.fex_mode_mix_detail),
        ),
        fex.mode, single, first, actions.onMode,
        inUse = {
            SlotsCard(listOf(
                SlotSpec(SLOT_FEX_LINUX, Icons.Outlined.Terminal, stringResource(R.string.fex_slot_linux), fex.linux),
                SlotSpec(SLOT_FEX_WINDOWS, Icons.Outlined.DesktopWindows, stringResource(R.string.fex_slot_windows), fex.windows),
            ), onTile = if (fex.mode == GPU_MODE_MIX) onOpenSlot else null)
        },
    ) { mode ->
        when (mode) {
            GPU_MODE_AUTO -> AutoComponentBody(stringResource(R.string.fex_builds_title), fex.auto, fex.checking)
            GPU_MODE_PAIR -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PanelTitle(stringResource(R.string.fex_pair_title), "")
                if (fex.pairs.isEmpty()) Text(
                    stringResource(if (fex.checking) R.string.comp_auto_checking else R.string.fex_none_listed),
                    fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                PairRows(fex.pairs, null, -1, download = false) { if (!it.active) actions.onPair(it.key) }
            }
            else -> SlotButtons(
                stringResource(R.string.fex_mix_title), "", single,
                listOf(SLOT_FEX_LINUX to R.string.fex_change_linux, SLOT_FEX_WINDOWS to R.string.fex_change_windows),
                slotFocus, onOpenSlot,
            )
        }
    }
}

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
internal fun ModePanel(
    title: String,
    modes: List<Triple<String, Int, Int>>,
    mode: String,
    single: Boolean,
    first: FocusRequester,
    onMode: (String) -> Unit,
    inUse: @Composable () -> Unit,
    body: @Composable (String) -> Unit,
) {
    val scroll = rememberScrollState()
    val scope = rememberCoroutineScope()
    val placed = remember { arrayOfNulls<LayoutCoordinates>(2) }
    val revealCard = {
        val (viewport, top) = placed
        if (viewport != null && top != null && viewport.isAttached && top.isAttached) scope.launch {
            val bottom = viewport.localPositionOf(top, Offset(0f, top.size.height.toFloat())).y + scroll.value
            scroll.animateScrollTo((bottom - viewport.size.height).toInt().coerceAtLeast(0))
        }
    }
    Column(
        verticalArrangement = Arrangement.spacedBy(14.dp),
        modifier = Modifier.fillMaxSize().onGloballyPositioned { placed[0] = it }.verticalScroll(scroll).padding(bottom = 16.dp)
            .focusProperties { enter = { first } }.focusGroup(),
    ) {
        inUse()
        PanelHeading(title)
        ModeChoices(modes, mode, single, first, onPick = onMode) { i ->
            if (i == 0) Modifier.onGloballyPositioned { placed[1] = it }.onFocusChanged { if (it.isFocused) revealCard() } else Modifier
        }
        body(mode)
    }
}

private class SlotSpec(val key: String, val icon: ImageVector, val label: String, val slot: DriverSlot)

@Composable
private fun InUseCard(gpu: GpuDriversState, actions: GpuDriversActions, first: FocusRequester, onTile: ((String, Rect) -> Unit)?) {
    SlotsCard(listOf(
        SlotSpec(SLOT_DISPLAY, Icons.Outlined.Monitor, stringResource(R.string.comp_display_driver), gpu.display),
        SlotSpec(SLOT_RUNTIME, Icons.Outlined.SportsEsports, stringResource(R.string.comp_runtime_driver), gpu.runtime),
    ), onTile) {
        if (gpu.busy != null) LinearProgressIndicator(
            progress = { (gpu.percent.coerceAtLeast(0)) / 100f }, modifier = Modifier.fillMaxWidth(),
        )
        if (gpu.display.pending) RestartBanner(gpu.display.name, gpu.canRestart, first, actions.onRestart)
    }
}

@Composable
private fun SlotsCard(slots: List<SlotSpec>, onTile: ((String, Rect) -> Unit)?, footer: @Composable ColumnScope.() -> Unit = {}) {
    androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxWidth()) {
        val stacked = maxWidth < 320.dp
        val tile: @Composable (Modifier, SlotSpec) -> Unit = { mod, s ->
            SlotTile(mod, s.icon, s.label, s.slot, onTile?.let { f -> { at: Rect -> f(s.key, at) } })
        }
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (stacked) slots.forEach { tile(Modifier.fillMaxWidth(), it) }
            else Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                slots.forEach { tile(Modifier.weight(1f).fillMaxHeight(), it) }
            }
            footer()
        }
    }
}

@Composable
private fun SlotTile(modifier: Modifier, icon: ImageVector, label: String, slot: DriverSlot, onClick: ((Rect) -> Unit)?) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    val shape = RoundedCornerShape(16.dp)
    val src = remember { MutableInteractionSource() }
    val hot = rememberHot(src)
    var at by remember { mutableStateOf(Rect.Zero) }
    Column(
        verticalArrangement = Arrangement.spacedBy(2.dp),
        modifier = modifier.onGloballyPositioned { at = it.boundsInRoot() }.clip(shape).background(colors.surface)
            .then(if (hot) Modifier.background(pal.signal.copy(alpha = 0.10f)) else Modifier)
            .glideBorder(hot, shape, pal.signal, pal.line)
            .then(
                if (onClick != null) Modifier.hoverable(src)
                    .clickable(interactionSource = src, indication = null, role = Role.Button) { onClick(at) }
                    .controllerConfirm { onClick(at) }
                else Modifier,
            )
            .padding(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
            Box(contentAlignment = Alignment.Center, modifier = Modifier.size(36.dp).clip(RoundedCornerShape(10.dp)).background(colors.surfaceVariant)) {
                Icon(icon, contentDescription = null, tint = colors.onBackground, modifier = Modifier.size(18.dp))
            }
            Box(Modifier.weight(1f))
            Pill(slot.source, pal.line2.copy(alpha = 0.6f), colors.onBackground)
        }
        Text(label, fontSize = 12.5.sp, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(slot.name, fontSize = 16.sp, fontWeight = FontWeight.Bold, color = colors.onBackground, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (slot.status.isNotEmpty()) Text(
            slot.status, fontSize = 12.5.sp, color = if (slot.pending) AttentionAmber else colors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun RestartBanner(target: String, canRestart: Boolean, afterLater: FocusRequester, onRestart: () -> Unit) {
    var later by rememberSaveable(target) { mutableStateOf(false) }
    if (later) return
    val shape = RoundedCornerShape(12.dp)
    Row(
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier.fillMaxWidth().clip(shape).background(AttentionAmber.copy(alpha = 0.12f))
            .border(1.dp, AttentionAmber.copy(alpha = 0.45f), shape).padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        Icon(Icons.Outlined.Refresh, contentDescription = null, tint = AttentionAmber, modifier = Modifier.size(20.dp))
        Text(
            stringResource(if (canRestart) R.string.gpu_restart_banner else R.string.gpu_restart_blocked),
            fontSize = 13.5.sp, color = MaterialTheme.colorScheme.onBackground, modifier = Modifier.weight(1f),
        )
        FocusText(stringResource(R.string.gpu_restart_later), MaterialTheme.colorScheme.onBackground) {
            runCatching { afterLater.requestFocus() }
            later = true
        }
        if (canRestart) FocusText(stringResource(R.string.gpu_restart_now), AttentionAmber, onClick = onRestart)
    }
}

@Composable
private fun AutoBody(gpu: GpuDriversState, actions: GpuDriversActions) {
    val colors = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        PanelTitle(
            stringResource(if (gpu.activePair != null) R.string.gpu_auto_title else R.string.gpu_auto_builtin_title, gpu.gpuName),
            stringResource(R.string.gpu_auto_reason, gpu.gpuFamily),
        )
        gpu.activePair?.let { p ->
            // An open non-Adreno pair is rebuilt in place while it is tested: offer the newer build.
            PanelRow(
                p.name, "${p.version} · " + (p.update?.let { stringResource(R.string.proton_update_available, it) } ?: p.detail), selected = true,
                trailing = when {
                    gpu.busy == p.key -> "${gpu.percent.coerceAtLeast(0)}%"
                    p.update != null -> stringResource(R.string.common_update)
                    else -> null
                },
                enabled = gpu.busy == null,
                radio = false,
                onClick = p.update?.let { { actions.onPairUpdate(p.key) } },
            )
        }
        if (gpu.autoStatus.isNotEmpty()) Text(gpu.autoStatus, fontSize = 13.sp, color = colors.onSurfaceVariant)
    }
}

@Composable
private fun PairBody(gpu: GpuDriversState, actions: GpuDriversActions) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    var showAll by rememberSaveable { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        PanelTitle(stringResource(R.string.gpu_pair_title), stringResource(R.string.gpu_pair_hint))
        val rows = gpu.pairs.filter { (it.installed || it.complete) && (it.suits || showAll) }
        if (rows.isEmpty()) Text(
            stringResource(if (gpu.checking) R.string.gpu_checking else R.string.gpu_none_listed),
            fontSize = 13.sp, color = colors.onSurfaceVariant,
        )
        // A rebuilt open non-Adreno pair (same release, newer build) is updated in place.
        PairRows(rows, gpu.busy, gpu.percent) { p -> if (p.update != null) actions.onPairUpdate(p.key) else if (!p.active) actions.onPair(p.key) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (gpu.pairs.any { !it.suits }) FocusText(stringResource(if (showAll) R.string.gpu_hide_other else R.string.gpu_show_other), pal.signal) { showAll = !showAll }
            FocusText(stringResource(R.string.comp_import_zip), pal.signal, onClick = actions.onImportZip)
        }
    }
}

@Composable
private fun PairRows(rows: List<PairRow>, busy: String?, percent: Int, download: Boolean = true, onPick: (PairRow) -> Unit) {
    for (p in rows) PanelRow(
        p.name, "${p.version} · " + (p.update?.let { stringResource(R.string.proton_update_available, it) } ?: p.detail), selected = p.active,
        badge = if (p.recommended) stringResource(R.string.gpu_autos_pick) else null,
        trailing = when {
            busy == p.key -> "${percent.coerceAtLeast(0)}%"
            p.update != null -> stringResource(R.string.common_update)
            p.installed -> stringResource(R.string.gpu_installed)
            download -> stringResource(R.string.common_download)
            else -> null
        },
        enabled = busy == null,
        onClick = { onPick(p) },
    )
}

@Composable
private fun MixBody(single: Boolean, actions: GpuDriversActions, slotFocus: Map<String, FocusRequester>, onOpenSlot: (String, Rect) -> Unit) {
    val pal = LocalPalette.current
    SlotButtons(
        stringResource(R.string.gpu_mix_title), stringResource(R.string.gpu_mix_hint), single,
        listOf(SLOT_DISPLAY to R.string.gpu_change_display, SLOT_RUNTIME to R.string.gpu_change_runtime),
        slotFocus, onOpenSlot,
    ) {
        FocusText(stringResource(R.string.comp_import_zip), pal.signal, onClick = actions.onImportZip)
    }
}

@Composable
private fun SlotButtons(
    title: String,
    hint: String,
    single: Boolean,
    slots: List<Pair<String, Int>>,
    slotFocus: Map<String, FocusRequester>,
    onOpenSlot: (String, Rect) -> Unit,
    footer: @Composable () -> Unit = {},
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        PanelTitle(title, hint)
        val at = remember { mutableMapOf<String, Rect>() }
        val slotButton: @Composable (String, Int, Modifier) -> Unit = { slot, label, mod ->
            SecondaryButton(
                stringResource(label),
                modifier = mod.focusRequester(slotFocus.getValue(slot)).onGloballyPositioned { at[slot] = it.boundsInRoot() },
            ) { onOpenSlot(slot, at[slot] ?: Rect.Zero) }
        }
        val buttons: @Composable (Modifier) -> Unit = { mod -> for ((slot, label) in slots) slotButton(slot, label, mod) }
        if (single) Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { buttons(Modifier.fillMaxWidth()) }
        else Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) { buttons(Modifier.weight(1f)) }
        footer()
    }
}

internal const val SLOT_DISPLAY = "panel"
internal const val SLOT_RUNTIME = "rt"
internal const val SLOT_FEX_LINUX = "fexLinux"
internal const val SLOT_FEX_WINDOWS = "fexWindows"

@Composable
internal fun ModeChoices(
    modes: List<Triple<String, Int, Int>>,
    selected: String,
    single: Boolean,
    first: FocusRequester,
    onPick: (String) -> Unit,
    extra: (Int) -> Modifier = { Modifier },
) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    val outer = RoundedCornerShape(14.dp)
    val inner = RoundedCornerShape(11.dp)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            Modifier.fillMaxWidth().clip(outer).background(colors.surface).border(1.dp, pal.line, outer)
                .selectableGroup().padding(3.dp),
        ) {
            modes.forEachIndexed { i, (id, title, _) ->
                val on = selected == id
                val src = remember { MutableInteractionSource() }
                val hot = rememberHot(src)
                val pick = { if (!on) onPick(id) }
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                        .then(if (on) Modifier.focusRequester(first) else Modifier).then(extra(i))
                        .clip(inner)
                        .background(if (on) pal.signal.copy(alpha = 0.16f) else if (hot) pal.signal.copy(alpha = 0.10f) else Color.Transparent)
                        .glideBorder(hot, inner, pal.signal, if (on) pal.signal else Color.Transparent)
                        .hoverable(src).selectable(selected = on, interactionSource = src, indication = null, role = Role.RadioButton, onClick = pick)
                        .controllerConfirm(onClick = pick)
                        .padding(horizontal = 6.dp),
                ) {
                    Text(
                        stringResource(title), fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        fontWeight = if (on) FontWeight.Bold else FontWeight.SemiBold,
                        color = if (on) pal.signal else if (hot) colors.onBackground else colors.onSurfaceVariant,
                    )
                }
            }
        }
        modes.firstOrNull { it.first == selected }?.let { (_, _, detail) ->
            Text(stringResource(detail), fontSize = 13.sp, color = colors.onSurfaceVariant, modifier = Modifier.padding(start = 4.dp))
        }
    }
}

@Composable
internal fun PanelHeading(text: String) {
    Text(text.uppercase(), fontSize = 12.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun PanelTitle(title: String, hint: String) {
    Column(verticalArrangement = Arrangement.spacedBy(3.dp), modifier = Modifier.padding(top = 4.dp)) {
        Text(title, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onBackground)
        if (hint.isNotEmpty()) Text(hint, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun Pill(text: String, fill: Color, ink: Color) {
    if (text.isEmpty()) return
    Text(
        text, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.8.sp, color = ink, maxLines = 1,
        modifier = Modifier.clip(RoundedCornerShape(6.dp)).background(fill).padding(horizontal = 7.dp, vertical = 3.dp),
    )
}

@Composable
internal fun PanelRow(
    title: String,
    detail: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    badge: String? = null,
    trailing: String? = null,
    enabled: Boolean = true,
    radio: Boolean = true,
    onClick: (() -> Unit)?,
) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    val src = remember { MutableInteractionSource() }
    val hot = rememberHot(src)
    val shape = RoundedCornerShape(12.dp)
    Row(
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
        modifier = modifier.fillMaxWidth().heightIn(min = 56.dp).clip(shape)
            .background(if (hot) pal.signal.copy(alpha = 0.14f) else if (selected) pal.signal.copy(alpha = 0.08f) else colors.surface)
            .glideBorder(hot, shape, pal.signal, if (selected) pal.signal.copy(alpha = 0.7f) else pal.line)
            .then(
                if (onClick != null) Modifier.hoverable(src)
                    .clickable(interactionSource = src, indication = null, enabled = enabled, role = Role.RadioButton, onClick = onClick)
                else Modifier,
            )
            .padding(horizontal = 14.dp, vertical = 10.dp),
    ) {
        if (radio) Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.size(20.dp).border(2.dp, if (selected) pal.signal else colors.onSurfaceVariant, CircleShape),
        ) { if (selected) Box(Modifier.size(10.dp).background(pal.signal, CircleShape)) }
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = if (selected && radio) pal.signal else colors.onBackground, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (detail.isNotEmpty()) Text(detail, fontSize = 12.5.sp, color = colors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        if (badge != null) Pill(badge, pal.signal.copy(alpha = 0.16f), pal.signal)
        if (trailing != null) Text(trailing, fontSize = 13.sp, color = colors.onSurfaceVariant, maxLines = 1)
    }
}
