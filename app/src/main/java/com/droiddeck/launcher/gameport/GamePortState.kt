package com.droiddeck.launcher.gameport

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.droiddeck.launcher.R
import com.droiddeck.launcher.ports.PortApk
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreAccounts
import com.droiddeck.launcher.stores.StoresState
import com.droiddeck.launcher.stores.download.DownloadEntry
import com.droiddeck.launcher.stores.download.DownloadQueue
import com.droiddeck.launcher.stores.download.DownloadStage
import com.droiddeck.launcher.stores.steam.SteamExportJob
import com.droiddeck.launcher.gameport.patch.PatchPlan
import com.droiddeck.launcher.gameport.patch.PatchRequest
import com.droiddeck.launcher.update.SelfInstaller
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

// The GamePort tab: Android builds of the Steam games the player owns, downloaded from Steam's own depots and installed
// as apps of their own. Downloads run in the Downloads queue as Steam rows whose origin is "gameport:<app id>".
object GamePortState {
    private const val TAG = "GamePortState"
    private val main = Handler(Looper.getMainLooper())

    var games by mutableStateOf<List<GamePortCatalog.Game>>(emptyList())
        private set
    var loaded by mutableStateOf(false)
        private set
    var failed by mutableStateOf(false)
        private set
    // Package of each game installed from here, by Steam app id.
    val installed = mutableStateMapOf<Int, String>()
    val errors = mutableStateMapOf<Int, String>()
    // Games the player chose to install with the Steamworks stand-in. Off unless asked: the one game tried with it quit at once.
    val patched = mutableStateMapOf<Int, Boolean>()

    private fun prefs(context: Context) = context.getSharedPreferences("gameport", Context.MODE_PRIVATE)

    fun patchEnabled(appId: Int) = patched[appId] == true

    fun setPatch(context: Context, appId: Int, on: Boolean) {
        if (on) patched[appId] = true else patched.remove(appId)
        prefs(context).edit().putStringSet("patched", patched.keys.map { it.toString() }.toSet()).apply()
    }

    fun jobId(appId: Int) = "gameport-$appId"
    fun origin(appId: Int) = "gameport:$appId"
    fun entry(appId: Int): DownloadEntry? = StoresState.download("${Store.STEAM.id}:${jobId(appId)}")
    fun active(appId: Int): DownloadEntry? = entry(appId)?.takeIf { it.isActive }

    fun signedIn(): Boolean = StoresState.isSignedIn(Store.STEAM)

    // The Steam app ids of the signed-in account's library; null until Steam's list has been read.
    fun ownedIds(): Set<Int>? = StoresState.library[Store.STEAM]?.mapNotNull { it.id.toIntOrNull() }?.toSet()

    fun refresh(context: Context, force: Boolean = false) {
        val app = context.applicationContext
        if (signedIn()) StoresState.loadLibrary(app, Store.STEAM)
        prefs(app).getStringSet("patched", emptySet()).orEmpty().mapNotNull { it.toIntOrNull() }.forEach { patched[it] = true }
        Thread({
            val offline = GamePortCatalog.load(app, offline = true)
            if (offline.isNotEmpty() && games.isEmpty()) main.post { games = offline; loaded = true }
            val list = runCatching { GamePortCatalog.load(app, force) }.onFailure { Log.w(TAG, "load: $it") }.getOrDefault(emptyList())
            val have = readInstalled(app, list)
            main.post {
                if (list.isNotEmpty()) games = list
                failed = list.isEmpty() && games.isEmpty()
                loaded = true
                installed.clear()
                installed.putAll(have)
            }
        }, "gameport-load").start()
    }

    fun refreshInstalled(context: Context) {
        val app = context.applicationContext
        Thread({
            val have = readInstalled(app, games)
            main.post { installed.clear(); installed.putAll(have) }
        }, "gameport-installed").start()
    }

    // The catalog's "updated" date of the build installed from here, kept beside the package record.
    private fun builtFile(context: Context, appId: Int) = File(recordsDir(context), "$appId.built")

    fun built(context: Context, appId: Int): String? = builtFile(context, appId).takeIf { it.isFile }?.readText()?.trim()?.takeIf { it.isNotEmpty() }

    // Steam published a build after the one installed. A game installed before this was recorded is not offered one.
    internal fun updateAvailable(installedBuild: String?, catalogUpdated: String): Boolean =
        installedBuild != null && catalogUpdated.isNotBlank() && catalogUpdated > installedBuild

