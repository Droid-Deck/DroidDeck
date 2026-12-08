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

    class Installed(val pkg: String, val version: String?, val tag: String?, val repo: String?)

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

    // A port's installed app: any of its packages present on the device, with the release DroidDeck last installed.
    fun installed(context: Context, port: PortCatalog.Port): Installed? {
        val pm = context.packageManager
        val known = portRecord(context, port).takeIf { it.isFile }?.readText()?.trim()?.takeIf { it.isNotEmpty() }
        for (pkg in (port.packages + listOfNotNull(known)).distinct()) {
            val info = runCatching { pm.getPackageInfo(pkg, 0) }.getOrNull() ?: continue
            val lines = record(context, pkg).takeIf { it.isFile }?.readLines().orEmpty()
            return Installed(pkg, info.versionName, lines.getOrNull(0)?.takeIf { it.isNotEmpty() }, lines.getOrNull(1)?.takeIf { it.isNotEmpty() })
        }
        return null
    }

    // The APK inside a release zip, for forks that ship one that way.
    internal fun unzipApk(zip: File, entry: Regex?, out: File): File {
        ZipFile(zip).use { z ->
            val e = z.entries().asSequence().filter { !it.isDirectory && it.name.endsWith(".apk", ignoreCase = true) }
                .sortedBy { if (entry != null && entry.containsMatchIn(it.name.substringAfterLast('/'))) 0 else 1 }.firstOrNull()
                ?: throw IOException("no APK in ${zip.name}")
            z.getInputStream(e).use { input -> out.outputStream().use { input.copyTo(it) } }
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
        record(context, pkg).writeText("${build.tag}\n${build.repo}\n")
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
