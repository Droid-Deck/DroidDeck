package com.droiddeck.launcher.frontend

import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.graphics.drawable.Icon
import android.net.Uri
import com.droiddeck.launcher.FrontEndActivity
import com.droiddeck.launcher.LauncherIcon
import com.droiddeck.launcher.R

internal object PinnedShortcuts {
    fun launchIntent(context: Context, uri: Uri) = Intent(Intent.ACTION_VIEW, uri, context, FrontEndActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)

    fun info(context: Context, id: String, name: String, intent: Intent, icon: Icon?): ShortcutInfo {
        val label = name.ifBlank { context.getString(R.string.app_name) }
        return ShortcutInfo.Builder(context, id)
            .setActivity(LauncherIcon.activity(context))
            .setShortLabel(label.take(40)).setLongLabel(label)
            .setIcon(icon ?: Icon.createWithResource(context, R.mipmap.ic_launcher))
            .setIntent(intent).build()
    }
}
