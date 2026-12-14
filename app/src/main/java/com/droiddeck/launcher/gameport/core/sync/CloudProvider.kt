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
import java.io.FileNotFoundException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking

internal class CloudEntryPoint {
    private val g get() = com.droiddeck.launcher.gameport.GamePortGraph
    fun coordinator(): CloudSyncCoordinator = g.cloudSyncCoordinator
    fun installedGames(): InstalledGames = g.installedGames
    fun deviceProfile(): com.droiddeck.launcher.gameport.core.device.DeviceProfile = g.deviceProfile
    fun playtime(): PlaytimeTracker = g.playtimeTracker
    fun catchUp(): SaveCatchUp = g.saveCatchUp
    fun achievementNotifier(): AchievementNotifier = g.achievementNotifier
    fun playDecisions(): PlayDecisions = g.playDecisions
    fun lifeWatch(): LifeWatch = g.lifeWatch
    fun steamAchievements(): SteamAchievementSync = g.steamAchievementSync
    fun expansionHandoff(): com.droiddeck.launcher.gameport.core.install.ExpansionHandoff = g.expansionHandoff
    fun inGameDlc(): com.droiddeck.launcher.gameport.core.install.InGameDlc = g.inGameDlc
    fun installs(): com.droiddeck.launcher.gameport.core.install.GameInstallRepository = g.gameInstallRepository
}

/**
 * The door patched games knock on. Android starts GamePort's process to answer, even when it was
 * closed or force-stopped. Every request is accepted only from the game it is about: the package
 * Android reports for the caller must be the package named in the request.
 *
 * Calls (all with the game's package name as the argument):
 * - `config` -> what the game is told at start: its extra content, its language, and neutral values for GamePort's per-game VR settings,
 *   which DroidDeck does not offer
 * - `ticket` -> a Steam session ticket for the game, made with the signed-in account
 * - `begin` -> status and the save rules to scan
 * - `plan` (local files, optional forced side) -> what to download, upload or ask the player
 * - `conflict` -> the player's answer once given
 * - `ack` (local files after a download) and `commit` (after uploading) -> finish a sync
 * - `local` (local files) -> what the saves are now, outside a sync
 * - `end` -> the game is done
 * - `resumed`, `alive`, `paused` -> the game is on screen, still there, gone: its playing time
 * - `log`, `controller_profile`, `image_filter`, `graphics_cache_cleared`, `obb_journal` -> accepted and dropped (GamePort's problem reports,
 *   controller mapping and per-game settings are not ported); `workshop` and `workshop_files` answer that no Workshop item is available
 * - `achievement` (the names) -> the game unlocked achievements: they are announced
 * - `closed` -> the game's process is ending
 * - `dlc` (the ids of extra contents the game asks to install) -> the state of each, installing the ones that are not there
 * - `obb_list` -> the expansion files that wait for the game, with their sizes; `obb_progress` (done, total) and `obb_done` (ok, reason) -> the game is placing them
 *   in its own folder, which GamePort cannot write on some devices (see [com.droiddeck.launcher.gameport.core.install.ExpansionHandoff]). Only while GamePort asked for it.
 *
 * Files travel through `openFile`: `fetch` reads a cloud file, `push` writes a file to upload.
 */
