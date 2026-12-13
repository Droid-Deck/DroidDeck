package com.droiddeck.launcher.ui

import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.material.icons.filled.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import com.droiddeck.launcher.R
import com.droiddeck.launcher.input.SecondScreenMode

/** The launcher as a whole: rail and page, opened on each tab through FrontEndState.navigate. */
@Composable
private fun Launcher(tab: String, games: List<com.droiddeck.launcher.frontend.Library.SteamGame> = sampleGames, ready: Boolean = true) =
    PreviewHost { FrontEndScreen(sampleState(games = games, navigate = tab, ready = ready), sampleActions) }

@DroidDeckPreviews @Composable private fun SteamTabPreview() = Launcher("steam")
@DroidDeckPreviews @Composable private fun SteamEmptyPreview() = Launcher("steam", games = emptyList())
@DroidDeckPreviews @Composable private fun LibraryPreview() = Launcher("games")
@DroidDeckPreviews @Composable private fun LibraryEmptyPreview() = Launcher("games", games = emptyList())
@DroidDeckPreviews @Composable private fun LibraryRatingsPreview() = RatedLibrary()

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
@DroidDeckPreviews @Composable private fun StoresPreview() = Launcher("stores")
@DroidDeckPreviews @Composable private fun DownloadsPreview() = Launcher("downloads")
@DroidDeckPreviews @Composable private fun SettingsPreview() = Launcher("setup")
@DroidDeckPreviews @Composable private fun RuntimeMissingPreview() = Launcher("setup", ready = false)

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

/** The Display page while the game shows on an external monitor, with its Second screen group open. */
@DroidDeckPreviews @Composable private fun SessionMenuMonitorPreview() = PreviewHost {
    val context = androidx.compose.ui.platform.LocalContext.current
    remember { DrawerSectionState.openForPreview(context, listOf("display-second")) }
    SessionDrawer(true, SessionDrawerPage.DISPLAY, controllerActive = true, onPageChange = {}, a = sampleDrawerActions(monitor = true))
}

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
            paceCores = true, tuSysmem = false, zinkLazy = false, glThread = false, noGlError = false, noXalia = false, fastSync = true,
            syncFallback = false, fsyncFirst = false, gamescopeRealtime = false, gpuClockPin = false,
            steamUiLite = com.droiddeck.launcher.session.SessionPrefs.STEAM_UI_AUTO,
            steamDownloadPause = com.droiddeck.launcher.session.SessionPrefs.STEAM_UI_AUTO,
            nativeDesktopAvailable = false, desktopAsUser = false, cursorComposite = false, guestHostname = "droiddeck", phantomWarning = null,
            onClientOverride = {}, onPaceCores = {}, onTuSysmem = {}, onZinkLazy = {}, onGlThread = {}, onNoGlError = {}, onNoXalia = {},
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

@DroidDeckPreviews @Composable private fun LayoutEditorSelectedPreview() = LayoutEditorSelected()
@DroidDeckPreviews @Composable private fun ControllerSettingsPreview() = ControllerSettings()
@DroidDeckPreviews @Composable private fun ControllerButtonsPreview() = ControllerButtons()
@Composable private fun FrozenTab() = PreviewHost { FrontEndScreen(sampleState(navigate = "frozen", frozen = samplePicture()), sampleActions) }
@Composable private fun FrostMoment(lift: Float, frost: Float, shatter: Float = 0f) = PreviewHost { FrostStill(samplePicture(), lift = lift, frost = frost, shatter = shatter) }

