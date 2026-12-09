package com.droiddeck.launcher.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.CircularProgressIndicator
import com.droiddeck.launcher.ui.GlideAlertDialog as AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.droiddeck.launcher.R
import com.droiddeck.launcher.session.ComponentUpdater
import com.droiddeck.launcher.session.ComponentUpdates
import com.droiddeck.launcher.session.ComponentsManager
import com.droiddeck.launcher.session.ExperimentalProtons
import com.droiddeck.launcher.session.ComponentsManager.CatalogItem
import com.droiddeck.launcher.session.ComponentsManager.Snapshot
import com.droiddeck.launcher.session.ProtonExtras
import kotlinx.coroutines.delay
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.rememberCoroutineScope
import com.droiddeck.launcher.core.FexPreset
import com.droiddeck.launcher.core.GameEnvironment
import com.droiddeck.launcher.frontend.Library
import com.droiddeck.launcher.session.GameEnvironmentStore
import com.droiddeck.launcher.session.GameProfileManager
import com.droiddeck.launcher.session.ProtonDefault
import com.droiddeck.launcher.session.WinComponents
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

const val GPU_TAB = "gpu"

const val PROTON_TAB = "proton"

internal val LAYERS = listOf(GPU_TAB, PROTON_TAB, "dxvk", "vkd3d", "fex")

internal fun layerStep(current: String, by: Int): String {
    val i = LAYERS.indexOf(current).coerceAtLeast(0)
    return LAYERS[((i + by) % LAYERS.size + LAYERS.size) % LAYERS.size]
}

private class InstalledItem(
    val name: String, val detail: String, val tag: String,
    val selected: Boolean, val removable: Boolean,
    val file: String?,
    val protonVersion: String?,
)

private data class ProfileEditorState(
    val environment: GameEnvironment.Config,
    val protonChoice: ProtonDefault.GameChoice?,
    val protonId: String?,
    val components: Map<String, String>,
)

