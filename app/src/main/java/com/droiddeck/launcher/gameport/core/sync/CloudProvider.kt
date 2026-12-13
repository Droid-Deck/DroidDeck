package com.droiddeck.launcher.gameport.core.sync

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/sync/CloudProvider.kt

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.util.Log
import com.droiddeck.launcher.gameport.core.install.InstalledGames
import com.droiddeck.launcher.gameport.core.settings.GameSettingsStore
import java.io.FileNotFoundException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking

internal class CloudEntryPoint {
    fun coordinator(): CloudSyncCoordinator = com.droiddeck.launcher.gameport.GamePortGraph.cloudSyncCoordinator
    fun installedGames(): InstalledGames = com.droiddeck.launcher.gameport.GamePortGraph.installedGames
    fun gameSettings(): GameSettingsStore = com.droiddeck.launcher.gameport.GamePortGraph.gameSettingsStore
    fun controllerMappings(): com.droiddeck.launcher.gameport.core.settings.ControllerMappingStore = com.droiddeck.launcher.gameport.GamePortGraph.controllerMappingStore
    fun deviceProfile(): com.droiddeck.launcher.gameport.core.device.DeviceProfile = com.droiddeck.launcher.gameport.GamePortGraph.deviceProfile
    fun gameDefaults(): com.droiddeck.launcher.gameport.core.settings.GameDefaults = com.droiddeck.launcher.gameport.GamePortGraph.gameDefaults
    fun playHistory(): com.droiddeck.launcher.gameport.core.settings.PlayHistoryStore = com.droiddeck.launcher.gameport.GamePortGraph.playHistoryStore
    fun launchRecords(): com.droiddeck.launcher.gameport.core.settings.LaunchRecords = com.droiddeck.launcher.gameport.GamePortGraph.launchRecords
    fun playtime(): PlaytimeTracker = com.droiddeck.launcher.gameport.GamePortGraph.playtimeTracker
    fun userSettings(): com.droiddeck.launcher.gameport.core.settings.UserSettings = com.droiddeck.launcher.gameport.GamePortGraph.userSettings
    fun reports(): ReportStore = com.droiddeck.launcher.gameport.GamePortGraph.reportStore
    fun catchUp(): SaveCatchUp = com.droiddeck.launcher.gameport.GamePortGraph.saveCatchUp
    fun achievementNotifier(): AchievementNotifier = com.droiddeck.launcher.gameport.GamePortGraph.achievementNotifier
    fun sharpeningNotifier(): SharpeningNotifier = com.droiddeck.launcher.gameport.GamePortGraph.sharpeningNotifier
    fun memoryNotice(): com.droiddeck.launcher.gameport.core.install.MemoryNotice = com.droiddeck.launcher.gameport.GamePortGraph.memoryNotice
    fun playDecisions(): PlayDecisions = com.droiddeck.launcher.gameport.GamePortGraph.playDecisions
    fun verdictAsker(): VerdictAsker = com.droiddeck.launcher.gameport.GamePortGraph.verdictAsker
    fun lifeWatch(): LifeWatch = com.droiddeck.launcher.gameport.GamePortGraph.lifeWatch
    fun steamAchievements(): SteamAchievementSync = com.droiddeck.launcher.gameport.GamePortGraph.steamAchievementSync
    fun expansionHandoff(): com.droiddeck.launcher.gameport.core.install.ExpansionHandoff = com.droiddeck.launcher.gameport.GamePortGraph.expansionHandoff
    fun workshop(): com.droiddeck.launcher.gameport.core.install.WorkshopRepository = com.droiddeck.launcher.gameport.GamePortGraph.workshopRepository
    fun inGameDlc(): com.droiddeck.launcher.gameport.core.install.InGameDlc = com.droiddeck.launcher.gameport.GamePortGraph.inGameDlc
    fun installs(): com.droiddeck.launcher.gameport.core.install.GameInstallRepository = com.droiddeck.launcher.gameport.GamePortGraph.gameInstallRepository
}

