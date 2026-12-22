package com.droiddeck.launcher.ui

import android.view.InputDevice
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import com.droiddeck.launcher.ui.GlideAlertDialog as AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import com.droiddeck.launcher.R
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import com.droiddeck.launcher.core.FexPreset
import com.droiddeck.launcher.gpu.FrameGen
import com.droiddeck.launcher.input.JoyCon
import com.droiddeck.launcher.input.PadBridge
import com.droiddeck.launcher.input.PhysicalInputKey
import com.droiddeck.launcher.runtime.DeckyManager
import com.droiddeck.launcher.session.BootMovie
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.session.SessionService

class DriverRow(val id: String, val name: String, val detail: String, val removable: Boolean, val tag: String = "") {
    companion object {
        const val BUNDLED = "BUNDLED"
        const val DOWNLOADED = "DOWNLOADED"
        const val IMPORTED = "IMPORTED"
        const val BUNDLE = "ANDROID + LINUX"
    }
}

@Composable
internal fun driverTagLabel(tag: String): String = when (tag) {
    DriverRow.BUNDLED -> stringResource(R.string.driver_tag_bundled)
    DriverRow.DOWNLOADED -> stringResource(R.string.driver_tag_downloaded)
    DriverRow.IMPORTED -> stringResource(R.string.driver_tag_imported)
    DriverRow.BUNDLE -> stringResource(R.string.driver_tag_bundle)
    else -> tag
}

class DownloadRow(val key: String, val label: String, val detail: String, val progress: Int? = null)

@Composable
internal fun SwitchProInputRow(host: MenuHost, modifier: Modifier = Modifier, onChange: () -> Unit = {}) {
    val context = LocalContext.current
    var selected by remember(context) { mutableStateOf(SessionPrefs.switchProInputDevice(context)) }
    val pads = remember(host.open == "switch-pro-input") {
        InputDevice.getDeviceIds().asList().mapNotNull { InputDevice.getDevice(it) }
            .filter { PadBridge.isFromController(it) && JoyCon.side(it) < 0 }
            .map { PhysicalInputKey.identity(it) to it.name }.distinctBy { it.first }
    }
    val options = listOf("" to stringResource(R.string.widgets_off)) + pads
    val choices = if (options.any { it.first == selected }) options
        else options + (selected to stringResource(R.string.spatial_disconnected))
    ChoiceRow(host, "switch-pro-input", stringResource(R.string.switch_pro_input), stringResource(R.string.switch_pro_input_hint),
        choices, selected, chipModifier = modifier) { device ->
        SessionPrefs.setSwitchProInputDevice(context, device)
        selected = device
        onChange()
    }
}

class ModeSettings(
    val mode: String,
    val resolution: String,
    val resolutionPortrait: String = com.droiddeck.launcher.session.SessionDisplay.LINK_LANDSCAPE,
    val panelSize: Pair<Int, Int> = 1280 to 720,
    val hdr: Boolean,
    val hdrReason: String?,
    val hdrDisplay: Boolean = true,
    val zeroCopy: Boolean = true,
    val producerAcquireFences: Boolean? = null,
    val gpuDrivers: String? = null,
    val upscaler: Int = 0,
    val upscaleSharpness: Int = 75,
    val upscaleFrameGenOrder: Int = SessionPrefs.UPSCALE_ORDER_AUTO,
    val frameGen: FrameGen.Mode = FrameGen.Mode.OFF,
    val touchMode: String,
    val pen: SessionPrefs.Pen? = null,
    val suspendPolicy: String,
    val steamDownloadsInBackground: Boolean = false,
    val diskSpill: Boolean = false,
    val pipSupported: Boolean = false,
    val pipAutoEnter: Boolean = false,
    val oscMode: String?,
    val backHold: Boolean = true,
    val backActionsInverted: Boolean = false,
    val directAudio: Boolean?,
    val mic: Boolean?,
    val gameStorage: String? = null,
    val storageOptions: List<com.droiddeck.launcher.session.GameStorage.Option> = emptyList(),
    val storageFat32: Boolean = false,
    val steamLibraries: List<com.droiddeck.launcher.session.SteamLibraries.Entry> = emptyList(),
    val foundSteamLibraries: List<com.droiddeck.launcher.session.SteamLibraries.Found> = emptyList(),
    val allFilesAccessMissing: Boolean = false,
    val storageDiagnostics: Boolean = false,
    val fexPreset: String? = null,
    val forceSsbs: Boolean = false,
    val syncBackend: String? = null,
    val picturePositionLandscape: String? = null,
    val picturePositionPortrait: String? = null,
    val integerScaling: Boolean? = null,
    val stretch16x9: Boolean? = null,
    val avoidNotch: Boolean? = null,
    val forceSoftwareRendering: Boolean? = null,
    val forceSoftwareRenderingConflicted: Boolean = false,
    val steamClientArch: String? = null,
    val returnAfterGame: Boolean? = null,
    val shaderPrecache: Boolean? = null,
    val valveProtonOnDemand: Boolean? = null,
    val steamRepairQueued: Boolean = false,
    val mangoapp: Boolean = true,
    val steamController: String? = null,
    val unfoldedControls: Boolean? = null,
    val unfoldedControlsWithController: Boolean = false,
    val controlsBelow: SessionPrefs.ControlsBelow? = null,
    val menuControls: SessionPrefs.ControlsBelow? = null,
    val startupSession: String = SessionPrefs.STARTUP_OFF,
    val bootMovie: String? = null,
    val bootMovieSound: Boolean = true,
    val bootMovieCustomName: String? = null,
    val bootMovieImporting: Boolean = false,
    val bootMovieProgress: Int = -1,
    val integration: com.droiddeck.launcher.core.SteamIntegration.State? = null,
    val deckyInstalled: String? = null,
    val deckyLatestRelease: DeckyManager.Release? = null,
    val deckyBranch: Int = DeckyManager.BRANCH_STABLE,
    val deckyChecking: Boolean = false,
    val deckyStage: String? = null,
    val deckyPercent: Int = -1,
    val deckyDownloadingBinary: Boolean = false,
    val deckyEnabled: Boolean = false,
    val deckySessionRunning: Boolean = false,
    val deckyPlugins: List<com.droiddeck.launcher.runtime.DeckyStore.Installed> = emptyList(),
    val deckyStore: List<com.droiddeck.launcher.runtime.DeckyStore.Plugin>? = null,
    val deckyStoreFailed: Boolean = false,
)

