package com.droiddeck.launcher.companion

import android.content.Context
import android.util.AtomicFile
import androidx.compose.runtime.mutableIntStateOf
import com.droiddeck.launcher.runtime.LinuxRuntime
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.util.zip.ZipInputStream

/** Installed companion packages, which game each one is on for, and the launch changes the game wrapper applies. */
object CompanionStore {
    private const val DIR = "companions"
    private const val PACKAGES = "packages"
    private const val PREFS = "companions"
    private const val GUEST_FILE = "root/.config/droiddeck/companions.json"
    const val MAX_BYTES = 64L * 1024 * 1024
    const val MAX_ENTRIES = 4000

    data class Installed(val manifest: CompanionManifest, val dir: File) {
        val page: File get() = File(dir, manifest.page)
    }

    /** Held by every change to packages, their game files and the published launch changes; the UI and agent both make them. */
    private val lock = Any()

    /** Token reads happen while a page composes, so they must not wait behind installs and downloads holding [lock]. */
    private val tokenLock = Any()

    /** Bumped whenever packages or their game choices change, so open pages reload. */
    val revision = mutableIntStateOf(0)

    fun root(context: Context) = File(context.filesDir, DIR)
    private fun packagesDir(context: Context) = File(root(context), PACKAGES)

    fun installed(context: Context): List<Installed> =
        packagesDir(context).listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") }?.mapNotNull { dir ->
            runCatching { Installed(CompanionManifest.parse(File(dir, CompanionManifest.FILE).readText()), dir) }.getOrNull()
        }?.sortedBy { it.manifest.name.lowercase() }.orEmpty()

    fun get(context: Context, id: String): Installed? = installed(context).firstOrNull { it.manifest.id == id }

    fun forGame(context: Context, appId: Long): List<Installed> = installed(context).filter { appId in it.manifest.steamApps }

    fun enabledId(context: Context, appId: Long): String? = prefs(context).getString("app.$appId", null)

    fun enabledFor(context: Context, appId: Long): Installed? = enabledId(context, appId)?.let { get(context, it) }

    fun enabledGames(context: Context): Map<Long, String> = prefs(context).all.mapNotNull { (key, value) ->
        key.removePrefix("app.").takeIf { key.startsWith("app.") }?.toLongOrNull()?.let { it to value as String }
    }.toMap()

    /** The secret a token link expects as the mod's first line; the game gets it in its environment. */
    fun token(context: Context, manifest: CompanionManifest): String? {
        if (manifest.link?.token != true) return null
        return synchronized(tokenLock) {
            val prefs = prefs(context)
            prefs.getString("token.${manifest.id}", null) ?: ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
                .joinToString("") { "%02x".format(it) }
                .also { prefs.edit().putString("token.${manifest.id}", it).commit() }
        }
    }

    /** Whether [appId] has a package on, game files from one, or launch changes still published, as after a failed turn-off. */
    fun needsCleanup(context: Context, appId: Long): Boolean =
        enabledId(context, appId) != null || CompanionGameFiles.hasRecord(context, appId) || hasPublishedLaunch(context, appId)

    private fun hasPublishedLaunch(context: Context, appId: Long): Boolean =
        runCatching { JSONObject(File(LinuxRuntime.rootDir(context), GUEST_FILE).readText()).getJSONObject("games").has(appId.toString()) }
            .getOrDefault(false)

    /** The catalog hash [id] was installed from, or null when it was imported from a file. */
    fun catalogSha(context: Context, id: String): String? = prefs(context).getString("catalog.$id", null)

    /** The saved choice and files changed, but the guest launch configuration did not publish. */
    internal class LaunchPublishException(cause: Exception, val affectsLaunch: Boolean) : IllegalStateException(cause.message, cause)

    /** Installation failed after removing the previous package's launch configuration or game files. */
    internal class PackageApplyException(cause: Exception, val staleLaunch: Boolean) : IllegalStateException(cause.message, cause)

    /** Turns [id] on for [appId], or every package off with null, and installs or removes its game files. */
    fun setEnabled(
        context: Context, appId: Long, id: String?, beforePublish: (Boolean) -> Unit = {}, afterFilesApplied: () -> Unit = {},
    ): Unit = synchronized(lock) {
        val next = id?.let { requireNotNull(get(context, it)) { "No companion package '$it'" } }
        if (next != null) require(appId in next.manifest.steamApps) { "${next.manifest.name} is not made for app $appId" }
        val previousLaunch = hasPublishedLaunch(context, appId)
        val previousFiles = CompanionGameFiles.hasRecord(context, appId)
        val affectsLaunch = next?.manifest?.changesLaunch == true || previousLaunch
        CompanionGameFiles.remove(context, appId)
        prefs(context).edit().apply { if (next == null) remove("app.$appId") else putString("app.$appId", next.manifest.id) }.commit()
        var applicationError: Exception? = null
        var filesChangedOnFailure = false
        try {
            if (next != null) CompanionGameFiles.apply(context, next, appId)
            afterFilesApplied()
        } catch (error: Exception) {
            applicationError = error
            filesChangedOnFailure = runCatching { CompanionGameFiles.remove(context, appId) }.isFailure || previousFiles
            prefs(context).edit().remove("app.$appId").commit()
            if (filesChangedOnFailure) afterFilesApplied()
        }
        try {
            // A failed package never contributes launch settings. Only removal of the old settings matters.
            publishLaunch(context) { beforePublish(if (applicationError == null) affectsLaunch else previousLaunch) }
        } catch (error: Exception) {
            val failure = applicationError ?: throw LaunchPublishException(error, affectsLaunch)
            failure.addSuppressed(error)
            if (previousLaunch || filesChangedOnFailure) throw PackageApplyException(failure, staleLaunch = previousLaunch)
            throw failure
        } finally {
            revision.intValue++
        }
        applicationError?.let { error ->
            if (previousLaunch || filesChangedOnFailure) throw PackageApplyException(error, staleLaunch = false)
            throw error
        }
    }

    /**
     * Unpacks a `.ddcompanion` zip, replacing an older copy of the same package. Games it is on for get the new game files.
     * [expect] can reject the manifest before anything installed changes; [catalogSha] records a catalog install.
     */
    fun import(
        context: Context, input: InputStream, expect: (CompanionManifest) -> Unit = {}, catalogSha: String? = null,
    ): Installed = synchronized(lock) {
        val incoming = File(packagesDir(context), ".incoming-${System.nanoTime()}")
        try {
            unzip(input, incoming)
            val manifest = CompanionManifest.parse(File(incoming, CompanionManifest.FILE).readText())
            expect(manifest)
            require(File(incoming, manifest.page).isFile) { "The package has no ${manifest.page}" }
            for (copy in manifest.install.files) require(File(incoming, copy.from).exists()) { "The package has no ${copy.from}" }
            val games = enabledGames(context).filterValues { it == manifest.id }.keys
            for (game in games) checkNotNull(CompanionGameFiles.gameDir(context, game)) { "The storage of app $game is not available" }
            for (game in games) CompanionGameFiles.remove(context, game)
            val target = File(packagesDir(context), manifest.id)
            target.deleteRecursively()
            check(incoming.renameTo(target)) { "Could not store the package" }
            prefs(context).edit().apply {
                if (catalogSha == null) remove("catalog.${manifest.id}") else putString("catalog.${manifest.id}", catalogSha)
            }.commit()
            val installed = Installed(manifest, target)
            for (game in games) {
                val applied = game in manifest.steamApps && runCatching { CompanionGameFiles.apply(context, installed, game) }
                    .onFailure { runCatching { CompanionGameFiles.remove(context, game) } }.isSuccess
                if (!applied) prefs(context).edit().remove("app.$game").commit()
            }
            publishLaunch(context)
            revision.intValue++
            installed
        } finally {
            incoming.deleteRecursively()
        }
    }

    fun remove(context: Context, id: String): Unit = synchronized(lock) {
        for ((game, pkg) in enabledGames(context)) if (pkg == id) setEnabled(context, game, null)
        File(packagesDir(context), id).takeIf { CompanionManifest.relative(id, "id") == id }?.deleteRecursively()
        prefs(context).edit().remove("catalog.$id").commit()
        revision.intValue++
    }

    /**
     * Extracts [input] into [target]. A package zipped with its folder (as GitHub's source archives are) has that one
     * top folder dropped, so `companion.json` always ends up at the root.
     */
    internal fun unzip(input: InputStream, target: File) {
        check(target.mkdirs() || target.isDirectory)
        val canonical = target.canonicalFile
        var total = 0L
        var count = 0
        ZipInputStream(input.buffered()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                require(++count <= MAX_ENTRIES) { "The package has too many files" }
                // Zips made by some Windows tools separate folders with backslashes, folder entries included.
                val raw = entry.name.replace('\\', '/')
                if (raw.endsWith('/')) continue
                val name = CompanionManifest.relative(raw, "zip entry")
                val out = File(canonical, name).canonicalFile
                require(out.path.startsWith(canonical.path + File.separator)) { "zip entry ${entry.name} leaves the package" }
                out.parentFile!!.mkdirs()
                out.outputStream().use { sink ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = zip.read(buffer)
                        if (n < 0) break
                        total += n
                        require(total <= MAX_BYTES) { "The package is larger than ${MAX_BYTES / (1024 * 1024)} MiB" }
                        sink.write(buffer, 0, n)
                    }
                }
            }
        }
        if (!File(target, CompanionManifest.FILE).isFile) {
            val only = target.listFiles()?.singleOrNull()?.takeIf { it.isDirectory && File(it, CompanionManifest.FILE).isFile }
                ?: throw IllegalArgumentException("The package has no ${CompanionManifest.FILE}")
            val lifted = File(target.parentFile, target.name + ".lift")
            check(only.renameTo(lifted) && target.delete() && lifted.renameTo(target)) { "Could not unpack the package" }
        }
    }

    /** Writes the exe, argument and environment changes of every enabled package where the guest's game wrapper reads them. */
    fun publishLaunch(context: Context, beforeCommit: () -> Unit = {}) {
        val games = JSONObject()
        for ((appId, id) in enabledGames(context)) {
            val pkg = get(context, id) ?: continue
            if (pkg.manifest.changesLaunch) games.put(appId.toString(), pkg.manifest.launchJson(token(context, pkg.manifest)))
        }
        val file = File(LinuxRuntime.rootDir(context), GUEST_FILE)
        check(file.parentFile!!.isDirectory || file.parentFile!!.mkdirs())
        val atomic = AtomicFile(file)
        val out = atomic.startWrite()
        try {
            out.write(JSONObject().put("version", 1).put("games", games).toString().toByteArray(Charsets.UTF_8))
            beforeCommit()
            atomic.finishWrite(out)
        } catch (error: Exception) {
            atomic.failWrite(out)
            throw error
        }
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