/**
 * The door patched games knock on. Android starts GamePort's process to answer, even when it was
 * closed or force-stopped. Every request is accepted only from the game it is about: the package
 * Android reports for the caller must be the package named in the request.
 *
 * Calls (all with the game's package name as the argument):
 * - `config` -> the player's settings for the game (seated mode, eye height)
 * - `ticket` -> a Steam session ticket for the game, made with the signed-in account
 * - `begin` -> status and the save rules to scan
 * - `plan` (local files, optional forced side) -> what to download, upload or ask the player
 * - `conflict` -> the player's answer once given
 * - `ack` (local files after a download) and `commit` (after uploading) -> finish a sync
 * - `local` (local files) -> what the saves are now, outside a sync
 * - `end` -> the game is done
 * - `resumed`, `alive`, `paused` -> the game is on screen, still there, gone: its playing time
 * - `log` (its last log lines, how its last runs ended) -> kept for a problem report
 * - `achievement` (the names) -> the game unlocked achievements: they are announced
 * - `closed` -> the game's process is ending
 * - `workshop` (the ids of Workshop items the game asks for) -> the state of each, started when new (see [com.droiddeck.launcher.gameport.core.install.WorkshopRepository])
 * - `dlc` (the ids of extra contents the game asks to install) -> the state of each, installing the ones that are not there
 * - `workshop_files` (an item id) -> the files of that item; they are read through `openFile` (`workshop`)
 * - `obb_list` -> the expansion files that wait for the game, with their sizes; `obb_progress` (done, total) and `obb_done` (ok, reason) -> the game is placing them
 *   in its own folder, which GamePort cannot write on some devices (see [com.droiddeck.launcher.gameport.core.install.ExpansionHandoff]). Only while GamePort asked for it.
 *
 * Files travel through `openFile`: `fetch` reads a cloud file, `push` writes a file to upload.
 */
class CloudProvider : ContentProvider() {
    /**
     * A frame rate the runtime of this device does not accept is taken off the game (back to the game's own), and the game's page says which rates the device accepts. A Quest game that
     * does not yet say which Quests it is made for is left as it is: the Performance page offers the patch that makes the runtime accept the rate.
     */
    /** A Quest game that does not say which Quests it is made for: its runtime accepts the base frame rate only, and what it lists says nothing of the other games. */
    private fun needsSupportedDevices(appId: Int?): Boolean =
        appId != null && entryPoint.deviceProfile().vrPlatform?.id == com.droiddeck.launcher.gameport.core.model.vr.MetaQuestPlatform.id && !entryPoint.installs().declaresSupportedDevices(appId)

    private fun resetRefusedRate(packageName: String) {
        val outcome = entryPoint.reports().refreshOutcome(packageName) ?: return
        val appId = entryPoint.installedGames().all().entries.firstOrNull { it.value == packageName }?.key ?: return
        val settings = entryPoint.gameSettings()
        val current = settings.get(appId)
        if (!outcome.shouldTakeOff(current.refreshRate, needsSupportedDevices(appId))) return
        // The note first: the page reads it when the choice changes.
        entryPoint.reports().noteRateReset(packageName, com.droiddeck.launcher.gameport.core.model.RateReset(outcome.asked, outcome.accepted))
        // The image size that was lowered to match the rate's smaller picture goes back with it: nothing now asks for it.
        val platform = com.droiddeck.launcher.gameport.core.model.vr.VrPlatforms.byId(entryPoint.deviceProfile().vrPlatform?.id)
        val cap = com.droiddeck.launcher.gameport.core.model.PerformanceTuning.capForMode(settings.displayRates().lowerResolutionAt(outcome.asked), settings.eyeSides(platform).screen)
        val resolution = if (cap != null && current.resolutionPercent == cap) com.droiddeck.launcher.gameport.core.model.PerformanceTuning.DEFAULT_RESOLUTION else current.resolutionPercent
        settings.set(appId, current.copy(refreshRate = 0, resolutionPercent = resolution))
    }

