package com.droiddeck.launcher.files

import android.app.Activity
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
    fun covers(path: String): Boolean {
        val inside = VOLUME.matchEntire(path)?.groupValues?.get(2) ?: return false
        return APP_FOLDERS.none { inside == it || inside.startsWith("$it/") }
    }

    /** Try the app-specific Android page first, then the global special-access page, then app details on OEM ROMs. */
    internal fun settingsIntents(packageName: String): List<Intent> = listOf(
        Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
            .addCategory(Intent.CATEGORY_DEFAULT)
            .setData(Uri.parse("package:$packageName")),
        Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
            .addCategory(Intent.CATEGORY_DEFAULT),
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            .setData(Uri.parse("package:$packageName")),
    )

    /** Returns false only when every system settings entry point failed to launch. */
    fun open(context: Context): Boolean {
        for (intent in settingsIntents(context.packageName)) {
            try {
                if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                return true
            } catch (_: Exception) {
                // Several OEM settings apps omit one of the standard special-access actions.
            }
        }
        return false
    }
}
