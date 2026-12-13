package com.droiddeck.launcher.gameport.core.sync

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/sync/ProblemReporter.kt

import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.droiddeck.launcher.gameport.core.device.DeviceProfile
import com.droiddeck.launcher.gameport.core.install.InstalledGames
import com.droiddeck.launcher.gameport.core.install.PackageGateway
import com.droiddeck.launcher.gameport.core.model.AuthState
import com.droiddeck.launcher.gameport.core.model.Game
import com.droiddeck.launcher.gameport.core.steam.SteamAuthRepository
import com.droiddeck.launcher.gameport.di.ApplicationContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** A report saved in the Downloads folder. */
data class SavedReport(val fileName: String, val uri: Uri)

/**
 * Builds the file a player attaches to a bug report: a zip with what explains a problem with one game (versions,
 * files, permissions, the game's and GamePort's log lines, how the last run ended). Nothing that identifies the
 * player goes in: see [ReportRedactor]. The zip is saved in Downloads, and nothing is sent anywhere by GamePort.
 *
 * The file name is plain ASCII whatever the language or the game's name, and the entries are UTF-8, so every
 * file manager reads it.
 */
@Singleton
class ProblemReporter @Inject constructor(
    @ApplicationContext private val context: Context,
    private val installed: InstalledGames,
    private val installer: com.droiddeck.launcher.gameport.core.install.GameInstallRepository,
    private val packages: PackageGateway,
    private val device: DeviceProfile,
    private val gameDefaults: com.droiddeck.launcher.gameport.core.settings.GameDefaults,
    private val auth: SteamAuthRepository,
    private val store: ReportStore,
    private val events: com.droiddeck.launcher.gameport.core.install.GameEventLog,
    private val gameSettings: com.droiddeck.launcher.gameport.core.settings.GameSettingsStore,
    private val controllers: com.droiddeck.launcher.gameport.core.settings.ControllerMappingStore,
    private val syncStatus: SyncStatusStore,
    private val userSettings: com.droiddeck.launcher.gameport.core.settings.UserSettings,
    private val launchRecords: com.droiddeck.launcher.gameport.core.settings.LaunchRecords,
    private val launchOptions: com.droiddeck.launcher.gameport.core.steam.LaunchOptionsRepository,
) {
    /** Writes the report to the Downloads folder and returns where it is. */
    suspend fun save(game: Game, installFailure: String? = null, description: String? = null, symptoms: Set<com.droiddeck.launcher.gameport.core.model.Symptom> = emptySet()): SavedReport? = withContext(Dispatchers.IO) {
        // A game whose install failed has no package yet: the report then holds the download and the events instead.
        val packageName = installed.all()[game.appId]?.takeIf(packages::isInstalled)
        if (packageName == null && installFailure == null) return@withContext null
        val name = "gameport-report-${game.appId}-${SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())}.zip"
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, "application/zip")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return@withContext null
        try {
            // Written straight to the file as it is built: a report never sits whole in memory.
            resolver.openOutputStream(uri)?.use { raw -> writeZip(game, packageName, installFailure, raw.buffered(), description = description, symptoms = symptoms) } ?: return@withContext null
            resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            return@withContext null
        }
        SavedReport(name, uri)
    }

    /**
     * The report as bytes, to send it to the relay. A report larger than [maxBytes] is made again without its heaviest optional files (the list of
     * the game's files, the engine's logs, the crash dump); when it is still too large, or the game is not installed, there is none.
     */
    suspend fun bytes(game: Game, maxBytes: Int = MAX_SENT_BYTES, installFailure: String? = null, description: String? = null, symptoms: Set<com.droiddeck.launcher.gameport.core.model.Symptom> = emptySet(), trigger: String? = null): ByteArray? = withContext(Dispatchers.IO) {
        // A game whose install failed has no package yet: the report then holds the download and the events instead.
        val packageName = installed.all()[game.appId]?.takeIf(packages::isInstalled)
        if (packageName == null && installFailure == null) return@withContext null
        fun build(lean: Boolean) = java.io.ByteArrayOutputStream().also { writeZip(game, packageName, installFailure, it, lean, description, symptoms, trigger) }.toByteArray()
        build(lean = false).takeIf { it.size <= maxBytes } ?: build(lean = true).takeIf { it.size <= maxBytes }
    }

    /** The page that opens a new ticket on the project's tracker with the title and the facts filled in. */
    fun ticketUrl(game: Game, fileName: String?): Uri {
        val body = buildString {
            appendLine("**Game:** ${game.name} (Steam app ${game.appId})")
            appendLine("**GamePort:** ${gameportVersion()}")
            appendLine("**Device:** ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}")
            appendLine()
            appendLine("**What happened:**")
            appendLine()
            appendLine("**What was expected:**")
            appendLine()
            if (fileName != null) appendLine("The report file `$fileName` (saved in Downloads) is attached below.")
            else appendLine("Please attach the report file saved in Downloads.")
        }
        return Uri.parse("https://github.com/gameport-project/gameport-app/issues/new").buildUpon()
            .appendQueryParameter("title", "[Game] ${game.name}: ")
            .appendQueryParameter("body", body)
            .build()
    }

    /**
     * The report with more entries added to it by [extras] (the game's libraries, when the player chose to send them), as bytes. There is none when the game is not installed or the zip comes out
     * larger than [maxBytes]: the caller then asks for fewer entries.
     */
    suspend fun bytesWith(
        game: Game,
        maxBytes: Int,
        trigger: String,
        description: String? = null,
        symptoms: Set<com.droiddeck.launcher.gameport.core.model.Symptom> = emptySet(),
        extras: (ZipOutputStream) -> Unit,
    ): ByteArray? = withContext(Dispatchers.IO) {
        val packageName = installed.all()[game.appId]?.takeIf(packages::isInstalled) ?: return@withContext null
        java.io.ByteArrayOutputStream().also { writeZip(game, packageName, null, it, description = description, symptoms = symptoms, trigger = trigger, extras = extras) }.toByteArray().takeIf { it.size <= maxBytes }
    }

    private fun writeZip(game: Game, packageName: String?, installFailure: String?, target: java.io.OutputStream, lean: Boolean = false, description: String? = null, symptoms: Set<com.droiddeck.launcher.gameport.core.model.Symptom> = emptySet(), trigger: String? = null, extras: ((ZipOutputStream) -> Unit)? = null) {
        val names = (auth.authState.value as? AuthState.SignedIn)?.account?.displayName?.let(::listOf).orEmpty()
        fun clean(text: String) = ReportRedactor.clean(text, names)
        ZipOutputStream(target, Charsets.UTF_8).use { zip ->
            fun entry(name: String, text: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            entry("README.txt", README)
            // What the player says went wrong, in their own words: the files below show how the game ran, not what was seen.
            ReportDescription.of(description)?.let { entry("description.txt", clean(it)) }
            entry("report.json", clean(summary(game, packageName, installFailure, symptoms, trigger)))
            entry("device.txt", clean(deviceFacts()))
            entry("settings.txt", clean(settingsFacts(game)))
            if (packageName != null) {
                entry("performance.txt", clean(store.text(packageName, "performance.txt").ifBlank { "(none received: the runtime printed no such line while the hook was handing over, or the hook handed nothing over: see hook-calls.txt)" }))
                entry("network.txt", clean(store.text(packageName, "network.txt").ifBlank { "(none received: the hook handed no traffic line over, see hook-calls.txt for when it last reached GamePort)" }))
                entry("threads.txt", clean(store.text(packageName, "threads.txt").ifBlank { "(none received: the lists are taken 8, 20 and 45 s after the start, and none had been handed over by then, see hook-calls.txt)" }))
                store.diagnostics(packageName).forEach { (name, text) -> entry(name, clean(text)) }
                // Every call of the game to GamePort, one line each: what reached GamePort and until when, and from which process.
                entry("hook-calls.txt", clean(store.calls(packageName).ifBlank { "(no call of the game was recorded)" }))
                // The run before, as the hook kept it in the game's own folder (it does not depend on GamePort being there), and the files of the run before that are kept apart.
                store.previousBlackBox(packageName).takeIf { it.isNotBlank() }?.let { entry("previous-run-blackbox.txt", clean(it)) }
                store.previousLogcat(packageName).takeIf { it.isNotBlank() }?.let { entry("previous-run-logcat.txt", clean(it)) }
                store.text(packageName, "previous-log-digest.txt").takeIf { it.isNotBlank() }?.let { entry("previous-run-log-digest.txt", clean(it)) }
                store.text(packageName, "previous-performance.txt").takeIf { it.isNotBlank() }?.let { entry("previous-run-performance.txt", clean(it)) }
                entry("files.txt", clean(files(packageName)))
                // The naming rule of the expansion files: what GamePort and the hook in the game each saw and did, and what the game said about its files.
                entry("expansion-files.txt", clean(com.droiddeck.launcher.gameport.core.install.ObbJournal.report(context, packageName) ?: "(the naming rule of the expansion files has not run for this game)"))
                if (!lean) entry("apk-contents.txt", clean(apkContents(packageName)))
                entry("steam-interfaces.txt", clean(steamInterfaces(packageName)))
                entry("patch.txt", clean(patchFacts(packageName)))
                entry("engine-settings.txt", clean(engineSettings(packageName)))
                entry("manifest.txt", clean(manifest(packageName)))
                entry("components.txt", clean(components(packageName)))
                entry("launch.txt", clean(launchFacts(packageName)))
                entry("loaded-libraries.txt", clean(store.text(packageName, "libraries.txt").ifBlank { "(the game has not handed it over yet)" }))
                store.text(packageName, "log-digest.txt").takeIf { it.isNotBlank() }?.let { entry("log-digest.txt", clean(it)) }
                store.text(packageName, "steam-calls.txt").takeIf { it.isNotBlank() }?.let { entry("steam-calls.txt", clean(it)) }
                // What each action of the game answered, as the OpenXR layer counted it: which control does what, in one file.
                store.text(packageName, "actions.txt").takeIf { it.isNotBlank() }?.let { entry("actions.txt", clean(it)) }
                // Every controller table of the game, whole, and what its controls did (the layer's files), and the same for the run before when it left them.
                for (name in listOf("controller-tables.txt", "controller-usage.txt", "previous-run-controller-tables.txt", "previous-run-controller-usage.txt")) {
                    store.text(packageName, name).takeIf { it.isNotBlank() }?.let { entry(name, clean(it)) }
                }
                // Which controllers the game's engine knows, from its own files (the engine's library is too large to be sent).
                entry("xr-strings.txt", clean(xrStrings(packageName)))
                entry("missing-native.txt", clean(store.text(packageName, "native-gaps.txt").ifBlank { "(the game's log shows no function, library or symbol it asked for and did not find)" }))
                entry("game-log-start.txt", clean(store.text(packageName, "log-start.txt").ifBlank { "(the game has not handed over its log yet)" }))
                entry("game-log.txt", clean(store.hookLog(packageName).ifBlank { "(empty: a short run fits in game-log-start.txt, or the game has not handed over its log)" }))
                // The run before the last one, when the last one began after it ended: the one that explains how it ended.
                store.previousLogStart(packageName).takeIf { it.isNotBlank() }?.let { entry("previous-run-log-start.txt", clean(it)) }
                store.previousHookLog(packageName).takeIf { it.isNotBlank() }?.let { entry("previous-run-log.txt", clean(it)) }
                // Left out when the game's engine wrote no log file of its own: a line saying so in every report was noise.
                if (!lean) store.text(packageName, "engine.log").takeIf { it.isNotBlank() }?.let { entry("engine-logs.txt", clean(it)) }
                entry("last-exits.txt", clean(ExitReasons.withTimes(store.previousExit(packageName)).ifBlank { "(not available)" }))
                entry("diagnosis.txt", ReportDiagnosis.of(store.text(packageName, "libraries.txt"), store.text(packageName, "log-start.txt"), store.previousExit(packageName), store.lastDataMillis(packageName)?.let { (System.currentTimeMillis() - it) / 1000 }, expansionFacts(packageName), ReportDiagnosis.Launch(events.lastTimeOf(game.appId, com.droiddeck.launcher.gameport.core.install.LAUNCH_NOTE), store.lastSignOfLifeMillis(packageName), System.currentTimeMillis(), onPico = device.vrPlatform?.id == "pico"), vendorChecks(packageName), store.text(packageName, "log-digest.txt"), store.text(packageName, "steam-calls.txt"), sessionMillis = store.lastSessionMillis(packageName), calls = store.calls(packageName), events = events.read(game.appId), blackBox = store.previousBlackBox(packageName), controllerChoice = controllers.get(game.appId).let { ReportDiagnosis.ControllerChoice(it.presented.key, it.presentedResult, it.used, it.listed.key) }, actions = store.text(packageName, "actions.txt"), controllerTables = store.text(packageName, "controller-tables.txt"), controllerUsage = store.text(packageName, "controller-usage.txt"), thermalStatus = (context.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager)?.currentThermalStatus))
                // The crash in words, in every report (it is a few lines). The raw trace is not attached: it holds a copy of the memory of the stack, which no filter can clean.
                store.bytes(packageName, "tombstone.pb")?.let { trace ->
                    CrashSummary.of(trace)?.let { summary -> entry("crash-summary.txt", clean(staleNote(store.text(packageName, "tombstone-info.txt"), events.lastTimeOf(game.appId, com.droiddeck.launcher.gameport.core.install.LAUNCH_NOTE)) + summary)) }
                }
            }
            if (installFailure != null) entry("install.txt", clean("Install error: $installFailure\n\n" + installer.downloadReport(game.appId)))
            entry("events.txt", clean(events.read(game.appId).ifBlank { "(nothing recorded for this game)" }))
            entry("gameport-log.txt", clean(ownLog(packageName ?: "", events.lastTimeOf(game.appId, com.droiddeck.launcher.gameport.core.install.LAUNCH_NOTE)?.minus(60_000L))))
            // How GamePort's own process ended lately: a headset stops GamePort while a game runs, and what the game handed over to it is lost with it.
            entry("gameport-exits.txt", clean(ownExits()))
            extras?.invoke(zip)
        }
    }

    private fun summary(game: Game, packageName: String?, installFailure: String?, symptoms: Set<com.droiddeck.launcher.gameport.core.model.Symptom> = emptySet(), trigger: String? = null): String {
        fun q(value: Any?) = "\"" + value.toString().replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ") + "\""
        val info = packageName?.let { runCatching { context.packageManager.getPackageInfo(it, 0) }.getOrNull() }
        val patchVersion = packageName?.let { packages.metaDataInt(it, "app.gameport.patch_version") }
        val originalCode = packageName?.let { packages.metaDataInt(it, "app.gameport.original_version_code") }
        val run = launchRecords.inUse(game.appId)
        val facts = linkedMapOf<String, Any?>(
            "created" to SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(Date()),
            "gameport" to gameportVersion(),
            "game.name" to game.name,
            "game.steamAppId" to game.appId,
            "game.kind" to game.kind,
            "game.vr" to game.androidBuild?.isVr,
            "game.installed" to (packageName != null),
            "install.error" to installFailure,
            "game.package" to packageName,
            "game.versionName" to info?.versionName,
            "game.versionCode" to info?.longVersionCode,
            "game.originalVersionCode" to originalCode,
            // When Android installed and last updated the game, and by whom: a game GamePort installed has GamePort here, another store has its own.
            "game.firstInstalledAt" to info?.firstInstallTime?.let(::dateTime),
            "game.updatedAt" to info?.lastUpdateTime?.let(::dateTime),
            "game.installedBy" to packageName?.let(::installerOf),
            "game.patchVersion" to patchVersion,
            // The arguments of the last run, when GamePort started it (null when not known; empty for none), where they came from, and what Steam offers.
            "launch.args" to run?.args,
            "launch.source" to run?.source?.wire,
            "launch.steamOptions" to steamOptions(game.appId),
            "device.manufacturer" to Build.MANUFACTURER,
            "device.model" to Build.MODEL,
            "device.os" to Build.DISPLAY,
            "device.android" to Build.VERSION.SDK_INT,
            "device.fingerprint" to Build.FINGERPRINT,
            "device.vrPlatform" to device.vrPlatform?.id,
            "steam.connected" to (auth.connection.value.name),
            // What the player ticked as going wrong, as fixed codes (see Symptom).
            "player.symptoms" to com.droiddeck.launcher.gameport.core.model.Symptom.write(symptoms),
            "suspicion" to packageName?.let { store.suspected.value[it]?.name },
            // How this report came to be made: the answer the player gave in the window that follows a game ("vote:fails", "vote:offline-only"), the button on the game's page
            // ("game-page") or a failed install. What the player ticked is in player.symptoms; nothing here is ticked for them.
            "report.trigger" to trigger,
            // A device whose system was changed to inject code into every app (Zygisk shows in the game's own log): a crash there says little of the game or of GamePort.
            "device.injection" to packageName?.let { store.text(it, "log-start.txt").contains("zygisk", ignoreCase = true) }?.takeIf { it }?.let { "zygisk seen in the game's log" },
            // How old what the game handed over is: a game that logs little leaves it as it was.
            "hook.lastDataSecondsAgo" to packageName?.let { store.lastDataMillis(it) }?.let { (System.currentTimeMillis() - it) / 1000 },
            "lastSession.seconds" to packageName?.let { store.lastSessionMillis(it) }?.let { it / 1000 },
        )
        return facts.entries.joinToString(",\n", "{\n", "\n}\n") { (key, value) -> "  ${q(key)}: ${if (value == null) "null" else q(value)}" }
    }

    /** How long the game's last run lasted, in seconds, or null when GamePort does not know (the game never ran, or ended before it was told). */
    fun lastRunSeconds(appId: Int): Long? =
        installed.all()[appId]?.let { store.lastSessionMillis(it) }?.let { it / 1000 }

    /** How steadily the game's last run went, when there was enough play to say (see [com.droiddeck.launcher.gameport.core.model.Steadiness.usable]); null otherwise. */
    fun lastRunSteadiness(appId: Int): com.droiddeck.launcher.gameport.core.model.Steadiness? {
        val packageName = installed.all()[appId] ?: return null
        val steadiness = store.steadiness(packageName)?.takeIf { it.usable } ?: return null
        return steadiness.copy(figures = runFiguresOf(appId, packageName, steadiness.seconds))
    }

    /** The version of the system as a player knows it; the build where the version cannot be told. */
    private fun systemLabel(): String {
        val platform = device.vrPlatform
        val version = platform?.osVersionProperty?.let { property ->
            runCatching { ProcessBuilder("getprop", property).redirectErrorStream(true).start().inputStream.bufferedReader().use { it.readText().trim() } }.getOrNull()
        }
        return platform?.osVersionName(version, Build.DISPLAY.orEmpty()) ?: Build.VERSION.INCREMENTAL.orEmpty()
    }

    /** What the last run measured, with the chip, the memory and the system build of the device and the size the player chose (0 for the default): sent with the steadiness, under the same agreement. */
    private fun runFiguresOf(appId: Int, packageName: String, runSeconds: Int): com.droiddeck.launcher.gameport.core.model.RunFigures? {
        val stats = store.runs.value[packageName] ?: return null
        val memory = android.app.ActivityManager.MemoryInfo()
        (context.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager)?.getMemoryInfo(memory)
        val soc = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL.orEmpty() else ""
        return com.droiddeck.launcher.gameport.core.model.RunFigures.of(stats, gameSettings.get(appId).resolutionPercent, soc, memory.totalMem / MIB, systemLabel(), runSeconds,
            optimized = gameSettings.optimizerState(device.vrPlatform, packageName) != com.droiddeck.launcher.gameport.core.settings.OptimizerState.NONE,
            sharpening = sharpeningOf(appId), sharpenArea = sharpenAreaOf(appId))
    }

    /** What the player asked of the sharpening for the game, as reports and figures say it. */
    private fun sharpeningOf(appId: Int): String = com.droiddeck.launcher.gameport.core.model.Sharpening.reported(
        gameSettings.get(appId).sharpening ?: gameSettings.defaults.value.sharpening, device.vrPlatform?.id, gameSettings.sharpeningStopped(appId) && !gameSettings.get(appId).sharpeningForced)

    /** The part of the view GamePort's own sharpening covers in the game; 0 where it does not sharpen. */
    private fun sharpenAreaOf(appId: Int): Int =
        if (!com.droiddeck.launcher.gameport.core.model.Sharpening.byGamePort(device.vrPlatform?.id) || sharpeningOf(appId) in listOf("off", "stopped")) 0
        else com.droiddeck.launcher.gameport.core.model.Sharpening.area(gameSettings.get(appId).sharpenArea ?: gameSettings.defaults.value.sharpenArea)

    /** A crash from before the last launch of the game is not the run of this report: the summary says so, with how long before it was. */
    private fun staleNote(info: String, launchedAtMillis: Long?): String {
        val time = Regex("time=(\\d+)").find(info)?.groupValues?.get(1)?.toLongOrNull() ?: return ""
        if (launchedAtMillis == null || time >= launchedAtMillis) return ""
        return "NOTE: this crash ended a run that came before the last launch of the game (${ReportDiagnosis.ago(System.currentTimeMillis() - time)} before this report): it does not explain the run of this report.\n\n"
    }

    private fun files(packageName: String): String = buildString {
        appendLine("APK files:")
        packages.apkFilesOf(packageName).forEach { appendLine("  ${it.name}  ${it.length()} bytes") }
        appendLine("Expansion files (Android/obb):")
        val obb = File(Environment.getExternalStorageDirectory(), "Android/obb/$packageName")
        val listed = obb.listFiles()?.sortedBy { it.name }
        when {
            listed == null && obb.exists() -> appendLine("  (the folder is there but GamePort cannot list it)")
            listed == null -> appendLine("  (no folder for this game, or GamePort cannot see it)")
            listed.isEmpty() -> appendLine("  (the folder is empty)")
            else -> listed.forEach { appendLine("  ${it.name}  ${it.length()} bytes") }
        }
    }

    /** What the game says it needs and what is there, for the diagnosis. */
    private fun expansionFacts(packageName: String): ReportDiagnosis.Expansion {
        val declared = runCatching {
            context.packageManager.getApplicationInfo(packageName, PackageManager.GET_META_DATA).metaData?.getBoolean("com.epicgames.ue4.GameActivity.bHasOBBFiles", false)
        }.getOrNull() == true
        val obb = File(Environment.getExternalStorageDirectory(), "Android/obb/$packageName")
        val listed = obb.listFiles()
        val folder = when {
            listed != null -> ReportDiagnosis.Expansion.Folder.READABLE
            obb.exists() -> ReportDiagnosis.Expansion.Folder.NOT_READABLE
            else -> ReportDiagnosis.Expansion.Folder.ABSENT
        }
        val access = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Environment.isExternalStorageManager() else null
        val obbRoot = File(Environment.getExternalStorageDirectory(), "Android/obb")
        return ReportDiagnosis.Expansion(declared, folder, listed?.count { it.isFile } ?: 0, access, obbRoot.canWrite())
    }

    private fun dateTime(millis: Long): String = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(millis))

    private fun installerOf(packageName: String): String? = runCatching { context.packageManager.getInstallSourceInfo(packageName).installingPackageName }.getOrNull()

    private fun manifest(packageName: String): String = buildString {
        val manager = context.packageManager
        val info = runCatching { manager.getPackageInfo(packageName, PackageManager.GET_PERMISSIONS or PackageManager.GET_META_DATA) }.getOrNull()
        val app = info?.applicationInfo
        appendLine("targetSdk=${app?.targetSdkVersion} minSdk=${app?.minSdkVersion}")
        appendLine("Permissions (granted?):")
        info?.requestedPermissions?.forEachIndexed { index, permission ->
            val granted = (info.requestedPermissionsFlags?.getOrNull(index) ?: 0) and android.content.pm.PackageInfo.REQUESTED_PERMISSION_GRANTED != 0
            appendLine("  $permission  $granted")
        }
        appendLine("Meta-data:")
        app?.metaData?.keySet()?.sorted()?.forEach { key -> appendLine("  $key = ${app.metaData.get(key)}") }
    }

    /** GamePort's own log lines (an app only sees its own): warnings and errors, and everything GamePort tags as its own. */
    private fun ownLog(packageName: String, sinceMillis: Long? = null): String = runCatching {
        // The log of a busy headset fills a few thousand lines a minute: with a launch to look back to, more lines are read and only those from a little before it are kept.
        val process = ProcessBuilder("logcat", "-d", "-t", if (sinceMillis != null) "30000" else "4000", "-v", "threadtime").redirectErrorStream(true).start()
        val lines = process.inputStream.bufferedReader(Charsets.UTF_8).readLines()
        process.destroy()
        val year = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR)
        val format = java.text.SimpleDateFormat("yyyy MM-dd HH:mm:ss.SSS", java.util.Locale.ROOT)
        lines.filter { line ->
            val parts = line.trim().split(Regex("\\s+"), limit = 7)
            val level = parts.getOrNull(4)
            val tag = parts.getOrNull(5)?.removeSuffix(":").orEmpty()
            level == "W" || level == "E" || level == "F" || tag.startsWith("GP") || (packageName.isNotEmpty() && line.contains(packageName))
        }.filter { line ->
            val at = if (sinceMillis == null || line.length < 18) null else runCatching { format.parse("$year ${line.substring(0, 18)}")?.time }.getOrNull()
            at == null || at >= sinceMillis!!
        }.takeLast(if (sinceMillis != null) 2500 else 1500).joinToString("\n")
    }.getOrDefault("(GamePort's log is not available)")

    /** How GamePort's own process ended lately, as Android recorded it, newest first, with the date. */
    private fun ownExits(): String = runCatching {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return@runCatching "(not recorded before Android 11)"
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        val lines = manager.getHistoricalProcessExitReasons(context.packageName, 0, 8).joinToString("\n") { info ->
            "time=${info.timestamp} pid=${info.pid} reason=${ExitReasons.name(info.reason)} status=${info.status} importance=${info.importance} description=${info.description}"
        }
        ExitReasons.withTimes(lines).ifBlank { "(none recorded)" }
    }.getOrDefault("(not available)")

    /** The player's choices that change how the game runs, and the sync state. Nothing about the account. */
    private fun settingsFacts(game: Game): String = buildString {
        val appId = game.appId
        val settings = gameSettings.get(appId)
        appendLine("seated=${settings.seated} heightCm=${settings.heightCm ?: "default"} defaultHeightCm=${gameSettings.defaults.value.heightCm}")
        // Whether GamePort's own image size is in use: with the default the game decides and none of it runs, with a choice the layer gives that size and keeps an engine's own scale at 1.
        val performance = gameSettings.get(appId)
        appendLine(
            "image size: " + (if (performance.resolutionPercent == com.droiddeck.launcher.gameport.core.model.PerformanceTuning.DEFAULT_RESOLUTION) "default (the game decides, GamePort's size choice is not used)"
            else "chosen ${performance.resolutionPercent}% (GamePort's size choice is in use)") +
                " refreshRate=${if (performance.refreshRate == 0) "default" else performance.refreshRate} cpuLevel=${if (performance.cpuLevel < 0) "default" else performance.cpuLevel} gpuLevel=${if (performance.gpuLevel < 0) "default" else performance.gpuLevel}" +
                " sharpening=${sharpeningOf(appId).ifEmpty { "not offered" }}" + (sharpenAreaOf(appId).takeIf { it > 0 }?.let { " sharpenArea=$it%" } ?: "") +
                " workarounds=${com.droiddeck.launcher.gameport.core.model.Workarounds.active(appId, gameSettings.get(appId).workarounds, gameDefaults.list.workaroundsFor(appId, device.vrPlatform?.id)).joinToString(",").ifEmpty { "none" }}"
        )
        val mapping = controllers.get(appId)
        appendLine("launch arguments of the last run: ${describe(launchRecords.inUse(appId))}")
        appendLine("launch arguments of the next start: ${describe(installer.nextLaunch(appId, game.androidBuild?.isVr))}")
        appendLine("launch options Steam offers: ${steamOptions(appId)}")
        appendLine("controller mapping: $mapping")
        appendLine("layer config: ${controllers.layerConfig(appId).ifBlank { "(none)" }}")
        appendLine("save sync status: ${syncStatus.statuses.value[appId] ?: "unknown"}")
        appendLine("returnMode=${userSettings.returnMode.value.id} countPlaytimeOnSteam=${userSettings.countPlaytimeOnSteam.value} sendAchievementsToSteam=${userSettings.sendAchievementsToSteam.value}")
        appendLine("steam connection: ${auth.connection.value}")
    }

    private fun describe(launch: com.droiddeck.launcher.gameport.core.model.LaunchChoice?): String =
        if (launch == null) "not known" else "\"${launch.args}\" source=${launch.source.wire}"

    /** What Steam lists for starting the game, each with what it is marked for; "none" when it lists nothing or was never asked. */
    private fun steamOptions(appId: Int): String = launchOptions.cached(appId).joinToString(" | ") { option ->
        option.arguments + listOfNotNull("VR".takeIf { option.vr }, "Android".takeIf { option.android }).joinToString(", ").let { if (it.isEmpty()) "" else " [$it]" }
    }.ifEmpty { "none" }

    private fun deviceFacts(): String = buildString {
        appendLine("manufacturer=${Build.MANUFACTURER} brand=${Build.BRAND} model=${Build.MODEL} device=${Build.DEVICE} product=${Build.PRODUCT}")
        appendLine("hardware=${Build.HARDWARE} board=${Build.BOARD} abis=${Build.SUPPORTED_ABIS.joinToString()}")
        appendLine("android=${Build.VERSION.RELEASE} sdk=${Build.VERSION.SDK_INT} securityPatch=${Build.VERSION.SECURITY_PATCH} incremental=${Build.VERSION.INCREMENTAL}")
        appendLine("display=${Build.DISPLAY}")
        appendLine("system=${systemLabel()}")
        appendLine("fingerprint=${Build.FINGERPRINT}")
        appendLine("type=${Build.TYPE} tags=${Build.TAGS}")
        appendLine("vrPlatform=${device.vrPlatform?.id} headset=${device.isHeadset}")
        appendLine("locale=${Locale.getDefault()} timezoneOffsetMinutes=${java.util.TimeZone.getDefault().rawOffset / 60000}")
        val external = Environment.getExternalStorageDirectory()
        appendLine("storage free=${external.usableSpace / MIB} MiB of ${external.totalSpace / MIB} MiB")
        appendLine("internal free=${context.filesDir.usableSpace / MIB} MiB")
        val memory = android.app.ActivityManager.MemoryInfo()
        (context.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager)?.getMemoryInfo(memory)
        appendLine("memory total=${memory.totalMem / MIB} MiB available=${memory.availMem / MIB} MiB lowMemory=${memory.lowMemory}")
        (context.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager)?.let { appendLine("thermalStatus=${it.currentThermalStatus}") }
        append(openXrFacts())
        appendLine("features of interest:")
        val interesting = listOf("vr", "xr", "oculus", "pico", "meta", "tracking", "passthrough", "controller", "openxr", "vulkan", "opengl")
        context.packageManager.systemAvailableFeatures.mapNotNull { it.name }.filter { name -> interesting.any { name.contains(it, ignoreCase = true) } }.sorted()
            .forEach { appendLine("  $it") }
    }

    /**
     * What this device offers a game's OpenXR loader to find the runtime: the brokers the standard (Khronos) loader asks, the runtime packages, and the OpenXR
     * libraries of the system. Read only, and nothing about the player.
     */
    private fun openXrFacts(): String = buildString {
        val manager = context.packageManager
        appendLine("OpenXR on this device:")
        for (authority in listOf("org.khronos.openxr.runtime_broker", "org.khronos.openxr.system_runtime_broker")) {
            val provider = runCatching { manager.resolveContentProvider(authority, 0) }.getOrNull()
            appendLine("  broker $authority: ${provider?.packageName ?: "absent"}")
        }
        val runtimes = runCatching { manager.getInstalledPackages(0) }.getOrDefault(emptyList())
            .filter { it.packageName.contains("openxr", ignoreCase = true) || it.packageName.contains("xr.runtime", ignoreCase = true) }
        if (runtimes.isEmpty()) appendLine("  runtime packages: none") else runtimes.forEach { appendLine("  runtime package ${it.packageName} ${it.versionName} (${it.longVersionCode})") }
        for (folder in listOf("/system/lib64", "/system_ext/lib64", "/vendor/lib64", "/product/lib64")) {
            val names = runCatching { File(folder).list()?.filter { it.contains("openxr", ignoreCase = true) }?.sorted() }.getOrNull().orEmpty()
            if (names.isNotEmpty()) appendLine("  $folder: ${names.joinToString()}")
        }
    }

    /** The checks of the headset's maker the game carries (see [ReportDiagnosis.vendorChecks]), read from its manifest and the names inside its APK. */
    private fun vendorChecks(packageName: String): List<String> {
        val info = runCatching { context.packageManager.getPackageInfo(packageName, PackageManager.GET_PERMISSIONS or PackageManager.GET_META_DATA) }.getOrNull()
        val entries = packages.apkFilesOf(packageName).flatMap { apk ->
            runCatching { java.util.zip.ZipFile(apk).use { zip -> zip.entries().asSequence().map { it.name }.toList() } }.getOrDefault(emptyList())
        }
        return ReportDiagnosis.vendorChecks(info?.requestedPermissions?.toList().orEmpty(), info?.applicationInfo?.metaData?.keySet()?.toList().orEmpty(), entries)
    }

    /**
     * What the game's APKs hold: every native library and the files that name the engine or the scripting (the metadata, the engine's data), and for everything else
     * one line per folder with how many files and how many bytes. The full list ran to 230 KB and said little more.
     */
    private fun apkContents(packageName: String): String = buildString {
        packages.apkFilesOf(packageName).forEach { apk ->
            appendLine("== ${apk.name} (${apk.length()} bytes)")
            runCatching {
                java.util.zip.ZipFile(apk).use { zip ->
                    val others = sortedMapOf<String, LongArray>()
                    zip.entries().asSequence().take(MAX_APK_ENTRIES).forEach { entry ->
                        val name = entry.name
                        if (name.startsWith("lib/") || name.endsWith(".dex") || name == "AndroidManifest.xml" || name.endsWith("global-metadata.dat") || name.startsWith("META-INF/") && name.endsWith(".version")) {
                            appendLine("  $name  ${entry.size} (${entry.compressedSize})")
                        } else {
                            val folder = name.substringBeforeLast('/', "").split('/').take(2).joinToString("/").ifEmpty { "(top)" }
                            val total = others.getOrPut(folder) { LongArray(2) }
                            total[0]++
                            total[1] += entry.size
                        }
                    }
                    others.forEach { (folder, total) -> appendLine("  $folder/  ${total[0]} file(s), ${total[1]} bytes") }
                }
            }.onFailure { appendLine("  (not readable: ${it.javaClass.simpleName})") }
        }
    }

    /**
     * The Steam interface versions the game's own libraries ask for, and which of them GamePort's Steam shim
     * (libsteamclient.so) does not offer: a version the shim lacks makes the game call the wrong functions.
     */
    private fun steamInterfaces(packageName: String): String = buildString {
        val found = linkedMapOf<String, List<String>>()
        packages.apkFilesOf(packageName).forEach { apk ->
            runCatching {
                java.util.zip.ZipFile(apk).use { zip ->
                    zip.entries().asSequence()
                        .filter { it.name.startsWith("lib/arm64-v8a/") && it.name.endsWith(".so") && it.size in 1..MAX_SCANNED_LIBRARY }
                        .filter { it.name.contains("steam", ignoreCase = true) }
                        .forEach { entry -> found[entry.name] = zip.getInputStream(entry).use { SteamInterfaces.find(it) } }
                }
            }
        }
        // The versions the shim offers are GamePort's own and the same for every game: only what the game asks for, and what is missing, is listed.
        found.filterKeys { it != "lib/arm64-v8a/libsteamclient.so" }.forEach { (name, versions) ->
            appendLine("$name:")
            if (versions.isEmpty()) appendLine("  (none found)") else versions.forEach { appendLine("  $it") }
        }
        val asked = found["lib/arm64-v8a/libsteam_api.so"]
        val offered = found["lib/arm64-v8a/libsteamclient.so"]
        if (asked != null && offered != null) {
            appendLine()
            appendLine("Asked by libsteam_api.so and not offered by libsteamclient.so (the shim):")
            val missing = asked.filter { it !in offered }
            if (missing.isEmpty()) appendLine("  (none)") else missing.forEach { appendLine("  $it") }
        }
        if (found.isEmpty()) appendLine("(no Steam library found in the APK)")
    }

    /** The OpenXR profiles, input paths and controller key names written in the game's engine (see [XrStrings]), read from its APK. */
    private fun xrStrings(packageName: String): String {
        val found = linkedSetOf<String>()
        val sources = mutableListOf<String>()
        packages.apkFilesOf(packageName).forEach { apk ->
            runCatching {
                java.util.zip.ZipFile(apk).use { zip ->
                    zip.entries().asSequence().filter { XrStrings.isScanned(it.name) && it.size in 1..MAX_SCANNED_LIBRARY }.forEach { entry ->
                        sources += entry.name
                        runCatching { zip.getInputStream(entry).use { XrStrings.scan(it, found) } }
                    }
                }
            }
        }
        return XrStrings.text(sources, found)
    }

    /** The engine of the game and its settings (see [EngineSettings]), read from its APK. */
    private fun engineSettings(packageName: String): String {
        var engine: String? = null
        var version: String? = null
        var settings: List<String> = emptyList()
        packages.apkFilesOf(packageName).forEach { apk ->
            runCatching {
                java.util.zip.ZipFile(apk).use { zip ->
                    zip.getEntry(EngineSettings.DATA_FILE)?.let { entry ->
                        engine = "Unity"
                        val head = zip.getInputStream(entry).use { it.readUpTo(EngineSettings.HEAD_BYTES) }
                        version = version ?: EngineSettings.unityVersion(head)
                    }
                    zip.getEntry(EngineSettings.BOOT_CONFIG)?.takeIf { it.size in 1..EngineSettings.MAX_CONFIG_BYTES }?.let { entry ->
                        settings = EngineSettings.bootConfig(zip.getInputStream(entry).use { String(it.readBytes(), Charsets.UTF_8) })
                    }
                    if (engine == null && (zip.getEntry("lib/arm64-v8a/libUnreal.so") != null || zip.getEntry("lib/arm64-v8a/libUE4.so") != null)) engine = "Unreal"
                }
            }
        }
        return EngineSettings.text(engine, version, settings)
    }

    /** Which GamePort pieces the game carries (names and sizes only: nothing from the account file). */
    private fun patchFacts(packageName: String): String = buildString {
        val wanted = listOf(
            "lib/arm64-v8a/libsteamclient.so", "lib/arm64-v8a/libXrApiLayer_gameport.so",
            "assets/openxr/1/api_layers/implicit.d/XrApiLayer_gameport.json", "assets/gameport/steam.cfg",
        )
        packages.apkFilesOf(packageName).forEach { apk ->
            runCatching {
                java.util.zip.ZipFile(apk).use { zip ->
                    wanted.forEach { name -> appendLine("$name: ${zip.getEntry(name)?.size?.let { "$it bytes" } ?: "absent"}") }
                    val hook = zip.entries().asSequence().firstOrNull { it.name.matches(Regex("classes\\d*\\.dex")) && it.size < 3_000_000 &&
                        zip.getInputStream(it).use { s -> String(s.readBytes(), Charsets.ISO_8859_1).contains("Lapp/gameport/hook/GamePortHookProvider;") } }
                    appendLine("hook dex: ${hook?.name ?: "absent"}")
                }
            }
        }
        val meta = runCatching { context.packageManager.getApplicationInfo(packageName, PackageManager.GET_META_DATA).metaData }.getOrNull()
        meta?.keySet()?.filter { it.startsWith("app.gameport") }?.sorted()?.forEach { appendLine("$it = ${meta.get(it)}") }
    }

    private fun components(packageName: String): String = buildString {
        val flags = PackageManager.GET_ACTIVITIES or PackageManager.GET_SERVICES or PackageManager.GET_PROVIDERS or PackageManager.GET_RECEIVERS
        val info = runCatching { context.packageManager.getPackageInfo(packageName, flags) }.getOrNull() ?: return "(not readable)"
        appendLine("activities:"); info.activities?.forEach { appendLine("  ${it.name} exported=${it.exported} launchMode=${it.launchMode} orientation=${it.screenOrientation}") }
        appendLine("services:"); info.services?.forEach { appendLine("  ${it.name} exported=${it.exported}") }
        appendLine("providers:"); info.providers?.forEach { appendLine("  ${it.name} authority=${it.authority}") }
        appendLine("receivers:"); info.receivers?.forEach { appendLine("  ${it.name} exported=${it.exported}") }
    }

    private fun launchFacts(packageName: String): String = buildString {
        appendLine("How GamePort starts the game: ${packages.launchIntent(packageName, immersive = true)}")
        appendLine("How the game's first screen was started the last time it ran:")
        append(store.text(packageName, "launch.txt").ifBlank { "  (not recorded: the game has not run with the current patch)\n" })
    }

    private fun gameportVersion(): String = runCatching {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        "${info.versionName} (${info.longVersionCode})"
    }.getOrDefault("unknown")

    private companion object {
        const val MIB = 1024L * 1024L

        /** What the relay accepts (see its README): a report is sent only when it fits. */
        const val MAX_SENT_BYTES = 2_000_000
        const val MAX_APK_ENTRIES = 6000
        const val MAX_SCANNED_LIBRARY = 200L * 1024 * 1024
        val README = """
            GamePort problem report
            -----------------------
            Made on the player's device to help find why one game does not work. Nothing was sent anywhere:
            the player chose to share this file.

            description.txt       what the player wrote about the problem, when they did (optional); the symptoms they ticked are in report.json (player.symptoms)
            diagnosis.txt         what the files show at once (the hook ran, the OpenXR loader and layer loaded, the expansion files, the controllers the game asked for, how the last runs ended) and how old the data is
            report.json           versions of GamePort, the game and the patch; the launch arguments of the last run and where they came from; the connection to Steam; why a report is suggested; how it was made (report.trigger: the answer to the window after a game, the game's page, a failed install)
            device.txt            the device, its system, storage, memory, VR features
            settings.txt          the player's choices for this game (seated mode, height, launch arguments, controller mapping), the save sync state
            performance.txt       the runtime's frame rate, CPU and GPU lines from the last minutes of play
            network.txt           how much data the game received and sent over time (tells whether a transfer moves)
            threads.txt           what each thread of the game was doing 8, 20 and 45 s after its start (waiting or working)
            diag-*.txt            diagnostics from inside the game: when its screens came and went (lifecycle), whether it can write where it keeps its data (storage),
                                  the state of the network and whether the servers online games use can be reached (network-state, reach), what its threads were doing (stacks), and at the moment the process ended, the thread that asked for it first (exit)
            files.txt             the game's APK and expansion files (names and sizes)
            apk-contents.txt      the native libraries and the engine's key files inside the game's APK, and one line per folder for the rest (files and bytes)
            libraries.txt         only when the player chose to send the game's libraries: each one that is in the libraries/ folder, with its size and its SHA-256, and the ones left out
            steam-interfaces.txt  the Steam interface versions the game's libraries ask for, and the ones GamePort's stand-in does not offer
            patch.txt             which GamePort pieces the game carries (shim, OpenXR layer, hook)
            engine-settings.txt   the game's engine (Unity with its version, or Unreal) and the text of its boot.config: the engine's graphics and XR settings
            manifest.txt          the permissions and metadata the game declares
            components.txt        the game's screens, services, providers, receivers
            launch.txt            how the game is started
            loaded-libraries.txt  the files the game process really loaded (which OpenXR runtime, the shim...)
            missing-native.txt    the functions, libraries and symbols the game asked for and did not find, each once with how many times: what a stand-in library would have to answer
            log-digest.txt        what the whole log of the run says, counted on every line: the steps and when they came, the OpenXR session states, the frame rate, the sign-in problems,
                                  the exceptions with how many times, the lines that repeat the most, the memory of the game over time
            actions.txt           what each action of the game answered while it ran (how many reads, how many active, how often the value changed, the controls bound), to tell which button does what
            controller-tables.txt every controller table the game gave (all its interaction profiles, whatever controllers they are for), whole: each path bound with its hand,
                                  control and part, the type of each action and how the control is read (a value read as on or off, a float, a stick), the thresholds the game gave,
                                  its action set, what the runtime answered, how a profile the runtime does not name was told (and how surely), and why each table was used or not;
                                  where the layer put each control on this device. A cut, if any, is said in a line "truncated" with what is missing
            controller-usage.txt  what the game's controls did while it ran: for each action read, how often, whether a control answered it, how often it moved away from rest and
                                  was pressed; the poses and whether the runtime gave them a place; the vibrations; the controls the runtime really binds to each action; the
                                  controllers in use over time
            previous-run-controller-*.txt  the same two files for the run before the last one, when it left them
            xr-strings.txt        the OpenXR profiles, input paths and controller key names written in the game's engine (its library, or Unity's metadata): which controllers it knows
            steam-calls.txt       the calls the game made to Steam through GamePort's stand-in, in the order each was first made, with how many times and when (counted over the whole run, no value kept):
                                  tells at once whether the game asked for a ticket, for which service, and what it never asked
            game-log-start.txt    the first lines of the game's system log (its start); a line repeated many times is kept 40 times, the others are only counted in log-digest.txt
            game-log.txt          the latest lines of the game's system log (same rule)
            previous-run-log-*.txt the same for the run before the last one, when there was one
            previous-run-logcat.txt  the game's own system log of the run before the last one, kept on disk by the hook: the start in full, then the end of the run (a long run lacks its middle).
                                  It explains a game the system ended before it could say anything. Handed over by the last run, so it exists from the second launch of a game
            previous-run-blackbox.txt  what the run before the last one kept in the game's own folder, which does not depend on GamePort being there: a line every two seconds
                                  (the hand-overs to GamePort that worked or failed, the lines of the system log read, the threads and what they wait in) and a line "GAP" for each
                                  stretch where the process did not run. Handed over by the last run, so it exists from the second launch of a game
            previous-run-log-digest.txt, previous-run-performance.txt  the same files for the run before the last one
            hook-calls.txt        every call of the game to GamePort, one line each (the time, the moment in the run, the process, the kind of call, how it ended and how big): tells
                                  until when the game reached GamePort, and which process each file of the report comes from
            expansion-files.txt   the naming rule of the expansion files, as GamePort and the hook in the game each ran it last: the engine sheet read from the APK, the version
                                  codes, the plan of the build, the files seen with their sizes, the pairing of the APK and the files, each operation with its reason and how sure
                                  the rule is, what is missing; then what the game wrote about its files (mounted, not found, or its downloader started)
            engine-logs.txt       log files the game's engine wrote in the game's folders, when there are some
            last-exits.txt        how the last runs ended, as Android recorded it
            crash-summary.txt     the last native crash in words: the signal, the address that faulted, the thread that crashed and the top of its call stack
                                  (a crash from before the last launch is marked as such; the raw crash dump is never attached, as it holds a copy of memory)
            install.txt           for a failed install: the error, the download folder and what its APKs say about themselves
            events.txt            what GamePort did for this game: download (and what it held besides the APK), patch, install and their errors, each line with the version of GamePort
            gameport-log.txt      GamePort's own warnings, errors and messages about this game, from a little before the last launch
            gameport-exits.txt    how GamePort's own process ended lately, as Android recorded it (a headset stops GamePort while a game runs)

            Account numbers, tickets and keys, e-mail addresses, network addresses and the account's display name are removed from every text file.
        """.trimIndent() + "\n"
    }
}
