package com.droiddeck.launcher.ui

import com.droiddeck.launcher.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.droiddeck.launcher.frontend.Library
import com.droiddeck.launcher.session.GpuClockPin
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.session.VramCap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class CoreRow(val core: Int, val label: String)

@Composable
fun PerformancePage(
    cores: List<CoreRow>,
    clientOverride: Boolean,
    clientCores: Set<Int>,
    gameCores: Set<Int>,
    paceCores: Boolean,
    steamSleep: Boolean?,
    tuSysmem: Boolean,
    zinkLazy: Boolean,
    glThread: Boolean,
    noGlError: Boolean,
    noXalia: Boolean,
    fastSync: Boolean,
    syncFallback: Boolean,
    fsyncFirst: Boolean,
    gamescopeRealtime: Boolean,
    gpuClockPin: Boolean,
    steamUiLite: String,
    steamDownloadPause: String,
    nativeDesktopAvailable: Boolean,
    desktopAsUser: Boolean,
    cursorComposite: Boolean,
    guestHostname: String,
    phantomWarning: String?,
    onClientOverride: (Boolean) -> Unit,
    onPaceCores: (Boolean) -> Unit,
    onSteamSleep: (Boolean) -> Unit,
    onTuSysmem: (Boolean) -> Unit,
    onZinkLazy: (Boolean) -> Unit,
    onGlThread: (Boolean) -> Unit,
    onNoGlError: (Boolean) -> Unit,
    onNoXalia: (Boolean) -> Unit,
    onFastSync: (Boolean) -> Unit,
    onSyncFallback: (Boolean) -> Unit,
    onFsyncFirst: (Boolean) -> Unit,
    onGamescopeRealtime: (Boolean) -> Unit,
    onGpuClockPin: (Boolean) -> Unit,
    onSteamUiLite: (String) -> Unit,
    onSteamDownloadPause: (String) -> Unit,
    onDesktopAsUser: (Boolean) -> Unit,
    onCursorComposite: (Boolean) -> Unit,
    onGuestHostname: (String) -> Unit,
    onClientCore: (Int, Boolean) -> Unit,
    onGameCore: (Int, Boolean) -> Unit,
    onDismiss: () -> Unit,
    embedded: Boolean = false,
    memory: @Composable () -> Unit = {},
    games: List<Library.SteamGame> = emptyList(),
) {
    val host = rememberMenuHost()
    val colors = MaterialTheme.colorScheme
    val coreItems = cores.map { it.core to it.label }
    var showCompatibility by rememberSaveable { mutableStateOf(false) }
    var hostnameDraft by remember(guestHostname) { mutableStateOf(guestHostname) }
    val jump = SettingsJump.target
    val compatibilityLabels = listOf(
        R.string.perf_glthread, R.string.perf_zink, R.string.perf_noglerror, R.string.perf_gsrealtime,
        R.string.perf_sysmem, R.string.perf_xalia, R.string.perf_esync, R.string.perf_fsync,
        R.string.perf_fastsync,
        R.string.perf_cursor_composite, R.string.perf_hostname, R.string.perf_desktop_as_user,
    ).map { stringResource(it) }
    LaunchedEffect(jump) {
        if (jump != null && jump.label in compatibilityLabels) showCompatibility = true
    }
    val body: @Composable () -> Unit = {
        SettingsGroup(stringResource(R.string.setup_performance_cpu)) {
            ToggleRow(
                host, "override", stringResource(R.string.perf_override),
                stringResource(R.string.perf_override_hint),
                clientOverride, sideBySide = true, onChange = onClientOverride,
            )
            MultiRow(
                host, "clientCores", stringResource(R.string.perf_client_cores), if (clientOverride) stringResource(R.string.perf_client_cores_on) else stringResource(R.string.perf_client_cores_off),
                coreItems, clientCores, enabled = clientOverride, sideBySide = true, onToggle = onClientCore,
            )
            MultiRow(
                host, "gameCores", stringResource(R.string.perf_game_cores),
                stringResource(R.string.perf_game_cores_hint),
                coreItems, gameCores, sideBySide = true, onToggle = onGameCore,
            )
        }
        SettingsGroup(stringResource(R.string.setup_performance_graphics), key = "performance-gpu") {
            ToggleRow(
                host, "paceCores", stringResource(R.string.perf_pace_cores),
                stringResource(R.string.perf_pace_cores_hint),
                paceCores, sideBySide = true, onChange = onPaceCores,
            )
            if (steamSleep != null) ToggleRow(
                host, "steamSleep", stringResource(R.string.perf_steam_sleep),
                stringResource(R.string.perf_steam_sleep_hint),
                steamSleep, sideBySide = true, onChange = onSteamSleep,
            )
            if (GpuClockPin.supported) ToggleRow(
                host, "gpuclock", stringResource(R.string.perf_gpuclock), null,
                gpuClockPin, sideBySide = true, onChange = onGpuClockPin,
            )
            GraphicsMemoryLimitRow(host)
            GameSpaceFanRow(host)
            ShaderPrecompRows(host, games)
        }
        SettingsGroup(stringResource(R.string.perf_steam_ui)) {
            val choices = listOf(
                SessionPrefs.STEAM_UI_AUTO to stringResource(R.string.common_auto),
                SessionPrefs.STEAM_UI_ON to stringResource(R.string.app_fex_on),
                SessionPrefs.STEAM_UI_OFF to stringResource(R.string.app_fex_off),
            )
            ChoiceRow(
                host, "steam-ui-lite", stringResource(R.string.perf_steam_ui_lite), stringResource(R.string.perf_steam_ui_lite_hint),
                choices, steamUiLite, onPick = onSteamUiLite, sideBySide = true,
            )
            ChoiceRow(
                host, "steam-download-pause", stringResource(R.string.perf_steam_download_pause),
                stringResource(R.string.perf_steam_download_pause_hint),
                choices, steamDownloadPause, onPick = onSteamDownloadPause, sideBySide = true,
            )
        }
        memory()
        if (embedded) SettingsGroup(stringResource(R.string.setup_performance_advanced)) {
            ActionRow(
                stringResource(R.string.setup_performance_compatibility), stringResource(R.string.setup_performance_compatibility_hint),
                stringResource(if (showCompatibility) R.string.common_close else R.string.setup_expand_open),
                onClick = { showCompatibility = !showCompatibility }, sideBySide = true,
            )
        }
        if (!embedded || showCompatibility) {
            SettingsGroup(stringResource(R.string.perf_client_ui)) {
                ToggleRow(
                    host, "glthread", stringResource(R.string.perf_glthread),
                    stringResource(R.string.perf_glthread_hint),
                    glThread, onChange = onGlThread,
                )
                ToggleRow(
                    host, "zink", stringResource(R.string.perf_zink),
                    stringResource(R.string.perf_zink_hint),
                    zinkLazy, onChange = onZinkLazy,
                )
                ToggleRow(
                    host, "noglerror", stringResource(R.string.perf_noglerror),
                    stringResource(R.string.perf_noglerror_hint),
                    noGlError, onChange = onNoGlError,
                )
                ToggleRow(
                    host, "gsrealtime", stringResource(R.string.perf_gsrealtime),
                    stringResource(R.string.perf_gsrealtime_hint),
                    gamescopeRealtime, onChange = onGamescopeRealtime,
                )
            }
            SettingsGroup(stringResource(R.string.perf_fixes)) {
                ToggleRow(
                    host, "sysmem", stringResource(R.string.perf_sysmem),
                    stringResource(R.string.perf_sysmem_hint),
                    tuSysmem, onChange = onTuSysmem,
                )
                ToggleRow(
                    host, "xalia", stringResource(R.string.perf_xalia),
                    stringResource(R.string.perf_xalia_hint),
                    noXalia, onChange = onNoXalia,
                )
                ToggleRow(
                    host, "syncfallback", stringResource(R.string.perf_esync),
                    stringResource(R.string.perf_esync_hint),
                    syncFallback, onChange = onSyncFallback,
                )
                ToggleRow(
                    host, "fsyncfirst", stringResource(R.string.perf_fsync),
                    stringResource(R.string.perf_fsync_hint),
                    fsyncFirst, onChange = onFsyncFirst,
                )
                ToggleRow(
                    host, "fastsync", stringResource(R.string.perf_fastsync),
                    stringResource(R.string.perf_fastsync_hint),
                    fastSync, onChange = onFastSync,
                )
                ToggleRow(
                    host, "cursorcomposite", stringResource(R.string.perf_cursor_composite),
                    stringResource(R.string.perf_cursor_composite_hint),
                    cursorComposite, onChange = onCursorComposite,
                )
            }
            SettingsGroup(stringResource(R.string.perf_identity)) {
                val valid = SessionPrefs.validGuestHostname(hostnameDraft) != null
                SettingsRow(
                    stringResource(R.string.perf_hostname),
                    if (valid || hostnameDraft.isBlank()) stringResource(R.string.perf_hostname_hint, SessionPrefs.DEFAULT_GUEST_HOSTNAME)
                    else stringResource(R.string.perf_hostname_invalid),
                ) {
                    OutlinedTextField(
                        hostnameDraft, { v ->
                            hostnameDraft = v.take(63)
                            if (hostnameDraft.isBlank() || SessionPrefs.validGuestHostname(hostnameDraft) != null) onGuestHostname(hostnameDraft)
                        },
                        singleLine = true, isError = !valid && hostnameDraft.isNotBlank(),
                        placeholder = { Text(SessionPrefs.DEFAULT_GUEST_HOSTNAME) },
                        modifier = Modifier.width(220.dp).focusGlide(),
                    )
                }
                ToggleRow(
                    host, "desktopasuser", stringResource(R.string.perf_desktop_as_user),
                    stringResource(R.string.perf_desktop_as_user_hint),
                    desktopAsUser && nativeDesktopAvailable, enabled = nativeDesktopAvailable,
                    onChange = onDesktopAsUser,
                )
            }
        }
        if (phantomWarning != null) {
            Spacer(Modifier.height(16.dp))
            Column(
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(colors.error.copy(alpha = 0.08f))
                    .border(1.dp, colors.error.copy(alpha = 0.4f), RoundedCornerShape(12.dp)).padding(12.dp),
            ) {
                Text(stringResource(R.string.perf_phantom_warning), fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = colors.error)
                Text(phantomWarning, fontSize = 12.sp, color = colors.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
            }
        }
    }
    if (embedded) body() else SettingsPage(
        host, title = stringResource(R.string.perf_title),
        lede = stringResource(R.string.perf_lede),
        onBack = onDismiss,
    ) { body() }
}

@Composable
internal fun GpuClockGroup(host: MenuHost, on: Boolean, chipModifier: Modifier = Modifier, onChange: (Boolean) -> Unit) {
    SettingsGroup(stringResource(R.string.perf_gpu), key = "performance-gpu") {
        ToggleRow(
            host, "gpuclock", stringResource(R.string.perf_gpuclock),
            null,
            on, chipModifier = chipModifier, onChange = onChange,
        )
    }
}

@Composable
private fun GraphicsMemoryLimitRow(host: MenuHost) {
    val context = LocalContext.current
    val totalRamMb = remember {
        val info = android.app.ActivityManager.MemoryInfo()
        context.getSystemService(android.app.ActivityManager::class.java)?.getMemoryInfo(info)
        info.totalMem shr 20
    }
    var limit by remember { mutableStateOf(SessionPrefs.graphicsMemoryLimitMb(context)) }
    val choices = VramCap.choices(totalRamMb).let { if (limit in it) it else it + limit }
    ChoiceRow(
        host, "graphics-memory-limit", stringResource(R.string.perf_graphics_memory_limit),
        stringResource(R.string.perf_graphics_memory_limit_hint),
        choices.map { mb ->
            mb to if (mb == VramCap.OFF) stringResource(R.string.game_env_off) else stringResource(R.string.perf_graphics_memory_gb, mb / 1024)
        },
        limit, sideBySide = true,
    ) {
        SessionPrefs.setGraphicsMemoryLimitMb(context, it)
        limit = it
    }
}

@Composable
private fun GameSpaceFanRow(host: MenuHost) {
    val context = LocalContext.current
    val supported by produceState(false) {
        value = withContext(Dispatchers.IO) { com.droiddeck.launcher.power.GameSpaceFan.supported(context) }
    }
    if (!supported) return
    var on by remember { mutableStateOf(com.droiddeck.launcher.power.GameSpaceFan.enabled(context)) }
    ToggleRow(
        host, "menuFanOff", stringResource(R.string.perf_menu_fan_off), stringResource(R.string.perf_menu_fan_off_hint),
        on, sideBySide = true,
    ) {
        com.droiddeck.launcher.power.GameSpaceFan.setEnabled(context, it)
        on = it
    }
}