private val GOLD = Color(0xFFF2C66D)
private val QUEUED = Color(0xFFFFB86B)
private val ROW_SHAPE = RoundedCornerShape(10.dp)
private val LAYER_SHAPE = RoundedCornerShape(12.dp)

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
fun ComponentsPage(
    snapshot: Snapshot?,
    catalog: List<CatalogItem>,
    catalogAt: Long,
    protonId: String?,
    comp: String,
    checking: Boolean,
    busy: String?,
    downloads: Map<String, ComponentsManager.DownloadProgress>,
    onProton: (String) -> Unit,
    onComp: (String) -> Unit,
    onSwap: (String) -> Unit,
    onRestore: (String) -> Unit,
    onCancelQueued: () -> Unit,
    onDeletePackage: (String) -> Unit,
    onDeleteOriginal: (String) -> Unit,
    onDownload: (CatalogItem) -> Unit,
    onRefresh: () -> Unit,
    onImport: () -> Unit,
    onBack: () -> Unit,
    games: List<Library.SteamGame> = emptyList(),
    initialGameKey: String? = null,
    generalFexPreset: String = "",
    onGeneralFexPreset: (String) -> Unit = {},
    requestInitialFocus: Boolean = true,
    gpu: GpuDriversState = GpuDriversState(),
    gpuActions: GpuDriversActions = GpuDriversActions(),
    protons: ProtonsState = ProtonsState(),
    protonActions: ProtonsActions = ProtonsActions(),
    protonOptions: @Composable () -> Unit = {},
    onSourcesChanged: (String) -> Unit = { onRefresh() },
    compModes: Map<String, String> = emptyMap(),
    compAuto: Map<String, List<ComponentUpdater.Status>> = emptyMap(),
    compAutoHeld: Set<String> = emptySet(),
    compAutoChecking: Boolean = false,
    onCompMode: (String, String) -> Unit = { _, _ -> },
) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    val narrow = LocalNarrowPane.current
    val ctx = LocalContext.current
    val density = LocalDensity.current
    val inputMode = LocalInputModeManager.current
    val layer = if (comp in LAYERS) comp else GPU_TAB
    BackHandler(onBack = onBack)
    var scopeMenu by remember { mutableStateOf(false) }
    var selectedGameKey by remember(initialGameKey) { mutableStateOf(initialGameKey) }
    var fexMenu by remember { mutableStateOf(false) }
    var gameProtonMenu by remember { mutableStateOf(false) }
    var gameProtonId by remember { mutableStateOf<String?>(null) }
    var gameProtonChoice by remember { mutableStateOf<ProtonDefault.GameChoice?>(null) }
    var gameComponents by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var gameComponentMenu by remember { mutableStateOf<String?>(null) }
    var environmentEditor by remember { mutableStateOf(false) }
    var winComponentsOpen by remember { mutableStateOf<Boolean?>(null) }
    var winComponentsRevision by remember { mutableStateOf(0) }
    var environment by remember { mutableStateOf<GameEnvironment.Config?>(null) }
    var profileLoading by remember { mutableStateOf(false) }
    var profileLoadGeneration by remember { mutableStateOf(0L) }
    var environmentBusy by remember { mutableStateOf(false) }
    var environmentError by remember { mutableStateOf(false) }
    var profileNotice by remember { mutableStateOf<String?>(null) }
    var confirm by remember { mutableStateOf<Pair<String, () -> Unit>?>(null) }
    var confirmTitle by remember { mutableStateOf("") }
    var confirmVerb by remember { mutableStateOf(R.string.comp_swap) }
    fun ask(title: String, body: String, verb: Int, action: () -> Unit) {
        confirmTitle = title
        confirmVerb = verb
        confirm = body to action
    }
    val coroutine = rememberCoroutineScope()
    val selectedGame = games.firstOrNull { it.profileKey == selectedGameKey }
    LaunchedEffect(Unit) {
        runCatching { withContext(Dispatchers.IO) { GameEnvironmentStore.read(ctx) } }
            .onSuccess { environment = it }
            .onFailure { environmentError = true }
    }
    LaunchedEffect(games, selectedGameKey) {
        if (selectedGameKey != null && games.none { it.profileKey == selectedGameKey }) selectedGameKey = null
    }
    LaunchedEffect(selectedGame?.profileKey, snapshot) {
        profileLoadGeneration++
        val generation = profileLoadGeneration
        val game = selectedGame
        profileNotice = null
        environmentError = false
        gameProtonChoice = null
        gameProtonId = null
        gameComponents = emptyMap()
        gameProtonMenu = false
        gameComponentMenu = null
        fexMenu = false
        if (game == null) {
            profileLoading = false
            return@LaunchedEffect
        }
        profileLoading = true
        try {
            val (choice, id, components) = withContext(Dispatchers.IO) {
                val choice = ProtonDefault.gameChoice(ctx, game.profileKey)
                Triple(
                    choice,
                    ProtonDefault.gameSelectedId(ctx, game.profileKey, snapshot?.protons.orEmpty().map { it.proton }),
                    ComponentsManager.gameComponents(ctx, game.profileKey),
                )
            }
            if (profileLoadGeneration == generation && selectedGameKey == game.profileKey) {
                gameProtonChoice = choice
                gameProtonId = id
                gameComponents = components
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (profileLoadGeneration == generation && selectedGameKey == game.profileKey) {
                environmentError = true
                profileNotice = ctx.getString(
                    R.string.comp_game_load_failed,
                    game.name,
                    error.message ?: error.javaClass.simpleName,
                )
            }
        } finally {
            if (profileLoadGeneration == generation) profileLoading = false
        }
    }
    fun setGameFexPreset(preset: String?) {
        val game = selectedGame ?: return
        environmentBusy = true
        profileNotice = null
        coroutine.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    GameEnvironmentStore.setGameFexPreset(ctx, game.profileKey, preset)
                }
            }.onSuccess { saved ->
                environment = saved
                if (selectedGameKey == game.profileKey) {
                    environmentError = false
                    profileNotice = ctx.getString(R.string.comp_game_saved_next, game.name)
                }
            }.onFailure {
                if (selectedGameKey == game.profileKey) {
                    environmentError = true
                    profileNotice = ctx.getString(R.string.comp_game_save_failed, it.message ?: it.javaClass.simpleName)
                }
            }
            environmentBusy = false
        }
    }
    fun setGameProton(id: String?) {
        val game = selectedGame ?: return
        val proton = id?.let { wanted -> snapshot?.protons?.firstOrNull { it.proton.id == wanted }?.proton }
        environmentBusy = true
        profileNotice = null
        coroutine.launch {
            runCatching { withContext(Dispatchers.IO) { ProtonDefault.requestGame(ctx, game.profileKey, proton) } }
                .onSuccess { outcome ->
                    if (selectedGameKey == game.profileKey) {
                        gameProtonChoice = proton?.let { ProtonDefault.GameChoice(it.valve, it.dir.name) }
                        gameProtonId = id
                        environmentError = false
                        profileNotice = ctx.getString(
                            when (outcome) {
                                ProtonDefault.Outcome.LIVE -> R.string.comp_game_proton_live
                                ProtonDefault.Outcome.NEXT_START -> R.string.comp_game_proton_next
                                ProtonDefault.Outcome.NOT_RUNNABLE -> R.string.comp_game_proton_not_runnable
                            },
                            game.name,
                        )
                    }
                }
                .onFailure {
                    if (selectedGameKey == game.profileKey) {
                        environmentError = true
                        profileNotice = ctx.getString(R.string.comp_game_save_failed, it.message ?: it.javaClass.simpleName)
                    }
                }
            environmentBusy = false
        }
    }
    fun setGameComponent(comp: String, file: String?) {
        val game = selectedGame ?: return
        environmentBusy = true
        profileNotice = null
        coroutine.launch {
            runCatching { withContext(Dispatchers.IO) { ComponentsManager.setGameComponent(ctx, game.profileKey, comp, file) } }
                .onSuccess {
                    val components = ComponentsManager.gameComponents(ctx, game.profileKey)
                    if (selectedGameKey == game.profileKey) {
                        gameComponents = components
                        environmentError = false
                        profileNotice = ctx.getString(R.string.comp_game_saved_next, game.name)
                    }
                }
                .onFailure {
                    if (selectedGameKey == game.profileKey) {
                        environmentError = true
                        profileNotice = ctx.getString(R.string.comp_game_save_failed, it.message ?: it.javaClass.simpleName)
                    }
                }
            environmentBusy = false
        }
    }
    fun resetGameProfile() {
        val game = selectedGame ?: return
        environmentBusy = true
        profileNotice = null
        coroutine.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    val resetFailure = runCatching { GameProfileManager.reset(ctx, game.profileKey) }.exceptionOrNull()
                    val config = GameEnvironmentStore.read(ctx)
                    val choice = ProtonDefault.gameChoice(ctx, game.profileKey)
                    val id = ProtonDefault.gameSelectedId(
                        ctx,
                        game.profileKey,
                        snapshot?.protons.orEmpty().map { it.proton },
                    )
                    val components = ComponentsManager.gameComponents(ctx, game.profileKey)
                    ProfileEditorState(config, choice, id, components) to resetFailure
                }
            }.onSuccess { (state, resetFailure) ->
                environment = state.environment
                if (selectedGameKey == game.profileKey) {
                    gameProtonChoice = state.protonChoice
                    gameProtonId = state.protonId
                    gameComponents = state.components
                    winComponentsRevision++
                    environmentError = resetFailure != null
                    profileNotice = if (resetFailure == null) {
                        ctx.getString(R.string.comp_game_reset_done, game.name)
                    } else {
                        ctx.getString(
                            R.string.comp_game_reset_failed,
                            resetFailure.message ?: resetFailure.javaClass.simpleName,
                        )
                    }
                }
            }.onFailure {
                if (selectedGameKey == game.profileKey) {
                    environmentError = true
                    profileNotice = ctx.getString(R.string.comp_game_reset_failed, it.message ?: it.javaClass.simpleName)
                }
            }
            environmentBusy = false
        }
    }

    val views = snapshot?.protons ?: emptyList()
    val view = views.firstOrNull { it.proton.id == protonId } ?: views.firstOrNull()

    val cardsAt = remember { mutableStateMapOf<String, Rect>() }
    val rowsAt = remember { HashMap<String, Rect>() }
    var stackAt by remember { mutableStateOf(Offset.Zero) }
    var pageAt by remember { mutableStateOf(Offset.Zero) }
    val landed = remember { mutableStateMapOf<String, Int>() }
    val nightlyPicked = remember { mutableStateMapOf<String, Boolean>() }
    val rings = remember { mutableStateMapOf<String, Int>() }
    fun land(l: String) { landed[l] = (landed[l] ?: 0) + 1; rings[l] = (rings[l] ?: 0) + 1 }
    val arrivedSeen = remember { intArrayOf(Hops.arrived) }
    LaunchedEffect(Hops.arrived) {
        if (Hops.arrived == arrivedSeen[0]) return@LaunchedEffect
        arrivedSeen[0] = Hops.arrived
        delay(Motion.ms(700).toLong())
        rings[layer] = (rings[layer] ?: 0) + 1
    }
    fun flyHome(key: String, to: String) {
        val from = rowsAt[key] ?: return land(to)
        Flights.fly(Flight(from, to = { cardsAt[to]?.center }, onLand = { land(to) }))
    }

    fun ask(key: String, right: Boolean, title: String, note: String, verb: String, danger: Boolean, face: String = "", then: () -> Unit) {
        val at = rowsAt[key] ?: return then()
        val cancel = ctx.getString(R.string.common_cancel)
        Steps.ask(StepAsk(
            anchor = at, side = if (right) StepSide.Left else StepSide.Right,
            accent = if (danger) colors.error else pal.signal, pillCorner = 10.dp, items = 3, maxWidth = 340.dp,
            handle = {
                Box(Modifier.fillMaxSize().padding(start = 46.dp, end = 14.dp), contentAlignment = Alignment.CenterStart) {
                    Text(face, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = if (danger) colors.error else pal.signal, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            },
        ) {
            StepTitle(title)
            if (note.isNotEmpty()) Text(note, fontSize = 13.sp, color = colors.onSurfaceVariant, modifier = Modifier.stepItem(1).padding(start = 4.dp, bottom = 12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End), modifier = Modifier.fillMaxWidth().stepItem(2)) {
                StepChoice(cancel, enabled = open, modifier = Modifier.focusRequester(first)) { Steps.fold() }
                StepChoice(verb, danger = danger, enabled = open) { Steps.fold(); then() }
            }
        })
    }

    var driverPage by remember { mutableStateOf<String?>(null) }
    var driverShown by remember { mutableStateOf<String?>(null) }
    var driverLeaving by remember { mutableStateOf(false) }
    var driverFrom by remember { mutableStateOf<Origin?>(null) }
    val slotFocus = remember { mapOf(SLOT_DISPLAY to FocusRequester(), SLOT_RUNTIME to FocusRequester()) }
    LaunchedEffect(driverPage) {
        val d = driverPage
        if (d != null) { driverLeaving = false; driverShown = d }
        else driverShown?.let { closed ->
            if (driverFrom != null) { driverLeaving = true; delay(Motion.ms(PAGE_RETURN_MS).toLong()) }
            driverShown = null; driverLeaving = false; driverFrom = null
            if (inputMode.inputMode == InputMode.Keyboard) focusSoon { slotFocus.getValue(closed) }
        }
    }
    var narrowOpen by rememberSaveable { mutableStateOf<String?>(null) }
    var narrowShown by remember { mutableStateOf<String?>(null) }
    var narrowLeaving by remember { mutableStateOf(false) }
    LaunchedEffect(narrowOpen) {
        val d = narrowOpen
        if (d != null) { narrowLeaving = false; narrowShown = d }
        else if (narrowShown != null) {
            narrowLeaving = true; delay(Motion.ms(PAGE_RETURN_MS).toLong())
            narrowShown = null; narrowLeaving = false
        }
    }
    if (!narrow && narrowOpen != null) narrowOpen = null
    BackHandler(enabled = driverPage != null || narrowOpen != null) {
        if (driverPage != null) driverPage = null else narrowOpen = null
    }
    androidx.compose.runtime.DisposableEffect(Unit) { onDispose { Steps.drop() } }

    val checked = if (catalogAt > 0) DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(catalogAt * 1000)) else stringResource(R.string.comp_never)
    val firstRow = remember { FocusRequester() }
    val layerFocus = remember { LAYERS.associateWith { FocusRequester() } }
    LaunchedEffect(requestInitialFocus) {
        if (!requestInitialFocus || selectedGame != null || inputMode.inputMode != InputMode.Keyboard) return@LaunchedEffect
        delay(Motion.ms(200).toLong())
        focusSoon { layerFocus.getValue(layer) }
    }
    var travel by remember { mutableIntStateOf(1) }
    var pageFocused by remember { mutableStateOf(false) }
    val seenLayer = remember { arrayOf(layer) }
    LaunchedEffect(layer) {
        if (seenLayer[0] == layer) return@LaunchedEffect
        seenLayer[0] = layer
        if (selectedGame != null || !pageFocused || inputMode.inputMode != InputMode.Keyboard) return@LaunchedEffect
        if (narrowOpen != null) runCatching { firstRow.requestFocus() }
        else focusSoon { layerFocus.getValue(layer) }
    }
    val pick: (String) -> Unit = { l ->
        if (l != layer) { travel = if (LAYERS.indexOf(l) > LAYERS.indexOf(layer)) 1 else -1; onComp(l) }
    }

    val compState = { l: String -> view?.components?.get(l) }
    val bar: @Composable (String) -> Unit = { l ->
        when (l) {
            PROTON_TAB -> InUseBar(
                queued = false,
                sentence = view?.let { stringResource(R.string.comp_proton_bar, it.proton.name) } ?: stringResource(R.string.comp_no_proton),
                note = if (view?.inUseByGame == true) stringResource(R.string.comp_waits) else "",
            )
            else -> {
                val st = compState(l)
                val managedDxvk = ComponentsManager.runtimeManaged(l, gpu.systemPowerVr)
                val label = ComponentsManager.LABEL[l] ?: l
                if (st == null) InUseBar(false, stringResource(R.string.comp_no_proton), "")
                else {
                    val reappliedAt = view?.reappliedAt?.takeIf { it > 0 }?.let { DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(it * 1000)) }
                    Column {
                        InUseBar(
                            queued = st.queued != null,
                            sentence = (if (managedDxvk) stringResource(R.string.comp_in_use, label, stringResource(R.string.gpu_system_powervr)) +
                                (st.queued?.let { "\n" + stringResource(R.string.cmgr_powervr_dxvk_queued, it) } ?: "")
                                else if (st.queued != null) stringResource(R.string.comp_next_queued, st.queued) else stringResource(R.string.comp_in_use, label, st.inUse))
                                .let { if (reappliedAt != null && !managedDxvk) stringResource(R.string.comp_reapplied, it, reappliedAt) else it },
                            note = if (managedDxvk) "" else if (view?.inUseByGame == true) stringResource(R.string.comp_waits) else stringResource(R.string.comp_applies_next_game),
                            onCancel = if (st.queued != null) onCancelQueued else null,
                            maxLines = if (managedDxvk && st.queued != null) 3 else 2,
                        )
                        if (managedDxvk) Text(
                            stringResource(R.string.cmgr_powervr_dxvk_managed),
                            fontSize = 13.sp, color = colors.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                }
            }
        }
    }

    val installedTitle: @Composable (String) -> String = { l ->
        when (l) {
            PROTON_TAB -> stringResource(R.string.comp_installed_count, views.size)
            else -> stringResource(R.string.comp_installed_count, installedFor(l, view, snapshot).size)
        }
    }
    val availableTitle: @Composable (String) -> String = { l ->
        when (l) {
            PROTON_TAB -> stringResource(R.string.comp_available_count, protons.rows.count(ProtonRow::available))
            else -> stringResource(R.string.comp_nightlies_count, availableRows(l, catalog, snapshot, view?.proton?.dir?.name).size)
        }
    }
    val followed: (String) -> Boolean = { l -> view?.proton?.let { ComponentUpdates.autoFollows(it, l) } == true }
    val moded: (String) -> Boolean = { followed(it) && it in compModes && it !in compAutoHeld && !ComponentsManager.runtimeManaged(it, gpu.systemPowerVr) }
    val automatic: (String) -> Boolean = { moded(it) && compModes[it] == ComponentUpdates.AUTO }
    val installedRows: @Composable ColumnScope.(String, Boolean) -> Unit = { l, right ->
        when (l) {
            PROTON_TAB -> {
                if (views.isEmpty()) EmptyLine(stringResource(if (snapshot == null) R.string.comp_reading else R.string.comp_no_proton))
                views.forEachIndexed { i, v ->
                    val key = "proton:${v.proton.id}"
                    val swaps = v.components.values.count { it.activeFile != null }
                    val extra = protons.rows.firstOrNull { v.proton.dir.name in it.installedAll }
                    val experimental = v.proton.dir.name in protons.experimental
                    val removable = (extra != null || experimental) && protons.busyId == null && protons.runtimeReady && !protons.sessionRunning
                    ChoiceLine(
                        v.proton.name,
                        (if (swaps > 0) stringResource(R.string.comp_swapped, v.proton.version, swaps) else stringResource(R.string.comp_all_original, v.proton.version))
                            .let { if (v.inUseByGame) stringResource(R.string.comp_game_running_suffix, it) else it },
                        v.proton.id == view?.proton?.id, removable = removable,
                        modifier = (if (i == 0 && !moded(l)) Modifier.focusRequester(firstRow) else Modifier).trackRow(key, rowsAt),
                        onSelect = { if (v.proton.id != view?.proton?.id) { onProton(v.proton.id); flyHome(key, PROTON_TAB) } },
                        onDelete = {
                            if (experimental) ask(key, right, ctx.getString(R.string.proton_remove_title, v.proton.name), ctx.getString(R.string.proton_remove_body), ctx.getString(R.string.store_remove), true, v.proton.name) {
                                protonActions.onRemoveExperimental(v.proton.dir.name)
                            }
                            else if (extra != null) ask(key, right, ctx.getString(R.string.proton_remove_title, v.proton.name), ctx.getString(R.string.proton_remove_body), ctx.getString(R.string.store_remove), true, v.proton.name) {
                                protonActions.onRemove(extra.id, v.proton.dir.name)
                            }
                        },
                    )
                }
            }
            else -> {
                val label = ComponentsManager.LABEL[l] ?: l
                val managedDxvk = ComponentsManager.runtimeManaged(l, gpu.systemPowerVr)
                val rows = installedFor(l, view, snapshot, managedDxvk)
                if (rows.isEmpty()) EmptyLine(stringResource(R.string.comp_nothing_stored, label))
                val p = view?.proton
                rows.forEachIndexed { i, item ->
                    val key = "row:$l:${item.file ?: item.protonVersion}"
                    ChoiceLine(
                        item.name, item.detail, item.selected, item.removable, tag = item.tag, enabled = !managedDxvk,
                        modifier = (if (i == 0 && !managedDxvk && !moded(l)) Modifier.focusRequester(firstRow) else Modifier).trackRow(key, rowsAt),
                        onSelect = {
                            if (managedDxvk || item.selected || p == null) return@ChoiceLine
                            val waits = if (view.inUseByGame) ctx.getString(R.string.comp_waits_long) else ctx.getString(R.string.comp_applies_long)
                            if (item.file != null) ask(key, right, ctx.getString(R.string.comp_swap_title, label), ctx.getString(R.string.comp_swap_body, item.name, p.name, waits), ctx.getString(R.string.comp_swap), false, item.name) {
                                onSwap(item.file); flyHome(key, l)
                            }
                            else ask(key, right, ctx.getString(R.string.comp_restore_title, label), ctx.getString(R.string.comp_restore_body, item.protonVersion, p.name, waits), ctx.getString(R.string.common_restore), false, item.name) {
                                onRestore(item.protonVersion!!); flyHome(key, l)
                            }
                        },
                        onDelete = {
                            if (p == null) return@ChoiceLine
                            if (item.file != null) ask(key, right, ctx.getString(R.string.common_delete_named, item.name) + "?", ctx.getString(R.string.comp_delete_package_body), ctx.getString(R.string.common_delete), true, item.name) { onDeletePackage(item.file) }
                            else ask(key, right, ctx.getString(R.string.comp_delete_original_title), ctx.getString(R.string.comp_delete_original_body, item.protonVersion, p.name), ctx.getString(R.string.common_delete), true, item.name) { onDeleteOriginal(item.protonVersion!!) }
                        },
                    )
                }
            }
        }
    }
    val availableRows: @Composable ColumnScope.(String) -> Unit = { l ->
        when (l) {
            PROTON_TAB -> {
                val rows = protons.rows.filter(ProtonRow::available)
                if (rows.isEmpty()) EmptyLine(stringResource(R.string.comp_nothing_new))
                for (row in rows) {
                    val idle = protons.busyId == null && protons.runtimeReady && !protons.sessionRunning
                    GetLine(
                        row.name,
                        when {
                            row.update != null -> stringResource(R.string.proton_update_available, row.update)
                            row.queued -> stringResource(R.string.proton_queued)
                            else -> stringResource(R.string.proton_not_installed)
                        },
                        progress = if (protons.busyId == row.id) protons.percent else null,
                        stage = if (protons.busyId == row.id) protons.stage else null,
                        enabled = idle,
                        onCancel = if (row.queued && protons.busyId == null && !protons.sessionRunning) ({ protonActions.onCancel(row.id) }) else null,
                        action = if (row.update != null) stringResource(R.string.common_update) else null,
                    ) { protonActions.onInstall(row.id) }
                }
            }
            else -> {
                val available = availableRows(l, catalog, snapshot, view?.proton?.dir?.name)
                if (available.isEmpty()) EmptyLine(if (catalogAt == 0L) stringResource(R.string.comp_refresh_to_list) else stringResource(R.string.comp_nothing_new))
                for ((stable, nightly) in available) {
                    val d = if (nightly != null && nightlyPicked[stable.id] == true) nightly else stable
                    GetLine(
                        d.file.removeSuffix(".wcp"), "${d.repository} · ${d.release} · " + stringResource(R.string.common_size_mb, d.size / 1048576.0),
                        progress = downloads[d.id]?.percent, enabled = busy == null,
                        channel = if (nightly != null) ({ ChannelToggle(d === nightly, enabled = busy == null,
                            modifier = Modifier.testTag("component-channel:${stable.id}")) { nightlyPicked[stable.id] = d !== nightly } }) else null,
                    ) { onDownload(d) }
                }
            }
        }
    }
    val actions: @Composable (String) -> Unit = { l ->
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
            when (l) {
                PROTON_TAB -> {
                    val idle = protons.busyId == null && protons.runtimeReady && !protons.sessionRunning
                    for (row in protons.rows.filter { it.installedAll.size > 1 }) {
                        val key = "older:${row.id}"
                        val older = row.installedAll.dropLast(1)
                        Box(Modifier.trackRow(key, rowsAt)) {
                            FocusText(stringResource(R.string.proton_remove_older, row.name), if (idle) pal.signal else colors.onSurfaceVariant) {
                                if (!idle) return@FocusText
                                ask(key, false, ctx.getString(R.string.proton_remove_older, row.name) + "?",
                                    ctx.getString(R.string.proton_remove_older_body, older.joinToString(", ")),
                                    ctx.getString(R.string.store_remove), true, row.name) { protonActions.onRemoveOlder(row.id) }
                            }
                        }
                    }
                }
                else -> {
                    val managedDxvk = ComponentsManager.runtimeManaged(l, gpu.systemPowerVr)
                    SmallButton(
                        stringResource(R.string.comp_import_wcp), onClick = onImport,
                        modifier = if (managedDxvk) Modifier.focusRequester(firstRow) else Modifier,
                    )
                    val st = compState(l)
                    val p = view?.proton
                    val build = p?.let { ComponentsManager.safeName(it.version) }
                    if (st != null && p != null && st.activeFile != null && view.originals.any { it.comp == l && it.protonVersion == build }) {
                        val label = ComponentsManager.LABEL[l] ?: l
                        Box(Modifier.trackRow("restore:$l", rowsAt)) {
                            if (managedDxvk) SmallButton(stringResource(R.string.comp_restore_original), enabled = false) {}
                            else FocusText(stringResource(R.string.comp_restore_original), pal.signal) {
                                ask("restore:$l", false, ctx.getString(R.string.comp_restore_title, label), ctx.getString(R.string.comp_restore_original_body, p.name, label), ctx.getString(R.string.common_restore), false, ctx.getString(R.string.comp_restore_original)) {
                                    onRestore(build!!); flyHome("restore:$l", l)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    val detail: @Composable (String, Boolean) -> Unit = { l, narrowPage ->
        androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxSize()) {
        val single = narrowPage || maxWidth < 600.dp
        if (l == GPU_TAB) GpuDriversBody(gpu, gpuActions, single, firstRow, slotFocus) { slot, at ->
            driverFrom = Origin(at.translate(-pageAt), 10f * density.density); driverPage = slot
        }
        else Column(Modifier.fillMaxSize()) {
            AnimatedContent(l, transitionSpec = { fadeIn(Motion.tw(240)) togetherWith fadeOut(Motion.tw(160)) }, label = "inUse") { k -> bar(k) }
            val detailScroll = androidx.compose.runtime.key(l) { rememberScrollState() }
            Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(detailScroll).padding(top = 12.dp, bottom = 16.dp)) {
                if (l == PROTON_TAB) {
                    if (!protons.runtimeReady) EmptyLine(stringResource(R.string.content_needs_runtime))
                    if (protons.sessionRunning) EmptyLine(stringResource(R.string.proton_stop_first))
                    SettingsGroup(stringResource(R.string.comp_for_every_proton)) { protonOptions() }
                    Spacer(Modifier.height(12.dp))
                }
                val slide: @Composable (@Composable (String) -> Unit) -> Unit = { body ->
                    AnimatedContent(
                        l,
                        transitionSpec = {
                            val d = travel
                            val shift = with(density) { 16.dp.roundToPx() }
                            (slideInVertically(Motion.tw(240)) { shift * d } + fadeIn(Motion.tw(240)))
                                .togetherWith(slideOutVertically(Motion.tw(240)) { -shift * d } + fadeOut(Motion.tw(240)))
                        },
                        label = "layerRows",
                    ) { k -> body(k) }
                }
                if (moded(l)) slide { k ->
                    if (moded(k)) Column(verticalArrangement = Arrangement.spacedBy(14.dp), modifier = Modifier.padding(bottom = 14.dp)) {
                        PanelHeading(stringResource(R.string.comp_mode_title))
                        ModeChoices(
                            listOf(
                                Triple(ComponentUpdates.AUTO, R.string.common_auto, R.string.comp_mode_auto_detail),
                                Triple(ComponentUpdates.MANUAL, R.string.drivers_manual, R.string.comp_mode_manual_detail),
                            ),
                            if (automatic(k)) ComponentUpdates.AUTO else ComponentUpdates.MANUAL, single, firstRow,
                            onPick = { onCompMode(k, it) },
                        )
                        if (automatic(k)) AutoComponentBody(ComponentsManager.LABEL[k] ?: k, compAuto[k].orEmpty(), compAutoChecking)
                    }
                }
                if (!automatic(l)) {
                    if (single) {
                        slide { k -> RowGroup(installedTitle(k)) { installedRows(k, false) } }
                        Spacer(Modifier.height(12.dp))
                        slide { k -> RowGroup(availableTitle(k)) { availableRows(k) } }
                    } else Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.Top) {
                        Column(Modifier.weight(1f)) { slide { k -> RowGroup(installedTitle(k)) { installedRows(k, false) } } }
                        Column(Modifier.weight(1f)) { slide { k -> RowGroup(availableTitle(k)) { availableRows(k) } } }
                    }
                    Box(Modifier.padding(top = 14.dp)) { slide { k -> actions(k) } }
                }
                if (l == "fex") {
                    SettingsGroup(stringResource(R.string.fex_preset_title)) {
                        SettingsRow(stringResource(R.string.fex_preset_title), null) {
                            FexPresetChip(
                                preset = generalFexPreset,
                                inherited = false,
                                open = fexMenu,
                                enabled = true,
                                onToggle = { fexMenu = !fexMenu },
                                onDismiss = { fexMenu = false },
                                onPick = { it?.let(onGeneralFexPreset) },
                            )
                        }
                    }
                }
                if (l == PROTON_TAB) {
                    Spacer(Modifier.height(12.dp))
                    ExperimentalProtonGroup(protons, protonActions)
                    Spacer(Modifier.height(12.dp))
                    Note(stringResource(R.string.comp_about_text))
                }
            }
        }
        }
    }

    Box(Modifier.fillMaxSize().onGloballyPositioned { pageAt = it.positionInRoot() }.onFocusChanged { pageFocused = it.hasFocus }) {
        Column(
            Modifier.fillMaxSize().padding(horizontal = if (narrow) 16.dp else 22.dp).padding(top = if (narrow) 12.dp else 18.dp)
                .then(if (selectedGame == null) Modifier.bumpers(
                    onPrevious = { pick(layerStep(layer, -1)) },
                    onNext = { pick(layerStep(layer, 1)) },
                ) else Modifier),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.comp_title), fontSize = if (narrow) 22.sp else 26.sp, fontWeight = FontWeight.Bold, color = colors.onBackground, maxLines = 1)
                if (!narrow) DeviceChip(gpu)
                Spacer(Modifier.weight(1f))
                HopBackChip(onBack)
                if (!narrow) Text(
                    if (busy != null) "$busy…" else stringResource(R.string.comp_checked, checked),
                    fontSize = 13.sp, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                val refreshing = checking || gpu.checking
                RepositorySourcesButton(
                    scopeKey = when (layer) {
                        GPU_TAB -> gpu.sourceKey
                        PROTON_TAB -> ProtonExtras.SOURCE_SCOPE
                        else -> ComponentsManager.sourceScope(layer)
                    },
                    builtIns = when (layer) {
                        GPU_TAB -> gpu.sourceBuiltIns
                        PROTON_TAB -> ProtonExtras.sourceBuiltIns()
                        else -> ComponentsManager.sourceBuiltIns(layer)
                    },
                    enabled = downloads.isEmpty() &&
                        gpu.linuxDownloads.none { it.progress != null } &&
                        gpu.androidDownloads.none { it.progress != null } &&
                        busy == null && gpu.busy == null &&
                        (layer != PROTON_TAB || protons.busyId == null),
                    onSaved = { if (layer == GPU_TAB) gpuActions.onSourcesChanged() else onSourcesChanged(layer) },
                )
                ToolIcon(Icons.Outlined.Refresh, stringResource(R.string.comp_check_all), busy = refreshing, enabled = !refreshing && gpu.busy == null) {
                    onRefresh(); gpuActions.onRefresh()
                }
            }
            if (narrow) Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 6.dp)) { DeviceChip(gpu) }
            Spacer(Modifier.height(14.dp))
            if (games.isNotEmpty()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp),
                ) {
                    Text(stringResource(R.string.comp_profile), fontSize = 14.sp, color = colors.onSurfaceVariant)
                    Box(Modifier.weight(1f, fill = false)) {
                        ValueChip(
                            selectedGame?.name ?: stringResource(R.string.comp_scope_general),
                            scopeMenu,
                            modifier = Modifier.widthIn(max = 320.dp).heightIn(min = 44.dp),
                        ) { scopeMenu = !scopeMenu }
                        AnchoredMenu(
                            scopeMenu,
                            onDismiss = { scopeMenu = false },
                            title = stringResource(R.string.comp_profile_configure),
                        ) { first ->
                            MenuItem(
                                stringResource(R.string.comp_scope_general),
                                checked = selectedGame == null,
                                detail = stringResource(R.string.comp_scope_general_detail),
                                focusRequester = first,
                            ) {
                                selectedGameKey = null
                                scopeMenu = false
                            }
                            games.sortedBy { it.name.lowercase() }.forEach { game ->
                                MenuItem(game.name, checked = selectedGameKey == game.profileKey) {
                                    selectedGameKey = game.profileKey
                                    scopeMenu = false
                                }
                            }
                        }
                    }
                }
            }

            if (selectedGame != null) {
                GameComponentOverrides(
                    game = selectedGame,
                    config = environment,
                    generalFexPreset = generalFexPreset,
                    generalProton = view?.proton,
                    protons = views.map { it.proton },
                    protonId = gameProtonId,
                    protonChoice = gameProtonChoice,
                    packages = snapshot?.packages.orEmpty(),
                    componentChoices = gameComponents,
                    systemPowerVr = gpu.systemPowerVr,
                    componentMenu = gameComponentMenu,
                    protonMenu = gameProtonMenu,
                    fexMenu = fexMenu,
                    busy = environmentBusy || profileLoading,
                    error = environmentError,
                    notice = profileNotice,
                    winComponentsRevision = winComponentsRevision,
                    onFexMenu = { fexMenu = it },
                    onFexPreset = ::setGameFexPreset,
                    onProtonMenu = { gameProtonMenu = it },
                    onProton = ::setGameProton,
                    onComponentMenu = { gameComponentMenu = it },
                    onComponent = ::setGameComponent,
                    onEnvironment = { environmentEditor = true },
                    onWinComponents = { winComponentsOpen = false },
                    onReset = {
                        ask(
                            ctx.getString(R.string.comp_game_reset_title, selectedGame.name),
                            ctx.getString(R.string.comp_game_reset_body),
                            R.string.comp_game_reset,
                            ::resetGameProfile,
                        )
                    },
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                )
            } else {
                Row(Modifier.weight(1f).fillMaxWidth()) {
                    Box(
                        (if (narrow) Modifier.fillMaxWidth() else Modifier.width(250.dp)).fillMaxHeight()
                            .onGloballyPositioned { stackAt = it.positionInRoot() }
                            .focusProperties { enter = { layerFocus.getValue(layer) } }.focusGroup(),
                    ) {
                        val tint = rememberUpdatedState(pal.signal)
                        val local = cardsAt[layer]?.translate(-stackAt)
                        Stack(
                            layer, view, gpu, focus = layerFocus, landed = landed, rings = rings,
                            onPlaced = { l, r -> cardsAt[l] = r },
                            onFocus = { l -> pick(l) },
                            onOpen = { l ->
                                pick(l)
                                if (narrow) narrowOpen = l
                                else runCatching { firstRow.requestFocus() }
                            },
                        )
                        ChipGlide(LAYERS.indexOf(layer), local, tint, GlideAxis.Vertical, corner = 12.dp)
                    }
                    if (!narrow) {
                        Spacer(Modifier.width(16.dp))
                        Box(Modifier.weight(1f).fillMaxHeight()) { detail(layer, false) }
                    }
                }
            }
        }
        narrowShown?.let { l ->
            val from = cardsAt[l]?.let { Origin(it.translate(-pageAt), 12f * density.density) }
            val body: @Composable () -> Unit = {
                Column(
                    Modifier.fillMaxSize().background(colors.background).pointerInput(Unit) { detectTapGestures { } }
                        .padding(horizontal = 16.dp, vertical = 12.dp).focusGroup(),
                ) {
                    BackLink(LayerTitle(l), compact = true) { narrowOpen = null }
                    Spacer(Modifier.height(8.dp))
                    detail(layer, true)
                }
            }
            if (from == null) body() else PageFlood(from, narrowLeaving) { body() }
        }
        driverShown?.let { d ->
            val body: @Composable () -> Unit = {
                Box(Modifier.fillMaxSize().background(colors.background).pointerInput(Unit) { detectTapGestures { } }) {
                    if (d == SLOT_RUNTIME) DriverPage(
                        title = stringResource(R.string.comp_runtime_driver), hint = stringResource(R.string.comp_runtime_driver_hint),
                        rows = gpu.linuxRows, selected = gpu.linuxSelected, downloads = gpu.linuxDownloads,
                        status = gpu.releaseStatus, checking = gpu.checking, checkedAt = gpu.checkedAt, importLabel = stringResource(R.string.comp_import_turnip), canRestore = false,
                        onSelect = gpuActions.onSelectLinux, onDelete = gpuActions.onRemoveLinux, onRefresh = gpuActions.onRefresh,
                        onDownload = gpuActions.onDownloadDriver, onImport = gpuActions.onImportLinux, onRestore = {}, onBack = { driverPage = null },
                        sourceKey = gpu.sourceKey, sourceBuiltIns = gpu.sourceBuiltIns, onSourcesChanged = gpuActions.onSourcesChanged,
                        canEditSources = gpu.busy == null && (gpu.linuxDownloads + gpu.androidDownloads).none { it.progress != null },
                    )
                    else DriverPage(
                        title = stringResource(R.string.comp_display_driver), hint = stringResource(R.string.comp_display_driver_hint),
                        rows = gpu.androidRows, selected = gpu.androidSelected, downloads = gpu.androidDownloads,
                        status = gpu.releaseStatus, checking = gpu.checking, checkedAt = gpu.checkedAt, importLabel = stringResource(R.string.comp_import_adrenotools),
                        canRestore = gpu.canRestoreBundled,
                        onSelect = gpuActions.onSelectAndroid, onDelete = gpuActions.onRemoveAndroid, onRefresh = gpuActions.onRefresh,
                        onDownload = gpuActions.onDownloadDriver, onImport = gpuActions.onImportAndroid, onRestore = gpuActions.onRestoreBundled,
                        onBack = { driverPage = null },
                        sourceKey = gpu.sourceKey, sourceBuiltIns = gpu.sourceBuiltIns, onSourcesChanged = gpuActions.onSourcesChanged,
                        canEditSources = gpu.busy == null && (gpu.linuxDownloads + gpu.androidDownloads).none { it.progress != null },
                    )
                }
            }
            val from = driverFrom
            if (from == null) body() else PageFlood(from, driverLeaving) { body() }
        }
    }
    confirm?.let { (body, action) ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(confirmTitle) },
            text = { Text(body, fontSize = 14.sp) },
            confirmButton = {
                val del = confirmVerb == R.string.common_delete || confirmVerb == R.string.comp_game_reset
                FocusText(stringResource(confirmVerb), if (del) colors.error else pal.signal) { confirm = null; action() }
            },
            dismissButton = {
                val cancelFocus = remember { FocusRequester() }
                LaunchedEffect(Unit) { runCatching { cancelFocus.requestFocus() } }
                FocusText(stringResource(R.string.common_cancel), colors.onBackground, modifier = Modifier.focusRequester(cancelFocus)) { confirm = null }
            },
        )
    }
    if (environmentEditor && selectedGame != null) {
        GameEnvironmentEditor(
            byPad = androidx.compose.ui.platform.LocalInputModeManager.current.inputMode == androidx.compose.ui.input.InputMode.Keyboard,
            initialScope = selectedGame.profileKey,
        ) {
            environmentEditor = false
            coroutine.launch {
                runCatching { withContext(Dispatchers.IO) { GameEnvironmentStore.read(ctx) } }
                    .onSuccess { environment = it; environmentError = false }
                    .onFailure { environmentError = true }
            }
        }
    }
    val winOpen = winComponentsOpen
    if (winOpen != null && selectedGame != null) {
        WinComponentsDialog(
            selectedGame.profileKey,
            selectedGame.name,
            selectedGame.gameFiles,
            winOpen,
            compat = selectedGame.protonPrefix,
            steamAppId = selectedGame.appId.takeIf { selectedGame.library != Library.ADDED },
            game = selectedGame,
        ) {
            winComponentsOpen = null
            winComponentsRevision++
        }
    }
}