class CloudProvider : ContentProvider() {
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
        val answer = try {
            handle(method, packageName, extras ?: Bundle.EMPTY)
        } catch (e: Exception) {
            Log.w(TAG, "$method failed", e)
            Bundle().apply { putString(STATUS, ERROR) }
        }
        return answer
    }

    private fun handle(method: String, packageName: String, extras: Bundle): Bundle = when (method) {
        // Read by the hook before the game starts. GamePort's per-game VR settings (image size, frame rate, sharpening, controller mapping) are not ported:
        // each key holds the value that leaves the game alone.
        "config" -> {
            val appId = entryPoint.installedGames().all().entries.firstOrNull { it.value == packageName }?.key
            val family = entryPoint.deviceProfile().vrPlatform?.id
            Bundle().apply {
                // The extra contents that are on the device now (the ones the account has and whose files are placed): the game is told only these are installed.
                putString("dlcInstalled", appId?.let { id -> runCatching { runBlocking { kotlinx.coroutines.withTimeoutOrNull(3_000) { entryPoint.installs().observeInstalledDlc(id).first().first } } }.getOrNull() }.orEmpty().sorted().joinToString(","))
                putString("ownedApps", runCatching { runBlocking { entryPoint.inGameDlc().ownedApps() } }.getOrDefault(emptySet()).sorted().joinToString(","))
                putString("dlcWithContent", runCatching { runBlocking { entryPoint.inGameDlc().withContent(packageName) } }.getOrDefault(emptySet()).sorted().joinToString(","))
                putString("steamLanguage", android.content.res.Resources.getSystem().configuration.locales[0].let { com.droiddeck.launcher.gameport.core.model.SteamLanguage.of(it.language, it.country, it.script) })
                putBoolean("seated", false)
                putString("xrWorkarounds", appId?.let { com.droiddeck.launcher.gameport.core.model.Workarounds.active(it, emptyMap(), emptySet()).joinToString(",") }.orEmpty())
                putBoolean("clearGraphicsCache", false)
                putString("xrRecenter", "auto")
                putString("xrEyeFoveation", "auto")
                putInt("eyeCm", 0)
                putInt("xrHaptics", 100)
                putString("xrHandTilt", NO_TILT)
                putInt("xrResolution", 0)
                putInt("xrResolutionHeight", 0)
                putInt("xrRefreshRate", 0)
                putInt("xrCpuLevel", -1)
                putInt("xrGpuLevel", -1)
                putString("xrMap", "")
                putBoolean("xrFramePlugin", true)
                putString("xrPresent", "auto")
                putBoolean("xrPreferFrame", false)
                // The kind of headset (meta, pico, openxr), so the layer knows which controllers to translate onto.
                putString("xrFamily", family.orEmpty())
                putInt("xrImageFilter", 0)
                putString("xrSystemName", "")
                // The game does not open GamePort's screens when it closes.
                putString("returnMode", "never")
                putBoolean("returnToGamePort", false)
            }
        }
        "controller_profile", "log", "graphics_cache_cleared", "obb_journal" -> Bundle().apply { putString(STATUS, OK) }
        // The game came to the screen, is still there, or left it: the time it is on screen is counted (see PlaytimeTracker).
        "resumed" -> okAfter {
            watchLife(packageName, extras)
            entryPoint.playtime().resumed(packageName, android.os.Binder.getCallingPid())
        }
        "alive" -> okAfter { watchLife(packageName, extras); entryPoint.playtime().alive(packageName) }
        "paused" -> okAfter { watchLife(packageName, extras); entryPoint.playtime().paused(packageName) }
        // The game's process is ending (it quit by itself, or its last screen closed). Saves it could not send are then sent by GamePort itself (see [SaveCatchUp]).
        "closed" -> okAfter {
            entryPoint.playDecisions().clear(packageName)
            entryPoint.catchUp().afterClose()
        }
        // What the saves are now, whatever the connection: the page of the game's saves shows it, and what is not sent is remembered.
        "local" -> okAfter { coordinator.observeLocal(packageName, parseFiles(extras)) }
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
        // Asked every second by a running game: no sharpening, no tilt of the hands.
        "image_filter" -> Bundle().apply { putString(STATUS, OK); putInt("flags", 0); putString("handTilt", NO_TILT) }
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
        // Workshop items are not downloaded here: the hook takes nothing away from the game while the subscriptions are not known.
        "workshop" -> Bundle().apply { putString(STATUS, OK); putBoolean("known", false); putStringArray("items", emptyArray()) }
        "dlc" -> Bundle().apply {
            val lines = runBlocking { entryPoint.inGameDlc().request(packageName, extras.getLongArray("ids")?.map { it.toInt() }.orEmpty()) }
            putString(STATUS, OK)
            // One line per extra content: id, phase, fraction (tab separated), as for the Workshop.
            putStringArray("items", lines.map { listOf(it.id, it.phase, it.fraction).joinToString("\t") }.toTypedArray())
        }
        "workshop_files" -> Bundle().apply { putString(STATUS, OK); putStringArray("names", emptyArray()); putLongArray("sizes", LongArray(0)) }
        "obb_list" -> Bundle().apply {
            val files = if (entryPoint.expansionHandoff().isRequested(packageName)) entryPoint.expansionHandoff().stagedNamed(packageName) else emptyList()
            putStringArray("names", files.map { it.first }.toTypedArray())
            putLongArray("sizes", files.map { it.second.length() }.toLongArray())
        }
        // The naming rule of the expansion files, for the hook to run in the game's own folder before the engine starts (see com.droiddeck.launcher.gameport.hook.ObbRule).
        "obb_rule" -> Bundle().apply {
            putString(STATUS, OK)
            entryPoint.installs().obbRuleFor(packageName)?.let { putString("rule", it) }
        }
        "obb_progress" -> okAfter { entryPoint.expansionHandoff().reportProgress(packageName, extras.getLong("done"), extras.getLong("total")) }
        "obb_done" -> okAfter { entryPoint.expansionHandoff().reportDone(packageName, extras.getBoolean("ok"), extras.getString("reason")) }
        // A hook that looks at more than one place of Steam Cloud (the Windows saves, then the Android ones) says which look this is; an older one does not.
        "begin" -> when (val result = runBlocking {
            val pass = extras.getInt("pass", 0)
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

    /** The game gave its witness of life (a game patched before has none): GamePort will know the moment its process is gone. */
    private fun watchLife(packageName: String, extras: Bundle) {
        extras.getBinder("life")?.let { entryPoint.lifeWatch().watch(packageName, it) }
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
        const val NO_TILT = "0,0,0"
    }
}
