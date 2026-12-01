package com.droiddeck.launcher.runtime

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.widget.Toast
import com.droiddeck.launcher.R
import com.droiddeck.launcher.core.FileUtils
import com.droiddeck.launcher.update.SelfInstaller
import java.io.File

object RecompAndroid {
    const val ACTION_STATUS = "com.droiddeck.launcher.recomps.INSTALL_STATUS"
    private const val RECORDS = "recomps-android"

    private const val INCOMPATIBLE = "incompatible"

    @Volatile private var registered = false
    @Volatile var onChanged: () -> Unit = {}
    // Why the last install of each package failed, in words for the player.
    @Volatile var onFailed: (pkg: String, message: String) -> Unit = { _, _ -> }
    private val sessions = java.util.concurrent.ConcurrentHashMap<Int, Pair<String, String>>()

    private fun incompatibleFile(context: Context) = File(File(context.filesDir, RECORDS).apply { mkdirs() }, INCOMPATIBLE)

    // Packages whose APK has no code for this device's CPUs, found when one was downloaded or refused.
    fun incompatible(context: Context): Set<String> =
        FileUtils.readString(incompatibleFile(context))?.lines()?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet().orEmpty()

    private fun markIncompatible(context: Context, pkg: String) {
        val now = incompatible(context) + pkg
        FileUtils.writeString(incompatibleFile(context), now.joinToString("\n"))
    }

    // The CPUs an APK has native code for, from its lib/<abi>/ folders; empty when it has none (Java only).
    internal fun apkAbis(apk: File): Set<String> = runCatching {
        java.util.zip.ZipFile(apk).use { zip ->
            zip.entries().asSequence().map { it.name }.filter { it.startsWith("lib/") }.mapNotNull { it.split('/').getOrNull(1)?.takeIf { a -> a.isNotEmpty() } }.toSet()
        }
    }.getOrDefault(emptySet())

    internal fun fits(abis: Set<String>, device: List<String>): Boolean = abis.isEmpty() || abis.any { it in device }

    private fun record(context: Context, pkg: String) = File(File(context.filesDir, RECORDS), pkg)

    fun installed(context: Context, entries: List<RecompCatalog.Entry>): Map<String, RecompInstaller.Installed> {
        val pm = context.packageManager
        return entries.mapNotNull { e ->
            val pkg = e.android?.pkg ?: return@mapNotNull null
            runCatching { pm.getPackageInfo(pkg, 0) }.getOrNull() ?: return@mapNotNull null
            val lines = FileUtils.readString(record(context, pkg))?.lines().orEmpty()
            e.id to RecompInstaller.Installed(e.id, "android:$pkg", lines.getOrNull(0)?.takeIf { it.isNotEmpty() },
                lines.getOrNull(1), RecompCatalog.Platform.ANDROID.key, record(context, pkg))
        }.toMap()
    }

    // Runs on a worker thread. The APK must carry the package name and signing certificate the catalog
    // names, so a replaced release asset cannot install as, or over, a different app.
    fun install(context: Context, entry: RecompCatalog.Entry, build: RecompCatalog.Build, release: RecompInstaller.Release, apk: File): String? {
        val pkg = build.pkg ?: return context.getString(R.string.recomps_apk_mismatch)
        val abis = apkAbis(apk)
        val device = Build.SUPPORTED_ABIS.toList()
        if (!fits(abis, device)) {
            markIncompatible(context, pkg)
            return context.getString(R.string.recomps_apk_wrong_cpu, abis.sorted().joinToString(", "), device.joinToString(", "))
        }
        if (!SelfInstaller.canInstall(context)) {
            context.startActivity(SelfInstaller.permissionIntent(context).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return context.getString(R.string.recomps_allow_installs)
        }
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else @Suppress("DEPRECATION") PackageManager.GET_SIGNATURES
        val info = context.packageManager.getPackageArchiveInfo(apk.path, flags) ?: return context.getString(R.string.recomps_apk_mismatch)
        if (info.packageName != pkg) return context.getString(R.string.recomps_apk_mismatch)
        if (build.signer != null && build.signer !in SelfInstaller.archiveSignerDigests(info)) return context.getString(R.string.recomps_apk_mismatch)
        listen(context)
        FileUtils.writeString(record(context, pkg).apply { parentFile?.mkdirs() }, "${release.tag}\n${release.published}\n")
        SelfInstaller.install(context, apk, pkg, ACTION_STATUS) { id -> sessions[id] = pkg to entry.name }
        return null
    }

    fun launch(context: Context, pkg: String): Boolean {
        val intent = context.packageManager.getLaunchIntentForPackage(pkg) ?: return false
        return runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess
    }

    fun uninstall(context: Context, pkg: String) {
        record(context, pkg).delete()
        runCatching {
            context.startActivity(Intent(Intent.ACTION_DELETE, Uri.parse("package:$pkg")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    private fun listen(context: Context) {
        if (registered) return
        registered = true
        val app = context.applicationContext
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                val session = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
                val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
                val (pkg, name) = (if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) sessions[session] else sessions.remove(session))
                    ?: (intent.getStringExtra(PackageInstaller.EXTRA_PACKAGE_NAME).orEmpty() to "")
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
                        val message = failure(app, status, raw)
                        Toast.makeText(app, if (name.isNotEmpty()) app.getString(R.string.recomps_apk_failed_named, name, message) else message,
                            Toast.LENGTH_LONG).show()
                        if (pkg.isNotEmpty()) onFailed(pkg, message)
                        onChanged()
                    }
                }
            }
        }
        val filter = IntentFilter(ACTION_STATUS)
        if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else app.registerReceiver(receiver, filter)
    }

    // What went wrong, in words: Android's own status message names the cause but not what to do about it.
    internal fun failure(context: Context, status: Int, message: String?): String = when {
        message?.contains("NO_MATCHING_ABIS") == true || status == PackageInstaller.STATUS_FAILURE_INCOMPATIBLE ->
            context.getString(R.string.recomps_apk_fail_cpu, Build.SUPPORTED_ABIS.joinToString(", "))
        message?.contains("UPDATE_INCOMPATIBLE") == true || status == PackageInstaller.STATUS_FAILURE_CONFLICT ->
            context.getString(R.string.recomps_apk_fail_conflict)
        message?.contains("VERSION_DOWNGRADE") == true -> context.getString(R.string.recomps_apk_fail_downgrade)
        status == PackageInstaller.STATUS_FAILURE_STORAGE -> context.getString(R.string.recomps_apk_fail_storage)
        status == PackageInstaller.STATUS_FAILURE_ABORTED -> context.getString(R.string.recomps_apk_fail_cancelled)
        status == PackageInstaller.STATUS_FAILURE_BLOCKED -> context.getString(R.string.recomps_apk_fail_blocked)
        status == PackageInstaller.STATUS_FAILURE_INVALID -> context.getString(R.string.recomps_apk_fail_invalid)
        else -> context.getString(R.string.recomps_apk_fail_other, message ?: status.toString())
    }
}