@Composable
private fun installedFor(l: String, view: ComponentsManager.ProtonView?, snapshot: Snapshot?, runtimeManaged: Boolean = false): List<InstalledItem> {
    view ?: return emptyList()
    val st = view.components[l] ?: return emptyList()
    val build = ComponentsManager.safeName(view.proton.version)
    val activeIsOriginal = !runtimeManaged && st.activeFile == null
    return view.originals.filter { it.comp == l }.map { o ->
        val isCurrent = o.protonVersion == build
        InstalledItem(
            stringResource(R.string.comp_original, o.protonVersion),
            o.label.substringAfterLast(" · ", "").ifEmpty { o.label }.let { if (isCurrent) stringResource(R.string.comp_this_build, it) else stringResource(R.string.comp_earlier_build, it) },
            "ORIGINAL", activeIsOriginal && isCurrent, !isCurrent, null, o.protonVersion,
        )
    } + ComponentsManager.forStoredTool(l, view.proton.dir.name, (snapshot?.packages ?: emptyList()).filter { it.comp == l }, st.activeFile).map { s ->
        InstalledItem(s.version, stringResource(R.string.common_size_mb, s.size / 1048576.0), "STORED", !runtimeManaged && s.file == st.activeFile, true, s.file, null)
    }
}

private fun availableFor(l: String, catalog: List<CatalogItem>, snapshot: Snapshot?, toolDir: String?): List<CatalogItem> {
    val stored = (snapshot?.packages ?: emptyList()).map { it.file }.toSet()
    return ComponentsManager.forTool(l, toolDir, catalog.filter { it.comp == l && it.localFile !in stored }) { it.file }
}

