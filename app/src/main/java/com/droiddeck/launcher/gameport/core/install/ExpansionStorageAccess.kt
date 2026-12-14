package com.droiddeck.launcher.gameport.core.install

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/install/ExpansionStorageAccess.kt

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings

/** Opens Android's special-access page for GamePort, so it can place the expansion files of a game. */
object ExpansionStorageAccess {
    private fun appIntent(context: Context): Intent =
        Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply { data = Uri.parse("package:${context.packageName}") }

    private fun generalIntent(): Intent = Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)

    /** True when the system has a page where the access can be given. */
    fun settingsPageExists(context: Context): Boolean =
        appIntent(context).resolveActivity(context.packageManager) != null || generalIntent().resolveActivity(context.packageManager) != null
}
