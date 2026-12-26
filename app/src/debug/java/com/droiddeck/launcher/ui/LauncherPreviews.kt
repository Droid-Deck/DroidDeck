package com.droiddeck.launcher.ui

import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.Alignment
import com.droiddeck.launcher.gpu.FrameGen
import com.droiddeck.launcher.gpu.LsfgNpu
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.material.icons.filled.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import com.droiddeck.launcher.R
import com.droiddeck.launcher.input.SecondScreenMode
import com.droiddeck.launcher.session.SessionHealthRecorder.Outcome
import com.droiddeck.launcher.session.SessionPrefs

/** The launcher as a whole: rail and page, opened on each tab through FrontEndState.navigate. */
@Composable
private fun Launcher(tab: String, games: List<com.droiddeck.launcher.frontend.Library.SteamGame> = sampleGames, ready: Boolean = true) =
    PreviewHost { FrontEndScreen(sampleState(games = games, navigate = tab, ready = ready), sampleActions) }

@DroidDeckPreviews @Composable private fun NpuFlowPreview() = NpuFlow(80)
@DroidDeckPreviews @Composable private fun NpuResolutionPreview() = NpuFlow(60)

@Composable
private fun NpuFlow(percent: Int) = PreviewHost {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(Modifier.widthIn(max = 440.dp).padding(16.dp)) {
            LsfgSettings(
                FrameGen.Mode(FrameGen.ENGINE_LSFG, 2, npu = true), {}, percent, {}, true,
                LsfgNpu.State(LsfgNpu.FLOW_MEMORY), FrameGen.LSFG_MODEL_31, {},
            )
        }
    }
}

@DroidDeckPreviews @Composable private fun GameHintsPreview() = PreviewHost {
    GameBackdrop(null, null, 215f, fadeTop = false, modifier = Modifier.fillMaxSize()) {
        Column(Modifier.padding(24.dp), verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(12.dp)) {
            GameStatusChips("steam", "Internal storage", 31L shl 30, com.droiddeck.launcher.frontend.SteamAppInfo.ControllerSupport.NONE)
            GameHintBanner(Outcome.KILLED, {}, {})
            GameHintBanner(Outcome.SLOW, {}, {})
            GameHintBanner(null, {}, {})
        }
    }
}

@DroidDeckPreviews @Composable private fun SteamTabPreview() = Launcher("steam")
@DroidDeckPreviews @Composable private fun SteamEmptyPreview() = Launcher("steam", games = emptyList())
@DroidDeckPreviews @Composable private fun LibraryPreview() = Launcher("games")
@DroidDeckPreviews @Composable private fun LibraryEmptyPreview() = Launcher("games", games = emptyList())
@DroidDeckPreviews @Composable private fun LibraryRatingsPreview() = RatedLibrary()
@DroidDeckPreviews @Composable private fun LibraryNonSteamPreview() = NonSteamLibrary(expanded = true)
@DroidDeckPreviews @Composable private fun LibraryNonSteamCollapsedPreview() = NonSteamLibrary(expanded = false)

private val sampleShortcuts = listOf("Sample Mod Manager" to 3_000_000_001L, "Sample Emulator Tool" to 3_000_000_002L).map { (name, id) ->
    com.droiddeck.launcher.frontend.Library.SteamGame(
        id.toInt(), name, art = null, library = com.droiddeck.launcher.frontend.Library.STEAM_SHORTCUT,
        gameId = (id shl 32) or 0x02000000L,
    )
}

/** The Library with two non-Steam shortcuts, their section expanded or collapsed. */
@Composable
private fun NonSteamLibrary(expanded: Boolean) {
    val context = androidx.compose.ui.platform.LocalContext.current
    androidx.compose.runtime.DisposableEffect(expanded) {
        val before = com.droiddeck.launcher.session.SessionPrefs.libraryShowNonSteamGames(context)
        com.droiddeck.launcher.session.SessionPrefs.setLibraryShowNonSteamGames(context, expanded)
        onDispose { com.droiddeck.launcher.session.SessionPrefs.setLibraryShowNonSteamGames(context, before) }
    }
    Launcher("games", games = sampleGames + sampleShortcuts)
}