private fun availableRows(l: String, catalog: List<CatalogItem>, snapshot: Snapshot?, toolDir: String?): List<Pair<CatalogItem, CatalogItem?>> {
    val available = availableFor(l, catalog, snapshot, toolDir)
    val pairs = ComponentsManager.nightlyPairs(available)
    val paired = pairs.values.toSet()
    return available.filter { it !in paired }.map { it to pairs[it] }
}

@Composable
private fun LayerTitle(l: String): String = when (l) {
    GPU_TAB -> stringResource(R.string.comp_gpu_drivers)
    PROTON_TAB -> stringResource(R.string.comp_proton)
    else -> ComponentsManager.LABEL[l] ?: l
}

private fun Modifier.trackRow(key: String, into: HashMap<String, Rect>): Modifier = onGloballyPositioned { into[key] = it.boundsInRoot() }

@Composable
private fun Stack(
    layer: String, view: ComponentsManager.ProtonView?, gpu: GpuDriversState,
    focus: Map<String, FocusRequester>, landed: Map<String, Int>, rings: Map<String, Int>,
    onPlaced: (String, Rect) -> Unit, onFocus: (String) -> Unit, onOpen: (String) -> Unit,
) {
    val pal = LocalPalette.current
    val original = stringResource(R.string.comp_tag_original)
    val auto = stringResource(R.string.common_auto)
    val card: @Composable (String) -> Unit = { l ->
        val st = view?.components?.get(l)
        LayerCard(
            title = LayerTitle(l),
            value = when (l) {
                GPU_TAB -> if (gpu.systemPowerVr) stringResource(R.string.gpu_system_powervr) else gpuCardValue(gpu, auto)
                PROTON_TAB -> (view?.proton?.name ?: "") + " ▾"
                else -> if (ComponentsManager.runtimeManaged(l, gpu.systemPowerVr)) stringResource(R.string.gpu_system_powervr)
                    else st?.let { if (it.activeFile == null) original else it.inUse } ?: ""
            },
            swapped = l in ComponentsManager.COMPONENTS && st?.activeFile != null && !ComponentsManager.runtimeManaged(l, gpu.systemPowerVr),
            selected = l == layer,
            landed = landed[l] ?: 0, ring = rings[l] ?: 0,
            modifier = Modifier.focusRequester(focus.getValue(l)).onGloballyPositioned { onPlaced(l, it.boundsInRoot()) },
            onFocus = { onFocus(l) }, onClick = { onOpen(l) },
        )
    }
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        StackHeading(stringResource(R.string.comp_this_device))
        card(GPU_TAB)
        Spacer(Modifier.height(6.dp))
        StackHeading(stringResource(R.string.comp_this_proton))
        card(PROTON_TAB)
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
            Box(Modifier.padding(start = 8.dp, top = 4.dp, bottom = 4.dp).width(2.dp).fillMaxHeight().background(pal.line2))
            Column(Modifier.weight(1f).padding(start = 6.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                card("dxvk"); card("vkd3d"); card("fex")
            }
        }
    }
}

