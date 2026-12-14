package com.droiddeck.launcher.gameport

import android.content.Context
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.droiddeck.launcher.R
import com.droiddeck.launcher.gameport.core.model.AchievementList
import com.droiddeck.launcher.gameport.core.model.AndroidApp
import com.droiddeck.launcher.gameport.core.model.DlcContent
import com.droiddeck.launcher.gameport.core.model.DlcWork
import com.droiddeck.launcher.gameport.core.model.AuthState
import com.droiddeck.launcher.gameport.core.model.Game
import com.droiddeck.launcher.gameport.core.model.InstallError
import com.droiddeck.launcher.gameport.core.model.InstallState
import com.droiddeck.launcher.gameport.core.model.Ownership
import com.droiddeck.launcher.gameport.core.model.SaveOverview
import com.droiddeck.launcher.gameport.core.model.SteamImages
import com.droiddeck.launcher.gameport.core.model.StorePrice
import com.droiddeck.launcher.ports.PortApk
import com.droiddeck.launcher.ui.ChipTone
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

// What the GamePort tab shows and does: the ported engine's repositories (library, catalog, installs, saves) read into Compose state.
// The page itself is DroidDeck's, in ui/GamePortPage.kt.
internal object GamePortUi {
    enum class Filter { LIBRARY, INSTALLED, STORE, VR }

    // One game of the list: an owned game with its Android build, or a catalog game to get.
    class Entry(
        val appId: Int, val name: String, val cover: String, val developer: String, val year: String, val vr: Boolean, val flat: Boolean,
        val reviewPercent: Int?, val controller: String?, val size: Long?, val game: Game?, val owned: Boolean, val installable: Boolean, val price: StorePrice? = null,
    ) {
        val free: Boolean get() = price == StorePrice.Free
    }

    class Step(val ok: Boolean, val title: String, val detail: String?, val busy: Boolean = false)

    var games by mutableStateOf<List<Game>>(emptyList())
        private set
    var catalog by mutableStateOf<List<AndroidApp>>(emptyList())
        private set
    var states by mutableStateOf<Map<Int, InstallState>>(emptyMap())
        private set
    var updates by mutableStateOf<Set<Int>>(emptySet())
        private set
    var auth by mutableStateOf<AuthState>(AuthState.Connecting)
        private set
    var scanning by mutableStateOf(false)
        private set
    var saves by mutableStateOf<Map<Int, SaveOverview>>(emptyMap())
        private set
    var prices by mutableStateOf<Map<Int, StorePrice>>(emptyMap())
        private set
    var achievements by mutableStateOf<Map<Int, AchievementList?>>(emptyMap())
        private set
    var dlcWork by mutableStateOf<Map<Int, DlcWork?>>(emptyMap())
        private set
    var dlcInstalled by mutableStateOf<Map<Int, Set<Int>>>(emptyMap())
        private set
    var claiming by mutableStateOf<Set<Int>>(emptySet())
        private set
    var claimError by mutableStateOf<Pair<Int, String>?>(null)
        private set
    var query by mutableStateOf("")
    var filter by mutableStateOf(Filter.LIBRARY)
    var open by mutableStateOf<Int?>(null)
    val grid = LazyGridState()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var started = false
    private var savesJob: kotlinx.coroutines.Job? = null
    private var savesFor: Int? = null

    fun start() {
        if (started) return
        started = true
        val g = GamePortGraph
        scope.launch { g.steamLibraryRepository.observeLibrary().collect { games = it.games; scanning = it.isScanning } }
        scope.launch { g.androidCatalogRepository.observe().collect { catalog = it?.apps.orEmpty() } }
        scope.launch { g.gameInstallRepository.observeAll().collect { states = it } }
        scope.launch { g.gameUpdatesRepository.updates.collect { list -> updates = list.map { it.appId }.toSet() } }
        scope.launch { g.steamAuthRepository.authState.collect { auth = it } }
        scope.launch { runCatching { g.androidCatalogRepository.refreshIfStale() } }
        // What the games cost, in the country that fits the account.
        scope.launch {
            runCatching {
                val country = g.priceRepository.observeIndex().first { it != null }?.countryFor(g.accountRegion.country.value ?: java.util.Locale.getDefault().country, g.accountRegion.currency.value)
                if (country != null) {
                    g.priceRepository.refreshIfStale(country)
                    g.priceRepository.observeNow(country).collect { prices = it?.all().orEmpty() }
                }
            }
        }
        // The connection to Steam: the login DroidDeck's Steam client saved, unless the player never opens this tab.
        scope.launch(Dispatchers.IO) { runCatching { g.steamAuthRepository.restoreSession() } }
    }