@Composable
private fun MoreLayout(rows: Boolean) = PreviewHost {
    val context = LocalContext.current
    remember(context, rows) {
        NavTabs.load(context)
        SessionPrefs.setMoreTabRows(context, rows)
    }
    FrontEndScreen(sampleState(navigate = "more"), sampleActions)
}

@DroidDeckPreviews @Composable private fun MoreGridPreview() = MoreLayout(rows = false)
@DroidDeckPreviews @Composable private fun MoreListPreview() = MoreLayout(rows = true)

/** The Library sorted by Metacritic score with ratings on the cards; the scores are seeded so nothing is looked up. */
@Composable
private fun RatedLibrary() {
    val context = androidx.compose.ui.platform.LocalContext.current
    androidx.compose.runtime.remember {
        com.droiddeck.launcher.session.SessionPrefs.setLibraryShowRatings(context, true)
        val scores = mapOf(620 to (95 to 98), 1145360 to (93 to 98), 504230 to (92 to 97), 413150 to (89 to 98), 367520 to (87 to 97),
            2379780 to (90 to 97), 588650 to (89 to 96), 105600 to (83 to 97), 1794680 to (0 to 98), 646570 to (0 to 52))
        for ((id, s) in scores) {
            com.droiddeck.launcher.stores.LibraryScores.metacritic["app:$id"] = s.first
            com.droiddeck.launcher.stores.LibraryScores.steam["app:$id"] = com.droiddeck.launcher.stores.LibraryScores.Reviews(s.second, 10_000)
        }
    }
    androidx.compose.runtime.DisposableEffect(Unit) {
        onDispose {
            com.droiddeck.launcher.session.SessionPrefs.setLibraryShowRatings(context, false)
            LibraryDisplay.load(context)
        }
    }
    PreviewHost { FrontEndScreen(sampleState(navigate = "games", storesSort = "metacriticDesc"), sampleActions) }
}
/** A Library with games from several stores, each tile naming its store. */
@Composable
private fun StoreNamesLibrary() {
    val context = androidx.compose.ui.platform.LocalContext.current
    androidx.compose.runtime.remember {
        com.droiddeck.launcher.session.SessionPrefs.setLibraryShowStoreNames(context, true)
        com.droiddeck.launcher.session.SessionPrefs.setLibraryShowTitle(context, true)
    }
    androidx.compose.runtime.DisposableEffect(Unit) {
        onDispose {
            com.droiddeck.launcher.session.SessionPrefs.setLibraryShowStoreNames(context, false)
            com.droiddeck.launcher.session.SessionPrefs.setLibraryShowTitle(context, false)
            LibraryDisplay.load(context)
        }
    }
    val sources = listOf(
        com.droiddeck.launcher.frontend.Library.SOURCE_STEAM, com.droiddeck.launcher.stores.Store.UBISOFT.id,
        com.droiddeck.launcher.stores.Store.GOG.id, com.droiddeck.launcher.stores.Store.EPIC.id, com.droiddeck.launcher.stores.Store.EA.id,
    )
    Launcher("games", games = sampleGames.mapIndexed { i, g ->
        com.droiddeck.launcher.frontend.Library.SteamGame(
            g.appId, g.name, art = null, library = g.library, lastPlayed = g.lastPlayed, source = sources[i % sources.size],
        )
    })
}
@DroidDeckPreviews @Composable private fun LibraryStoreNamesPreview() = StoreNamesLibrary()
@DroidDeckPreviews @Composable private fun StoresPreview() = Launcher("stores")
@DroidDeckPreviews @Composable private fun DownloadsPreview() = Launcher("downloads")
@DroidDeckPreviews @Composable private fun SettingsPreview() = Launcher("setup")
@DroidDeckPreviews @Composable private fun RuntimeMissingPreview() = Launcher("setup", ready = false)

@Composable
private fun AndroidAppDisplaySetting(open: Boolean = false) = PreviewHost {
    val host = androidx.compose.runtime.remember(open) {
        MenuHost().apply { if (open) this.open = "android-app-display" }
    }
    Column(Modifier.padding(24.dp)) {
        SettingsGroup(androidx.compose.ui.res.stringResource(R.string.setup_group_display)) {
            AndroidAppDisplayRow(host)
        }
    }
}