@Composable
private fun StackHeading(text: String) {
    Text(
        text.uppercase(), fontSize = 11.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.4.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 4.dp, top = 6.dp, bottom = 2.dp),
    )
}

@Composable
private fun LayerCard(
    title: String, value: String, swapped: Boolean, selected: Boolean, landed: Int, ring: Int,
    modifier: Modifier, onFocus: () -> Unit, onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    val src = remember { MutableInteractionSource() }
    val hot = rememberHot(src)
    val under = selected && androidx.compose.ui.platform.LocalInputModeManager.current.inputMode != androidx.compose.ui.input.InputMode.Keyboard
    Box(Modifier.fillMaxWidth().heightIn(min = 44.dp), contentAlignment = Alignment.Center) {
        Row(
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = modifier.fillMaxWidth().height(40.dp)
                .landingPop(landed).pulseRing(ring, pal.signal)
                .clip(LAYER_SHAPE)
                .background(if (under) Color.Transparent else colors.surface)
                .shownBar(selected, pal.signal, vertical = true)
                .glideBorder(hot, LAYER_SHAPE, pal.signal, if (under) Color.Transparent else pal.line)
                .onFocusChanged { if (it.isFocused) onFocus() }
                .hoverable(src).clickable(interactionSource = src, indication = null, role = Role.Tab, onClick = onClick)
                .controllerConfirm(onClick = onClick)
                .padding(horizontal = 12.dp),
        ) {
            if (swapped) Box(Modifier.size(7.dp).clip(CircleShape).background(pal.signal))
            Text(title, fontSize = 13.5.sp, fontWeight = FontWeight.Bold, color = if (selected || hot) colors.onBackground else colors.onSurfaceVariant, maxLines = 1)
            Spacer(Modifier.weight(1f))
            AnimatedContent(
                value,
                transitionSpec = { (slideInVertically(Motion.tw(260)) { it / 2 } + fadeIn(Motion.tw(260))) togetherWith (slideOutVertically(Motion.tw(160)) { -it / 2 } + fadeOut(Motion.tw(160))) },
                label = "layerValue",
            ) { v -> Text(v, fontSize = 12.sp, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        }
    }
}

@Composable
private fun InUseBar(queued: Boolean, sentence: String, note: String, onCancel: (() -> Unit)? = null, maxLines: Int = 2) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    Row(
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(12.dp)).background(colors.surface)
            .border(1.dp, pal.line, RoundedCornerShape(12.dp)).padding(horizontal = 14.dp, vertical = 8.dp),
    ) {
        Box(Modifier.size(8.dp).background(if (queued) QUEUED else pal.good, CircleShape))
        Text(sentence, fontSize = 14.sp, color = colors.onBackground, maxLines = maxLines, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        if (onCancel != null) FocusText(stringResource(R.string.common_cancel), pal.signal, onClick = onCancel)
        else if (note.isNotEmpty() && !LocalNarrowPane.current) Text(note, fontSize = 13.sp, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun RowGroup(title: String, content: @Composable ColumnScope.() -> Unit) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp)) {
            Text(title.uppercase(), fontSize = 12.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.5.sp, color = colors.onSurfaceVariant, maxLines = 1)
            Box(Modifier.weight(1f).height(1.dp).background(pal.line))
        }
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(colors.surface).border(1.dp, pal.line, RoundedCornerShape(14.dp)), content = content)
    }
}

