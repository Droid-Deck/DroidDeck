package com.droiddeck.launcher.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.droiddeck.launcher.R
import com.droiddeck.launcher.core.GameEnvironment
import com.droiddeck.launcher.core.GameUpscaler
import com.droiddeck.launcher.core.UpscalerDllScan
import com.droiddeck.launcher.frontend.Library
import com.droiddeck.launcher.gpu.NpuFgGraph
import com.droiddeck.launcher.session.GameEnvironmentStore
import com.droiddeck.launcher.session.ProtonDefault
import com.droiddeck.launcher.session.UpscaleComponent
import com.droiddeck.launcher.session.UpscaleNpuCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.Locale

// More > NPU: the in-game upscaler of every game in one place (on or off, engine, render size), the phone's NPU and
// what runs now. Settings are the same per-game profile entries the game page and Components use.

/** Set to a game's profile key to open that game here the next time the NPU tab shows (Components > Upscaler). */
internal object NpuPageNav {
    var openGame by mutableStateOf<String?>(null)
}

private const val NPU_OVERVIEW = "overview"
private const val NPU_GAMES = "games"
private val NPU_TABS = listOf(NPU_OVERVIEW, NPU_GAMES)
private val NPU_TAB_LABELS = mapOf(NPU_OVERVIEW to R.string.setup_tab_overview, NPU_GAMES to R.string.content_games)
private fun npuTabStep(current: String, by: Int): String =
    NPU_TABS[((NPU_TABS.indexOf(current) + by) % NPU_TABS.size + NPU_TABS.size) % NPU_TABS.size]

private enum class NpuFilter { ALL, ACTIVE, OFF }

/** The NPU now: usable, switched off for now (the Odin 3 Portal at stock), or none these files serve. */
private enum class NpuState { READY, OFF, NONE }

private data class NpuInfo(val state: NpuState, val arch: String?, val chip: String, val device: String)

/** "AYN Odin3 Portal": maker and model, the maker left out when the model already starts with it. */
private fun deviceName(): String {
    val maker = android.os.Build.MANUFACTURER.orEmpty().trim()
    val model = android.os.Build.MODEL.orEmpty().trim()
    if (maker.isEmpty() || model.startsWith(maker, ignoreCase = true)) return model
    return (if (maker.length <= 3) maker.uppercase() else maker.replaceFirstChar { it.titlecase() }) + " " + model
}

private fun readNpuInfo(): NpuInfo {
    val on = runCatching { UpscaleComponent.npuArch() }.getOrNull()
    val off = if (on == null) runCatching { UpscaleComponent.npuOffArch() }.getOrNull() else null
    val chip = runCatching { com.droiddeck.launcher.gpu.SocNames.label() }.getOrDefault("")
    return NpuInfo(if (on != null) NpuState.READY else if (off != null) NpuState.OFF else NpuState.NONE, on ?: off, chip, deviceName())
}

/** The Proton a game starts with, by its shown name, and whether that is the default (the game has no pick). */
private data class ProtonShown(val name: String, val isDefault: Boolean)

private fun protonShown(context: android.content.Context, scope: String): ProtonShown? {
    val own = ProtonDefault.gameChoice(context, scope)
    val pick = own?.let { it.valve to it.dir } ?: ProtonDefault.defaultChoice(context) ?: return null
    val tool = ProtonDefault.state(context).tools.firstOrNull { it.valve == pick.first && it.dir == pick.second }
    val name = tool?.display?.takeIf { it.isNotEmpty() } ?: pick.second.ifEmpty { tool?.name.orEmpty() }
    return name.takeIf { it.isNotEmpty() }?.let { ProtonShown(it, own == null) }
}

/**
 * The game's folder scan is finished, or there is none to wait for (DroidDeck does not know the folder). Until then a
 * game that is off cannot be switched on: the scan decides whether it ships an upscaler the bridges replace.
 */
private fun scanDone(game: Library.SteamGame, scans: Map<String, Set<UpscalerDllScan.Kind>?>): Boolean =
    game.gameFiles == null || scans.containsKey(game.profileKey)

/** A game that is off can be switched on: its scan is done and did not find "none". */
private fun canSwitchOn(game: Library.SteamGame, scans: Map<String, Set<UpscalerDllScan.Kind>?>): Boolean =
    scanDone(game, scans) && scans[game.profileKey]?.isEmpty() != true

