package com.droiddeck.launcher.frontend

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.Icon
import android.net.Uri
import android.widget.Toast
import com.droiddeck.launcher.FrontEndActivity
import com.droiddeck.launcher.LauncherIcon
import com.droiddeck.launcher.R
import com.droiddeck.launcher.runtime.UserApps
import java.io.File

object UserAppShortcuts {
    private const val HOST = "app"
    private const val ICON_PX = 256

    fun uri(key: String): Uri = Uri.Builder().scheme("droiddeck").authority(HOST).appendPath(key).build()

    fun parse(uri: Uri?): String? {
        if (uri == null || uri.scheme != "droiddeck" || uri.host != HOST) return null
        return uri.pathSegments.singleOrNull()?.takeIf { it.isNotBlank() }
    }

    fun read(intent: Intent): String? = if (intent.action == Intent.ACTION_VIEW) parse(intent.data) else null

    private fun shortcutId(key: String) = "app:$key"

    private fun info(context: Context, app: UserApps.App): ShortcutInfo {
        val name = app.name.ifBlank { context.getString(R.string.app_name) }
        val icon = iconBitmap(app)?.let(Icon::createWithBitmap) ?: Icon.createWithResource(context, R.mipmap.ic_launcher)
        val intent = Intent(Intent.ACTION_VIEW, uri(app.key), context, FrontEndActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return ShortcutInfo.Builder(context, shortcutId(app.key))
            .setActivity(LauncherIcon.activity(context))
            .setShortLabel(name.take(40)).setLongLabel(name).setIcon(icon).setIntent(intent).build()
    }

    private fun iconBitmap(app: UserApps.App): Bitmap? {
        val file = when (val icon = app.icon) {
            is File -> icon
            is String -> File(icon).takeIf { icon.startsWith("/") }
            else -> null
        } ?: return null
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.path, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
            val options = BitmapFactory.Options().apply {
                inSampleSize = 1
                while (minOf(bounds.outWidth, bounds.outHeight) / (inSampleSize * 2) >= ICON_PX) inSampleSize *= 2
            }
            BitmapFactory.decodeFile(file.path, options)
        }.getOrNull()
    }

    fun pin(activity: Activity, app: UserApps.App) {
        val manager = activity.getSystemService(ShortcutManager::class.java)
        // Removing an app disables its pinned shortcut; adding it again reuses the id.
        runCatching { manager.enableShortcuts(listOf(shortcutId(app.key))) }
        val requested = runCatching {
            manager.isRequestPinShortcutSupported && manager.requestPinShortcut(info(activity, app), null)
        }.getOrDefault(false)
        if (!requested) Toast.makeText(activity, R.string.game_shortcut_unsupported, Toast.LENGTH_LONG).show()
    }

    /** [problem] is the result of removing the app: its shortcut stays usable when the removal failed. */
    internal fun afterRemoval(problem: String?, disable: () -> Unit): String? = problem.also { if (it == null) disable() }

    fun disable(context: Context, app: UserApps.App) {
        runCatching {
            context.getSystemService(ShortcutManager::class.java)
                .disableShortcuts(listOf(shortcutId(app.key)), context.getString(R.string.user_apps_gone))
        }
    }
}