@DroidDeckPreviews @Composable private fun AndroidAppDisplayPreview() = AndroidAppDisplaySetting()
@DroidDeckPreviews @Composable private fun AndroidAppDisplayOptionsPreview() = AndroidAppDisplaySetting(open = true)

/** [content] over a stand-in wallpaper as the frost shows it, with see-through [cards] or solid ones. */
@Composable
private fun Frosted(transparency: Int = FROST_WALLPAPER_DEFAULT, cards: Boolean = false, cardTransparency: Int = FROST_DEFAULT, content: @Composable () -> Unit) =
    DroidDeckTheme(frost = FrostChoice(transparency, cards, cardTransparency)) {
        val wallpaper = Brush.linearGradient(listOf(Color(0xFFE2725B), Color(0xFF7A4BC2), Color(0xFF2A9D8F)))
        Box(Modifier.fillMaxSize().background(wallpaper).background(LocalFrost.current ?: Color.Transparent)) { content() }
    }

@Composable
private fun FrostedLauncher(tab: String, transparency: Int = FROST_WALLPAPER_DEFAULT, cards: Boolean = false, cardTransparency: Int = FROST_DEFAULT) =
    Frosted(transparency, cards, cardTransparency) { FrontEndScreen(sampleState(navigate = tab), sampleActions) }

/** A settings step opened over frosted page text with see-through cards: the step is solid, so none of the text shows through it. */
@Composable
private fun FrostedStepOut() = Frosted(cards = true) {
    val text: @Composable (Int) -> String = { androidx.compose.ui.res.stringResource(it) }
    Column(Modifier.padding(24.dp)) {
        val line = List(8) { text(R.string.stores_shelf_new) }.joinToString("  ")
        repeat(14) { androidx.compose.material3.Text(line, fontSize = 24.sp, color = LocalPalette.current.onBackground, maxLines = 1, softWrap = false) }
    }
    androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxSize()) {
        val pill = with(androidx.compose.ui.platform.LocalDensity.current) {
            androidx.compose.ui.geometry.Rect(androidx.compose.ui.geometry.Offset((maxWidth - 68.dp).toPx(), 16.dp.toPx()), androidx.compose.ui.geometry.Size(44.dp.toPx(), 44.dp.toPx()))
        }
        val accent = LocalPalette.current.signal
        StepOut(
            open = true, pill = pill, preferredSide = StepSide.Left, accent = accent, onDismiss = {}, onClosed = {}, items = 2, maxWidth = 440.dp,
            handle = { androidx.compose.material3.Icon(androidx.compose.material.icons.Icons.Filled.Settings, null, tint = accent, modifier = Modifier.size(20.dp)) },
        ) {
            StepTitle(text(R.string.stores_settings_eyebrow))
            Column(Modifier.stepItem(1)) {
                SettingsRow(text(R.string.stores_show_mature), null) { ToggleSwitch(true, label = text(R.string.stores_show_mature)) {} }
                SettingsRow(text(R.string.gog_achievements), text(R.string.gog_achievements_hint)) { ToggleSwitch(false, label = text(R.string.gog_achievements)) {} }
            }
        }
    }
}

@DroidDeckPreviews @Composable private fun FrostedSteamTabPreview() = FrostedLauncher("steam")
@DroidDeckPreviews @Composable private fun FrostedLibraryPreview() = FrostedLauncher("games")
@DroidDeckPreviews @Composable private fun FrostedSettingsCardsPreview() = FrostedLauncher("setup", cards = true)
@DroidDeckPreviews @Composable private fun FrostedSettingsClearestPreview() = FrostedLauncher("setup", transparency = FROST_MAX, cards = true, cardTransparency = FROST_MAX)
@DroidDeckPreviews @Composable private fun FrostedStepOutPreview() = FrostedStepOut()

/** The in-game menu on one page, as a session shows it. */
@Composable
private fun SessionMenu(page: SessionDrawerPage, steam: Boolean = true, desktop: Boolean = false, saveStates: Boolean = false) = PreviewHost {
    SessionDrawer(true, page, controllerActive = true, onPageChange = {}, a = sampleDrawerActions(steam, desktop, snapshotsOn = saveStates))
}