    fun entries(): List<Entry> {
        val owned = games.associateBy { it.appId }
        val fromLibrary = games.map { game ->
            val app = catalog.firstOrNull { it.appid == game.appId }
            Entry(
                game.appId, game.name, app?.cover ?: game.capsuleUrl, app?.developer?.firstOrNull().orEmpty(), app?.release.orEmpty().take(4),
                vr = (game.androidBuild?.isVr ?: app?.vr) == true, flat = app?.vrMode != "only" && game.androidBuild?.isVr != true || app?.vrMode == "supported",
                reviewPercent = app?.reviewPercent, controller = app?.controller, size = app?.installBytes?.takeIf { it > 0 }, game = game,
                owned = true, installable = true, price = prices[game.appId],
            )
        }
        val rest = catalog.filter { it.appid !in owned && it.android == "ready" && it.installable }.map { app ->
            Entry(
                app.appid, app.name, app.cover ?: app.header ?: SteamImages.asset(app.appid, "library_600x900.jpg"), app.developer.firstOrNull().orEmpty(), app.release.orEmpty().take(4),
                vr = app.vr, flat = app.vrMode != "only", reviewPercent = app.reviewPercent, controller = app.controller,
                size = app.installBytes?.takeIf { it > 0 }, game = null, owned = false, installable = true, price = prices[app.appid],
            )
        }
        return fromLibrary + rest
    }

    fun matches(e: Entry, f: Filter): Boolean = when (f) {
        Filter.LIBRARY -> e.owned && (e.flat || headset)
        Filter.INSTALLED -> installedPackage(e.appId) != null || states[e.appId].let { it != null && it != InstallState.NotInstalled }
        Filter.STORE -> !e.owned && (e.flat || headset)
        // Games that need a headset: in the main lists on a headset, and on their own chip everywhere, so a handheld's lists stay about what it can run.
        Filter.VR -> !e.flat
    }

    fun visible(all: List<Entry>): List<Entry> {
        val words = query.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        return all.filter { e -> matches(e, filter) && words.all { e.name.contains(it, ignoreCase = true) || e.developer.contains(it, ignoreCase = true) } }
            .sortedWith(compareBy<Entry> { if (installedPackage(it.appId) != null) 0 else 1 }.thenByDescending { it.reviewPercent ?: -1 }.thenBy { it.name.lowercase() })
    }

    // A headset shows the VR games in its lists like any other game.
    val headset: Boolean get() = runCatching { GamePortGraph.deviceProfile.isHeadset }.getOrDefault(false)

    fun installedPackage(appId: Int): String? = runCatching { GamePortGraph.gameInstallRepository.installedPackage(appId) }.getOrNull()

    fun connectionNote(): Int? = when (auth) {
        is AuthState.SignedIn -> null
        AuthState.Connecting -> R.string.gameport_connecting
        else -> R.string.gameport_sign_in
    }

    fun badge(e: Entry, state: InstallState?): Pair<Int, ChipTone>? = when {
        state is InstallState.Downloading || state == InstallState.Queued || state == InstallState.Patching || state is InstallState.Installing ||
            state == InstallState.Finishing || state is InstallState.ExtraContent -> R.string.ports_working to ChipTone.BUSY
        state is InstallState.Failed -> R.string.gameport_failed to ChipTone.WARN
        e.appId in updates -> R.string.ports_update_short to ChipTone.WARN
        installedPackage(e.appId) != null -> R.string.ports_filter_installed to ChipTone.OK
        else -> null
    }

    // The price on a tile or a page: "Free", or what the account pays (with its currency).
    fun priceLabel(e: Entry): String? = when (val p = e.price) {
        null -> null
        StorePrice.Free -> GamePortGraph.context.getString(R.string.gameport_free)
        is StorePrice.Paid -> runCatching {
            java.text.NumberFormat.getCurrencyInstance().apply { currency = java.util.Currency.getInstance(p.currency) }.format(p.finalCents / 100.0)
        }.getOrDefault("${p.finalCents / 100.0} ${p.currency}")
    }