@DroidDeckPreviews @Composable private fun FrozenTabPreview() = FrozenTab()
@DroidDeckPreviews @Composable private fun FrostGrowingPreview() = FrostMoment(1f, 0.5f)
@DroidDeckPreviews @Composable private fun FrostFrozenPreview() = FrostMoment(1f, 1f)
@DroidDeckPreviews @Composable private fun FrostBreakingPreview() = FrostMoment(0.5f, 0.62f, 0.45f)
/** The Stardew Valley companion page, fed with the mod's messages. */
@Composable
private fun BottomStardew() = PreviewHost {
    val S = com.droiddeck.launcher.companion.StardewCompanion
    val state = listOf(
        """{"type":"game_info","saveName":"Sunny Farm"}""",
        """{"type":"sdv_day","season":"spring","day":5,"year":1,"weekday":"Fri","timeOfDay":1330,"weatherToday":"Sunny","gold":12500,"energy":200,"maxEnergy":270,"health":90,"maxHealth":100,"location":"Farm"}""",
        """{"type":"sdv_inventory","selected":2,"items":[{"slot":0,"id":"(T)Axe","name":"Axe"},{"slot":1,"id":"(T)Hoe","name":"Hoe"},{"slot":2,"id":"(O)24","name":"Parsnip","count":15},{"slot":4,"id":"(O)388","name":"Wood","count":99}]}""",
        """{"type":"sdv_villagers","villagers":[{"name":"Haley","birthdayIn":0},{"name":"Abigail","birthdayIn":3}]}""",
        """{"type":"sdv_quests","quests":[{"title":"Introductions","objective":"Meet 28 people (12 of 28)"},{"title":"How To Win Friends","objective":"Give a gift to someone"}]}""",
    ).fold(com.droiddeck.launcher.companion.StardewCompanion.State()) { st, m -> S.reduce(st, m) }
    androidx.compose.foundation.layout.Box(Modifier.size(640.dp, 420.dp).background(androidx.compose.material3.MaterialTheme.colorScheme.background)) { StardewPanel(state) {} }
}

@DroidDeckPreviews @Composable private fun BottomStardewPreview() = BottomStardew()

/** The Fallout 4 companion page, fed with a Thor Pip-Boy data message. */
@Composable
private fun BottomPipBoy() = PreviewHost {
    val rpg = com.droiddeck.launcher.companion.RpgCompanion
    val state = rpg.reduce(rpg.FALLOUT_4, com.droiddeck.launcher.companion.RpgCompanion.State(), """{"type":"data","id":"droiddeck","data":{
        "player.stats":{"level":23,"hp":245,"hpMax":310,"ap":88,"apMax":105,"rads":65,"caps":1834,"weight":187.4,"weightMax":260},
        "player.inventory":[{"id":"0x102","name":"Service Pistol","count":1,"equipped":true,"fav":1},{"id":"0x236","name":"Med Kit","count":7,"fav":0},
            {"id":"0x303","name":"Clean Water","count":4,"fav":2}],"radio":{"enabled":true}}}""")
    androidx.compose.foundation.layout.Box(Modifier.size(640.dp, 420.dp).background(androidx.compose.material3.MaterialTheme.colorScheme.background)) { RpgPanel(state, {}, {}) }
}

@DroidDeckPreviews @Composable private fun BottomPipBoyPreview() = BottomPipBoy()

/** The Library and Stores tabs read store accounts, which load on a background thread. */
private val storesLoaded = { com.droiddeck.launcher.stores.StoresState.accountsLoaded }

/** Every preview above, for the render test. Add a case when adding a preview. */
internal val previewCases: List<PreviewCase> = portsPreviewCases + listOf(
    PreviewCase("steam-tab") { Launcher("steam") },
    PreviewCase("library", storesLoaded) { Launcher("games") },
    PreviewCase("library-empty", storesLoaded) { Launcher("games", games = emptyList()) },
    PreviewCase("library-ratings", storesLoaded) { RatedLibrary() },
    PreviewCase("stores", storesLoaded) { Launcher("stores") },
    PreviewCase("downloads") { Launcher("downloads") },
    PreviewCase("settings") { Launcher("setup") },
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
    PreviewCase("session-menu-monitor") { SessionMenuMonitorPreview() },
    PreviewCase("session-menu-docked") { DockedMenu(SessionDrawerPage.CONTROLLER) },
    PreviewCase("session-menu-docked-display") { DockedMenu(SessionDrawerPage.DISPLAY) },
    PreviewCase("bottom-panel-bar") { BottomPanelBar() },
    PreviewCase("controller-settings") { ControllerSettings() },
    PreviewCase("controller-buttons") { ControllerButtons() },
    PreviewCase("layout-editor-selected") { LayoutEditorSelected() },
    PreviewCase("frozen-tab") { FrozenTab() },
    PreviewCase("frost-growing") { FrostMoment(1f, 0.5f) },
    PreviewCase("frost-frozen") { FrostMoment(1f, 1f) },
    PreviewCase("frost-breaking") { FrostMoment(0.5f, 0.62f, 0.45f) },
    PreviewCase("performance") { Performance() },
    PreviewCase("bottom-companion-stardew") { BottomStardew() },
    PreviewCase("bottom-companion-pipboy") { BottomPipBoy() },
) + powerPreviewCases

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