@DroidDeckPreviews @Composable private fun SessionMenuControllerPreview() = SessionMenu(SessionDrawerPage.CONTROLLER)
@DroidDeckPreviews @Composable private fun SessionMenuDisplayPreview() = SessionMenu(SessionDrawerPage.DISPLAY)
@DroidDeckPreviews @Composable private fun SessionMenuHudPreview() = SessionMenu(SessionDrawerPage.HUD)
@DroidDeckPreviews @Composable private fun SessionMenuSessionPreview() = SessionMenu(SessionDrawerPage.SESSION)
@DroidDeckPreviews @Composable private fun SessionMenuSaveStatePreview() = SessionMenu(SessionDrawerPage.SESSION, saveStates = true)
@DroidDeckPreviews @Composable private fun SessionMenuDesktopPreview() = SessionMenu(SessionDrawerPage.CONTROLLER, steam = false, desktop = true)

/** The in-game menu docked on the bottom screen, with the screen picker in its header. */
@Composable
private fun DockedMenu(page: SessionDrawerPage) = PreviewHost {
    SessionDrawer(true, page, controllerActive = false, onPageChange = {},
        a = sampleDrawerActions(secondScreen = SecondScreenMode.KEYBOARD_TRACKPAD), docked = true)
}

/** The bottom screen's bar on a panel: the panel's name is the screen picker. */
@Composable
private fun BottomPanelBar() = PreviewHost {
    val modes = secondScreenModes(false, deckPad = false, sessionPanels = true, desktop = false)
    Column(Modifier.fillMaxSize().background(Color.Black)) {
        BottomScreenBar(BottomBarModel("Keyboard + trackpad", {}, {}, {}, {},
            listOf(BarExtra("Keyboard", icon = R.drawable.ic_bottom_keyboard) {}),
            picker = ScreenPicker(modes, SecondScreenMode.KEYBOARD_TRACKPAD, {}, onMenu = {})))
    }
}

/** Settings › Performance as the launcher embeds it, with the Steam interface choices on Auto. */
@Composable
private fun Performance() = PreviewHost {
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).verticalScroll(rememberScrollState())) {
        PerformancePage(
            cores = (0..7).map { CoreRow(it, "cpu$it") }, clientOverride = false, clientCores = emptySet(), gameCores = setOf(4, 5, 6, 7),
            paceCores = true, steamSleep = false, tuSysmem = false, zinkLazy = false, glThread = false, noGlError = false, noXalia = false, fastSync = true,
            syncFallback = false, fsyncFirst = false, gamescopeRealtime = false, gpuClockPin = false,
            steamUiLite = com.droiddeck.launcher.session.SessionPrefs.STEAM_UI_AUTO,
            steamDownloadPause = com.droiddeck.launcher.session.SessionPrefs.STEAM_UI_AUTO,
            nativeDesktopAvailable = false, desktopAsUser = false, cursorComposite = false, guestHostname = "droiddeck", phantomWarning = null,
            onClientOverride = {}, onPaceCores = {}, onSteamSleep = {}, onTuSysmem = {}, onZinkLazy = {}, onGlThread = {}, onNoGlError = {}, onNoXalia = {},
            onFastSync = {}, onSyncFallback = {}, onFsyncFirst = {}, onGamescopeRealtime = {}, onGpuClockPin = {}, onSteamUiLite = {},
            onSteamDownloadPause = {}, onDesktopAsUser = {}, onCursorComposite = {}, onGuestHostname = {}, onClientCore = { _, _ -> },
            onGameCore = { _, _ -> }, onDismiss = {}, embedded = true,
        )
    }
}

@DroidDeckPreviews @Composable private fun PerformancePreview() = Performance()
@DroidDeckPreviews @Composable private fun SessionMenuDockedPreview() = DockedMenu(SessionDrawerPage.CONTROLLER)
@DroidDeckPreviews @Composable private fun SessionMenuDockedDisplayPreview() = DockedMenu(SessionDrawerPage.DISPLAY)
@DroidDeckPreviews @Composable private fun BottomPanelBarPreview() = BottomPanelBar()

/** Controller settings as the launcher opens them: profiles, what they are used for, and touch control size. */
@Composable
private fun ControllerSettings() = PreviewHost { InputSettingsPage(onBack = {}) }