class ModeSettingsActions(
    val onResolution: (String) -> Unit,
    val onResolutionPortrait: (String) -> Unit = {},
    val onHdr: (Boolean) -> Unit,
    val onZeroCopy: (Boolean) -> Unit = {},
    val onProducerAcquireFences: (Boolean) -> Unit = {},
    val onGpuDrivers: () -> Unit = {},
    val onUpscaler: (Int) -> Unit = {},
    val onUpscaleSharpness: (Int) -> Unit = {},
    val onUpscaleFrameGenOrder: (Int) -> Unit = {},
    val onTouch: (String) -> Unit,
    val onPen: (key: String, value: String) -> Unit = { _, _ -> },
    val onPenPalm: (Boolean) -> Unit = {},
    val onSuspendPolicy: (String) -> Unit,
    val onSteamDownloadsInBackground: (Boolean) -> Unit = {},
    val onDiskSpill: (Boolean) -> Unit = {},
    val onPipAutoEnter: (Boolean) -> Unit = {},
    val onOsc: (String) -> Unit,
    val onInputSettings: () -> Unit,
    val onBackHold: (Boolean) -> Unit = {},
    val onBackActionsInverted: (Boolean) -> Unit = {},
    val onDirectAudio: (Boolean) -> Unit,
    val onMic: (Boolean) -> Unit,
    val onGameStorage: (path: String, label: String) -> Unit = { _, _ -> },
    val onPickGameStorageFolder: () -> Unit = {},
    val onStorageDiagnostics: (Boolean) -> Unit = {},
    val onAddSteamLibrary: () -> Unit = {},
    val onAddFoundSteamLibrary: (path: String) -> Unit = {},
    val onAllowAllFilesAccess: () -> Unit = {},
    val onRenameSteamLibrary: (id: String, label: String) -> Unit = { _, _ -> },
    val onRemoveSteamLibrary: (id: String) -> Unit = {},
    val onFexPreset: (String) -> Unit = {},
    val onForceSsbs: (Boolean) -> Unit = {},
    val onSyncBackend: (String) -> Unit = {},
    val onPicturePosition: (Boolean, String) -> Unit = { _, _ -> },
    val onIntegerScaling: (Boolean) -> Unit = {},
    val onStretch16x9: (Boolean) -> Unit = {},
    val onAvoidNotch: (Boolean) -> Unit = {},
    val onForceSoftwareRendering: (Boolean) -> Unit = {},
    val onSteamRepair: () -> Unit = {},
    val onSteamClientArch: (String) -> Unit = {},
    val onMangoapp: (Boolean) -> Unit = {},
    val onReturnAfterGame: (Boolean) -> Unit = {},
    val onShaderPrecache: (Boolean) -> Unit = {},
    val onValveProtonOnDemand: (Boolean) -> Unit = {},
    val onSteamController: (String) -> Unit = {},
    val onUnfoldedControls: (Boolean) -> Unit = {},
    val onUnfoldedControlsWithController: (Boolean) -> Unit = {},
    val onControlsBelow: (SessionPrefs.ControlsBelow) -> Unit = {},
    val onMenuControls: (SessionPrefs.ControlsBelow) -> Unit = {},
    val onStartupSession: (String) -> Unit = {},
    val onBootMovie: (String) -> Unit = {},
    val onBootMovieSound: (Boolean) -> Unit = {},
    val onImportBootMovie: () -> Unit = {},
    val onBootMovieChanged: () -> Unit = {},
    val onIntegration: (com.droiddeck.launcher.core.SteamIntegration.Feature) -> Unit = {},
    val onIntegrationAppInfo: () -> Unit = {},
    val onIntegrationLocation: () -> Unit = {},
    val onDeckyInstall: (DeckyManager.Release) -> Unit = {},
    val onDeckyCheck: () -> Unit = {},
    val onDeckyBranch: (Int) -> Unit = {},
    val onDeckyEnabled: (Boolean) -> Unit = {},
    val onDeckyUninstall: () -> Unit = {},
    val onPickDeckyPluginZip: () -> Unit = {},
    val onDeckyStoreRefresh: () -> Unit = {},
    val onDeckyStoreInstall: (com.droiddeck.launcher.runtime.DeckyStore.Plugin) -> Unit = {},
    val onDeckyRemove: (com.droiddeck.launcher.runtime.DeckyStore.Installed) -> Unit = {},
    val onDismiss: () -> Unit,
)

internal fun fexVersionOf(script: String): String? =
    Regex("""(?m)^FEX_TAG=(fex-\d+-r\d+)\s*$""").find(script)?.let { fexVersionOfTag(it.groupValues[1]) }

internal fun fexVersionOfTag(tag: String): String? =
    Regex("""fex-(\d+)-r(\d+)""").matchEntire(tag.trim())?.let { "${it.groupValues[1]} r${it.groupValues[2]}" }

@Composable
private fun x64FexVersion(context: android.content.Context): String? = remember {
    val root = com.droiddeck.launcher.runtime.LinuxRuntime.rootDir(context)
    runCatching { java.io.File(root, "usr/local/share/fex-emu/.droiddeck-tag").readText() }.getOrNull()?.let(::fexVersionOfTag)
        ?: com.droiddeck.launcher.session.ComponentUpdater.fexLinux(context)?.build?.tag?.let(::fexVersionOfTag)
        ?: runCatching {
            context.assets.open("linuxfs/usr/local/bin/droiddeck-fex-update").bufferedReader().use { fexVersionOf(it.readText()) }
        }.getOrNull()
}

@Composable
private fun clientArchHint(hint: String, fex: String?): String =
    if (fex == null) hint else hint + " " + stringResource(R.string.mode_client_arch_fex, fex)