    private fun recordsDir(context: Context) = File(context.filesDir, "gameport/installed").apply { mkdirs() }
    private fun record(context: Context, appId: Int) = File(recordsDir(context), appId.toString())

    val builds = mutableStateMapOf<Int, String>()

    private fun readInstalled(context: Context, list: List<GamePortCatalog.Game>): Map<Int, String> {
        val out = HashMap<Int, String>()
        val pm = context.packageManager
        for (game in list) {
            val pkg = record(context, game.appId).takeIf { it.isFile }?.readText()?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            if (runCatching { pm.getPackageInfo(pkg, 0) }.isSuccess) {
                out[game.appId] = pkg
                built(context, game.appId)?.let { b -> main.post { builds[game.appId] = b } }
            }
        }
        return out
    }

    // Where a download is staged: the app's folder on the volume with the most room. Android keeps a second copy of the
    // APK while it installs, so a nearly full internal storage cannot take both. Expansion files move to Android/obb
    // afterwards (a rename on the same volume, a copy otherwise).
    private fun staging(context: Context, appId: Int): File {
        val base = context.getExternalFilesDirs(null).filterNotNull().maxByOrNull { it.usableSpace } ?: context.filesDir
        return File(base, "gameport/$appId")
    }

    fun install(context: Context, game: GamePortCatalog.Game) {
        val app = context.applicationContext
        errors.remove(game.appId)
        if (!SelfInstaller.canInstall(app)) {
            errors[game.appId] = app.getString(R.string.ports_allow_installs)
            runCatching { app.startActivity(SelfInstaller.permissionIntent(app).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            return
        }
        DownloadQueue.enqueue(app, DownloadEntry(
            store = Store.STEAM, id = jobId(game.appId), name = game.name, cover = game.cover,
            bytesTotal = game.downloadBytes, origin = origin(game.appId),
        )) { InstallJob(app, game) }
    }

    fun cancel(context: Context, appId: Int) {
        entry(appId)?.let { DownloadQueue.cancel(context.applicationContext, it.key) }
    }

    fun launch(context: Context, appId: Int): Boolean = installed[appId]?.let { PortApk.launch(context, it) } ?: false

    fun uninstall(context: Context, appId: Int) {
        installed[appId]?.let { PortApk.uninstall(context, it) }
    }

    fun forget(context: Context, appId: Int) {
        record(context, appId).delete()
        builtFile(context, appId).delete()
        installed.remove(appId)
    }

    private fun fail(appId: Int, message: String): Nothing {
        main.post { errors[appId] = message }
        throw IllegalStateException(message)
    }

    private class InstallJob(private val app: Context, private val game: GamePortCatalog.Game) : DownloadQueue.DownloadJob {
        private val stop = AtomicBoolean(false)
        private val export = SteamExportJob(app, game.appId, "android", "public", staging(app, game.appId))

        override fun run(handle: DownloadQueue.JobHandle): String? {
            handle.interruptible(true)
            val dir = staging(app, game.appId)
            val result = try {
                export.run(handle)
            } catch (e: Exception) {
                fail(game.appId, e.message ?: e.toString())
            } ?: return null
            if (stop.get() || handle.isCancelled) return null

            handle.stage(DownloadStage.VERIFY)
            val apks = findApks(dir)
            if (apks.isEmpty()) fail(game.appId, app.getString(R.string.gameport_no_apk))
            val info = app.packageManager.getPackageArchiveInfo(apks.first().path, 0)
                ?: fail(game.appId, app.getString(R.string.ports_apk_unreadable))
            val pkg = info.packageName
            val abis = apks.flatMap { PortApk.apkAbis(it) }.toSet()
            if (!PortApk.fits(abis, Build.SUPPORTED_ABIS.toList())) {
                fail(game.appId, app.getString(R.string.ports_apk_wrong_cpu, abis.sorted().joinToString(", "), Build.SUPPORTED_ABIS.joinToString(", ")))
            }

            val installable = patched(handle, dir, apks)
            handle.stage(DownloadStage.INSTALL, app.getString(R.string.ports_waiting_android))
            handle.interruptible(false)
            val session = try {
                submit(app, installable, pkg, record(app, game.appId), versionCode(info))
            } catch (e: Exception) {
                fail(game.appId, e.message ?: e.toString())
            }
            val answer = PortApk.awaitResult(session, 15 * 60_000L) { stop.get() || handle.isCancelled }
            if (answer == null) {
                PortApk.abandon(app, session)
                if (stop.get() || handle.isCancelled) return null
                fail(game.appId, app.getString(R.string.ports_no_answer))
            }
            if (answer.status != PackageInstaller.STATUS_SUCCESS) fail(game.appId, answer.message ?: app.getString(R.string.ports_download_failed))

            runCatching { builtFile(app, game.appId).writeText(game.updated) }
            val moved = placeExpansionFiles(dir, pkg)
            if (moved != null) main.post { errors[game.appId] = moved }
            dir.deleteRecursively()
            main.post { refreshInstalled(app) }
            return pkg
        }

        override fun cancel(deleteFiles: Boolean) {
            stop.set(true)
            export.cancel(deleteFiles)
        }

        // The APKs with the Steamworks stand-in, signed on this device. When that fails the originals are installed: many games run without it.
        private fun patched(handle: DownloadQueue.JobHandle, dir: File, apks: List<File>): List<File> {
            if (!patchEnabled(game.appId)) return apks
            handle.stage(DownloadStage.VERIFY, app.getString(R.string.gameport_patching))
            val account = StoreAccounts.read(app, Store.STEAM)
            val steamId = account?.optString("steam_id").orEmpty()
            if (steamId.isEmpty()) return apks
            val request = PatchRequest(
                owner = app.packageName,
                steamAppId = game.appId,
                steamId = steamId.toLongOrNull() ?: return apks,
                personaName = account?.optString("display_name").orEmpty(),
                plan = PatchPlan.flat,
                gameName = game.name,
                hasExpansionFiles = dir.walkTopDown().any { it.isFile && it.name.endsWith(".obb", ignoreCase = true) },
            )
            return runCatching {
                apks.mapIndexed { i, apk ->
                    File(dir, "patched-${apk.name}").also { if (i == 0) GamePortPatch.patch(app, apk, it, request) else GamePortPatch.resign(app, apk, it) }
                }
            }.onFailure { handle.log("gameport: patching failed: $it") }.getOrDefault(apks)
        }

        // An APK lists files next to it; the biggest is taken as the base when several are there.
        private fun findApks(dir: File): List<File> =
            dir.walkTopDown().maxDepth(3).filter { it.isFile && it.name.endsWith(".apk", ignoreCase = true) && !it.name.startsWith("patched-") }
                .sortedByDescending { it.length() }.toList()

        // The games that need them keep their expansion files in Android/obb/<package>. Android 11 and later lets only the
        // app that installed a package write there.
        private fun placeExpansionFiles(dir: File, pkg: String): String? {
            val obbs = dir.walkTopDown().filter { it.isFile && it.name.endsWith(".obb", ignoreCase = true) }.toList()
            if (obbs.isEmpty()) return null
            val target = File(Environment.getExternalStorageDirectory(), "Android/obb/$pkg")
            val failed = obbs.filterNot { obb ->
                runCatching {
                    target.mkdirs()
                    val to = File(target, obb.name)
                    obb.renameTo(to) || run { obb.copyTo(to, overwrite = true); obb.delete(); true }
                }.getOrDefault(false)
            }
            return if (failed.isEmpty()) null else app.getString(R.string.gameport_obb_failed, failed.joinToString { it.name })
        }
    }

    @Suppress("DEPRECATION")
    private fun versionCode(info: android.content.pm.PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()

    // Android takes the base APK and any splits of one game in a single session.
    private fun submit(app: Context, apks: List<File>, pkg: String, record: File, versionCode: Long): Int {
        val installer = app.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(pkg)
            setSize(apks.sumOf { it.length() })
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = installer.createSession(params)
        installer.openSession(id).use { session ->
            try {
                apks.forEachIndexed { i, file ->
                    file.inputStream().use { input ->
                        session.openWrite(if (i == 0) "base.apk" else "split$i.apk", 0, file.length()).use { out ->
                            input.copyTo(out, 1 shl 16)
                            session.fsync(out)
                        }
                    }
                }
            } catch (e: Exception) {
                runCatching { session.abandon() }
                throw e
            }
            PortApk.track(id, pkg, record, "gameport\ngameport\n$versionCode\n")
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            val status = Intent(PortApk.ACTION_STATUS).setPackage(app.packageName)
            session.commit(PendingIntent.getBroadcast(app, id, status, flags).intentSender)
        }
        return id
    }
}