/** Buttons and sticks: the controller drawing with A picked, and what it does. */
@Composable
private fun ControllerButtons() = PreviewHost {
    val context = androidx.compose.ui.platform.LocalContext.current
    val library = androidx.compose.runtime.remember { com.droiddeck.launcher.input.InputLibraries.read(context) }
    InputButtonsPane(library.profile(com.droiddeck.launcher.input.InputProfile.GAME).binding(com.droiddeck.launcher.input.InputRole.PHYSICAL),
        profileLabel(context, library.profile(com.droiddeck.launcher.input.InputProfile.GAME)), null, {}, {})
}

/** The on-screen layout editor with the D-pad's down arm picked, its panel docked away from it. */
@Composable
private fun LayoutEditorSelected() = PreviewHost {
    val context = androidx.compose.ui.platform.LocalContext.current
    val library = androidx.compose.runtime.remember { com.droiddeck.launcher.input.InputLibraries.read(context) }
    val game = library.profile(com.droiddeck.launcher.input.InputProfile.GAME)
    InputSurfaceDialog(game.id, {}, {}, role = com.droiddeck.launcher.input.InputRole.PRIMARY,
        layoutId = game.parts.getValue(com.droiddeck.launcher.input.InputRole.PRIMARY).layout,
        bindingsId = game.binding(com.droiddeck.launcher.input.InputRole.PRIMARY), initialSelection = "legacy:down")
}

/** The World of Warcraft chat input choice: type in the game, the Android keyboard or voice type. */
@Composable
private fun WowChatChoice() = PreviewHost {
    val context = androidx.compose.ui.platform.LocalContext.current
    WowChatChoiceDialog(androidx.compose.runtime.remember { WowChat(context, { _, _ -> }, {}) })
}

@DroidDeckPreviews @Composable private fun WowChatChoicePreview() = WowChatChoice()

/** The in-game menu while a World of Warcraft client runs: the chat input row of the keyboard section. */
@Composable
private fun SessionMenuWowChat() = PreviewHost {
    val context = androidx.compose.ui.platform.LocalContext.current
    androidx.compose.runtime.remember { DrawerSectionState.openForPreview(context, listOf("controller-keyboard")) }
    SessionDrawer(true, SessionDrawerPage.CONTROLLER, controllerActive = true, onPageChange = {},
        a = sampleDrawerActions(wowChat = com.droiddeck.launcher.session.SessionPrefs.WOW_CHAT_GAME))
}

@DroidDeckPreviews @Composable private fun SessionMenuWowChatPreview() = SessionMenuWowChat()
@DroidDeckPreviews @Composable private fun LayoutEditorSelectedPreview() = LayoutEditorSelected()
@DroidDeckPreviews @Composable private fun ControllerSettingsPreview() = ControllerSettings()
@DroidDeckPreviews @Composable private fun CornerTapPreview() = PreviewHost {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        CompositionLocalProvider(LocalNarrowPane provides (maxWidth < NarrowPaneWidth)) {
            val context = LocalContext.current
            LaunchedEffect(Unit) { SettingsJump.to(context.getString(R.string.input_corner_tap)) }
            InputSettingsPage(onBack = {}, embedded = true)
        }
    }
}
@DroidDeckPreviews @Composable private fun ControllerButtonsPreview() = ControllerButtons()
@Composable private fun FrozenTab() = PreviewHost { FrontEndScreen(sampleState(navigate = "frozen", frozen = samplePicture()), sampleActions) }
@Composable private fun FrostMoment(lift: Float, frost: Float, shatter: Float = 0f) = PreviewHost { FrostStill(samplePicture(), lift = lift, frost = frost, shatter = shatter) }

@DroidDeckPreviews @Composable private fun FrozenTabPreview() = FrozenTab()
@DroidDeckPreviews @Composable private fun FrostGrowingPreview() = FrostMoment(1f, 0.5f)
@DroidDeckPreviews @Composable private fun FrostFrozenPreview() = FrostMoment(1f, 1f)
@DroidDeckPreviews @Composable private fun FrostBreakingPreview() = FrostMoment(0.5f, 0.62f, 0.45f)
private fun sampleOffer(id: String, name: String, hint: String, game: Long, installed: Boolean = true, on: Boolean = false, update: Boolean = false) =
    CompanionOffer(id, name, hint, null, listOf(game), installed, update, on)