internal fun modeSheetTabs(steam: Boolean): List<String> =
    if (steam) listOf(SheetTab.STEAM, SheetTab.DISPLAY, SheetTab.CONTROLS, SheetTab.AUDIO, SheetTab.SESSION, SheetTab.LIBRARY)
    else listOf(SheetTab.DISPLAY, SheetTab.CONTROLS, SheetTab.SESSION)

@Composable
internal fun sheetTabLabel(tab: String): String = when (tab) {
    SheetTab.DISPLAY -> stringResource(R.string.drawer_page_display)
    SheetTab.CONTROLS -> stringResource(R.string.drawer_page_controls)
    SheetTab.AUDIO -> stringResource(R.string.mode_audio)
    SheetTab.SESSION -> stringResource(R.string.mode_session)
    SheetTab.LIBRARY -> stringResource(R.string.stores_tab_library)
    SheetTab.STEAM -> stringResource(R.string.mode_tab_steam)
    else -> stringResource(R.string.setup_tool_files)
}

class SheetExtras(
    val frameGen: @Composable () -> Unit = {},
    val performance: @Composable () -> Unit = {},
    val drivers: @Composable (summary: String?) -> Unit = {},
    val account: @Composable (host: MenuHost) -> Unit = {},
)

@Composable
fun ModeSheetRows(s: ModeSettings, a: ModeSettingsActions, tab: String, extras: SheetExtras = SheetExtras()) {
    val steam = s.mode == SessionService.MODE_STEAM
    val host = rememberMenuHost()
    if (tab == SheetTab.DECKY) { DeckyGroups(s, a, host); return }
    if (tab == SheetTab.BOOT_MOVIES) { if (s.bootMovie != null) BootMovieGroup(s, a, host); return }
    Text(
        stringResource(when (s.mode) {
            SessionService.MODE_STEAM -> R.string.sheet_scope_steam
            SessionService.MODE_DESKTOP -> R.string.sheet_scope_desktop
            else -> R.string.sheet_scope_other
        }),
        fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 4.dp, top = 2.dp, bottom = 4.dp),
    )
    if (tab == SheetTab.DISPLAY) {
        val context = LocalContext.current
        val portraitWindow = SessionPrefs.portrait(context)
        val longSide = maxOf(s.panelSize.first, s.panelSize.second)
        val shortSide = minOf(s.panelSize.first, s.panelSize.second)
        val controlsBelow = SessionPrefs.controlsBelowWanted(context, s.mode,
            if (portraitWindow) shortSide else longSide, if (portraitWindow) longSide else shortSide)
        val portrait = portraitWindow && !controlsBelow
        val sessionDisplay = com.droiddeck.launcher.session.SessionDisplay
        val landscapeChoice = sessionDisplay.effectiveChoice(s.resolution, s.resolutionPortrait, false)
        val portraitChoice = sessionDisplay.effectiveChoice(s.resolution, s.resolutionPortrait, true)
        val activeChoice = if (portraitWindow) portraitChoice else landscapeChoice
        val displaySize = if (controlsBelow && s.mode == SessionService.MODE_STEAM && activeChoice == sessionDisplay.MATCH_SCREEN)
            sessionDisplay.steamControlsSize(if (portraitWindow) shortSide else longSide, if (portraitWindow) longSide else shortSide)
        else sessionDisplay.resolveChoice(s.panelSize, activeChoice, portrait)
        SettingsGroup(stringResource(R.string.display_session)) {
            ResolutionRow(host, "resolution", stringResource(R.string.display_resolution_landscape), s.resolution, landscapeChoice,
                com.droiddeck.launcher.session.SessionDisplay.LINK_PORTRAIT,
                if (sessionDisplay.isLink(s.resolutionPortrait)) landscapeChoice else sessionDisplay.orientCustom(s.resolutionPortrait, false),
                s.panelSize, a.onResolution, portrait = false)
            ResolutionRow(host, "resolution-portrait", stringResource(R.string.display_resolution_portrait), s.resolutionPortrait, portraitChoice,
                com.droiddeck.launcher.session.SessionDisplay.LINK_LANDSCAPE,
                if (sessionDisplay.isLink(s.resolution)) portraitChoice else sessionDisplay.orientCustom(s.resolution, true),
                s.panelSize, a.onResolutionPortrait, portrait = true)
            s.picturePositionLandscape?.let { position ->
                PicturePositionRow(host, position, key = "picture-position-landscape",
                    labelRes = R.string.display_picture_position_landscape) { a.onPicturePosition(false, it) }
            }
            s.picturePositionPortrait?.let { position ->
                PicturePositionRow(host, position, key = "picture-position-portrait",
                    labelRes = R.string.display_picture_position_portrait) { a.onPicturePosition(true, it) }
            }
            if (s.stretch16x9 != null && (com.droiddeck.launcher.session.SessionDisplay.canStretch16x9(s.panelSize) ||
                    com.droiddeck.launcher.session.SessionDisplay.canStretch16x9(displaySize))) {
                val canStretch = !com.droiddeck.launcher.session.SessionDisplay.isFollow(activeChoice) &&
                    com.droiddeck.launcher.session.SessionDisplay.canStretch16x9(displaySize)
                ChoiceRow(host, "game-fit", stringResource(R.string.display_game_fit),
                    stringResource(if (canStretch) R.string.display_game_fit_hint else R.string.display_game_fit_unavailable),
                    listOf(false to stringResource(R.string.display_preserve), true to stringResource(R.string.display_stretch)),
                    s.stretch16x9 && canStretch, enabled = canStretch, onPick = a.onStretch16x9)
            }
            s.avoidNotch?.let { enabled ->
                ToggleRow(host, "avoid-notch", stringResource(R.string.display_avoid_notch),
                    stringResource(R.string.display_avoid_notch_hint), checked = enabled, onChange = a.onAvoidNotch)
            }
            ToggleRow(host, "zero-copy", stringResource(R.string.display_zero_copy), null, checked = s.zeroCopy, onChange = a.onZeroCopy)
            s.producerAcquireFences?.let { enabled ->
                ToggleRow(host, "producer-acquire-fences", stringResource(R.string.producer_acquire_fences),
                    stringResource(R.string.producer_acquire_fences_summary), checked = enabled,
                    onChange = a.onProducerAcquireFences)
            }
        }
        SettingsGroup(stringResource(R.string.display_image_scaling)) {
            s.integerScaling?.let { enabled ->
                ChoiceRow(
                    host, "integer-scaling",
                    stringResource(R.string.display_integer_scaling),
                    stringResource(R.string.display_integer_scaling_hint),
                    listOf(
                        false to stringResource(R.string.display_scaling_fit),
                        true to stringResource(R.string.display_scaling_integer),
                    ),
                    enabled, onPick = a.onIntegerScaling,
                )
            }
            ChoiceRow(
                host, "upscaler", stringResource(R.string.display_filter), null,
                SessionPrefs.upscalerChoices(LocalContext.current), s.upscaler,
                note = stringResource(R.string.display_filter_note), onPick = a.onUpscaler,
            )
            if (SessionPrefs.upscalerHasSharpness(s.upscaler)) SliderRow(
                stringResource(R.string.display_sharpness), null, s.upscaleSharpness, 0..100, step = 5,
                format = { "$it%" }, onChange = a.onUpscaleSharpness,
            )
            if (SessionPrefs.upscalerIsSpatial(s.upscaler) && s.frameGen.engine != FrameGen.ENGINE_OFF) {
                // This dialog reads no session's state, so the line states Auto's rule and names no order in use.
                val orderHint = if (s.upscaleFrameGenOrder == SessionPrefs.UPSCALE_ORDER_AUTO) {
                    stringResource(SessionPrefs.autoUpscaleOrderRule(
                        s.upscaler, s.frameGen,
                        lsfg4 = FrameGen.lsfgModel(LocalContext.current) == FrameGen.LSFG_MODEL_4,
                    ))
                } else null
                ChoiceRow(
                    host, "upscale-framegen-order", stringResource(R.string.display_upscale_order), orderHint,
                    SessionPrefs.upscaleOrderChoices(LocalContext.current), s.upscaleFrameGenOrder,
                    note = stringResource(R.string.display_upscale_order_note),
                    onPick = a.onUpscaleFrameGenOrder,
                )
            }
        }
        SettingsGroup(stringResource(R.string.mode_hdr)) {
            ToggleRow(
                host, "hdr", stringResource(if (s.hdrDisplay) R.string.mode_hdr10 else R.string.drawer_fake_hdr),
                s.hdrReason?.let { stringResource(R.string.mode_hdr_unavailable, it) },
                checked = s.hdr && s.hdrReason == null, enabled = s.hdrReason == null, onChange = a.onHdr,
            )
        }
        if (!steam && s.forceSoftwareRendering != null) {
            SettingsGroup(
                stringResource(R.string.display_desktop_compositor),
                detail = stringResource(R.string.common_applies_next_session),
            ) {
                if (s.forceSoftwareRenderingConflicted) LockedToggleRow(
                    host, "software-rendering", stringResource(R.string.display_software_rendering),
                    stringResource(R.string.display_software_rendering_hint),
                    checked = s.forceSoftwareRendering,
                    note = stringResource(R.string.display_software_rendering_locked),
                ) else ToggleRow(
                    host, "software-rendering", stringResource(R.string.display_software_rendering),
                    stringResource(R.string.display_software_rendering_hint),
                    checked = s.forceSoftwareRendering, onChange = a.onForceSoftwareRendering,
                )
            }
        }
        extras.frameGen()
        extras.drivers(s.gpuDrivers)
    }
    if (tab == SheetTab.CONTROLS) {
        InputQuickSettings(host, desktop = s.mode == SessionService.MODE_DESKTOP, onEdit = a.onInputSettings)
        SettingsGroup(if (steam) stringResource(R.string.mode_touch_controls) else stringResource(R.string.mode_touch)) {
            ChoiceRow(
                host, "touch", stringResource(R.string.mode_touch), null,
                listOf(SessionPrefs.TOUCH_AUTO to stringResource(R.string.common_auto), SessionPrefs.TOUCH_PAD to stringResource(R.string.mode_touch_touchpad), SessionPrefs.TOUCH_DIRECT to stringResource(R.string.mode_touch_direct), SessionPrefs.TOUCH_GESTURES to stringResource(R.string.mode_touch_gestures), SessionPrefs.TOUCH_OFF to stringResource(R.string.widgets_off)), s.touchMode,
                note = stringResource(R.string.mode_touch_note),
                onPick = a.onTouch,
            )
            if (steam && s.oscMode != null) {
                val source = touchSource(s.oscMode)
                ChoiceRow(
                    host, "osc", stringResource(R.string.flow_touch_controls), null,
                    listOf(TOUCH_STEAM to stringResource(R.string.osc_steam_touch), TOUCH_DROIDDECK to stringResource(R.string.flow_touch_droiddeck),
                        TOUCH_OFF to stringResource(R.string.widgets_off)), source,
                    note = stringResource(R.string.mode_osc_note),
                ) { picked -> if (picked != source) a.onOsc(touchMode(picked)) }
                if (source == TOUCH_DROIDDECK) ChoiceRow(
                    host, "osc-show", stringResource(R.string.flow_show), null,
                    listOf(SessionPrefs.OSC_AUTO to stringResource(R.string.common_auto), SessionPrefs.OSC_ALWAYS to stringResource(R.string.common_always),
                        SessionPrefs.OSC_STEAM_QAM to stringResource(R.string.flow_show_steam_qam)), s.oscMode, onPick = a.onOsc,
                )
            }
            if (steam && s.steamController != null) ChoiceRow(
                host, "controller", stringResource(R.string.mode_controller), stringResource(R.string.mode_controller_hint),
                listOf(
                    SessionPrefs.CONTROLLER_DECK to stringResource(R.string.mode_controller_deck),
                    SessionPrefs.CONTROLLER_STEAM to stringResource(R.string.mode_controller_steam),
                    SessionPrefs.CONTROLLER_DS4 to stringResource(R.string.mode_controller_ds4),
                    SessionPrefs.CONTROLLER_DUALSENSE to stringResource(R.string.mode_controller_dualsense),
                    SessionPrefs.CONTROLLER_SWITCH_PRO to stringResource(R.string.mode_controller_switch_pro),
                    SessionPrefs.CONTROLLER_XBOX360 to stringResource(R.string.mode_controller_x360),
                    SessionPrefs.CONTROLLER_NONE to stringResource(R.string.second_mode_none),
                ), s.steamController,
                note = if (s.steamController == SessionPrefs.CONTROLLER_NONE) stringResource(R.string.common_applies_next_session)
                else stringResource(R.string.mode_controller_note),
                onPick = a.onSteamController,
            )
            if (steam && s.steamController == SessionPrefs.CONTROLLER_SWITCH_PRO) SwitchProInputRow(host)
            if (steam && s.controlsBelow != null) ChoiceRow(
                host, "unfolded-controls", stringResource(R.string.unfolded_controls), null,
                SessionPrefs.ControlsBelow.entries.map { it to stringResource(it.label) },
                s.controlsBelow, onPick = a.onControlsBelow,
            )
            else if (steam && s.unfoldedControls != null) ToggleRow(
                host, "unfolded-controls", stringResource(R.string.unfolded_controls),
                stringResource(R.string.unfolded_controls_hint),
                s.unfoldedControls, onChange = a.onUnfoldedControls,
            )
            if (steam && s.menuControls != null) ChoiceRow(
                host, "menu-controls", stringResource(R.string.menu_controls), null,
                SessionPrefs.ControlsBelow.entries.map { it to stringResource(it.label) },
                s.menuControls, onPick = a.onMenuControls,
            )
            if (steam && (s.unfoldedControls == true || listOfNotNull(s.controlsBelow, s.menuControls).any { it != SessionPrefs.ControlsBelow.OFF })) ToggleRow(
                host, "unfolded-controls-with-controller", stringResource(R.string.unfolded_controls_with_controller),
                stringResource(R.string.unfolded_controls_with_controller_hint),
                s.unfoldedControlsWithController, onChange = a.onUnfoldedControlsWithController,
            )
            if (steam) ToggleRow(
                host, "back-hold", stringResource(R.string.back_hold),
                stringResource(R.string.back_hold_hint), s.backHold, onChange = a.onBackHold,
            )
            if (steam) ChoiceRow(
                host, "back-actions", stringResource(R.string.mode_back), stringResource(SessionPrefs.backActionsOrder(s.backActionsInverted)),
                listOf(
                    false to stringResource(SessionPrefs.BACK_MENU_THEN_QAM),
                    true to stringResource(SessionPrefs.BACK_QAM_THEN_MENU),
                ), s.backActionsInverted, onPick = a.onBackActionsInverted,
            )
            if (steam && s.backHold && s.steamController in listOf(SessionPrefs.CONTROLLER_DECK, SessionPrefs.CONTROLLER_STEAM)) {
                Note(stringResource(R.string.back_native_qam_hint))
            }
            PhysicalShortcutRows()
        }
        s.pen?.let { PenSettingsGroup(host, it, onPick = a.onPen, onPalm = a.onPenPalm) }
    }
    if (tab == SheetTab.AUDIO && steam) {
        if (s.directAudio != null && s.mic != null) SettingsGroup(stringResource(R.string.mode_audio)) {
            ToggleRow(host, "da", stringResource(R.string.mode_directaudio), stringResource(R.string.mode_directaudio_hint), s.directAudio, onChange = a.onDirectAudio)
            ToggleRow(host, "mic", stringResource(R.string.mode_mic), stringResource(R.string.mode_mic_hint), s.mic, onChange = a.onMic)
        }
    }
    if (tab == SheetTab.SESSION) {
        SettingsGroup(stringResource(R.string.mode_session)) {
            SuspendPolicyRow(
                host, stringResource(R.string.mode_suspend),
                stringResource(R.string.mode_suspend_hint),
                listOf(
                    SessionPrefs.SUSPEND_AUTO to stringResource(R.string.common_auto),
                    SessionPrefs.SUSPEND_MANUAL to stringResource(R.string.mode_suspend_manual),
                    SessionPrefs.SUSPEND_NEVER to stringResource(R.string.common_never),
                ) + if (steam) listOf(
                    SessionPrefs.SUSPEND_NATIVE to stringResource(R.string.mode_suspend_native),
                ) else emptyList(),
                s.suspendPolicy,
                note = stringResource(if (steam) R.string.mode_suspend_steam_note else R.string.mode_suspend_note),
                steam = steam, onPick = a.onSuspendPolicy,
            )
            if (steam && s.suspendPolicy != SessionPrefs.SUSPEND_NEVER) ToggleRow(
                host, "background-downloads", stringResource(R.string.mode_background_downloads),
                stringResource(R.string.mode_background_downloads_hint),
                s.steamDownloadsInBackground, onChange = a.onSteamDownloadsInBackground,
            )
            if (SessionPrefs.DISK_SPILL_AVAILABLE && (s.suspendPolicy != SessionPrefs.SUSPEND_NEVER || s.diskSpill)) ToggleRow(
                host, "disk-spill", stringResource(R.string.mode_disk_spill),
                stringResource(R.string.mode_disk_spill_hint), s.diskSpill, onChange = a.onDiskSpill,
            )
            if (s.syncBackend != null) ChoiceRow(
                host, "sync", stringResource(R.string.sync_backend_title), stringResource(R.string.sync_backend_hint),
                listOf(
                    SessionPrefs.SYNC_NTSYNC to stringResource(R.string.sync_backend_ntsync),
                    SessionPrefs.SYNC_FSYNC to stringResource(R.string.sync_backend_fsync),
                    SessionPrefs.SYNC_ESYNC to stringResource(R.string.sync_backend_esync),
                    SessionPrefs.SYNC_WINESERVER to stringResource(R.string.sync_backend_wineserver),
                ), s.syncBackend, onPick = a.onSyncBackend,
            )
        }
        if (s.pipSupported) SettingsGroup(stringResource(R.string.pip_title)) {
            ToggleRow(host, "pip-auto", stringResource(R.string.pip_auto), null,
                s.pipAutoEnter, onChange = a.onPipAutoEnter)
        }
        SettingsGroup(stringResource(R.string.mode_startup)) {
            ChoiceRow(
                host, "startup-session", stringResource(R.string.mode_startup_session),
                stringResource(R.string.mode_startup_session_hint),
                listOf(
                    SessionPrefs.STARTUP_OFF to stringResource(R.string.common_never),
                    SessionPrefs.STARTUP_STEAM to stringResource(R.string.rail_steam),
                    SessionPrefs.STARTUP_DESKTOP to stringResource(R.string.rail_desktop),
                ), s.startupSession, onPick = a.onStartupSession,
            )
        }
        extras.performance()
    }
    if (tab == SheetTab.LIBRARY && steam) {
        if (s.gameStorage != null) SettingsGroup(stringResource(R.string.mode_storage)) {
            val custom = s.gameStorage.isNotEmpty() && s.gameStorage != "off" && s.storageOptions.none { it.path == s.gameStorage }
            class StorageChoice(val path: String, val label: String, val chip: String, val saved: String)
            val internal = stringResource(R.string.mode_storage_internal)
            val options = buildList {
                add(StorageChoice(
                    "", if (s.storageOptions.isEmpty()) stringResource(R.string.mode_storage_auto_none) else stringResource(R.string.mode_storage_auto),
                    stringResource(R.string.mode_storage_auto_short), "",
                ))
                add(StorageChoice("off", internal, internal, ""))
                for (o in s.storageOptions) add(StorageChoice(o.path, o.label, o.label, o.name))
                if (custom) stringResource(R.string.mode_storage_folder, s.gameStorage).let { add(StorageChoice(s.gameStorage, it, it, it)) }
            }
            val open = host.open == "storage"
            SettingsRow(
                stringResource(R.string.mode_second_library),
                stringResource(R.string.second_library_import_hint),
                highlighted = open,
            ) {
                androidx.compose.foundation.layout.Box {
                    ValueChip(options.firstOrNull { it.path == s.gameStorage }?.chip ?: "-", open) { host.open = if (open) null else "storage" }
                    AnchoredMenu(
                        open, onDismiss = { if (host.open == "storage") host.open = null }, title = stringResource(R.string.mode_second_library),
                        note = stringResource(R.string.mode_storage_note).let { if (s.storageFat32) stringResource(R.string.main_storage_fat32) + "\n" + it else it },
                    ) { firstItemFocus ->
                        options.forEachIndexed { index, choice ->
                            MenuItem(choice.label, checked = choice.path == s.gameStorage, focusRequester = if (index == 0) firstItemFocus else null) {
                                a.onGameStorage(choice.path, choice.saved)
                                host.open = null
                            }
                        }
                        MenuItem(stringResource(R.string.mode_choose_folder), checked = false) { host.open = null; a.onPickGameStorageFolder() }
                    }
                }
            }
            ToggleRow(
                host, "storageDiagnostics", stringResource(R.string.mode_storage_diagnostics),
                stringResource(R.string.mode_storage_diagnostics_hint), s.storageDiagnostics,
                onChange = a.onStorageDiagnostics,
            )
        }
        if (s.gameStorage != null) SettingsGroup(stringResource(R.string.libraries_title), detail = stringResource(R.string.libraries_applies_next)) {
            var renaming by remember { mutableStateOf<com.droiddeck.launcher.session.SteamLibraries.Entry?>(null) }
            for (library in s.steamLibraries) {
                val attached = library.host.isDirectory
                SettingsRow(library.label, if (attached) library.path else stringResource(R.string.libraries_missing, library.path)) {
                    Row(horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(6.dp)) {
                        SecondaryButton(stringResource(R.string.libraries_rename), compact = true) { renaming = library }
                        SecondaryButton(stringResource(R.string.edit_remove), compact = true) { a.onRemoveSteamLibrary(library.id) }
                    }
                }
            }
            if (s.steamLibraries.size < com.droiddeck.launcher.session.SteamLibraries.MAX) for (found in s.foundSteamLibraries) {
                SettingsRow(
                    found.label,
                    stringResource(R.string.libraries_found_hint, pluralStringResource(R.plurals.mode_added_count, found.games, found.games), found.shown),
                ) {
                    SecondaryButton(stringResource(R.string.libraries_add_found), compact = true) { a.onAddFoundSteamLibrary(found.path) }
                }
            }
            if (s.allFilesAccessMissing && s.steamLibraries.size < com.droiddeck.launcher.session.SteamLibraries.MAX) {
                SettingsRow(stringResource(R.string.libraries_access_title), stringResource(R.string.libraries_access_hint)) {
                    SecondaryButton(stringResource(R.string.libraries_access_allow), compact = true, onClick = a.onAllowAllFilesAccess)
                }
            }
            SettingsRow(
                stringResource(R.string.libraries_add),
                if (s.steamLibraries.size < com.droiddeck.launcher.session.SteamLibraries.MAX) stringResource(R.string.libraries_hint)
                else stringResource(R.string.libraries_full, com.droiddeck.launcher.session.SteamLibraries.MAX),
            ) {
                SecondaryButton(
                    stringResource(R.string.mode_choose_folder),
                    enabled = s.steamLibraries.size < com.droiddeck.launcher.session.SteamLibraries.MAX,
                    onClick = a.onAddSteamLibrary,
                )
            }
            renaming?.let { library ->
                TextEntryDialog(stringResource(R.string.libraries_rename_title), library.label, onDismiss = { renaming = null }) { name ->
                    a.onRenameSteamLibrary(library.id, name)
                }
            }
        }
    }
    if (tab == SheetTab.STEAM && steam) {
        extras.account(host)
        SettingsGroup(stringResource(R.string.mode_client)) {
            ToggleRow(
                host, "mangoapp", stringResource(R.string.mode_mangoapp),
                stringResource(R.string.mode_mangoapp_hint),
                s.mangoapp, onChange = a.onMangoapp,
            )
            if (s.returnAfterGame != null) ToggleRow(
                host, "returnaftergame", stringResource(R.string.mode_return_after_game),
                stringResource(R.string.mode_return_after_game_hint),
                s.returnAfterGame, onChange = a.onReturnAfterGame,
            )
            if (s.shaderPrecache != null) ToggleRow(
                host, "shaderprecache", stringResource(R.string.mode_shader_precache),
                stringResource(R.string.mode_shader_precache_hint),
                s.shaderPrecache, onChange = a.onShaderPrecache,
            )
            if (s.valveProtonOnDemand != null) ToggleRow(
                host, "valveprotonondemand", stringResource(R.string.mode_valve_proton_on_demand), null,
                s.valveProtonOnDemand, onChange = a.onValveProtonOnDemand,
            )
            SettingsRow(
                stringResource(R.string.mode_steam_repair),
                stringResource(if (s.steamRepairQueued) R.string.mode_steam_repair_queued else R.string.mode_steam_repair_hint),
            ) {
                SecondaryButton(stringResource(R.string.mode_steam_repair_button), enabled = !s.steamRepairQueued, onClick = a.onSteamRepair)
            }
            if (s.steamClientArch != null) ChoiceRow(
                host, "clientArch", stringResource(R.string.mode_client_arch),
                clientArchHint(stringResource(R.string.common_applies_next_session), x64FexVersion(LocalContext.current)),
                listOf("arm64" to stringResource(R.string.mode_client_arch_arm64), "x86_64" to stringResource(R.string.mode_client_arch_x64)), s.steamClientArch,
                onPick = a.onSteamClientArch,
            )
        }
        if (s.integration != null) SteamIntegrationGroup(s.integration,
            onFeature = a.onIntegration, onAppInfo = a.onIntegrationAppInfo, onLocation = a.onIntegrationLocation)
    }
}

