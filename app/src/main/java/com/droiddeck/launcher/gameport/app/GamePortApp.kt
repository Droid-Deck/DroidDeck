package com.droiddeck.launcher.gameport.app

import com.droiddeck.launcher.R

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): app/app/gameport/GamePortApp.kt

import androidx.navigation.NavController
import android.app.Activity
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.navigation.compose.currentBackStackEntryAsState
import com.droiddeck.launcher.gameport.core.designsystem.LocalTourTargets
import com.droiddeck.launcher.gameport.core.designsystem.TourOverlay
import com.droiddeck.launcher.gameport.core.designsystem.TourTransition
import com.droiddeck.launcher.gameport.core.designsystem.TourTargets
import com.droiddeck.launcher.gameport.core.model.TourKind
import com.droiddeck.launcher.gameport.feature.game.gameDemoScreens
import com.droiddeck.launcher.gameport.feature.game.navigateToGame
import com.droiddeck.launcher.gameport.feature.game.isTourDemo
import com.droiddeck.launcher.gameport.feature.game.navigateToTourDemo
import com.droiddeck.launcher.gameport.feature.downloads.downloadsDemoScreen
import com.droiddeck.launcher.gameport.feature.downloads.isDownloadsDemo
import com.droiddeck.launcher.gameport.feature.downloads.navigateToDownloadsDemo
import com.droiddeck.launcher.gameport.feature.store.isStoreGameDemo
import com.droiddeck.launcher.gameport.feature.store.navigateToStoreGameDemo
import com.droiddeck.launcher.gameport.feature.store.storeGameDemoScreen
import kotlinx.coroutines.delay
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import com.droiddeck.launcher.gameport.di.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.rememberNavController
import com.droiddeck.launcher.gameport.core.model.AuthState
import com.droiddeck.launcher.gameport.feature.auth.AuthRoute
import com.droiddeck.launcher.gameport.feature.auth.authScreen
import com.droiddeck.launcher.gameport.feature.compat.CompatRoute
import com.droiddeck.launcher.gameport.feature.compat.compatScreen
import com.droiddeck.launcher.gameport.feature.store.StoreGameRoute
import com.droiddeck.launcher.gameport.feature.store.StoreRoute
import com.droiddeck.launcher.gameport.feature.store.storeGameScreen
import com.droiddeck.launcher.gameport.feature.store.storeScreen
import com.droiddeck.launcher.gameport.feature.downloads.DownloadsRoute
import com.droiddeck.launcher.gameport.feature.downloads.downloadsScreen
import com.droiddeck.launcher.gameport.feature.game.gameScreen
import com.droiddeck.launcher.gameport.feature.game.gameCompatScreen
import com.droiddeck.launcher.gameport.feature.game.gamePerformanceScreen
import com.droiddeck.launcher.gameport.feature.game.navigateToGamePerformance
import com.droiddeck.launcher.gameport.feature.game.gameControllersScreen
import com.droiddeck.launcher.gameport.feature.game.navigateToGameCompat
import com.droiddeck.launcher.gameport.feature.game.gameAchievementsScreen
import com.droiddeck.launcher.gameport.feature.game.gameWorkshopScreen
import com.droiddeck.launcher.gameport.feature.game.gameMockupScreen
import com.droiddeck.launcher.gameport.feature.game.navigateToSteamPage
import com.droiddeck.launcher.gameport.feature.game.steamPageScreen
import com.droiddeck.launcher.gameport.feature.game.navigateToGameWorkshop
import com.droiddeck.launcher.gameport.feature.game.navigateToGameAchievements
import com.droiddeck.launcher.gameport.feature.game.gameSavesScreen
import com.droiddeck.launcher.gameport.feature.game.gameSettingsScreen
import com.droiddeck.launcher.gameport.feature.game.navigateToGameControllers
import com.droiddeck.launcher.gameport.feature.game.navigateToGameSaves
import com.droiddeck.launcher.gameport.feature.game.navigateToGameSettings
import com.droiddeck.launcher.gameport.feature.library.LibraryRoute
import com.droiddeck.launcher.gameport.feature.settings.SettingsRoute
import com.droiddeck.launcher.gameport.feature.settings.settingsScreen
import com.droiddeck.launcher.gameport.feature.library.libraryScreen

@Composable
fun GamePortApp(viewModel: AppViewModel = hiltViewModel(), openWorkshop: Int? = null, onWorkshopOpened: () -> Unit = {}, openMockup: Boolean = false, onMockupOpened: () -> Unit = {}) {
    // The height of the app's window is known to the dialogs, which keep to about 70 % of it.
    com.droiddeck.launcher.gameport.core.designsystem.ProvideAppWindowHeight { GamePortContent(viewModel, openWorkshop, onWorkshopOpened, openMockup, onMockupOpened) }
}