private val sampleOffers = listOf(
    sampleOffer("stardew-dual-screen", "Stardew Dual Screen", "Stardew Valley.exe → StardewModdingAPI.exe · game files", 413150, on = true),
    sampleOffer("isaac-duo", "Isaac Duo", "Verified · The Binding of Isaac: Rebirth · Kyss007 · 1.0.0", 250900, update = true),
    sampleOffer("stardew-almanac", "Stardew Almanac", "Imported · Stardew Valley · you · 0.1.0", 413150),
    sampleOffer("thor-pipboy", "Thor Pip-Boy", "Stats, favourites, inventory, quests and radio from the Thor Pip-Boy F4SE plugin.", 377160, installed = false),
    sampleOffer("source-console", "Source Console", "Quick save and load, the current map and the console. No mod needed.", 620, installed = false),
)

/** The bottom screen's companion list, as the Packages button opens it over a game, on the game's tab or the full list. */
@Composable
private fun BottomCompanionPackages(game: String?, allTab: Boolean = false) = PreviewHost {
    val state = CompanionPackagesState(
        game = game,
        forGame = if (game == null) emptyList() else sampleOffers.filter { 413150L in it.games },
        all = sampleOffers,
        files = listOf("my-farm-hud.ddcompanion" to "41 kB"),
        status = null, busy = false, catalogOffline = false,
    )
    val actions = CompanionPackagesActions({}, {}, {}, {})
    androidx.compose.foundation.layout.Box(Modifier.size(620.dp, 470.dp).background(androidx.compose.material3.MaterialTheme.colorScheme.background)) {
        androidx.compose.runtime.CompositionLocalProvider(LocalCompactSettings provides true) {
            if (allTab) CompanionPackages(state.copy(game = null), actions) else CompanionPackages(state, actions)
        }
    }
}

@Composable private fun SessionEndedInetBlocked() = PreviewHost {
    LoadingOverlay(
        step = androidx.compose.ui.res.stringResource(R.string.session_end_inet_blocked),
        percent = -1, elapsed = "", hint = "", ended = true,
        topic = com.droiddeck.launcher.session.LoadingState.Topic.STEAM_STARTING, readable = true,
        endedDetail = "Exit status -1 · /data/user/0/com.droiddeck.launcher/files/logs/2026-12-18-01-steam/session.log",
        onRetry = {}, onAppInfo = {}, onShareLogs = {}, onClose = {},
    )
}
@DroidDeckPreviews @Composable private fun SessionEndedInetBlockedPreview() = SessionEndedInetBlocked()

@DroidDeckPreviews @Composable private fun BottomCompanionPackagesPreview() = BottomCompanionPackages("Stardew Valley")

/** The Library and Stores tabs read store accounts, which load on a background thread. */
private val storesLoaded = { com.droiddeck.launcher.stores.StoresState.accountsLoaded }