/** The layer's status while a game runs with the upscaler, and that game's profile key. */
private data class NpuLive(val status: GameUpscaler.Status, val scope: String)

private fun Library.SteamGame.upscalerShown(): Boolean = !soundtrack && library != Library.EPIC_LAUNCHER

private fun dims(text: String): String = text.replace('x', '×')

private fun ms(value: Float?): String = value?.let { String.format(Locale.getDefault(), "%.1f", it) } ?: "–"

@Composable
internal fun upscaleModeLabel(mode: GameUpscaler.Mode?): String = stringResource(
    when (mode) {
        null -> R.string.game_upscaler_off
        GameUpscaler.Mode.AUTO -> R.string.game_upscaler_auto
        GameUpscaler.Mode.FSR_XESS -> R.string.game_upscaler_mode_fsr
        GameUpscaler.Mode.DLSS -> R.string.game_upscaler_mode_dlss
        GameUpscaler.Mode.NATIVE_FSR4 -> R.string.game_upscaler_mode_native
    },
)

@Composable
internal fun upscaleEngineLabel(engine: GameUpscaler.Engine): String = stringResource(
    when (engine) {
        GameUpscaler.Engine.FSR4_LITE_GPU -> R.string.game_upscaler_engine_fsr4_lite
        GameUpscaler.Engine.FSR4_FULL_GPU -> R.string.game_upscaler_engine_fsr4_full
        GameUpscaler.Engine.XESS -> R.string.game_upscaler_engine_xess
        GameUpscaler.Engine.BASIC -> R.string.game_upscaler_engine_basic
        GameUpscaler.Engine.SGSR2 -> R.string.game_upscaler_engine_sgsr2
        GameUpscaler.Engine.FSR4_NPU -> R.string.game_upscaler_engine_fsr4_npu
        GameUpscaler.Engine.FSR4_LITE_NPU -> R.string.game_upscaler_engine_fsr4_lite_npu
    },
)

/** The engine a game's choice shows: what it runs here, marked when it waits for a switched-off NPU. */
@Composable
private fun engineShown(engine: GameUpscaler.Engine, npu: NpuState): String = when {
    engine.npu && npu == NpuState.OFF -> upscaleEngineLabel(engine) + " · " + stringResource(R.string.game_upscaler_npu_off)
    else -> upscaleEngineLabel(GameUpscaler.effectiveEngine(engine, npu == NpuState.READY))
}