@Composable
private fun GamePortContent(viewModel: AppViewModel, openWorkshop: Int?, onWorkshopOpened: () -> Unit, openMockup: Boolean, onMockupOpened: () -> Unit) {
    val authState by viewModel.authState.collectAsStateWithLifecycle()
    val keepScreenOn by viewModel.keepScreenOn.collectAsStateWithLifecycle()
    val window = (LocalContext.current as? Activity)?.window
    DisposableEffect(keepScreenOn, window) {
        if (keepScreenOn) window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }
    val navController = rememberNavController()
    val signedIn = authState is AuthState.SignedIn

    LaunchedEffect(signedIn) {
        val alreadyThere = if (signedIn) {
            navController.currentDestination?.hasRoute<LibraryRoute>()
        } else {
            navController.currentDestination?.hasRoute<AuthRoute>()
        }
        if (alreadyThere == true) return@LaunchedEffect

        val target: Any = if (signedIn) LibraryRoute else AuthRoute
        navController.navigate(target) {
            popUpTo(navController.graph.id) { inclusive = true }
        }
    }

    // The Workshop of a game asked for from outside opens once the account is signed in, on top of the library.
    LaunchedEffect(signedIn, openWorkshop) {
        if (!signedIn || openWorkshop == null) return@LaunchedEffect
        navController.navigateToGameWorkshop(openWorkshop)
        onWorkshopOpened()
    }

    // The page of a game with made-up data (the one of the tour), asked for by a debug build only (see MainActivity): it needs no account, so a phone or an emulator can show it.
    LaunchedEffect(openMockup) {
        if (!openMockup) return@LaunchedEffect
        // After the start-up navigation (sign-in or library), which would otherwise take the page back.
        kotlinx.coroutines.delay(800)
        navController.navigate(com.droiddeck.launcher.gameport.feature.game.GameDemoRoute)
        onMockupOpened()
    }

    if (signedIn) com.droiddeck.launcher.gameport.feature.settings.AgeAsk()
    val targets = remember { TourTargets() }
    CompositionLocalProvider(LocalTourTargets provides targets, com.droiddeck.launcher.gameport.core.designsystem.LocalTourStarter provides { kind -> viewModel.tour.start(kind) }) {
    NavHost(navController = navController, startDestination = AuthRoute) {
        authScreen()
        libraryScreen(
            onGameClick = navController::navigateToGame,
            onOpenDownloads = { navController.navigate(DownloadsRoute) },
            onOpenSettings = { navController.navigate(SettingsRoute()) },
            onOpenSteamSettings = { navController.navigate(SettingsRoute(account = true)) },
            onOpenUpdates = { navController.navigate(SettingsRoute(updates = true)) },
            onOpenGameSettings = navController::navigateToGameSettings,
            onOpenCompat = { navController.navigate(CompatRoute) },
            onOpenStore = { navController.navigate(StoreRoute) },
            onOpenStoreGame = { navController.navigate(StoreGameRoute(it)) },
        )
        compatScreen(onBack = navController::goBack, onGameClick = navController::navigateToGame, onUnownedClick = { navController.navigate(StoreGameRoute(it)) })
        storeScreen(onBack = navController::goBack, onGameClick = navController::navigateToGame, onStoreGame = { navController.navigate(StoreGameRoute(it)) })
        // A link to Steam opens in the browser GamePort has for its pages, so everything stays inside.
        storeGameScreen(onBack = navController::goBack, onGameClick = navController::navigateToGame, onOpenSteam = navController::navigateToSteamPage)
        steamPageScreen(onBack = navController::goBack)
        settingsScreen(onBack = navController::goBack, onOpenGame = navController::navigateToGame)
        downloadsScreen(onBack = navController::goBack, onGameClick = navController::navigateToGame)
        gameScreen(onBack = navController::goBack, onOpenSettings = navController::navigateToGameSettings, onOpenSaves = navController::navigateToGameSaves, onOpenControllers = navController::navigateToGameControllers, onOpenCompat = navController::navigateToGameCompat, onOpenPerformance = navController::navigateToGamePerformance, onOpenComfort = { navController.navigateToGameSettings(it, comfort = true) }, onOpenAchievements = navController::navigateToGameAchievements, onOpenSteamSettings = { navController.navigate(SettingsRoute(account = true)) }, onOpenWorkshop = navController::navigateToGameWorkshop, onOpenStore = { navController.navigate(StoreGameRoute(it)) })
        gameWorkshopScreen(onBack = navController::goBack)
        gameMockupScreen(onBack = navController::goBack)
        gameControllersScreen(onBack = navController::goBack)
        gameCompatScreen(onBack = navController::goBack)
        gamePerformanceScreen(onBack = navController::goBack)
        gameAchievementsScreen(onBack = navController::goBack)
        gameSavesScreen(onBack = navController::goBack)
        gameSettingsScreen(onBack = navController::goBack)
        // Pages of made-up values, for the guided tours.
        gameDemoScreens(onBack = navController::goBack)
        downloadsDemoScreen(onBack = navController::goBack)
        storeGameDemoScreen(onBack = navController::goBack)
    }
    // What a new version changes, and the games to patch again when it needs it.
    // The windows of the chain can send the player to a page: the game being patched, or the page of the updates of GamePort.
    CompositionLocalProvider(
        com.droiddeck.launcher.gameport.whatsnew.LocalVerdictNavigation provides com.droiddeck.launcher.gameport.whatsnew.VerdictNavigation(
            openGame = { navController.navigateToGame(it) },
            openUpdates = { navController.navigate(SettingsRoute(updates = true)) },
        ),
    ) {
        if (signedIn) com.droiddeck.launcher.gameport.whatsnew.WhatsNewHost()
    }
    if (signedIn) com.droiddeck.launcher.gameport.whatsnew.ExpansionNoticeHost()
    if (signedIn) TourHost(navController, viewModel)
    }
}