@Composable
internal fun ProtonOptions(
    syncBackend: String, fexPreset: String, forceSsbs: Boolean,
    onSyncBackend: (String) -> Unit, onFexPreset: (String) -> Unit, onForceSsbs: (Boolean) -> Unit,
) {
    val host = rememberMenuHost()
    SettingsRow(stringResource(R.string.sync_backend_title), stringResource(R.string.sync_backend_hint), stacked = true) {
        SegmentedTabs(
            listOf(
                SessionPrefs.SYNC_NTSYNC to stringResource(R.string.sync_backend_ntsync),
                SessionPrefs.SYNC_FSYNC to stringResource(R.string.sync_backend_fsync),
                SessionPrefs.SYNC_ESYNC to stringResource(R.string.sync_backend_esync),
                SessionPrefs.SYNC_WINESERVER to stringResource(R.string.sync_backend_wineserver),
            ),
            syncBackend,
        ) { id -> host.open = null; onSyncBackend(id) }
    }
    ChoiceRow(
        host, "fex", stringResource(R.string.fex_preset_title), stringResource(R.string.fex_next_launch),
        FexPreset.all.map { it.id to stringResource(it.label) }, fexPreset,
        note = stringResource(FexPreset.byId(fexPreset).detail), onPick = onFexPreset,
    )
    ToggleRow(host, "ssbs", stringResource(R.string.force_ssbs_title), stringResource(R.string.force_ssbs_hint), forceSsbs, onChange = onForceSsbs)
    GameEnvironmentRow()
}