@Composable
internal fun NpuTabPage(s: FrontEndState, a: FrontEndActions, modifier: Modifier) {
    val appContext = LocalContext.current.applicationContext
    val inputMode = LocalInputModeManager.current
    var tab by rememberSaveable { mutableStateOf(NPU_OVERVIEW) }
    var gameKey by rememberSaveable { mutableStateOf<String?>(null) }
    var filter by rememberSaveable { mutableStateOf(NpuFilter.ALL) }
    var recheck by remember { mutableIntStateOf(0) }
    val settings = rememberGameSettings("")
    // Bumped by every save from this page: a refresh read before a save finished must not replace what it wrote.
    val saves = remember { intArrayOf(0) }
    fun save(change: (android.content.Context) -> GameEnvironment.Config?) {
        saves[0]++
        settings.save(change)
    }
    val games = remember(s.steamGames) {
        s.steamGames.filter { it.upscalerShown() }.distinctBy { it.profileKey }.sortedBy { it.name.lowercase() }
    }
    val npu by produceState<NpuInfo?>(null, recheck) { value = withContext(Dispatchers.IO) { readNpuInfo() } }
    // Read again whenever the page shows or is checked again: the in-game menu and the game page change it too.
    LaunchedEffect(recheck) {
        // A save that is running posts its own result; a read now could only return what it replaces.
        if (settings.saving) return@LaunchedEffect
        val before = saves[0]
        val read = withContext(Dispatchers.IO) { runCatching { GameEnvironmentStore.read(appContext) }.getOrNull() }
        if (read != null && before == saves[0] && !settings.saving) settings.config = read
    }
    val scans = remember { androidx.compose.runtime.mutableStateMapOf<String, Set<UpscalerDllScan.Kind>?>() }
    LaunchedEffect(games, recheck) {
        scans.keys.filter { scans[it] == null }.forEach { scans.remove(it) }
        for (g in games) {
            val dir = g.gameFiles ?: continue
            if (scans.containsKey(g.profileKey)) continue
            scans[g.profileKey] = withContext(Dispatchers.IO) { runCatching { UpscalerDllScan.scanCached(dir) }.getOrNull() }
        }
    }
    var live by remember { mutableStateOf<NpuLive?>(null) }
    LaunchedEffect(Unit) {
        while (true) {
            live = withContext(Dispatchers.IO) {
                runCatching {
                    val st = UpscaleComponent.status(appContext)
                    val scope = UpscaleComponent.launchScan(appContext)?.appId
                    if (st != null && !scope.isNullOrEmpty()) NpuLive(st, scope) else null
                }.getOrNull()
            }
            delay(1000)
        }
    }
    LaunchedEffect(NpuPageNav.openGame) {
        val key = NpuPageNav.openGame ?: return@LaunchedEffect
        NpuPageNav.openGame = null
        tab = NPU_GAMES
        gameKey = key
        recheck++
    }
    val choices = settings.config?.let { c -> games.associate { it.profileKey to GameUpscaler.choice(c, it.profileKey) } }.orEmpty()
    val tabFocus = remember { NPU_TABS.associateWith { FocusRequester() } }
    val cardFocus = remember { HashMap<String, FocusRequester>() }
    val pageTop = remember { FocusRequester() }
    val game = games.firstOrNull { it.profileKey == gameKey }

    val seenGame = remember { arrayOf(gameKey) }
    LaunchedEffect(gameKey) {
        val closed = seenGame[0]
        seenGame[0] = gameKey
        if (closed == gameKey || inputMode.inputMode != InputMode.Keyboard) return@LaunchedEffect
        if (gameKey != null) focusSoon { pageTop } else if (closed != null) focusSoon { cardFocus[closed] ?: tabFocus.getValue(NPU_GAMES) }
    }
    BackHandler(enabled = game != null) { gameKey = null }
    fun pickTab(t: String) {
        if (t == tab) return
        tab = t
        gameKey = null
        if (inputMode.inputMode == InputMode.Keyboard) tabFocus[t]?.let { r -> runCatching { r.requestFocus() } }
    }
    fun stepGame(by: Int) {
        val i = games.indexOfFirst { it.profileKey == gameKey }.takeIf { it >= 0 } ?: return
        gameKey = games[((i + by) % games.size + games.size) % games.size].profileKey
    }

    Column(
        modifier.verticalScroll(rememberScrollState()).padding(bottom = 24.dp)
            .bumpers(
                onPrevious = { if (game != null) stepGame(-1) else pickTab(npuTabStep(tab, -1)) },
                onNext = { if (game != null) stepGame(1) else pickTab(npuTabStep(tab, 1)) },
            ),
    ) {
        PageHeader(stringResource(R.string.rail_npu)) {
            Spacer(Modifier.weight(1f))
            ToolIcon(Icons.Outlined.Refresh, stringResource(R.string.npu_recheck)) { recheck++ }
        }
        if (game != null) {
            NpuGamePage(
                game = game, config = settings.config, npu = npu, live = live?.takeIf { it.scope == game.profileKey },
                scan = scans[game.profileKey], scanned = scanDone(game, scans), saving = settings.saving, top = pageTop,
                save = ::save, onBack = { gameKey = null }, onProfile = { a.onGameComponents(game) },
            )
            return@Column
        }
        PageTabs(tab, tabFocus, fill = true, modifier = Modifier.fillMaxWidth(), tabs = NPU_TABS, labels = NPU_TAB_LABELS, step = ::npuTabStep) { pickTab(it) }
        Spacer(Modifier.height(4.dp))
        when (tab) {
            NPU_OVERVIEW -> NpuOverview(
                npu = npu, games = games, choices = choices, live = live,
                onOpen = { gameKey = it }, onGames = { pickTab(NPU_GAMES) },
            )
            else -> NpuGames(
                games = games, choices = choices, npu = npu?.state ?: NpuState.NONE, live = live, scans = scans,
                filter = filter, onFilter = { filter = it }, cardFocus = cardFocus, ready = settings.config != null && !settings.saving,
                onOpen = { gameKey = it },
                onToggle = { g, on ->
                    val state = npu?.state ?: NpuState.NONE
                    val previous = choices[g.profileKey]
                    val next = if (on) GameUpscaler.Choice(GameUpscaler.Mode.AUTO,
                        engine = defaultUpscaleEngine(npuDefaultHere(appContext, state == NpuState.READY, state == NpuState.OFF))) else null
                    saveUpscaleChoice(appContext, g.profileKey, previous, next, state == NpuState.READY, state == NpuState.OFF, ::save)
                },
            )
        }
    }
}