/** Every preview above, for the render test. Add a case when adding a preview. */
internal val previewCases: List<PreviewCase> = com.droiddeck.launcher.files.explorerPreviewCases + portsPreviewCases + componentsPreviewCases + nexusPreviewCases + statsArtworkPreviewCases + listOf(
    PreviewCase("more-grid") { MoreLayout(rows = false) },
    PreviewCase("more-list") { MoreLayout(rows = true) },
    PreviewCase("npu-flow") { NpuFlowPreview() },
    PreviewCase("npu-resolution") { NpuResolutionPreview() },
    PreviewCase("steam-tab") { Launcher("steam") },
    PreviewCase("steam-tab-signed-in") {
        PreviewHost { FrontEndScreen(sampleState(navigate = "steam", offlineAccount = ""), sampleActions) }
    },
    PreviewCase("game-hints") { GameHintsPreview() },
    PreviewCase("library", storesLoaded) { Launcher("games") },
    PreviewCase("library-empty", storesLoaded) { Launcher("games", games = emptyList()) },
    PreviewCase("library-ratings", storesLoaded) { RatedLibrary() },
    PreviewCase("library-store-names", storesLoaded) { StoreNamesLibrary() },
    PreviewCase("library-non-steam", storesLoaded) { NonSteamLibrary(expanded = true) },
    PreviewCase("library-non-steam-collapsed", storesLoaded) { NonSteamLibrary(expanded = false) },
    PreviewCase("stores", storesLoaded) { Launcher("stores") },
    PreviewCase("downloads") { Launcher("downloads") },
    PreviewCase("settings") { Launcher("setup") },
    PreviewCase("android-app-display") { AndroidAppDisplaySetting() },
    PreviewCase("android-app-display-options") { AndroidAppDisplaySetting(open = true) },
    PreviewCase("runtime-missing") { Launcher("setup", ready = false) },
    PreviewCase("frosted-steam-tab") { FrostedLauncher("steam") },
    PreviewCase("frosted-library", storesLoaded) { FrostedLauncher("games") },
    PreviewCase("frosted-settings-cards") { FrostedLauncher("setup", cards = true) },
    PreviewCase("frosted-settings-clearest") { FrostedLauncher("setup", transparency = FROST_MAX, cards = true, cardTransparency = FROST_MAX) },
    PreviewCase("frosted-step-out") { FrostedStepOut() },
    PreviewCase("session-menu-controller") { SessionMenu(SessionDrawerPage.CONTROLLER) },
    PreviewCase("session-menu-display") { SessionMenu(SessionDrawerPage.DISPLAY) },
    PreviewCase("session-menu-hud") { SessionMenu(SessionDrawerPage.HUD) },
    PreviewCase("session-menu-session") { SessionMenu(SessionDrawerPage.SESSION) },
    PreviewCase("session-menu-save-state") { SessionMenu(SessionDrawerPage.SESSION, saveStates = true) },
    PreviewCase("session-menu-desktop") { SessionMenu(SessionDrawerPage.CONTROLLER, steam = false, desktop = true) },
    PreviewCase("session-menu-docked") { DockedMenu(SessionDrawerPage.CONTROLLER) },
    PreviewCase("session-menu-docked-display") { DockedMenu(SessionDrawerPage.DISPLAY) },
    PreviewCase("bottom-panel-bar") { BottomPanelBar() },
    PreviewCase("controller-settings") { ControllerSettings() },
    PreviewCase("controller-corner-tap") { CornerTapPreview() },
    PreviewCase("controller-buttons") { ControllerButtons() },
    PreviewCase("layout-editor-selected") { LayoutEditorSelected() },
    PreviewCase("wow-chat-choice") { WowChatChoice() },
    PreviewCase("session-menu-wow-chat") { SessionMenuWowChat() },
    PreviewCase("frozen-tab") { FrozenTab() },
    PreviewCase("frost-growing") { FrostMoment(1f, 0.5f) },
    PreviewCase("frost-frozen") { FrostMoment(1f, 1f) },
    PreviewCase("frost-breaking") { FrostMoment(0.5f, 0.62f, 0.45f) },
    PreviewCase("performance") { Performance() },
    PreviewCase("session-ended-inet-blocked") { SessionEndedInetBlocked() },
    PreviewCase("bottom-companion-game") { BottomCompanionPackages("Stardew Valley") },
    PreviewCase("bottom-companion-all") { BottomCompanionPackages(null, allTab = true) },
) + powerPreviewCases + gogPreviewCases

/** A stand-in for a game's picture: sky, hills and a sun. */
private fun samplePicture(): androidx.compose.ui.graphics.ImageBitmap {
    val bitmap = android.graphics.Bitmap.createBitmap(960, 540, android.graphics.Bitmap.Config.ARGB_8888)
    val canvas = android.graphics.Canvas(bitmap)
    val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    paint.shader = android.graphics.LinearGradient(0f, 0f, 0f, 540f, 0xFF2E6BD6.toInt(), 0xFFF2A65A.toInt(), android.graphics.Shader.TileMode.CLAMP)
    canvas.drawRect(0f, 0f, 960f, 540f, paint)
    paint.shader = null
    paint.color = 0xFFFFE08A.toInt()
    canvas.drawCircle(700f, 190f, 70f, paint)
    paint.color = 0xFF2F8F4E.toInt()
    canvas.drawOval(-200f, 360f, 620f, 760f, paint)
    paint.color = 0xFF1F6B3A.toInt()
    canvas.drawOval(380f, 400f, 1200f, 800f, paint)
    paint.color = 0xFFE03A3A.toInt()
    canvas.drawRect(430f, 300f, 500f, 400f, paint)
    return bitmap.asImageBitmap()
}
