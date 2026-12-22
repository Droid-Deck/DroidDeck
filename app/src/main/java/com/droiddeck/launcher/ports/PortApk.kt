package com.droiddeck.launcher.ports

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import com.droiddeck.launcher.R
import com.droiddeck.launcher.update.SelfInstaller
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipFile

// Installs a port's APK through PackageInstaller. Android shows its own confirmation; DroidDeck only checks that the
// file is the app the catalog names (package and signer) and that it has code for this device's CPU.
object PortApk {
    const val ACTION_STATUS = "com.droiddeck.launcher.ports.INSTALL_STATUS"
    private const val RECORDS = "ports-apk"
    private const val INCOMPATIBLE = "incompatible"

    @Volatile var onChanged: () -> Unit = {}
    @Volatile var onFailed: (pkg: String, message: String) -> Unit = { _, _ -> }
    // What each install session will be once Android confirms it: the record is written only on success, so a
    // cancelled or failed update keeps the old one and stays offered.
    private class Pending(val pkg: String, val portRecord: File, val record: String)
    private val sessions = ConcurrentHashMap<Int, Pending>()
    private val PACKAGE = Regex("[A-Za-z][\\w]*(?:\\.[A-Za-z][\\w]*)+")

    // OK: signed by a key a fork lists, or (for forks that list none) installed by DroidDeck itself, which is
    // Recompa's rule; only these are updated. UNVERIFIED: a fork with no listed key, installed elsewhere. OLD_KEY: a key
    // the fork used before, so the new release needs an uninstall first. UNKNOWN_SIGNER: someone else's build.
    enum class Trust { OK, UNVERIFIED, OLD_KEY, UNKNOWN_SIGNER }

    class Installed(val pkg: String, val version: String?, val tag: String?, val repo: String?, val trust: Trust = Trust.OK)

    private fun dir(context: Context) = File(context.filesDir, RECORDS).apply { mkdirs() }
    private fun record(context: Context, pkg: String): File {
        require(PACKAGE.matches(pkg)) { "not a package name: $pkg" }
        return File(dir(context), pkg)
    }

    // Decomp Buddy does not always name the package, so the one an install turned out to be is kept per port.
    private fun portRecord(context: Context, port: PortCatalog.Port) = File(dir(context), "port." + port.id.replace(Regex("[^A-Za-z0-9._-]"), "_"))

    fun incompatible(context: Context): Set<String> =
        File(dir(context), INCOMPATIBLE).takeIf { it.isFile }?.readLines()?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet().orEmpty()

    private fun markIncompatible(context: Context, pkg: String) {
        File(dir(context), INCOMPATIBLE).writeText((incompatible(context) + pkg).joinToString("\n"))
    }

    // The CPUs an APK has native code for, from its lib/<abi>/ folders; empty when it has none (Java only).
    internal fun apkAbis(apk: File): Set<String> = runCatching {
        ZipFile(apk).use { zip ->
            zip.entries().asSequence().map { it.name }.filter { it.startsWith("lib/") }
                .mapNotNull { it.split('/').getOrNull(1)?.takeIf { a -> a.isNotEmpty() } }.toSet()
        }
    }.getOrDefault(emptySet())

    internal fun fits(abis: Set<String>, device: List<String>): Boolean = abis.isEmpty() || abis.any { it in device }

    // A port's installed app: any of its packages present on the device. Its release is the one DroidDeck recorded
    // installing, else the release whose sha256 matches the installed APK, else the one whose tag reads as its
    // version name. This is how Recompa places installs it has no record of (core/install/InstalledRelease.kt).
    fun installed(context: Context, port: PortCatalog.Port): Installed? = installedAll(context, port).firstOrNull()

    // Every build of [port] on the device (forks with their own package can sit side by side), the one DroidDeck last
    // installed first.
    fun installedAll(context: Context, port: PortCatalog.Port): List<Installed> = scanInstalled(context, port).installed

    internal data class InstalledScan(val installed: List<Installed>, val packageConflicts: Set<String>)

    // Unrelated ports can share Unity's placeholder package name.
    internal fun isPackageConflict(pkg: String, trust: Trust): Boolean =
        pkg == "com.company.game" && trust == Trust.UNKNOWN_SIGNER

    internal fun hasPackageConflict(conflicts: Set<String>, pkg: String?): Boolean = pkg != null && pkg in conflicts