    private val entryPoint: CloudEntryPoint by lazy {
        CloudEntryPoint().also { com.droiddeck.launcher.gameport.GamePortGraph.init(context!!.applicationContext) }
    }
    private val coordinator: CloudSyncCoordinator get() = entryPoint.coordinator()

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val packageName = arg
        if (packageName == null || callingPackage != packageName) {
            Log.w(TAG, "refused $method from $callingPackage for $packageName")
            return null
        }
        // The game is there: GamePort stays connected for it (see [ConnectionKeeper]), except when it says it is leaving.
        if (method != "closed" && method != "end" && !method.startsWith("obb_")) entryPoint.playtime().gameCalled()
        val callerPid = android.os.Binder.getCallingPid()
        val startedAt = android.os.SystemClock.elapsedRealtime()
        val answer = try {
            handle(method, packageName, extras ?: Bundle.EMPTY)
        } catch (e: Exception) {
            Log.w(TAG, "$method failed", e)
            Bundle().apply { putString(STATUS, ERROR) }
        }
        // Asked every second by a running game: kept out of the record of calls, which it would fill in a few minutes.
        if (method != "image_filter") noteCall(packageName, method, callerPid, startedAt, answer, extras)
        return answer
    }

    /** Each call of the game is kept in a line (see [ReportStore.noteCall]): when it came, from which process, how long it took and how big it was. */
    private fun noteCall(packageName: String, method: String, callerPid: Int, startedAt: Long, answer: Bundle?, extras: Bundle?) {
        runCatching {
            val took = android.os.SystemClock.elapsedRealtime() - startedAt
            @Suppress("DEPRECATION")
            val bytes = extras?.keySet()?.sumOf { key -> (extras.get(key) as? ByteArray)?.size ?: 0 } ?: 0
            entryPoint.reports().noteCall(packageName, method, callerPid, "${answer?.getString(STATUS) ?: "none"} ${took}ms" + if (bytes > 0) " ${bytes}B" else "")
        }
    }

    private fun handle(method: String, packageName: String, extras: Bundle): Bundle = when (method) {
        // The player's settings for this game, read by the hook before the game starts.
        "config" -> {
            val appId = entryPoint.installedGames().all().entries.firstOrNull { it.value == packageName }?.key
            val settings = appId?.let { entryPoint.gameSettings().get(it) }
            Bundle().apply {
                // The extra contents that are on the device now (the ones the account has and whose files are placed): the game is told only these are installed.
                putString("dlcInstalled", appId?.let { id -> runCatching { runBlocking { kotlinx.coroutines.withTimeoutOrNull(3_000) { entryPoint.installs().observeInstalledDlc(id).first().first } } }.getOrNull() }.orEmpty().sorted().joinToString(","))
                putString("ownedApps", runCatching { runBlocking { entryPoint.inGameDlc().ownedApps() } }.getOrDefault(emptySet()).sorted().joinToString(","))
                putString("dlcWithContent", runCatching { runBlocking { entryPoint.inGameDlc().withContent(packageName) } }.getOrDefault(emptySet()).sorted().joinToString(","))
                // The language the game is told: the player's choice, else the device's own (the system's, not the one chosen for GamePort).
                putString("steamLanguage", settings?.language?.ifEmpty { null } ?: android.content.res.Resources.getSystem().configuration.locales[0].let { com.droiddeck.launcher.gameport.core.model.SteamLanguage.of(it.language, it.country, it.script) })
                putBoolean("seated", settings?.seated == true)
                // The workarounds on for this game: what is built in, the player's choices, else what the developer's list names for this family.
                putString("xrWorkarounds", appId?.let { com.droiddeck.launcher.gameport.core.model.Workarounds.active(it, settings?.workarounds.orEmpty(), entryPoint.gameDefaults().list.workaroundsFor(it, entryPoint.deviceProfile().vrPlatform?.id)).joinToString(",") }.orEmpty())
                // The player asked for the game's shader caches to be put aside: the hook does it before the engine reads them, then says so (graphics_cache_cleared).
                putBoolean("clearGraphicsCache", appId?.let { entryPoint.gameSettings().graphicsCacheClearRequested(it) } == true)
                // The player asked for the play space that the headset's recentering moves, for a game that keeps a fixed one: auto (where the headset has no play area), on or off.
                putString("xrRecenter", (settings?.recenter ?: com.droiddeck.launcher.gameport.core.model.RecenterMode.AUTO).name.lowercase())
                // The foveation that follows the eyes: kept where the device can do it (auto), always (on) or never (off).
                putString("xrEyeFoveation", (settings?.eyeFoveation ?: com.droiddeck.launcher.gameport.core.model.EyeFoveationMode.AUTO).name.lowercase())
                putInt("eyeCm", appId?.let { entryPoint.gameSettings().eyeHeightCm(it) } ?: 0)
                // How strongly the controllers vibrate in this game, as a percentage of what the game asks for (100 leaves it as it is).
                putInt("xrHaptics", settings?.hapticsPercent ?: com.droiddeck.launcher.gameport.core.model.HapticsStrength.NORMAL)
                // The tilt of the hands the player chose for a game that follows the palm ("pitch,yaw,roll" in degrees, "0,0,0" for none).
                putString("xrHandTilt", (settings?.handTilt ?: com.droiddeck.launcher.gameport.core.model.HandTilt.NONE).layerText)
                // What the player asked of the device's graphics for this game (image size, frame rate, processor and graphics levels): what leaves them alone is 0, 0, -1, -1.
                // The size of the image to ask for, in pixels: the choice is a share of the device's screen for one eye (100 % is the screen's own), and it is the size the game draws
                // (the layer holds the game's own scale to it). 0 leaves the size to the game. An app that sets the graphics by itself takes over: nothing is asked then.
                val platform = com.droiddeck.launcher.gameport.core.model.vr.VrPlatforms.byId(entryPoint.deviceProfile().vrPlatform?.id)
                val optimized = entryPoint.gameSettings().optimizerState(platform, packageName) != com.droiddeck.launcher.gameport.core.settings.OptimizerState.NONE
                val screen = entryPoint.gameSettings().eyeSides(platform).screen
                // A size chosen with an earlier version is put right by what the game really drew then, before it is given to the game.
                var chosenPercent = settings?.resolutionPercent ?: 0
                if (appId != null && entryPoint.gameSettings().resolutionChosenBeforeFix(appId)) {
                    com.droiddeck.launcher.gameport.core.model.PerformanceTuning.carriedOver(chosenPercent, screen, entryPoint.reports().runs.value[packageName])?.let {
                        entryPoint.gameSettings().carryResolutionOver(appId, chosenPercent, it)
                        chosenPercent = it
                    }
                }
                val percent = if (optimized) 0 else chosenPercent
                val sizes = if (percent > 0 && screen != null) com.droiddeck.launcher.gameport.core.model.PerformanceTuning.scaledSizes(screen.first, screen.second, percent) else null
                putInt("xrResolution", sizes?.first ?: 0)
                putInt("xrResolutionHeight", sizes?.second ?: 0)
                putInt("xrRefreshRate", if (optimized) 0 else settings?.refreshRate ?: 0)
                putInt("xrCpuLevel", if (optimized) -1 else settings?.cpuLevel ?: -1)
                putInt("xrGpuLevel", if (optimized) -1 else settings?.gpuLevel ?: -1)
                // The player's controller mapping for the game, empty unless they customise it.
                putString("xrMap", appId?.let { entryPoint.controllerMappings().layerConfig(it) }.orEmpty())
                // Valve's Unreal plugin for the Steam Frame, for a game that carries it and is offered its extensions: off makes the layer leave the Frame's d-pad out, at once, with no new patch.
                putBoolean("xrFramePlugin", settings?.steamFramePlugin != false)
                // Which controllers the player asked the game to be given: auto (the default, and what a hook that does not know the key assumes), frame or touch.
                // The player's choice, else what the developer's list names for this game.
                val presentation = ControllerPresentation.of(appId?.let { entryPoint.controllerMappings().get(it).forLayer(entryPoint.deviceProfile().vrPlatform?.id) })
                putString("xrPresent", presentation.present)
                // Kept for the hooks that only know this one: the Steam Frame's controls for a game that also has its own (off by default).
                putBoolean("xrPreferFrame", presentation.preferFrame)
                // The kind of headset (meta, pico, openxr), so the layer knows which controllers to translate onto.
                putString("xrFamily", entryPoint.deviceProfile().vrPlatform?.id.orEmpty())
                // The sharpening of this game (see Sharpening.flags; 0 asks for nothing): its own choice, else the default.
                val defaults = entryPoint.gameSettings().defaults.value
                val family = entryPoint.deviceProfile().vrPlatform?.id
                putInt("xrImageFilter", settings?.sharpeningFlags(defaults, family) ?: com.droiddeck.launcher.gameport.core.model.Sharpening.flags(defaults.sharpening, family, area = defaults.sharpenArea))
                // The headset name the game is shown, from the controls it reads here (see HeadsetName).
                putString("xrSystemName", HeadsetName.shownTo(entryPoint.deviceProfile().vrPlatform?.id, appId?.let { entryPoint.controllerMappings().get(it).used }))
                // For which games to open GamePort again when the game closes. Hooks from before the choice only know the first answer.
                val mode = entryPoint.userSettings().returnMode.value
                putString("returnMode", mode.id)
                putBoolean("returnToGamePort", mode == com.droiddeck.launcher.gameport.core.model.ReturnMode.APP || mode == com.droiddeck.launcher.gameport.core.model.ReturnMode.ALL)
            }
        }
        // The Steam Frame controls the game used the last time it ran (left by the OpenXR layer).
        "controller_profile" -> {
            val appId = entryPoint.installedGames().all().entries.firstOrNull { it.value == packageName }?.key
            val controls = extras.getStringArray("controls").orEmpty().mapNotNull(com.droiddeck.launcher.gameport.core.model.ControlRef::parse)
            // The same file also says whether the layer gave the game a space that follows the recentering by itself.
            if (appId != null) entryPoint.gameSettings().setStageFallback(appId, extras.getBoolean("stageFallback"))
            // The layer says too whether the game has a palm pose action, for which a tilt of the hand can be chosen.
            if (appId != null) entryPoint.gameSettings().setPalmAction(appId, extras.getBoolean("palm"))
            if (appId != null) {
                // What a newer hook adds (the profiles the game proposed, which table was used, what became of the player's choice) is optional and read apart: a malformed extra is ignored.
                val extra = runCatching { ControllerProfileExtras.read(extras) }.getOrDefault(ControllerProfileExtras())
                entryPoint.controllerMappings().setDetected(appId, controls, extras.getString("source").orEmpty(), extras.getBoolean("both"), extras.getBoolean("silent"), extra.profiles, extra.used, extra.presented, extra.present, extra.table, extra.tableControls, extra.frameControls, extra.touchControls, extra.nativeControls, entryPoint.deviceProfile().vrPlatform?.id)
            }
            Bundle().apply { putString(STATUS, OK) }
        }
        // The game came to the screen, is still there, or left it: the time it is on screen is counted (see PlaytimeTracker).
        "resumed" -> okAfter {
            watchLife(packageName, extras)
            noteRun(packageName)
            entryPoint.playtime().resumed(packageName, android.os.Binder.getCallingPid())
            // The game is on screen: what closing the apps in the background gave back can be announced over it.
            entryPoint.memoryNotice().gameShown(packageName)
        }
        "alive" -> okAfter { watchLife(packageName, extras); entryPoint.playtime().alive(packageName) }
        "paused" -> okAfter { watchLife(packageName, extras); entryPoint.playtime().paused(packageName) }
        // The game's process is ending (it quit by itself, or its last screen closed): how long it lasted shows a problem.
        // Saves it could not send are then sent by GamePort itself (see [SaveCatchUp]).
        "closed" -> okAfter {
            entryPoint.verdictAsker().gameClosed(packageName)
            entryPoint.playDecisions().clear(packageName)
            entryPoint.reports().left(packageName)
            entryPoint.catchUp().afterClose()
        }
        // What the saves are now, whatever the connection: the page of the game's saves shows it, and what is not sent is remembered.
        "local" -> okAfter { coordinator.observeLocal(packageName, parseFiles(extras)) }
        // What the game wrote to the system log lately and how it last ended, for a problem report.
        "log" -> okAfter {
            val appId = entryPoint.installedGames().all().entries.firstOrNull { it.value == packageName }?.key
            entryPoint.reports().saveGameData(packageName, extras, trustedRates = !needsSupportedDevices(appId))
            // What the game wrote about its expansion files (mounted, not found, downloader started): observations kept with the rule's journal.
            extras.getString("obbSignals")?.takeIf { it.isNotBlank() }?.let { com.droiddeck.launcher.gameport.core.install.ObbJournal.write(context!!, packageName, com.droiddeck.launcher.gameport.core.install.ObbJournal.SIGNALS, it) }
            resetRefusedRate(packageName)
        }
        // The game unlocked achievements, which the shim recorded: they are announced with a notification.
        // They are also added to the Steam account when the player chose so (see [SteamAchievementSync]).
        "achievement" -> okAfter {
            val names = extras.getStringArray("names").orEmpty().toList()
            entryPoint.achievementNotifier().unlocked(packageName, names, extras.getLongArray("times"))
            entryPoint.steamAchievements().unlocked(packageName, names)
        }
        // The game is starting: its record of unlocked achievements, in return with what the Steam account has added to it.
        "earned" -> {
            val merged = runBlocking { entryPoint.steamAchievements().mergedRecord(packageName, extras.getString("current").orEmpty()) }
            Bundle().apply {
                putString(STATUS, OK)
                if (merged != null) putString("merged", merged)
            }
        }
        // The sharpening chosen for the game now, asked every second by the running game so that a change made in GamePort reaches it at once.
        "image_filter" -> {
            val appId = entryPoint.installedGames().all().entries.firstOrNull { it.value == packageName }?.key
            val defaults = entryPoint.gameSettings().defaults.value
            val family = entryPoint.deviceProfile().vrPlatform?.id
            if (appId != null && extras.containsKey("sharpenStopped")) {
                val stopped = extras.getBoolean("sharpenStopped")
                if (entryPoint.gameSettings().setSharpeningStopped(appId, stopped) && stopped) entryPoint.sharpeningNotifier().stopped(appId, packageName)
            }
            if (appId != null && extras.containsKey("sharpenUnavailable")) entryPoint.gameSettings().setSharpeningUnavailable(appId, extras.getBoolean("sharpenUnavailable"))
            val flags = appId?.let { entryPoint.gameSettings().get(it).sharpeningFlags(defaults, family) } ?: com.droiddeck.launcher.gameport.core.model.Sharpening.flags(defaults.sharpening, family, area = defaults.sharpenArea)
            // The tilt of the hands too, read by the game at the same moment: a change made in GamePort reaches a running game.
            val tilt = appId?.let { entryPoint.gameSettings().get(it).handTilt } ?: com.droiddeck.launcher.gameport.core.model.HandTilt.NONE
            Bundle().apply { putString(STATUS, OK); putInt("flags", flags); putString("handTilt", tilt.layerText) }
        }
        // Sent regularly by the running game so GamePort stays connected to Steam (see `ticket`).
        "warm" -> {
            runBlocking { coordinator.warmUp() }
            Bundle().apply { putString(STATUS, OK) }
        }
        // A fresh Steam session ticket, for games that log in to their own online services.
        "ticket" -> if (entryPoint.playDecisions().playsWithout(packageName)) {
            // The player chose to play this game without its ticket: it is not asked again.
            Bundle().apply { putString(STATUS, ERROR) }
        } else if (entryPoint.playDecisions().isSimulated(packageName) && !extras.getBoolean("takeOver", false) && !extras.getBoolean("quiet", false)) {
            // A test: the question is put as if another device played.
            entryPoint.playDecisions().ask(packageName, gameLabel(packageName))
            Bundle().apply { putString(STATUS, "BLOCKED"); putInt("otherApp", 0) }
        } else when (val outcome = runBlocking { coordinator.authTicket(packageName, extras.getBoolean("takeOver", false), extras.getString("identity")?.takeIf { it.isNotEmpty() }) }) {
            is CloudSyncCoordinator.TicketOutcome.Given -> Bundle().apply { putByteArray("ticket", outcome.ticket) }
            // Another device plays with the account: at the start of the game the question is put to the player, in front of it.
            is CloudSyncCoordinator.TicketOutcome.Blocked -> if (extras.getBoolean("quiet", false)) {
                Bundle().apply { putString(STATUS, ERROR) }
            } else {
                entryPoint.playDecisions().ask(packageName, gameLabel(packageName))
                Bundle().apply { putString(STATUS, "BLOCKED"); putInt("otherApp", outcome.otherApp) }
            }
            CloudSyncCoordinator.TicketOutcome.None -> Bundle().apply { putString(STATUS, ERROR) }
        }
        // The real encrypted app ticket, for the games whose own service verifies it (mod.io): asked by the game's stand-in with what the game wants put in it.
        "encryptedticket" -> {
            val ticket = if (entryPoint.playDecisions().playsWithout(packageName)) {
                null
            } else {
                runBlocking { coordinator.encryptedTicket(packageName, extras.getByteArray("userdata")) }
            }
            if (ticket != null) Bundle().apply { putByteArray("ticket", ticket) } else Bundle().apply { putString(STATUS, ERROR) }
        }
        // The player's answer to that question: PENDING while it is open, then QUIT, KICK or PLAY.
        "playchoice" -> Bundle().apply { putString(CHOICE, entryPoint.playDecisions().answerFor(packageName)) }
        // The game gave up waiting for the answer.
        "playgiveup" -> okAfter { entryPoint.playDecisions().clear(packageName) }
        // Did GamePort start this game's process only to send its saves? Then it is not played: nothing else is set up (no ticket, no time counted).
        "catchup" -> Bundle().apply {
            putString(STATUS, OK)
            // GamePort started this process for something else than a play: the saves to send, or the expansion files to place.
            putBoolean("catchup", coordinator.isCatchUp(packageName) || entryPoint.expansionHandoff().isRequested(packageName))
        }
        "catchup_done" -> okAfter { coordinator.finishCatchUp(packageName) }
        "workshop" -> Bundle().apply {
            // What the game already holds whole ("id:size" for each), so that GamePort can drop its own copy of those.
            val have = extras.getStringArray("have").orEmpty().mapNotNull { line -> line.split(':').takeIf { it.size == 2 }?.let { (id, size) -> (id.toLongOrNull() ?: return@let null) to (size.toLongOrNull() ?: return@let null) } }.toMap()
            val answer = runBlocking { entryPoint.workshop().request(packageName, extras.getLongArray("ids")?.toList().orEmpty(), have) }
            val items = answer.items
            // The hook takes an item away from the game only when the subscriptions were read.
            putBoolean("known", answer.subscriptionsKnown)
            putString(STATUS, OK)
            // One line per item: id, phase, fraction, size on disk, folder, title, maker, last update, error (tab separated).
            putStringArray("items", items.map { listOf(it.id, it.phase.name, it.fraction, it.sizeOnDisk, it.folder, it.title.replace('\t', ' '), it.creator, it.updated, it.error.replace('\t', ' ').replace('\n', ' ')).joinToString("\t") }.toTypedArray())
        }
        "dlc" -> Bundle().apply {
            val lines = runBlocking { entryPoint.inGameDlc().request(packageName, extras.getLongArray("ids")?.map { it.toInt() }.orEmpty()) }
            putString(STATUS, OK)
            // One line per extra content: id, phase, fraction (tab separated), as for the Workshop.
            putStringArray("items", lines.map { listOf(it.id, it.phase, it.fraction).joinToString("\t") }.toTypedArray())
        }
        // The files of an installed Workshop item, for the game to copy into its own folder (it cannot enter the folders GamePort makes).
        "workshop_files" -> Bundle().apply {
            val files = entryPoint.workshop().filesOf(packageName, extras.getLong("id"))
            putString(STATUS, OK)
            putStringArray("names", files.map { it.first }.toTypedArray())
            putLongArray("sizes", files.map { it.second }.toLongArray())
        }
        "obb_list" -> Bundle().apply {
            val files = if (entryPoint.expansionHandoff().isRequested(packageName)) entryPoint.expansionHandoff().stagedNamed(packageName) else emptyList()
            putStringArray("names", files.map { it.first }.toTypedArray())
            putLongArray("sizes", files.map { it.second.length() }.toLongArray())
        }
        // The naming rule of the expansion files, for the hook to run in the game's own folder before the engine starts (same code as GamePort's, see com.droiddeck.launcher.gameport.hook.ObbRule).
        "graphics_cache_cleared" -> okAfter {
            entryPoint.installedGames().all().entries.firstOrNull { it.value == packageName }?.key?.let { entryPoint.gameSettings().graphicsCacheCleared(it) }
        }
        "obb_rule" -> Bundle().apply {
            putString(STATUS, OK)
            entryPoint.installs().obbRuleFor(packageName)?.let { putString("rule", it) }
        }
        // What the hook's run of the rule saw and did, for a problem report.
        "obb_journal" -> okAfter { com.droiddeck.launcher.gameport.core.install.ObbJournal.write(context!!, packageName, com.droiddeck.launcher.gameport.core.install.ObbJournal.HOOK, extras.getString("journal").orEmpty()) }
        "obb_progress" -> okAfter { entryPoint.expansionHandoff().reportProgress(packageName, extras.getLong("done"), extras.getLong("total")) }
        "obb_done" -> okAfter { entryPoint.expansionHandoff().reportDone(packageName, extras.getBoolean("ok"), extras.getString("reason")) }
        // A hook that looks at more than one place of Steam Cloud (the Windows saves, then the Android ones) says which look this is; an older one does not.
        "begin" -> when (val result = runBlocking {
            val pass = extras.getInt("pass", 0)
            if (pass == 0 && !coordinator.isCatchUp(packageName)) noteLaunch(packageName)
            coordinator.begin(packageName, extras.getBoolean("launch", true), pass, knowsPasses = extras.containsKey("pass"))
        }) {
            is BeginResult.Ready -> Bundle().apply {
                putString(STATUS, READY)
                putBoolean("more", result.more)
                putStringArray(RULES, result.rules.map { listOf(it.localDir, it.pattern, if (it.recursive) "1" else "0", it.cloudPrefix).joinToString("\t") }.toTypedArray())
            }
            BeginResult.Offline -> Bundle().apply { putString(STATUS, OFFLINE) }
            BeginResult.Unsupported -> Bundle().apply { putString(STATUS, UNSUPPORTED) }
        }
        "plan" -> planBundle(coordinator.plan(packageName, parseFiles(extras), extras.getString(FORCE)?.let(::parseSide)))
        "conflict" -> Bundle().apply { putString(CHOICE, coordinator.answerFor(packageName)) }
        "ack" -> {
            coordinator.acknowledgeDownload(packageName, parseFiles(extras))
            Bundle().apply { putString(STATUS, OK) }
        }
        "commit" -> Bundle().apply { putString(STATUS, if (runBlocking { coordinator.commitUpload(packageName) }) OK else ERROR) }
        "end" -> {
            coordinator.end(packageName)
            Bundle().apply { putString(STATUS, OK) }
        }
        else -> Bundle().apply { putString(STATUS, ERROR) }
    }

    /** The game says it started: that is its launch, whether GamePort or the system's library started it. */
    /** The game gave its witness of life (a game patched before has none): GamePort will know the moment its process is gone. */
    private fun watchLife(packageName: String, extras: Bundle) {
        extras.getBinder("life")?.let { entryPoint.lifeWatch().watch(packageName, it) }
    }

    private fun noteLaunch(packageName: String) {
        val appId = entryPoint.installedGames().all().entries.firstOrNull { it.value == packageName }?.key ?: return
        entryPoint.playHistory().markPlayed(appId)
        entryPoint.reports().launched(packageName, android.os.Binder.getCallingPid())
        noteRun(packageName)
    }

    /** The game says it runs: what is known of the arguments of its run follows (see [com.droiddeck.launcher.gameport.core.model.LaunchRecord]). */
    private fun noteRun(packageName: String) {
        val appId = entryPoint.installedGames().all().entries.firstOrNull { it.value == packageName }?.key ?: return
        entryPoint.launchRecords().running(appId, android.os.Binder.getCallingPid())
    }

    private fun gameLabel(packageName: String): String = runCatching {
        val manager = context!!.packageManager
        manager.getApplicationInfo(packageName, 0).loadLabel(manager).toString()
    }.getOrDefault(packageName)

    private inline fun okAfter(action: () -> Unit): Bundle {
        action()
        return Bundle().apply { putString(STATUS, OK) }
    }

    private fun planBundle(action: SyncAction): Bundle = Bundle().apply {
        when (action) {
            SyncAction.None -> putString(ACTION, "NONE")
            is SyncAction.Download -> {
                putString(ACTION, "DOWNLOAD")
                putStringArray(DOWNLOAD, action.files.map { listOf(it.name, it.rel, it.sha1, it.size, it.timestamp).joinToString("\t") }.toTypedArray())
                putStringArray(DELETE_LOCAL, action.deleteLocal.toTypedArray())
            }
            is SyncAction.Upload -> {
                putString(ACTION, "UPLOAD")
                putStringArray(UPLOAD, action.files.map { it.rel }.toTypedArray())
            }
            is SyncAction.Conflict -> putString(ACTION, "CONFLICT")
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val packageName = uri.getQueryParameter("pkg")
        if (packageName == null || callingPackage != packageName) throw FileNotFoundException("not allowed")
        return when (uri.lastPathSegment) {
            "fetch" -> {
                val file = runBlocking { coordinator.fetch(packageName, uri.getQueryParameter("name").orEmpty()) }
                    ?: throw FileNotFoundException("cloud file unavailable")
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            }
            "push" -> {
                val file = coordinator.pushTarget(packageName, uri.getQueryParameter("rel").orEmpty())
                    ?: throw FileNotFoundException("upload not expected")
                ParcelFileDescriptor.open(
                    file,
                    ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE,
                )
            }
            // One file of a Workshop item GamePort downloaded for this game.
            "workshop" -> {
                val file = entryPoint.workshop().fileOf(packageName, uri.getQueryParameter("id")?.toLongOrNull() ?: 0L, uri.getQueryParameter("name").orEmpty())
                    ?: throw FileNotFoundException("workshop file unavailable")
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            }
            // The expansion files of this game, served to the game only while GamePort asked it to place them.
            "obb" -> {
                val file = entryPoint.expansionHandoff().fileForGame(packageName, uri.getQueryParameter("name").orEmpty())
                    ?: throw FileNotFoundException("expansion file unavailable")
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            }
            else -> throw FileNotFoundException("unknown path")
        }
    }

    private fun parseFiles(extras: Bundle): List<LocalFile> = extras.getStringArray(FILES).orEmpty().mapNotNull { line ->
        val parts = line.split('\t')
        if (parts.size < 4) null else LocalFile(parts[0], parts[1], parts[2].toLongOrNull() ?: 0L, parts[3].toLongOrNull() ?: 0L)
    }

    private fun parseSide(name: String): Side? = Side.entries.firstOrNull { it.name.equals(name, ignoreCase = true) }

    override fun query(uri: Uri, projection: Array<String>?, selection: String?, selectionArgs: Array<String>?, sortOrder: String?): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?): Int = 0

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<String>?): Int = 0

    private companion object {
        const val TAG = "GPSync"
        const val STATUS = "status"
        const val ACTION = "action"
        const val CHOICE = "choice"
        const val RULES = "rules"
        const val FILES = "files"
        const val FORCE = "force"
        const val DOWNLOAD = "download"
        const val DELETE_LOCAL = "deleteLocal"
        const val UPLOAD = "upload"
        const val READY = "READY"
        const val OFFLINE = "OFFLINE"
        const val UNSUPPORTED = "UNSUPPORTED"
        const val OK = "OK"
        const val ERROR = "ERROR"
    }
}