@Composable
internal fun DeckyZipWarningDialog(onConfirm: () -> Unit, onCancel: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var left by remember { mutableIntStateOf(if (SessionPrefs.deckyZipWarningSeen(context)) 0 else DECKY_ZIP_WARNING_SECONDS) }
    androidx.compose.runtime.LaunchedEffect(Unit) {
        while (left > 0) {
            kotlinx.coroutines.delay(1000L)
            left--
        }
        SessionPrefs.setDeckyZipWarningSeen(context)
    }
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(stringResource(R.string.decky_zip_warning_title)) },
        text = { Text(stringResource(R.string.decky_zip_warning_text)) },
        confirmButton = {
            androidx.compose.material3.TextButton(onClick = onConfirm, enabled = left == 0, modifier = Modifier.focusGlide(CircleShape)) {
                Text(
                    if (left > 0) androidx.compose.ui.res.pluralStringResource(R.plurals.decky_zip_warning_wait, left, left)
                    else stringResource(R.string.decky_zip_warning_continue),
                )
            }
        },
        dismissButton = { androidx.compose.material3.TextButton(onClick = onCancel, modifier = Modifier.focusGlide(CircleShape)) { Text(stringResource(R.string.common_cancel)) } },
    )
}

private const val DECKY_ZIP_WARNING_SECONDS = 5