@Composable
private fun AutoComponentBody(label: String, lines: List<ComponentUpdater.Status>, checking: Boolean) {
    val colors = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        PanelTitle(stringResource(R.string.comp_auto_title, label), stringResource(R.string.comp_auto_hint))
        if (lines.isEmpty()) EmptyLine(stringResource(R.string.comp_auto_none))
        for (line in lines) {
            val previous = line.previous.removeSuffix(".wcp").ifEmpty { stringResource(R.string.comp_tag_original) }
            val fallback = if (line.current.isEmpty() || line.current == line.previous) null else stringResource(R.string.comp_auto_fallback, previous)
            PanelRow(
                line.current.removeSuffix(".wcp").ifEmpty { stringResource(if (checking) R.string.comp_auto_checking else R.string.comp_tag_original) },
                listOfNotNull(line.protons.joinToString(", ").ifEmpty { null }, fallback).joinToString(" · "),
                selected = true, onClick = null,
            )
        }
        lines.map { it.note }.filter { it.isNotEmpty() }.distinct().forEach { Text(it, fontSize = 13.sp, color = colors.onSurfaceVariant) }
    }
}

@Composable
private fun EmptyLine(text: String) {
    Text(text, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp))
}

@Composable
private fun GameComponentOverrides(
    game: Library.SteamGame,
    config: GameEnvironment.Config?,
    generalFexPreset: String,
    generalProton: ComponentsManager.Proton?,
    protons: List<ComponentsManager.Proton>,
    protonId: String?,
    protonChoice: ProtonDefault.GameChoice?,
    packages: List<ComponentsManager.Package>,
    componentChoices: Map<String, String>,
    systemPowerVr: Boolean,
    componentMenu: String?,
    protonMenu: Boolean,
    fexMenu: Boolean,
    busy: Boolean,
    error: Boolean,
    notice: String?,
    winComponentsRevision: Int,
    onFexMenu: (Boolean) -> Unit,
    onFexPreset: (String?) -> Unit,
    onProtonMenu: (Boolean) -> Unit,
    onProton: (String?) -> Unit,
    onComponentMenu: (String?) -> Unit,
    onComponent: (String, String?) -> Unit,
    onEnvironment: () -> Unit,
    onWinComponents: () -> Unit,
    onReset: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val override = config?.let { GameEnvironment.gameFexPreset(it, game.profileKey) }
    val proton = protons.firstOrNull { it.id == protonId }
    val effectiveProton = if (protonChoice == null) generalProton else proton
    val picks = remember(game.profileKey, winComponentsRevision) { WinComponents.picks(context, game.profileKey) }
    Column(
        verticalArrangement = Arrangement.spacedBy(14.dp),
        modifier = modifier.verticalScroll(rememberScrollState()).padding(top = 14.dp, bottom = 16.dp),
    ) {
        Text(
            stringResource(R.string.comp_game_hint),
            fontSize = 13.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        SettingsGroup(stringResource(R.string.fex_preset_title)) {
            SettingsRow(
                stringResource(R.string.comp_game_fex),
                stringResource(if (override == null) R.string.comp_game_fex_inherited else R.string.comp_game_fex_override),
            ) {
                FexPresetChip(
                    preset = override ?: generalFexPreset,
                    inherited = override == null,
                    open = fexMenu,
                    enabled = config != null && !busy,
                    allowInheritance = true,
                    generalPreset = generalFexPreset,
                    onToggle = { onFexMenu(!fexMenu) },
                    onDismiss = { onFexMenu(false) },
                    onPick = onFexPreset,
                )
            }
            GamePackageRow(
                comp = "fex",
                packages = ComponentsManager.forStoredTool("fex", protonChoice?.dir ?: generalProton?.dir?.name, packages, componentChoices["fex"]),
                selectedFile = componentChoices["fex"],
                open = componentMenu == "fex",
                busy = busy,
                onMenu = onComponentMenu,
                onPick = onComponent,
            )
        }
        SettingsGroup(stringResource(R.string.comp_game_compatibility)) {
            SettingsRow(
                stringResource(R.string.comp_proton),
                stringResource(if (protonChoice == null) R.string.comp_game_proton_inherited else R.string.comp_game_proton_override),
            ) {
                Box {
                    ValueChip(
                        proton?.name ?: protonChoice?.dir ?: stringResource(R.string.comp_game_use_general),
                        protonMenu,
                        enabled = protons.isNotEmpty() && !busy,
                        modifier = Modifier.widthIn(max = 280.dp),
                    ) { onProtonMenu(!protonMenu) }
                    AnchoredMenu(
                        protonMenu,
                        onDismiss = { onProtonMenu(false) },
                        title = stringResource(R.string.comp_proton),
                    ) { first ->
                        MenuItem(
                            stringResource(R.string.comp_game_use_general),
                            checked = protonChoice == null,
                            focusRequester = first,
                        ) { onProton(null); onProtonMenu(false) }
                        protons.forEach { option ->
                            MenuItem(option.name, checked = proton?.id == option.id) {
                                onProton(option.id)
                                onProtonMenu(false)
                            }
                        }
                    }
                }
            }
            GamePackageRow(
                comp = "dxvk",
                runtimeManaged = ComponentsManager.runtimeManaged("dxvk", systemPowerVr),
                packages = packages,
                selectedFile = componentChoices["dxvk"],
                open = componentMenu == "dxvk",
                busy = busy,
                proton = effectiveProton,
                onMenu = onComponentMenu,
                onPick = onComponent,
                onRuntimeOptions = onEnvironment,
            )
            GamePackageRow(
                comp = "vkd3d",
                packages = packages,
                selectedFile = componentChoices["vkd3d"],
                open = componentMenu == "vkd3d",
                busy = busy,
                proton = effectiveProton,
                onMenu = onComponentMenu,
                onPick = onComponent,
                onRuntimeOptions = onEnvironment,
            )
            SettingsRow(
                stringResource(R.string.game_env_title),
                stringResource(R.string.comp_game_environment_other_hint),
            ) {
                SecondaryButton(stringResource(R.string.game_env_edit), enabled = !busy, onClick = onEnvironment)
            }
            SettingsRow(
                stringResource(R.string.wincomp_title),
                if (picks.isEmpty()) stringResource(R.string.wincomp_card_none)
                else picks.joinToString(", ") { com.droiddeck.launcher.session.WinComponentNames.of(it) },
            ) {
                SecondaryButton(stringResource(R.string.game_env_edit), onClick = onWinComponents)
            }
        }
        notice?.let {
            Text(
                it,
                fontSize = 13.sp,
                color = if (error) MaterialTheme.colorScheme.error else LocalPalette.current.good,
            )
        }
        if (error && notice == null) Text(stringResource(R.string.game_env_error), fontSize = 13.sp, color = MaterialTheme.colorScheme.error)
        if (!busy) {
            FocusText(
                stringResource(R.string.comp_game_reset),
                MaterialTheme.colorScheme.error,
                onClick = onReset,
            )
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
    }
}

@Composable
private fun GamePackageRow(
    comp: String,
    packages: List<ComponentsManager.Package>,
    selectedFile: String?,
    open: Boolean,
    busy: Boolean,
    proton: ComponentsManager.Proton? = null,
    onMenu: (String?) -> Unit,
    onPick: (String, String?) -> Unit,
    onRuntimeOptions: (() -> Unit)? = null,
    runtimeManaged: Boolean = false,
) {
    val choices = packages.filter { it.comp == comp }
    val selected = choices.firstOrNull { it.file == selectedFile }
    val title = ComponentsManager.LABEL[comp] ?: comp
    val enabled = !busy && (!runtimeManaged || selectedFile != null)
    SettingsRow(
        title,
        if (runtimeManaged) stringResource(R.string.cmgr_powervr_dxvk_managed)
        else if (selected == null) {
            if (proton == null) stringResource(R.string.comp_game_component_general)
            else stringResource(R.string.comp_game_component_runtime, proton.name)
        } else stringResource(R.string.comp_game_component_override, selected.version),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Box {
                ValueChip(
                    if (runtimeManaged) stringResource(R.string.gpu_system_powervr) else selected?.version ?: stringResource(R.string.comp_game_use_general),
                    open && enabled,
                    enabled = enabled,
                    modifier = Modifier.widthIn(max = 240.dp),
                ) { onMenu(if (open) null else comp) }
                AnchoredMenu(open && enabled, onDismiss = { onMenu(null) }, title = title) { first ->
                    MenuItem(
                        stringResource(R.string.comp_game_use_general),
                        checked = selected == null,
                        focusRequester = first,
                    ) { onPick(comp, null); onMenu(null) }
                    if (!runtimeManaged) choices.forEach { option ->
                        MenuItem(option.version, checked = option.file == selectedFile, detail = option.description) {
                            onPick(comp, option.file)
                            onMenu(null)
                        }
                    }
                }
            }
            if (onRuntimeOptions != null) {
                SecondaryButton(stringResource(R.string.comp_game_runtime_options), enabled = !busy, onClick = onRuntimeOptions)
            }
        }
    }
}

@Composable
internal fun FexPresetChip(
    preset: String,
    inherited: Boolean,
    open: Boolean,
    enabled: Boolean,
    onToggle: () -> Unit,
    onDismiss: () -> Unit,
    onPick: (String?) -> Unit,
    allowInheritance: Boolean = false,
    generalPreset: String = preset,
    modifier: Modifier = Modifier,
) {
    val chosen = FexPreset.all.firstOrNull { it.id == if (inherited) generalPreset else preset }
    val label = when {
        preset == GameEnvironment.CUSTOM_FEX_PRESET -> stringResource(R.string.comp_game_fex_custom)
        chosen == null -> stringResource(FexPreset.byId("").label)
        else -> stringResource(chosen.label)
    }
    val general = FexPreset.all.firstOrNull { it.id == generalPreset }
    Box {
        ValueChip(label, open, enabled = enabled, modifier = modifier.widthIn(max = 260.dp), onClick = onToggle)
        AnchoredMenu(open && enabled, onDismiss = onDismiss, title = stringResource(R.string.fex_preset_title)) { first ->
            if (allowInheritance) {
                MenuItem(
                    stringResource(R.string.comp_game_use_general),
                    checked = inherited,
                    detail = general?.let { stringResource(it.label) },
                    focusRequester = first,
                ) { onPick(null); onDismiss() }
            }
            FexPreset.all.forEachIndexed { index, option ->
                MenuItem(
                    stringResource(option.label),
                    checked = !inherited && option.id == preset,
                    detail = stringResource(option.detail),
                    focusRequester = if (index == 0 && !allowInheritance) first else null,
                ) { onPick(option.id); onDismiss() }
            }
        }
    }
}

@Composable
internal fun ToolIcon(icon: ImageVector, description: String, busy: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    val src = remember { MutableInteractionSource() }
    val hot = rememberHot(src)
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier.size(44.dp).clip(RoundedCornerShape(12.dp))
            .background(if (hot) pal.signal.copy(alpha = 0.16f) else Color.Transparent)
            .glideBorder(hot, RoundedCornerShape(12.dp), pal.signal, pal.line2)
            .hoverable(src).clickable(role = androidx.compose.ui.semantics.Role.Button, interactionSource = src, indication = null, enabled = enabled, onClick = onClick)
            .controllerConfirm(enabled = enabled, onClick = onClick),
    ) {
        if (busy) CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(18.dp))
        else Icon(icon, contentDescription = description, tint = colors.onBackground, modifier = Modifier.size(20.dp))
    }
}