/**
 * Goes back one page, but never past the first one: a second tap on a back arrow, arriving while the page is
 * already closing, would otherwise pop the library too and leave an empty screen.
 */
private fun NavController.goBack() {
    if (previousBackStackEntry != null) popBackStack()
}

/**
 * The guided tours. The complete one opens by itself the first time and goes through every page; each page's own can be started from Settings > Help or
 * from the help button of the page. The page of a tour is opened first when it is not on screen, and the pages of a game (which a first launch has none
 * of) are pages of made-up values, so the tours show every button and notice. When a tour on such a page ends, the page is left.
 */
@Composable
private fun TourHost(navController: NavController, viewModel: AppViewModel) {
    val tour = viewModel.tour
    val active by tour.active.collectAsStateWithLifecycle()
    val entry by navController.currentBackStackEntryAsState()
    val destination = entry?.destination
    val onHome = destination?.hasRoute<LibraryRoute>() == true

    // The first time, the home shows itself a moment, then the complete tour starts.
    LaunchedEffect(onHome) {
        if (onHome && tour.firstLaunchDue()) {
            delay(1_200)
            if (tour.firstLaunchDue()) tour.startComplete()
        }
    }
    val kind = active
    val onPage = kind != null && destination?.let { isPageOf(kind, it) } == true
    // A tour brings its page first. In the complete tour each page replaces the last, so the pages do not pile up.
    LaunchedEffect(kind, onPage) {
        if (kind == null || onPage) return@LaunchedEffect
        if (tour.chaining && kind != TourKind.HOME) navController.popBackStack<LibraryRoute>(inclusive = false)
        when (kind) {
            TourKind.HOME -> navController.popBackStack<LibraryRoute>(inclusive = false)
            TourKind.STORE -> navController.navigate(StoreRoute)
            TourKind.STORE_GAME -> navController.navigateToStoreGameDemo()
            TourKind.COMPAT_TABLE -> navController.navigate(CompatRoute)
            TourKind.DOWNLOADS -> navController.navigateToDownloadsDemo()
            TourKind.SETTINGS -> navController.navigate(SettingsRoute())
            TourKind.GAME, TourKind.GAME_COMPAT, TourKind.GAME_CONTROLLERS, TourKind.GAME_SAVES -> navController.navigateToTourDemo(kind)
        }
    }
    // In the complete tour, each page is entered with its mark growing in the middle of the screen, while the page opens behind it.
    var introduced by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf<TourKind?>(null) }
    LaunchedEffect(kind) { if (kind == null) introduced = null }
    if (kind != null && tour.chaining && introduced != kind) {
        TourTransition(
            caption = stringResource(if (kind == TourKind.HOME) R.string.gp_tour_caption_start else R.string.gp_tour_caption_next),
            title = stringResource(tourPageName(kind)),
            icon = { TourPageIcon(kind) },
        ) { introduced = kind }
    } else if (kind != null && onPage) {
        val next = tour.upcoming
        TourOverlay(tourSteps(kind), lastStepLabel = next?.let { stringResource(R.string.gp_tour_next_page, stringResource(tourPageName(it))) }) { completed ->
            val wasComplete = tour.chaining
            tour.finish(completed)
            // The tour is over: a page of made-up values is left, back to where the tour was started from, and the complete tour ends on the home.
            if (tour.active.value == null && (kind.onDemoPage || wasComplete)) navController.goBack()
        }
    }
}

/** Whether [destination] is the page a tour of [kind] runs on: the real page, or the page of made-up values for a game's pages. */
private fun isPageOf(kind: TourKind, destination: androidx.navigation.NavDestination): Boolean = when (kind) {
    TourKind.HOME -> destination.hasRoute<LibraryRoute>()
    TourKind.STORE -> destination.hasRoute<StoreRoute>()
    TourKind.COMPAT_TABLE -> destination.hasRoute<CompatRoute>()
    TourKind.SETTINGS -> destination.hasRoute<SettingsRoute>()
    TourKind.STORE_GAME -> destination.isStoreGameDemo()
    TourKind.DOWNLOADS -> destination.isDownloadsDemo()
    TourKind.GAME, TourKind.GAME_COMPAT, TourKind.GAME_CONTROLLERS, TourKind.GAME_SAVES -> destination.isTourDemo(kind)
}
