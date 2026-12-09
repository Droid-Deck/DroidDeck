package com.droiddeck.launcher.ports

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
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

    @Volatile private var registered = false
    @Volatile var onChanged: () -> Unit = {}
    @Volatile var onFailed: (pkg: String, message: String) -> Unit = { _, _ -> }
    private val sessions = ConcurrentHashMap<Int, String>()

    // OK: signed by a fork the catalog lists (or one with no signer listed); OLD_KEY: by a key the fork used before,
    // so the new release needs an uninstall first; UNKNOWN_SIGNER: by someone else, so it is never updated.
    enum class Trust { OK, OLD_KEY, UNKNOWN_SIGNER }

    class Installed(val pkg: String, val version: String?, val tag: String?, val repo: String?, val trust: Trust = Trust.OK)

    private fun dir(context: Context) = File(context.filesDir, RECORDS).apply { mkdirs() }
    private fun record(context: Context, pkg: String) = File(dir(context), pkg)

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
    fun installed(context: Context, port: PortCatalog.Port): Installed? {
        val pm = context.packageManager
        val known = portRecord(context, port).takeIf { it.isFile }?.readText()?.trim()?.takeIf { it.isNotEmpty() }
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else @Suppress("DEPRECATION") PackageManager.GET_SIGNATURES
        for (pkg in (port.packages + listOfNotNull(known)).distinct()) {
            val info = runCatching { pm.getPackageInfo(pkg, flags) }.getOrNull() ?: continue
            val signers = runCatching { SelfInstaller.archiveSignerDigests(info).map { it.lowercase() } }.getOrDefault(emptyList())
            // A record describes the APK DroidDeck installed; once the app is replaced from elsewhere it no longer applies.
            val lines = record(context, pkg).takeIf { it.isFile }?.readLines().orEmpty()
                .takeIf { it.getOrNull(2)?.toLongOrNull()?.let { code -> code == versionCode(info) } ?: false }.orEmpty()
            val recorded = lines.getOrNull(0)?.takeIf { it.isNotEmpty() }
            val repo = lines.getOrNull(1)?.takeIf { it.isNotEmpty() }
            val forks = port.apks.filter { it.pkg == null || it.pkg == pkg }.ifEmpty { port.apks }
            val owner = forks.firstOrNull { f -> f.signers.isNotEmpty() && signers.any { it in f.signers } }
                ?: forks.firstOrNull { it.repo == repo && it.signers.isEmpty() }
                ?: forks.firstOrNull { it.signers.isEmpty() && repo == null }
            val trust = trust(owner, forks, pkg, signers)
            val apk = owner ?: forks.firstOrNull { it.repo == repo } ?: forks.first()
            val tag = recorded ?: identify(context, info.applicationInfo?.sourceDir, info.versionName, apk)
            return Installed(pkg, info.versionName, tag, owner?.repo ?: repo, trust)
        }
        return null
    }

    @Suppress("DEPRECATION")
    private fun versionCode(info: android.content.pm.PackageInfo): Long = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()

    internal fun trust(owner: PortCatalog.Apk?, forks: List<PortCatalog.Apk>, pkg: String, signers: List<String>): Trust = when {
        owner != null -> Trust.OK
        forks.any { f -> f.formerLines.any { (it.pkg == null || it.pkg == pkg) && it.signer != null && it.signer in signers } } -> Trust.OLD_KEY
        forks.all { it.signers.isEmpty() } -> Trust.OK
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
            val e = path?.let { z.getEntry(it) } ?: z.entries().asSequence().filter { !it.isDirectory && it.name.endsWith(".apk", ignoreCase = true) }
                .sortedBy { if (entry != null && entry.containsMatchIn(it.name.substringAfterLast('/'))) 0 else 1 }.firstOrNull()
                ?: throw IOException("no APK in ${zip.name}")
            z.getInputStream(e).use { input -> out.outputStream().use { input.copyTo(it) } }
        }
        if (sha256 != null && !sha256.equals(sha256(out), ignoreCase = true)) {
            out.delete()
            throw IOException("the APK in ${zip.name} is not the one the catalog lists")
        }
        return out
    }

    // Runs on a worker thread. Returns why it cannot install, or null once Android has the session.
    fun install(context: Context, port: PortCatalog.Port, build: PortCatalog.Apk, apk: File): String? {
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
        listen(context)
        record(context, pkg).writeText("${build.tag}\n${build.repo}\n${versionCode(info)}\n")
        portRecord(context, port).writeText(pkg)
        SelfInstaller.install(context, apk, pkg, ACTION_STATUS) { id -> sessions[id] = pkg }
        return null
    }

    fun launch(context: Context, pkg: String): Boolean {
        val intent = context.packageManager.getLaunchIntentForPackage(pkg) ?: return false
        return runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess
    }

    fun uninstall(context: Context, pkg: String) {
        runCatching { context.startActivity(Intent(Intent.ACTION_DELETE, Uri.parse("package:$pkg")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }

    fun forget(context: Context, pkg: String) { record(context, pkg).delete() }

    private fun listen(context: Context) {
        if (registered) return
        registered = true
        val app = context.applicationContext
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                val session = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
                val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
                val pkg = (if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) sessions[session] else sessions.remove(session))
                    ?: intent.getStringExtra(PackageInstaller.EXTRA_PACKAGE_NAME).orEmpty()
                when (status) {
                    PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                        val confirm = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                            else @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_INTENT)
                        confirm?.let { SelfInstaller.safeConfirmIntent(app, it) }?.let { runCatching { app.startActivity(it) } }
                    }
                    PackageInstaller.STATUS_SUCCESS -> onChanged()
                    else -> {
                        val raw = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                        if (raw?.contains("NO_MATCHING_ABIS") == true && pkg.isNotEmpty()) markIncompatible(app, pkg)
                        if (pkg.isNotEmpty() && runCatching { app.packageManager.getPackageInfo(pkg, 0) }.isFailure) forget(app, pkg)
                        if (pkg.isNotEmpty()) onFailed(pkg, failure(app, status, raw))
                        onChanged()
                    }
                }
            }
        }
        val filter = IntentFilter(ACTION_STATUS)
        if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else app.registerReceiver(receiver, filter)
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