    internal fun scanInstalled(context: Context, port: PortCatalog.Port): InstalledScan {
        val out = mutableListOf<Installed>()
        val conflicts = mutableSetOf<String>()
        val pm = context.packageManager
        val known = portRecord(context, port).takeIf { it.isFile }?.readText()?.trim()?.takeIf { it.isNotEmpty() }
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else @Suppress("DEPRECATION") PackageManager.GET_SIGNATURES
        // The package DroidDeck last installed for this port first: another fork's may still be installed beside it.
        for (pkg in (listOfNotNull(known) + port.packages).distinct().filter { PACKAGE.matches(it) }) {
            val info = runCatching { pm.getPackageInfo(pkg, flags) }.getOrNull() ?: continue
            val signers = runCatching { SelfInstaller.archiveSignerDigests(info).map { it.lowercase() } }.getOrDefault(emptyList())
            // A record describes the APK DroidDeck installed; once the app is replaced from elsewhere it no longer applies.
            val lines = runCatching { record(context, pkg) }.getOrNull()?.takeIf { it.isFile }?.readLines().orEmpty()
                .takeIf { it.getOrNull(2)?.toLongOrNull() == versionCode(info) && it.getOrNull(3)?.toLongOrNull() == info.lastUpdateTime }
                .orEmpty()
            val recorded = lines.getOrNull(0)?.takeIf { it.isNotEmpty() }
            val repo = lines.getOrNull(1)?.takeIf { it.isNotEmpty() }
            val forks = port.apks.filter { it.pkg == null || it.pkg == pkg }.ifEmpty { port.apks }
            val owner = owner(forks, signers, repo, recorded != null)
            val trust = trust(owner, forks, pkg, signers)
            if (isPackageConflict(pkg, trust)) {
                conflicts += pkg
                continue
            }
            val apk = owner ?: forks.firstOrNull { it.repo == repo } ?: forks.first()
            // A saved tag names a release of the repo that recorded it; another fork sharing the package is identified afresh.
            val tag = recorded?.takeIf { apk.repo == repo } ?: identify(context, info.applicationInfo?.sourceDir, info.versionName, apk)
            out += Installed(pkg, info.versionName, tag, owner?.repo ?: repo, trust)
        }
        return InstalledScan(out, conflicts)
    }

    @Suppress("DEPRECATION")
    private fun versionCode(info: android.content.pm.PackageInfo): Long = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()

    // The fork an install belongs to: one whose listed key signed it (the recorded repo first, as forks can share a key),
    // else, for forks that list no key, the one DroidDeck recorded installing.
    internal fun owner(forks: List<PortCatalog.Apk>, signers: List<String>, recordedRepo: String?, recorded: Boolean): PortCatalog.Apk? {
        val signed = forks.filter { f -> f.signers.isNotEmpty() && signers.any { it in f.signers } }
        signed.firstOrNull { it.repo == recordedRepo }?.let { return it }
        signed.firstOrNull()?.let { return it }
        return if (recorded) forks.firstOrNull { it.repo == recordedRepo && it.signers.isEmpty() } else null
    }

    internal fun trust(owner: PortCatalog.Apk?, forks: List<PortCatalog.Apk>, pkg: String, signers: List<String>): Trust = when {
        owner != null -> Trust.OK
        forks.any { f -> f.formerLines.any { (it.pkg == null || it.pkg == pkg) && it.signer != null && it.signer in signers } } -> Trust.OLD_KEY
        forks.all { it.signers.isEmpty() } -> Trust.UNVERIFIED
        else -> Trust.UNKNOWN_SIGNER
    }

    internal fun normalize(version: String): String = version.trim().lowercase().removePrefix("version").trim().removePrefix("v").trim()

    internal fun tagFor(apk: PortCatalog.Apk, sha256: String?, versionName: String?): String? {
        sha256?.let { apk.knownTags[it.lowercase()] }?.let { return it }
        val version = versionName?.let(::normalize)?.takeIf { it.isNotEmpty() } ?: return null
        return (apk.tags.ifEmpty { listOf(apk.tag) }).firstOrNull { normalize(it) == version }
    }

    private fun identify(context: Context, sourceDir: String?, versionName: String?, apk: PortCatalog.Apk): String? {
        val sha = if (apk.knownTags.isEmpty()) null else sourceDir?.let { hashOf(context, File(it)) }
        return tagFor(apk, sha, versionName)
    }

    // Hashing an installed APK is slow, so each answer is kept until its path, size or modified time changes.
    private fun hashOf(context: Context, file: File): String? {
        val cache = File(dir(context), "hashes.json")
        val json = runCatching { org.json.JSONObject(cache.readText()) }.getOrDefault(org.json.JSONObject())
        val key = "${file.path}|${file.length()}|${file.lastModified()}"
        json.optString(key).takeIf { it.isNotEmpty() }?.let { return it }
        val sha = runCatching { sha256(file) }.getOrNull() ?: return null
        json.put(key, sha)
        runCatching { cache.writeText(json.toString()) }
        return sha
    }