/** Two columns side by side when the page is wide enough, else one under the other. */
@Composable
private fun TwoColumns(first: @Composable ColumnScope.() -> Unit, second: @Composable ColumnScope.() -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (maxWidth >= 600.dp) Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.Top) {
            Column(Modifier.weight(1.1f), content = first)
            Column(Modifier.weight(1f), content = second)
        } else Column {
            first()
            second()
        }
    }
}

@Composable
private fun StatePill(running: Boolean, active: Boolean, noUpscaler: Boolean) {
    val pal = LocalPalette.current
    val colors = MaterialTheme.colorScheme
    when {
        running -> TagPill(stringResource(R.string.npu_running), pal.signal)
        active -> TagPill(stringResource(R.string.npu_active), pal.good)
        noUpscaler -> TagPill(stringResource(R.string.npu_no_upscaler), colors.onSurfaceVariant)
        else -> TagPill(stringResource(R.string.game_upscaler_off), colors.onSurfaceVariant)
    }
}

@Composable
private fun NpuStatePill(state: NpuState) {
    val pal = LocalPalette.current
    when (state) {
        NpuState.READY -> TagPill(stringResource(R.string.npu_state_ready), pal.good)
        NpuState.OFF -> TagPill(stringResource(R.string.game_upscaler_npu_off), pal.warning)
        NpuState.NONE -> TagPill(stringResource(R.string.npu_state_none), MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun GameArt(game: Library.SteamGame, modifier: Modifier) {
    val art = game.hero ?: game.art
    Box(modifier.aspectRatio(16f / 9f).clip(RoundedCornerShape(10.dp)).background(artBrush(hueOf(game.name)))) {
        if (art != null) AsyncImage(model = art, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
    }
}

@Composable
private fun ValueText(text: String, dim: Boolean = false, lines: Int = 1) {
    val colors = MaterialTheme.colorScheme
    Text(
        text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = lines, overflow = TextOverflow.Ellipsis,
        color = if (dim) colors.onSurfaceVariant else colors.onBackground,
        textAlign = androidx.compose.ui.text.style.TextAlign.End,
        modifier = Modifier.widthIn(max = 280.dp),
    )
}

/** The upscaler files for [engine] (and the Prepare NPU row when it runs on the NPU here). */
@Composable
private fun FilesRows(engine: GameUpscaler.Engine, npu: NpuState) {
    val appContext = LocalContext.current.applicationContext
    val npuHere = npu == NpuState.READY
    val groups = remember(engine, npuHere) { UpscaleComponent.groups(engine, npuHere) }
    val files by UpscaleComponent.state.collectAsState()
    val ready by produceState(false, files, groups) {
        value = withContext(Dispatchers.IO) { runCatching { UpscaleComponent.ready(appContext, groups) }.getOrDefault(false) }
    }
    val fetch = {
        UpscaleComponent.ensure(appContext, groups) { ok -> if (ok) UpscaleNpuCache.afterFiles(appContext, prep = engine.npu && npuHere) }
    }
    SettingsRow(stringResource(R.string.game_upscaler_files), null) {
        when (val f = files) {
            is UpscaleComponent.State.Downloading -> SecondaryButton(
                stringResource(R.string.game_upscaler_files_downloading, (f.progress * 100).toInt()), enabled = false, fillLevel = f.progress,
            ) {}
            else -> if (ready) ValueText(stringResource(R.string.game_upscaler_files_ready))
                else SecondaryButton(
                    if (f is UpscaleComponent.State.Failed) stringResource(R.string.game_upscaler_files_failed, f.message)
                    else stringResource(R.string.common_download),
                    onClick = fetch,
                )
        }
    }
    if (engine.npu && npuHere) {
        val prep = rememberNpuPrep()
        SettingsRow(npuPrepLabel(prep), null) {
            SecondaryButton(npuPrepButton(prep), enabled = ready && prep?.running == null, fillLevel = npuPrepFill(prep)) {
                UpscaleNpuCache.prepare(appContext)
            }
        }
    }
}

@Composable
private fun RifeModelRow(npu: NpuState) {
    val appContext = LocalContext.current.applicationContext
    val state by NpuFgGraph.state.collectAsState()
    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { NpuFgGraph.revalidate(appContext) } }
    val installed by produceState(false, state) {
        value = withContext(Dispatchers.IO) { NpuFgGraph.modelInstalled(appContext) }
    }
    val canFetch = npu == NpuState.READY
    val hint = if (npu == NpuState.OFF) stringResource(R.string.game_upscaler_npu_off) else null
    SettingsRow(stringResource(R.string.npu_fg_model), hint) {
        when (val s = state) {
            is NpuFgGraph.State.Downloading -> SecondaryButton(
                stringResource(R.string.npu_fg_downloading, (s.progress * 100).toInt()), enabled = false, fillLevel = s.progress,
            ) {}
            else -> Row(
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (installed) TagPill(stringResource(R.string.npu_state_ready), LocalPalette.current.good)
                if (!installed || s !is NpuFgGraph.State.Ready) {
                    SecondaryButton(
                        if (s is NpuFgGraph.State.Failed) stringResource(R.string.npu_fg_failed)
                        else stringResource(R.string.common_download),
                        enabled = canFetch,
                    ) { NpuFgGraph.ensure(appContext) }
                }
                if (installed) {
                    SecondaryButton(stringResource(R.string.common_delete), compact = true) { NpuFgGraph.delete(appContext) }
                }
            }
        }
    }
}

@Composable
private fun NpuOverview(
    npu: NpuInfo?, games: List<Library.SteamGame>, choices: Map<String, GameUpscaler.Choice?>, live: NpuLive?,
    onOpen: (String) -> Unit, onGames: () -> Unit,
) {
    val appContext = LocalContext.current.applicationContext
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    val state = npu?.state ?: NpuState.NONE
    val defaultEngine = defaultUpscaleEngine(npuDefaultHere(appContext, state == NpuState.READY, state == NpuState.OFF))
    val active = games.count { choices[it.profileKey] != null }
    TwoColumns(
        first = {
            SettingsGroup(stringResource(R.string.npu_this_device)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp),
                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                ) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier.size(48.dp).clip(RoundedCornerShape(14.dp)).background(pal.signal.copy(alpha = 0.14f)),
                    ) { Icon(Icons.Filled.Memory, contentDescription = null, tint = pal.signal, modifier = Modifier.size(28.dp)) }
                    Column(Modifier.weight(1f)) {
                        Text(npu?.device.orEmpty(), fontSize = 16.sp, fontWeight = FontWeight.Bold, color = colors.onBackground, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        npu?.chip?.takeIf { it.isNotEmpty() }?.let {
                            Text(it, fontSize = 13.sp, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Text(
                            npu?.arch?.let { stringResource(R.string.npu_hexagon, it) } ?: stringResource(R.string.npu_no_npu),
                            fontSize = 13.sp, color = colors.onSurfaceVariant, maxLines = 1,
                        )
                    }
                }
                Box(Modifier.fillMaxWidth().height(1.dp).background(pal.line))
                SettingsRow(stringResource(R.string.npu_status), null) { NpuStatePill(state) }
                FilesRows(defaultEngine, state)
            }
            npu?.arch?.takeIf { NpuFgGraph.packagePath(it) != null }?.let {
                SettingsGroup(stringResource(R.string.frame_gen_title)) {
                    RifeModelRow(state)
                }
            }
        },
        second = {
            SettingsGroup(stringResource(R.string.npu_now)) {
                val current = live?.let { l -> games.firstOrNull { it.profileKey == l.scope }?.let { it to l } }
                if (current == null) {
                    SettingsRow(stringResource(R.string.npu_running_now), null) { ValueText(stringResource(R.string.npu_no_game), dim = true) }
                } else {
                    val (running, now) = current
                    val choice = choices[running.profileKey]
                    TabCard(Modifier.padding(6.dp), onClick = { onOpen(running.profileKey) }) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                            modifier = Modifier.fillMaxWidth().padding(10.dp),
                        ) {
                            GameArt(running, Modifier.width(76.dp))
                            Column(Modifier.weight(1f)) {
                                Text(running.name, fontSize = 15.sp, fontWeight = FontWeight.Bold, color = colors.onBackground, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    listOfNotNull(now.status.backendTag.takeIf { it.isNotEmpty() } ?: choice?.let { engineShown(it.engine, state) }, "${dims(now.status.render)} → ${dims(now.status.output)}".takeIf { now.status.output.isNotEmpty() })
                                        .joinToString(" · "),
                                    fontSize = 12.5.sp, color = colors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                )
                            }
                            StatePill(running = true, active = true, noUpscaler = false)
                            Chevron()
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth().padding(start = 10.dp, end = 10.dp, bottom = 10.dp)) {
                            LiveTile(if (now.status.npu) ms(now.status.npuMs) else "–", stringResource(R.string.npu_ms), Modifier.weight(1f))
                            LiveTile(ms(now.status.gpuMs), stringResource(R.string.npu_gpu_ms), Modifier.weight(1f))
                            LiveTile(dims(now.status.output).ifEmpty { "–" }, stringResource(R.string.npu_output), Modifier.weight(1f))
                        }
                    }
                }
            }
            SettingsGroup(stringResource(R.string.npu_upscaling)) {
                SettingsRow(stringResource(R.string.npu_active), null) { ValueText(active.toString()) }
                SettingsRow(stringResource(R.string.game_upscaler_off), null) { ValueText((games.size - active).toString()) }
                SettingsRow(stringResource(R.string.content_games), null) { SecondaryButton(stringResource(R.string.npu_manage), onClick = onGames) }
            }
        },
    )
}