@Composable
internal fun DeckyUninstall(enabled: Boolean, onUninstall: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val label = stringResource(R.string.common_uninstall)
    val title = stringResource(R.string.mode_decky_remove_title)
    val note = stringResource(R.string.mode_decky_remove_text)
    val cancel = stringResource(R.string.common_cancel)
    var at by remember { mutableStateOf<androidx.compose.ui.geometry.Rect?>(null) }
    androidx.compose.foundation.layout.Box(Modifier.onGloballyPositioned { at = it.boundsInRoot() }) {
        SecondaryButton(label, enabled = enabled) {
            val from = at ?: return@SecondaryButton
            Steps.ask(StepAsk(
                anchor = from, side = StepSide.Left, accent = colors.error, pillCorner = 12.dp, items = 3,
                handle = { Text(label, fontSize = 15.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold, color = colors.error, maxLines = 1) },
            ) {
                StepTitle(title)
                Text(note, fontSize = 13.sp, color = colors.onSurfaceVariant, modifier = Modifier.stepItem(1).padding(start = 4.dp, bottom = 12.dp))
                Row(horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp, androidx.compose.ui.Alignment.End), modifier = Modifier.stepItem(2)) {
                    StepChoice(cancel, enabled = open, modifier = Modifier.focusRequester(first)) { Steps.fold() }
                    StepChoice(label, danger = true, enabled = open) { Steps.fold(); onUninstall() }
                }
            })
        }
    }
}

