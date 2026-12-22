package com.droiddeck.launcher.files

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings

object AllFilesAccess {
    private val VOLUME = Regex("^(/storage/emulated/\\d+|/storage/[^/]+|/sdcard)(/.*)?$")
    private val APP_FOLDERS = listOf("/Android/data", "/Android/obb")

    fun missing(sdk: Int = Build.VERSION.SDK_INT, granted: () -> Boolean = { Environment.isExternalStorageManager() }): Boolean =
        sdk >= Build.VERSION_CODES.R && !granted()

    fun state(sdk: Int = Build.VERSION.SDK_INT, granted: () -> Boolean = { Environment.isExternalStorageManager() }): String = when {
        sdk < Build.VERSION_CODES.R -> "not needed"
        granted() -> "granted"
        else -> "missing"
    }

    fun mayHideFilesIn(path: String, sdk: Int = Build.VERSION.SDK_INT, granted: () -> Boolean = { Environment.isExternalStorageManager() }): Boolean =
        covers(path) && missing(sdk, granted)

    /** Whether reading [path] takes all-files access: shared storage, outside the per-app folders directly under a volume's root, which Android always lets the app use. */
    fun covers(path: String, primary: String? = primaryRoot()): Boolean {
        val inside = VOLUME.matchEntire(path)?.groupValues?.get(2)
            ?: primary?.trimEnd('/')?.takeIf { it.isNotEmpty() && (path == it || path.startsWith("$it/")) }?.let { path.removePrefix(it) }
            ?: return false
        return APP_FOLDERS.none { inside == it || inside.startsWith("$it/") }
    }

    private fun primaryRoot(): String? = runCatching { Environment.getExternalStorageDirectory()?.path }.getOrNull()

    fun open(context: Context) {
        val app = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:" + context.packageName))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(app) }.recoverCatching {
            context.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}