@Composable
private fun LiveTile(value: String, caption: String, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = modifier.clip(RoundedCornerShape(12.dp)).background(colors.surfaceVariant).padding(vertical = 8.dp, horizontal = 6.dp),
    ) {
        Text(value, fontSize = 17.sp, fontWeight = FontWeight.Bold, color = colors.onBackground, maxLines = 1)
        Text(caption, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = colors.onSurfaceVariant, maxLines = 1)
    }
}

@Composable
private fun FilterPill(text: String, selected: Boolean, onClick: () -> Unit) {
    val pal = LocalPalette.current
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(99.dp)
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier.heightIn(min = 40.dp).clip(shape)
            .background(if (selected) pal.signal.copy(alpha = 0.16f) else colors.surface)
            .border(1.dp, if (selected) pal.signal else pal.line, shape)
            .pressable(shape, onClick).padding(horizontal = 16.dp),
    ) {
        Text(text, fontSize = 13.5.sp, fontWeight = FontWeight.Bold, color = if (selected) pal.signal else colors.onBackground, maxLines = 1)
    }
}

@Composable
private fun NpuGames(
    games: List<Library.SteamGame>, choices: Map<String, GameUpscaler.Choice?>, npu: NpuState, live: NpuLive?,
    scans: Map<String, Set<UpscalerDllScan.Kind>?>, filter: NpuFilter, onFilter: (NpuFilter) -> Unit,
    cardFocus: HashMap<String, FocusRequester>, ready: Boolean, onOpen: (String) -> Unit, onToggle: (Library.SteamGame, Boolean) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val active = games.filter { choices[it.profileKey] != null }
    val shown = when (filter) {
        NpuFilter.ALL -> games
        NpuFilter.ACTIVE -> active
        NpuFilter.OFF -> games - active.toSet()
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 10.dp, bottom = 12.dp)) {
        FilterPill(stringResource(R.string.npu_filter_all, games.size), filter == NpuFilter.ALL) { onFilter(NpuFilter.ALL) }
        FilterPill(stringResource(R.string.npu_filter_active, active.size), filter == NpuFilter.ACTIVE) { onFilter(NpuFilter.ACTIVE) }
        FilterPill(stringResource(R.string.npu_filter_off, games.size - active.size), filter == NpuFilter.OFF) { onFilter(NpuFilter.OFF) }
    }
    if (shown.isEmpty()) {
        Text(stringResource(R.string.npu_games_none), fontSize = 14.sp, color = colors.onSurfaceVariant, modifier = Modifier.padding(8.dp))
        return
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val columns = if (maxWidth >= 600.dp) 2 else 1
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            for (row in shown.chunked(columns)) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                    for (g in row) {
                        val choice = choices[g.profileKey]
                        val scan = scans[g.profileKey]
                        val line = when {
                            choice != null -> engineShown(choice.engine, npu) + " · " + upscaleModeLabel(choice.mode)
                            scan != null -> scan.joinToString(" · ") { it.label }
                            else -> ""
                        }
                        TabCard(
                            Modifier.weight(1f).focusRequester(cardFocus.getOrPut(g.profileKey) { FocusRequester() }),
                            onClick = { onOpen(g.profileKey) },
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
                                modifier = Modifier.fillMaxWidth().padding(start = 10.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                            ) {
                                GameArt(g, Modifier.width(76.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(g.name, fontSize = 14.5.sp, fontWeight = FontWeight.Bold, color = colors.onBackground, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    if (line.isNotEmpty()) Text(line, fontSize = 12.5.sp, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                StatePill(running = live?.scope == g.profileKey && choice != null, active = choice != null, noUpscaler = scan?.isEmpty() == true)
                                // A game whose folder has none of the DLLs the bridges replace can only be switched off.
                                ToggleSwitch(choice != null, enabled = ready && (choice != null || canSwitchOn(g, scans)), label = g.name) { on -> onToggle(g, on) }
                            }
                        }
                    }
                    if (row.size < columns) Spacer(Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun NpuGamePage(
    game: Library.SteamGame, config: GameEnvironment.Config?, npu: NpuInfo?, live: NpuLive?, scan: Set<UpscalerDllScan.Kind>?,
    scanned: Boolean, saving: Boolean, top: FocusRequester, save: ((android.content.Context) -> GameEnvironment.Config?) -> Unit,
    onBack: () -> Unit, onProfile: () -> Unit,
) {
    val appContext = LocalContext.current.applicationContext
    val host = rememberMenuHost()
    val scope = game.profileKey
    val state = npu?.state ?: NpuState.NONE
    val npuHere = state == NpuState.READY
    val npuOff = state == NpuState.OFF
    val upscale = config?.let { GameUpscaler.choice(it, scope) }
    val ready = config != null && !saving
    var confirmReset by remember(scope) { mutableStateOf(false) }
    val proton by produceState<ProtonShown?>(null, scope) {
        value = withContext(Dispatchers.IO) { runCatching { protonShown(appContext, scope) }.getOrNull() }
    }
    val lastOutput by produceState<Pair<Int, Int>?>(null, scope, live != null) {
        value = withContext(Dispatchers.IO) { runCatching { UpscaleComponent.lastOutput(appContext, scope) }.getOrNull() }
    }
    val renderOutput by produceState(1280 to 720, scope, config, lastOutput) {
        value = lastOutput ?: withContext(Dispatchers.IO) {
            runCatching { UpscaleComponent.gameOutputGuess(appContext, config, scope) }.getOrDefault(1280 to 720)
        }
    }
    fun pick(choice: GameUpscaler.Choice?) = saveUpscaleChoice(appContext, scope, upscale, choice, npuHere, npuOff, save)
    val defaultEngine = defaultUpscaleEngine(npuDefaultHere(appContext, npuHere, npuOff))
    val renderGame = stringResource(R.string.game_upscaler_render_game)
    val renderNames = mapOf(
        GameUpscaler.RenderSize.QUALITY to stringResource(R.string.game_upscaler_render_quality),
        GameUpscaler.RenderSize.BALANCED to stringResource(R.string.game_upscaler_render_balanced),
        GameUpscaler.RenderSize.PERFORMANCE to stringResource(R.string.game_upscaler_render_performance),
        GameUpscaler.RenderSize.ULTRA to stringResource(R.string.game_upscaler_render_ultra),
    )
    val modes = listOf<GameUpscaler.Mode?>(null) + GameUpscaler.Mode.entries
    val modeOptions = modes.map { it to upscaleModeLabel(it) }
    val npuListed = npuDefaultHere(appContext, npuHere, npuOff)
    val engines = GameUpscaler.Engine.entries.filter { !it.npu || npuListed }
    val engineOptions = engines.map { it to engineShown(it, state) }
    val selectedEngine = upscale?.engine?.let { if (it.npu && !npuListed) GameUpscaler.effectiveEngine(it, false) else it } ?: defaultEngine
    val sharpOptions = GameUpscaler.sharpnessSteps.map { it to stringResource(R.string.game_upscaler_sharpness_value, it) }
    val renderOptions = listOf<GameUpscaler.RenderSize?>(null).plus(GameUpscaler.RenderSize.entries).map { r ->
        r to (r?.let { val (w, h) = it.size(renderOutput); "$w×$h · ${renderNames.getValue(it)}" } ?: renderGame)
    }
    val on = upscale != null
    val canTurnOn = scanned && scan?.isEmpty() != true

    Box(Modifier.focusRequester(top)) { BackLink(game.name, compact = true, onClick = onBack) }
    Spacer(Modifier.height(4.dp))
    TwoColumns(
        first = {
            SettingsGroup(stringResource(R.string.game_upscaler_engine)) {
                ChoiceRow(host, "npu-mode", stringResource(R.string.game_upscaler_title), null, modeOptions, upscale?.mode, enabled = ready && (on || canTurnOn)) { mode ->
                    pick(mode?.let { (upscale ?: GameUpscaler.Choice(it, engine = defaultEngine)).copy(mode = it) })
                }
                ChoiceRow(host, "npu-engine", stringResource(R.string.game_upscaler_engine), null, engineOptions, selectedEngine, enabled = ready && on) { engine ->
                    upscale?.let { pick(it.copy(engine = engine)) }
                }
                ChoiceRow(host, "npu-sharp", stringResource(R.string.game_upscaler_sharpness), null, sharpOptions,
                    upscale?.sharpness ?: GameUpscaler.DEFAULT_SHARPNESS, enabled = ready && on) { value ->
                    upscale?.let { pick(it.copy(sharpness = value)) }
                }
                ChoiceRow(host, "npu-render", stringResource(R.string.game_upscaler_render), null, renderOptions, upscale?.render, enabled = ready && on) { render ->
                    upscale?.let { pick(it.copy(render = render)) }
                }
                if (upscale != null && (upscale.mode == GameUpscaler.Mode.DLSS || upscale.mode == GameUpscaler.Mode.AUTO)) {
                    ToggleRow(host, "npu-sigfix", stringResource(R.string.game_upscaler_sigfix), null, upscale.signatureFix, enabled = ready) {
                        pick(upscale.copy(signatureFix = it))
                    }
                }
                if (upscale != null) FilesRows(upscale.engine, state)
            }
        },
        second = {
            SettingsGroup(stringResource(R.string.npu_status)) {
                SettingsRow(stringResource(R.string.npu_state), null) {
                    StatePill(running = live != null && on, active = on, noUpscaler = scan?.isEmpty() == true)
                }
                if (live != null && on) SettingsRow(stringResource(R.string.npu_running_now), null) {
                    ValueText(stringResource(R.string.npu_live, if (live.status.npu) ms(live.status.npuMs) else "–", ms(live.status.gpuMs)))
                }
                if (scan != null) SettingsRow(stringResource(R.string.npu_game_has), null) {
                    if (scan.isEmpty()) ValueText(stringResource(R.string.npu_none_found), dim = true)
                    else ValueText(scan.joinToString(" · ") { it.label })
                }
                SettingsRow(stringResource(R.string.npu_last_output), null) {
                    lastOutput?.let { (w, h) -> ValueText("$w×$h") } ?: ValueText(stringResource(R.string.npu_not_run), dim = true)
                }
                SettingsRow(stringResource(R.string.comp_proton), null) {
                    val defaultLabel = stringResource(R.string.comp_default_pill)
                    ValueText(proton?.let { if (it.isDefault) "${it.name} · $defaultLabel" else it.name } ?: stringResource(R.string.comp_game_use_general), lines = 2)
                }
            }
            Row(
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.padding(top = 14.dp),
            ) {
                SecondaryButton(stringResource(R.string.npu_game_profile), onClick = onProfile)
                if (on && !saving) FocusText(stringResource(R.string.npu_reset), MaterialTheme.colorScheme.error) { confirmReset = true }
            }
        },
    )
    if (confirmReset && !saving) ConfirmDialog(
        stringResource(R.string.npu_reset_title, game.name), stringResource(R.string.npu_reset_body), stringResource(R.string.npu_reset),
        onConfirm = { confirmReset = false; pick(null) }, onDismiss = { confirmReset = false },
    )
}