    internal fun sha256(file: File): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered(1 shl 16).use { input ->
            val buf = ByteArray(1 shl 16)
            while (true) { val n = input.read(buf); if (n < 0) break; md.update(buf, 0, n) }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    // The APK inside a release zip, for forks that ship one that way.
    internal fun unzipApk(zip: File, entry: Regex?, out: File, path: String? = null, sha256: String? = null): File {
        ZipFile(zip).use { z ->
            val apks = z.entries().asSequence().filter { !it.isDirectory && it.name.endsWith(".apk", ignoreCase = true) }.toList()
            val e = when {
                path != null -> z.getEntry(path)
                entry != null -> apks.firstOrNull { entry.containsMatchIn(it.name.substringAfterLast('/')) }
                else -> apks.firstOrNull()
            } ?: throw IOException("no matching APK in ${zip.name}")
            z.getInputStream(e).use { input -> out.outputStream().use { input.copyTo(it) } }
        }
        if (sha256 != null && !sha256.equals(sha256(out), ignoreCase = true)) {
            out.delete()
            throw IOException("the APK in ${zip.name} is not the one the catalog lists")
        }
        return out
    }

    // Runs on a worker thread. Returns why it cannot install, or null once Android has the session.
    fun install(context: Context, port: PortCatalog.Port, build: PortCatalog.Apk, apk: File, onSubmitted: (session: Int) -> Unit = {}): String? {
        val abis = apkAbis(apk)
        val device = Build.SUPPORTED_ABIS.toList()
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else @Suppress("DEPRECATION") PackageManager.GET_SIGNATURES
        val info = context.packageManager.getPackageArchiveInfo(apk.path, flags) ?: return context.getString(R.string.ports_apk_unreadable)
        val pkg = info.packageName
        if (!fits(abis, device)) {
            markIncompatible(context, pkg)
            return context.getString(R.string.ports_apk_wrong_cpu, abis.sorted().joinToString(", "), device.joinToString(", "))
        }
        if (build.pkg != null && pkg != build.pkg) return context.getString(R.string.ports_apk_mismatch, pkg)
        if (build.signers.isNotEmpty() && SelfInstaller.archiveSignerDigests(info).none { it.lowercase() in build.signers }) {
            return context.getString(R.string.ports_apk_signer)
        }
        if (!SelfInstaller.canInstall(context)) {
            runCatching { context.startActivity(SelfInstaller.permissionIntent(context).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            return context.getString(R.string.ports_allow_installs)
        }
        val pending = Pending(pkg, portRecord(context, port), "${build.tag}\n${build.repo}\n${versionCode(info)}\n")
        var submitted = -1
        SelfInstaller.install(context, apk, pkg, ACTION_STATUS) { id -> sessions[id] = pending; submitted = id }
        onSubmitted(submitted)
        return null
    }

    // How a port reads files DroidDeck leaves in shared storage. Scoped storage only shows an app another app's
    // non-media files through all-files access (or, for apps targeting Android 10 and older, the storage permission);
    // a port that imports through Android's file picker needs neither. Android does not tell other apps whether
    // all-files access was granted, so that case can only be offered, not checked.
    enum class StorageAccess { ALL_FILES, STORAGE_MISSING }

    fun storageAccess(context: Context, pkg: String): StorageAccess? {
        val pm = context.packageManager
        val info = runCatching { pm.getPackageInfo(pkg, PackageManager.GET_PERMISSIONS) }.getOrNull() ?: return null
        val asked = info.requestedPermissions.orEmpty()
        if ("android.permission.MANAGE_EXTERNAL_STORAGE" in asked && Build.VERSION.SDK_INT >= 30) return StorageAccess.ALL_FILES
        val legacy = (info.applicationInfo?.targetSdkVersion ?: 0) < 30
        if (legacy && "android.permission.READ_EXTERNAL_STORAGE" in asked &&
            pm.checkPermission("android.permission.READ_EXTERNAL_STORAGE", pkg) != PackageManager.PERMISSION_GRANTED) return StorageAccess.STORAGE_MISSING
        return null
    }

    // The settings page where the player gives a port its file access.
    fun openStorageSettings(context: Context, pkg: String, access: StorageAccess) {
        val uri = Uri.parse("package:$pkg")
        val page = if (access == StorageAccess.ALL_FILES) Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, uri)
            else Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, uri)
        runCatching { context.startActivity(page.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.recoverCatching {
            context.startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    fun launch(context: Context, pkg: String): Boolean {
        val intent = context.packageManager.getLaunchIntentForPackage(pkg) ?: return false
        return runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess
    }

    fun uninstall(context: Context, pkg: String) {
        runCatching { context.startActivity(Intent(Intent.ACTION_DELETE, Uri.parse("package:$pkg")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }

    class Result(val status: Int, val message: String?)

    private val results = ConcurrentHashMap<Int, Result>()

    // Ends a session DroidDeck started and stopped waiting for; a late answer from it is then ignored. False when
    // Android may still hold it open (it refused to abandon a session that still exists).
    fun abandon(context: Context, session: Int): Boolean {
        if (session < 0) return true
        sessions.remove(session)
        results.remove(session)
        val installer = context.packageManager.packageInstaller
        return runCatching { installer.abandonSession(session) }.isSuccess ||
            runCatching { installer.getSessionInfo(session) == null }.getOrDefault(false)
    }
    private val waiting = ConcurrentHashMap<Int, java.util.concurrent.CountDownLatch>()

    /**
     * Waits for Android's answer to [session] (the install prompt may be up meanwhile). Null when [stop] says to give
     * up or Android hasn't answered within [timeoutMs].
     */
    fun awaitResult(session: Int, timeoutMs: Long, stop: () -> Boolean): Result? {
        val latch = waiting.getOrPut(session) { java.util.concurrent.CountDownLatch(1) }
        val until = System.currentTimeMillis() + timeoutMs
        try {
            while (System.currentTimeMillis() < until) {
                results.remove(session)?.let { return it }
                if (stop()) return null
                latch.await(500, java.util.concurrent.TimeUnit.MILLISECONDS)
            }
            return results.remove(session)
        } finally {
            waiting.remove(session)
        }
    }

    // Install results come to [PortInstallReceiver], declared in the manifest and not exported, through the
    // PendingIntent SelfInstaller gives PackageInstaller; only sessions this process started are acted on, with the
    // package name it recorded.
    internal fun onStatus(context: Context, intent: Intent) {
        val app = context.applicationContext
        val session = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val pending = (if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) sessions[session] else sessions.remove(session)) ?: run {
            onChanged()
            return
        }
        val pkg = pending.pkg
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                    else @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_INTENT)
                confirm?.let { SelfInstaller.safeConfirmIntent(app, it) }?.let { runCatching { app.startActivity(it) } }
                return
            }
            PackageInstaller.STATUS_SUCCESS -> runCatching {
                // The record is tied to this exact install: an external reinstall changes lastUpdateTime.
                val updated = app.packageManager.getPackageInfo(pkg, 0).lastUpdateTime
                record(app, pkg).writeText(pending.record + "$updated\n")
                pending.portRecord.writeText(pkg)
            }
            else -> {
                val raw = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                if (raw?.contains("NO_MATCHING_ABIS") == true) markIncompatible(app, pkg)
                onFailed(pkg, failure(app, status, raw))
            }
        }
        results[session] = Result(status, if (status == PackageInstaller.STATUS_SUCCESS) null
            else failure(app, status, intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)))
        waiting[session]?.countDown()
        onChanged()
    }

    internal fun failure(context: Context, status: Int, message: String?): String = when {
        message?.contains("NO_MATCHING_ABIS") == true || status == PackageInstaller.STATUS_FAILURE_INCOMPATIBLE ->
            context.getString(R.string.ports_apk_fail_cpu, Build.SUPPORTED_ABIS.joinToString(", "))
        message?.contains("UPDATE_INCOMPATIBLE") == true || status == PackageInstaller.STATUS_FAILURE_CONFLICT ->
            context.getString(R.string.ports_apk_fail_conflict)
        message?.contains("VERSION_DOWNGRADE") == true -> context.getString(R.string.ports_apk_fail_downgrade)
        status == PackageInstaller.STATUS_FAILURE_STORAGE -> context.getString(R.string.ports_apk_fail_storage)
        status == PackageInstaller.STATUS_FAILURE_ABORTED -> context.getString(R.string.ports_apk_fail_cancelled)
        status == PackageInstaller.STATUS_FAILURE_BLOCKED -> context.getString(R.string.ports_apk_fail_blocked)
        status == PackageInstaller.STATUS_FAILURE_INVALID -> context.getString(R.string.ports_apk_fail_invalid)
        else -> context.getString(R.string.ports_apk_fail_other, message ?: status.toString())
    }
}