    // Steam adds a free app to the account the way its own client does when the player presses Play on it.
    fun claim(e: Entry) {
        claiming = claiming + e.appId
        claimError = null
        scope.launch(Dispatchers.IO) {
            val outcome = runCatching { GamePortGraph.freeLicenseRepository.add(e.appId) }.getOrNull()
            val ctx = GamePortGraph.context
            val message = when (outcome) {
                com.droiddeck.launcher.gameport.core.steam.FreeLicenseOutcome.Added, com.droiddeck.launcher.gameport.core.steam.FreeLicenseOutcome.AlreadyOwned -> null
                com.droiddeck.launcher.gameport.core.steam.FreeLicenseOutcome.NotFree -> ctx.getString(R.string.gameport_claim_not_free)
                com.droiddeck.launcher.gameport.core.steam.FreeLicenseOutcome.NotConnected -> ctx.getString(R.string.gameport_sign_in)
                else -> ctx.getString(R.string.gameport_claim_failed)
            }
            if (message == null) runCatching { GamePortGraph.steamLibraryRepository.refreshLibrary(manual = true) }
            kotlinx.coroutines.withContext(Dispatchers.Main) {
                claiming = claiming - e.appId
                if (message != null) claimError = e.appId to message
            }
        }
    }

    fun storeUrl(e: Entry) = "https://store.steampowered.com/app/${e.appId}"

    fun canInstall(e: Entry): Boolean = auth is AuthState.SignedIn && e.owned && e.installable

    fun steps(e: Entry, state: InstallState, installed: String?): List<Step> {
        val ctx = GamePortGraph.context
        val signedIn = auth as? AuthState.SignedIn
        return listOf(
            Step(signedIn != null, ctx.getString(R.string.gameport_step_steam), signedIn?.account?.displayName ?: ctx.getString(R.string.gameport_sign_in),
                busy = auth == AuthState.Connecting),
            Step(e.owned, ctx.getString(R.string.gameport_step_owned), if (e.owned) null else ctx.getString(R.string.gameport_not_owned_note)),
            Step(installed != null, ctx.getString(R.string.gameport_step_app), when {
                installed != null -> installed
                state is InstallState.Failed -> errorText(ctx, state.error)
                else -> stateLine(ctx, state)
            }, busy = installed == null && state !is InstallState.NotInstalled && state !is InstallState.Failed &&
                state !is InstallState.ChoosingDuplicate && state !is InstallState.ChoosingVersion),
        )
    }

    private fun appLabel(ctx: Context, pkg: String): String = runCatching {
        ctx.packageManager.getApplicationLabel(ctx.packageManager.getApplicationInfo(pkg, 0)).toString()
    }.getOrDefault(pkg)

    private fun stateLine(ctx: Context, state: InstallState): String? = when (state) {
        is InstallState.Downloading -> progressLine(state)
        InstallState.Queued -> ctx.getString(R.string.gameport_queued)
        InstallState.Patching -> ctx.getString(R.string.gameport_patching)
        is InstallState.Installing, InstallState.Finishing -> ctx.getString(R.string.ports_waiting_android)
        InstallState.Interrupted -> ctx.getString(R.string.gameport_interrupted)
        is InstallState.ChoosingDuplicate -> state.otherGamePort?.let { ctx.getString(R.string.gameport_duplicate_other, appLabel(ctx, it)) }
            ?: ctx.getString(R.string.gameport_duplicate)
        is InstallState.ChoosingVersion -> ctx.getString(R.string.gameport_choose_version)
        else -> null
    }

    fun progressLine(d: InstallState.Downloading): String {
        val ctx = GamePortGraph.context
        val percent = (d.progress * 100).toInt()
        val speed = if (d.bytesPerSecond > 0) " · " + com.droiddeck.launcher.stores.formatSpeed(d.bytesPerSecond) else ""
        return (if (d.verifying) ctx.getString(R.string.gameport_checking) else ctx.getString(R.string.gameport_downloading)) + " $percent%$speed"
    }

    private fun errorText(ctx: Context, e: InstallError): String = when (e) {
        is InstallError.NotEnoughSpace -> ctx.getString(R.string.ports_apk_fail_storage)
        InstallError.NotSignedIn -> ctx.getString(R.string.gameport_sign_in)
        InstallError.Offline -> ctx.getString(R.string.gameport_offline)
        InstallError.AppUpdating -> ctx.getString(R.string.gameport_app_updating)
        InstallError.NoApk, InstallError.UnreadableApk -> ctx.getString(R.string.gameport_no_apk)
        InstallError.VersionConflict -> ctx.getString(R.string.ports_apk_fail_downgrade)
        InstallError.ExpansionStoragePermission, InstallError.ExpansionFiles -> ctx.getString(R.string.gameport_obb_failed, "")
        is InstallError.Other -> e.message ?: ctx.getString(R.string.ports_download_failed)
    }

    private fun gameOf(e: Entry): Game? = e.game ?: games.firstOrNull { it.appId == e.appId }