@Composable
private fun SmallButton(text: String, enabled: Boolean = true, accent: Boolean = false, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    val src = remember { MutableInteractionSource() }
    val hot = rememberHot(src) && enabled
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier.heightIn(min = 44.dp).clip(RoundedCornerShape(10.dp))
            .background(if (hot) pal.signal else colors.surfaceVariant)
            .glideBorder(hot, RoundedCornerShape(10.dp), colors.onBackground, pal.line2, restWidth = 2.dp)
            .hoverable(src).clickable(role = androidx.compose.ui.semantics.Role.Button, interactionSource = src, indication = null, enabled = enabled, onClick = onClick)
            .controllerConfirm(enabled = enabled, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
    ) {
        Text(
            text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
            color = if (!enabled) colors.onSurfaceVariant else if (hot) pal.onSignal else if (accent) pal.signal else colors.onBackground,
        )
    }
}

@Composable
private fun Tag(text: String) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    val (fg, bg) = when (text) {
        "ORIGINAL" -> GOLD to Color(0x22F2C66D)
        "IN USE" -> pal.onSignal to pal.signal
        "NEW" -> pal.good to Color(0x224CD37F)
        else -> colors.onSurfaceVariant to Color.White.copy(alpha = 0.07f)
    }
    Text(
        when (text) {
            "ORIGINAL" -> stringResource(R.string.comp_tag_original)
            "IN USE" -> stringResource(R.string.comp_tag_in_use)
            "NEW" -> stringResource(R.string.comp_tag_new)
            "STORED" -> stringResource(R.string.comp_tag_stored)
            else -> text.lowercase().replaceFirstChar { it.uppercase() }
        }, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = fg, maxLines = 1,
        modifier = Modifier.clip(RoundedCornerShape(6.dp)).background(bg).padding(horizontal = 7.dp, vertical = 1.dp),
    )
}

@Composable
private fun ChoiceLine(
    name: String, detail: String, selected: Boolean, removable: Boolean,
    modifier: Modifier = Modifier, tag: String? = null, badge: String? = null, progress: Int? = null, enabled: Boolean = true,
    onSelect: () -> Unit, onDelete: () -> Unit = {},
) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    val src = remember { MutableInteractionSource() }
    val hot = rememberHot(src) && enabled
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth()
            .background(if (hot) pal.signal.copy(alpha = 0.14f) else if (selected) pal.signal.copy(alpha = 0.07f) else Color.Transparent),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.weight(1f).heightIn(min = 56.dp).then(modifier)
                .glideBorder(hot, ROW_SHAPE, pal.signal)
                .hoverable(src).clickable(interactionSource = src, indication = null, enabled = enabled, role = Role.RadioButton, onClick = onSelect)
                .controllerConfirm(enabled = enabled, onClick = onSelect)
                .padding(start = 14.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
        ) {
            Box(contentAlignment = Alignment.Center, modifier = Modifier.size(20.dp).border(2.dp, if (selected) pal.signal else colors.onSurfaceVariant, CircleShape)) {
                if (selected) Box(Modifier.size(9.dp).background(pal.signal, CircleShape))
            }
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        name, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        color = if (!enabled) colors.onSurfaceVariant else if (selected) pal.signal else colors.onBackground, modifier = Modifier.weight(1f, fill = false),
                    )
                    if (tag != null) Tag(tag)
                }
                DetailLine(detail, badge)
            }
            if (progress != null) ProgressBit(progress)
        }
        if (!removable) Spacer(Modifier.padding(end = 6.dp).size(44.dp))
        else DeleteButton(name, onDelete = onDelete)
    }
    Box(Modifier.fillMaxWidth().height(1.dp).background(pal.line))
}

