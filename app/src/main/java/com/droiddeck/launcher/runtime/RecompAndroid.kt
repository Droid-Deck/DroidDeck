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

    @Volatile private var registered = false
    @Volatile var onChanged: () -> Unit = {}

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
        SelfInstaller.install(context, apk, pkg, ACTION_STATUS)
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
                when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                    PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                        val confirm = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                            else @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_INTENT)
                        confirm?.let { SelfInstaller.safeConfirmIntent(app, it) }?.let { runCatching { app.startActivity(it) } }
                    }
                    PackageInstaller.STATUS_SUCCESS -> onChanged()
                    else -> {
                        val message = SelfInstaller.describeFailure(app, status, intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE))
                        Toast.makeText(app, message, Toast.LENGTH_LONG).show()
                        onChanged()
                    }
                }
            }
        }
        val filter = IntentFilter(ACTION_STATUS)
        if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else app.registerReceiver(receiver, filter)
    }
}