@Composable
internal fun SgdbKeyDialog(hasKey: Boolean, onSave: (String) -> Unit, onDismiss: () -> Unit) {
    var key by remember { mutableStateOf("") }
    com.droiddeck.launcher.ui.GlideAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.mode_sgdb_key)) },
        text = {
            androidx.compose.material3.OutlinedTextField(
                key, { v -> key = v.trim() }, label = { Text(stringResource(R.string.mode_sgdb_key)) },
                singleLine = true, visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Password),
                modifier = Modifier.fillMaxWidth().focusGlide(),
            )
        },
        confirmButton = { androidx.compose.material3.TextButton(onClick = { onSave(key) }, enabled = key.isNotEmpty(), modifier = Modifier.focusGlide(CircleShape)) { Text(stringResource(R.string.common_ok)) } },
        dismissButton = {
            androidx.compose.foundation.layout.Row {
                if (hasKey) androidx.compose.material3.TextButton(onClick = { onSave("") }, modifier = Modifier.focusGlide(CircleShape)) { Text(stringResource(R.string.common_delete)) }
                androidx.compose.material3.TextButton(onClick = onDismiss, modifier = Modifier.focusGlide(CircleShape)) { Text(stringResource(R.string.common_cancel)) }
            }
        },
    )
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun CustomResolutionDialog(initial: Pair<Int, Int>?, onSave: (Pair<Int, Int>) -> Unit, onDismiss: () -> Unit, portrait: Boolean = false) {
    var w by remember { mutableStateOf(initial?.first?.toString() ?: "") }
    var h by remember { mutableStateOf(initial?.second?.toString() ?: "") }
    val parsed = if (portrait) SessionPrefs.parseOrientedResolution("${w}x$h") else SessionPrefs.parseResolution("${w}x$h")
    com.droiddeck.launcher.ui.GlideAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.mode_custom_res_title)) },
        text = {
            androidx.compose.foundation.layout.Column {
                Text(
                    stringResource(R.string.mode_custom_res_text),
                    fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                androidx.compose.foundation.layout.Row(
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                    modifier = Modifier.padding(top = 12.dp),
                ) {
                    val numbers = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Number)
                    androidx.compose.material3.OutlinedTextField(
                        w, { v -> w = v.filter(Char::isDigit).take(4) }, label = { Text(stringResource(R.string.mode_width)) },
                        singleLine = true, keyboardOptions = numbers, modifier = Modifier.weight(1f).focusGlide(),
                    )
                    Text("×", fontSize = 18.sp, modifier = Modifier.padding(horizontal = 10.dp))
                    androidx.compose.material3.OutlinedTextField(
                        h, { v -> h = v.filter(Char::isDigit).take(4) }, label = { Text(stringResource(R.string.mode_height)) },
                        singleLine = true, keyboardOptions = numbers, modifier = Modifier.weight(1f).focusGlide(),
                    )
                }
                androidx.compose.foundation.layout.FlowRow(
                    horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(6.dp),
                    modifier = Modifier.padding(top = 10.dp),
                ) {
                    for ((pw, ph, tag) in listOf(Triple(960, 720, "4:3"), Triple(1024, 768, "4:3"), Triple(1280, 960, "4:3"), Triple(1280, 800, "16:10"), Triple(1152, 648, "16:9"), Triple(1280, 720, "16:9"))) {
                        androidx.compose.material3.AssistChip(
                            onClick = { w = pw.toString(); h = ph.toString() },
                            label = { Text("$pw×$ph · $tag", fontSize = 12.sp) },
                            modifier = Modifier.focusGlide(),
                        )
                    }
                }
                if (parsed == null && (w.isNotEmpty() || h.isNotEmpty())) Text(
                    stringResource(R.string.mode_custom_res_range), fontSize = 12.sp, color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
        },
        confirmButton = { androidx.compose.material3.TextButton(enabled = parsed != null, onClick = { parsed?.let(onSave) }, modifier = Modifier.focusGlide(CircleShape)) { Text(stringResource(R.string.common_use)) } },
        dismissButton = { androidx.compose.material3.TextButton(onClick = onDismiss, modifier = Modifier.focusGlide(CircleShape)) { Text(stringResource(R.string.common_cancel)) } },
    )
}