@Composable
internal fun DeleteButton(name: String, modifier: Modifier = Modifier, enabled: Boolean = true, onDelete: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val delSrc = remember { MutableInteractionSource() }
    val delHot = rememberHot(delSrc) && enabled
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier.padding(end = 6.dp).size(44.dp).clip(ROW_SHAPE)
            .background(if (delHot) colors.error.copy(alpha = 0.14f) else Color.Transparent)
            .glideBorder(delHot, ROW_SHAPE, colors.error)
            .hoverable(delSrc).clickable(role = androidx.compose.ui.semantics.Role.Button, interactionSource = delSrc, indication = null, enabled = enabled, onClick = onDelete)
            .controllerConfirm(enabled = enabled, onClick = onDelete),
    ) { Icon(Icons.Outlined.Delete, contentDescription = stringResource(R.string.common_delete_named, name), tint = if (delHot) colors.error else colors.onSurfaceVariant, modifier = Modifier.size(19.dp)) }
}

@Composable
private fun GetLine(
    name: String, detail: String, progress: Int?, enabled: Boolean,
    badge: String? = null, stage: String? = null, onCancel: (() -> Unit)? = null, action: String? = null,
    channel: (@Composable () -> Unit)? = null, onGet: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    Row(
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = 14.dp, end = 10.dp, top = 8.dp, bottom = 8.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(name, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = colors.onBackground, maxLines = 2, overflow = TextOverflow.Ellipsis)
            DetailLine(stage ?: detail, badge)
        }
        if (progress != null) ProgressBit(progress)
        else {
            if (onCancel != null) FocusText(stringResource(R.string.proton_cancel_queued), pal.signal, onClick = onCancel)
            channel?.invoke()
            SmallButton(action ?: stringResource(R.string.comp_get), enabled = enabled, accent = true, onClick = onGet)
        }
    }
    Box(Modifier.fillMaxWidth().height(1.dp).background(pal.line))
}

@Composable
private fun ChannelToggle(nightly: Boolean, enabled: Boolean, other: Int = R.string.comp_channel_nightly, modifier: Modifier = Modifier, onFlip: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    val src = remember { MutableInteractionSource() }
    val hot = rememberHot(src) && enabled
    val state = stringResource(if (nightly) other else R.string.comp_channel_stable)
    Row(
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp),
        modifier = modifier.heightIn(min = 44.dp).clip(RoundedCornerShape(10.dp))
            .background(colors.surfaceVariant)
            .glideBorder(hot, RoundedCornerShape(10.dp), colors.onBackground, pal.line2, restWidth = 2.dp)
            .hoverable(src).toggleable(value = nightly, interactionSource = src, indication = null, enabled = enabled, role = Role.Switch, onValueChange = { onFlip() })
            .controllerConfirm(enabled = enabled, onClick = onFlip)
            .semantics { stateDescription = state }
            .padding(4.dp),
    ) {
        for ((label, on) in listOf(R.string.comp_channel_stable to !nightly, other to nightly)) {
            Text(
                stringResource(label), fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
                color = if (on) (if (hot) pal.onSignal else pal.signal) else colors.onSurfaceVariant,
                modifier = Modifier.clip(RoundedCornerShape(7.dp))
                    .background(if (on) (if (hot) pal.signal else pal.signal.copy(alpha = 0.16f)) else Color.Transparent)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
            )
        }
    }
}

@Composable
private fun DetailLine(detail: String, badge: String?) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    val text = androidx.compose.ui.text.buildAnnotatedString {
        if (badge != null) {
            pushStyle(androidx.compose.ui.text.SpanStyle(color = pal.good, fontWeight = FontWeight.SemiBold))
            append(badge.lowercase().replaceFirstChar { it.uppercase() })
            pop()
            append(" · ")
        }
        append(detail)
    }
    Text(text, fontSize = 13.sp, color = colors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 2.dp))
}

@Composable
private fun ProgressBit(progress: Int) {
    val colors = MaterialTheme.colorScheme
    Column(horizontalAlignment = Alignment.End, modifier = Modifier.width(96.dp)) {
        Text(if (progress < 0) "…" else "$progress%", fontSize = 13.sp, color = colors.onSurfaceVariant)
        Spacer(Modifier.height(4.dp))
        if (progress < 0) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        else LinearProgressIndicator(progress = { progress / 100f }, modifier = Modifier.fillMaxWidth())
    }
}

@Composable
private fun DeviceChip(s: GpuDriversState) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    val tint = if (s.supported && !s.unsupported && !s.display.pending) pal.good else AttentionAmber
    val label = if (s.display.pending) stringResource(R.string.gpu_chip_restart, s.gpuName) else stringResource(
        when {
            s.unsupported -> R.string.comp_device_unsupported
            s.supported -> R.string.comp_device_tested
            else -> R.string.comp_device_untested
        }, s.gpuName,
    )
    val src = remember { MutableInteractionSource() }
    val hot = rememberHot(src)
    var at by remember { mutableStateOf<Rect?>(null) }
    val shape = RoundedCornerShape(99.dp)
    val face: @Composable () -> Unit = {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            Box(Modifier.size(8.dp).clip(CircleShape).background(tint))
            Text(label, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = colors.onBackground, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
    val open: () -> Unit = {
        at?.let { from ->
            Steps.ask(StepAsk(anchor = from, side = StepSide.Right, accent = pal.signal, items = 2, maxWidth = 420.dp, handle = face) {
                Box(Modifier.stepItem(0)) { DeviceDetails(first) }
            })
        }
    }
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier.onGloballyPositioned { at = it.boundsInRoot() }.heightIn(min = 44.dp).paneItem("gpu-device").clip(shape)
            .background(colors.surface).then(if (hot) Modifier.background(pal.signal.copy(alpha = 0.14f)) else Modifier)
            .glideBorder(hot, shape, pal.signal, pal.line)
            .hoverable(src).clickable(interactionSource = src, indication = null, role = Role.Button, onClick = open)
            .controllerConfirm(onClick = open)
            .padding(horizontal = 14.dp, vertical = 8.dp),
    ) { face() }
}

@Composable
private fun ExperimentalProtonGroup(protons: ProtonsState, actions: ProtonsActions) {
    val busy = protons.busyId == com.droiddeck.launcher.ProtonMenu.EXPERIMENTAL
    val idle = protons.busyId == null && protons.runtimeReady && !protons.sessionRunning
    RowGroup(stringResource(R.string.xproton_title)) {
        if (busy) GetLine(stringResource(R.string.xproton_title), "", progress = protons.percent, enabled = false, stage = protons.stage) {}
        else {
            protons.experimentalReleases.forEach { release ->
                GetLine(release.name, release.tag, progress = null, enabled = idle, action = stringResource(R.string.proton_install_now)) {
                    actions.onExperimentalRelease(release)
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp), modifier = Modifier.padding(start = 14.dp, top = 4.dp, bottom = 8.dp)) {
                SmallButton(stringResource(R.string.xproton_install_file), enabled = idle, onClick = actions.onExperimentalFile)
            }
        }
    }
}

class ProtonsState(
    val rows: List<ProtonRow> = emptyList(),
    val busyId: String? = null,
    val stage: String? = null,
    val percent: Int = -1,
    val runtimeReady: Boolean = true,
    val sessionRunning: Boolean = false,
    val experimental: List<String> = emptyList(),
    val experimentalReleases: List<ExperimentalProtons.Release> = emptyList(),
)

class ProtonsActions(
    val onInstall: (String) -> Unit = {},
    val onCancel: (String) -> Unit = {},
    val onRemove: (String, String) -> Unit = { _, _ -> },
    val onRemoveOlder: (String) -> Unit = {},
    val onExperimentalFile: () -> Unit = {},
    val onExperimentalRelease: (ExperimentalProtons.Release) -> Unit = {},
    val onRemoveExperimental: (String) -> Unit = {},
)

class ProtonRow(
    val id: String, val name: String, val installed: String?, val queued: Boolean,
    val installedAll: List<String> = listOfNotNull(installed), val update: String? = null,
) {
    val available: Boolean get() = installed == null || update != null
}

@Composable
private fun gpuCardValue(gpu: GpuDriversState, auto: String): String {
    val value = when (gpu.mode) {
        GPU_MODE_AUTO -> gpu.activePair?.name?.let { stringResource(R.string.drivers_summary, auto, it) } ?: auto
        else -> gpu.activePair?.name?.takeIf { gpu.mode == GPU_MODE_PAIR }
            ?: if (gpu.display.name == gpu.runtime.name) gpu.display.name else stringResource(R.string.gpu_summary_mix, gpu.display.name, gpu.runtime.name)
    }
    return if (gpu.display.pending) stringResource(R.string.gpu_summary_restart, value) else value
}