    fun install(e: Entry) {
        val game = gameOf(e) ?: return
        scope.launch(Dispatchers.IO) { GamePortGraph.gameInstallRepository.install(game) }
    }

    fun update(e: Entry) {
        val game = gameOf(e) ?: return
        scope.launch(Dispatchers.IO) { GamePortGraph.gameInstallRepository.update(game) }
    }

    fun cancel(appId: Int) = GamePortGraph.gameInstallRepository.cancel(appId)

    fun pause(appId: Int) = GamePortGraph.gameInstallRepository.pause(appId)

    fun discard(appId: Int) = GamePortGraph.gameInstallRepository.discard(appId)

    fun uninstall(appId: Int) = GamePortGraph.gameInstallRepository.uninstall(appId)

    // Answers to the two questions an install can stop on: a copy from elsewhere is already installed, or the download holds several builds.
    fun chooseDuplicate(appId: Int, replace: Boolean) = GamePortGraph.gameInstallRepository.chooseDuplicate(appId, replace)

    fun chooseVersion(appId: Int, optionId: String?) = GamePortGraph.gameInstallRepository.chooseVersion(appId, optionId)

    fun versionLabel(ctx: Context, o: com.droiddeck.launcher.gameport.core.model.VersionOption): String =
        (o.versionName ?: o.versionCode.toString()) + if (o.forHeadset) " · " + ctx.getString(R.string.gameport_filter_vr) else ""

    fun launch(context: Context, appId: Int): Boolean = installedPackage(appId)?.let { PortApk.launch(context, it) } ?: false

    // What the open game's page shows beyond the install: its saves, achievements and extra content, read while the page is up.
    private fun watch(appId: Int) {
        if (savesFor == appId) return
        savesFor = appId
        savesJob?.cancel()
        val g = GamePortGraph
        savesJob = scope.launch {
            launch { g.saveStateRepository.observe(appId).collect { saves = saves + (appId to it) } }
            launch { g.achievementsRepository.observe(appId).collect { achievements = achievements + (appId to it) } }
            launch { g.gameInstallRepository.observeDlcWork(appId).collect { dlcWork = dlcWork + (appId to it) } }
            launch { g.gameInstallRepository.observeInstalledDlc(appId).collect { dlcInstalled = dlcInstalled + (appId to it.first) } }
        }
        scope.launch(Dispatchers.IO) { runCatching { g.saveStateRepository.refreshCloud(appId) } }
    }

    fun savesLine(appId: Int): String? {
        watch(appId)
        val o = saves[appId] ?: return null
        val ctx = GamePortGraph.context
        return when {
            o.files.isEmpty() -> ctx.getString(R.string.gameport_saves_none)
            o.inSync -> ctx.getString(R.string.gameport_saves_in_sync, o.files.size)
            o.hasLocal && !o.hasCloud -> ctx.getString(R.string.gameport_saves_local_only)
            !o.hasLocal && o.hasCloud -> ctx.getString(R.string.gameport_saves_cloud_only)
            else -> ctx.getString(R.string.gameport_saves_differ)
        }
    }

    fun achievementsLine(appId: Int): String? {
        val list = achievements[appId]?.takeIf { it.total > 0 } ?: return null
        return GamePortGraph.context.getString(R.string.gameport_achievements_line, list.unlockedCount, list.total)
    }

    // The extra content of the game the account has, with what is on the device and what is being done to it.
    fun extras(appId: Int): List<DlcContent> = gameOf(appId)?.androidBuild?.dlc.orEmpty().filter { it.owned && it.depots.isNotEmpty() }

    fun extraInstalled(appId: Int, dlc: DlcContent) = dlc.appId in dlcInstalled[appId].orEmpty()

    fun extraWork(appId: Int, dlc: DlcContent): DlcWork? = dlcWork[appId]?.takeIf { it.dlcAppId == dlc.appId }

    fun installExtra(appId: Int, dlc: DlcContent) {
        val game = gameOf(appId) ?: return
        scope.launch(Dispatchers.IO) { GamePortGraph.gameInstallRepository.installDlc(game, dlc.appId) }
    }

    fun removeExtra(appId: Int, dlc: DlcContent) {
        val game = gameOf(appId) ?: return
        scope.launch(Dispatchers.IO) { GamePortGraph.gameInstallRepository.removeDlc(game, dlc.appId) }
    }

    private fun gameOf(appId: Int): Game? = games.firstOrNull { it.appId == appId }

    fun sendSaves(appId: Int) = GamePortGraph.saveStateRepository.requestSend(appId)

    fun fetchSaves(appId: Int) = GamePortGraph.saveStateRepository.requestRestore(appId)
}