@Composable
internal fun CustomFollowScaleDialog(initial: Float?, onSave: (Float) -> Unit, onDismiss: () -> Unit) {
    var text by remember { mutableStateOf(initial?.let(com.droiddeck.launcher.session.SessionDisplay::formatScale) ?: "") }
    val parsed = com.droiddeck.launcher.session.SessionDisplay.parseFollowScale(text)
    com.droiddeck.launcher.ui.GlideAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.display_follow_screen_scaled, "…")) },
        text = {
            androidx.compose.material3.OutlinedTextField(
                text, { v -> text = v.filter { it.isDigit() || it == '.' || it == ',' }.take(4) },
                label = { Text("÷") }, singleLine = true, isError = parsed == null && text.isNotEmpty(),
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Decimal),
                modifier = Modifier.focusGlide(),
            )
        },
        confirmButton = { androidx.compose.material3.TextButton(enabled = parsed != null, onClick = { parsed?.let(onSave) }, modifier = Modifier.focusGlide(CircleShape)) { Text(stringResource(R.string.common_use)) } },
        dismissButton = { androidx.compose.material3.TextButton(onClick = onDismiss, modifier = Modifier.focusGlide(CircleShape)) { Text(stringResource(R.string.common_cancel)) } },
    )
}

@Composable
internal fun PicturePositionRow(
    host: MenuHost, position: String,
    chipModifier: Modifier = Modifier,
    key: String = "picture-position",
    @androidx.annotation.StringRes labelRes: Int = R.string.display_picture_position,
    onPick: (String) -> Unit,
) {
    ChoiceRow(host, key, stringResource(labelRes), null,
        listOf(
            "center" to stringResource(R.string.display_position_center),
            "top" to stringResource(R.string.display_position_top),
            "bottom" to stringResource(R.string.display_position_bottom),
            "left" to stringResource(R.string.display_position_left),
            "right" to stringResource(R.string.display_position_right),
        ),
        position, chipModifier = chipModifier, onPick = onPick)
}
