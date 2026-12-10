package com.droiddeck.launcher.frontend

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Icon
import android.net.Uri
import android.util.Log
import android.widget.Toast
import coil.imageLoader
import coil.request.ImageRequest
import com.droiddeck.launcher.FrontEndActivity
import com.droiddeck.launcher.LauncherIcon
import com.droiddeck.launcher.R
import com.droiddeck.launcher.runtime.LinuxRuntime
import com.droiddeck.launcher.runtime.UserApps
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal object LinuxAppShortcuts {
    private const val PREFIX = "droiddeck://app/"
    private const val EXTRA_TARGET = "com.droiddeck.launcher.extra.LINUX_SHORTCUT_TARGET"
    private val key = Regex("(?:(?:script|appimage):[a-z0-9-]{1,64}|flatpak:[A-Za-z][A-Za-z0-9_-]*(?:\\.[A-Za-z0-9_][A-Za-z0-9_-]*){2,})")
    private val token = Regex("[a-f0-9]{32}")

    data class Target(val key: String, val token: String) {
        val uri get() = "$PREFIX$key/$token"
        val shortcutId get() = "linux-app:$token"
    }

    sealed interface Resolution {
        data class Ready(val app: UserApps.App, val target: Target) : Resolution
        data class Unavailable(val message: Int) : Resolution
    }

    fun accepts(intent: Intent) = intent.action == Intent.ACTION_VIEW &&
        intent.data?.let { it.scheme == "droiddeck" && it.host == "app" } == true

    fun discardReplay(intent: Intent, restored: Boolean, savedProcess: String?, process: String): Boolean {
        if (!accepts(intent) || !GameLaunchIntent.replayed(intent, restored, savedProcess, process)) return false
        intent.action = null
        intent.data = null
        return true
    }

    fun sessionIntent(intent: Intent, target: Target) = intent.putExtra(EXTRA_TARGET, target.uri)

    fun isSessionShortcut(intent: Intent?) = intent?.hasExtra(EXTRA_TARGET) == true

    fun canDispatch(context: Context, intent: Intent): Boolean =
        !isSessionShortcut(intent) || parse(intent.getStringExtra(EXTRA_TARGET))?.let { isCurrent(context, it) } == true

    fun isCurrent(context: Context, target: Target): Boolean =
        runCatching { UserApps.shortcutToken(context, target.key) == target.token }.getOrDefault(false)

    fun parse(uri: String?): Target? {
        val path = uri?.takeIf { it.startsWith(PREFIX) }?.substring(PREFIX.length) ?: return null
        val appKey = path.substringBefore('/')
        val appToken = path.substringAfter('/', "")
        if (!validKey(appKey) || !token.matches(appToken)) return null
        return Target(appKey, appToken)
    }

    private fun validKey(appKey: String) = appKey.length <= 263 && key.matches(appKey)

    fun resolve(context: Context, target: Target?): Resolution {
        if (target == null) return Resolution.Unavailable(R.string.linux_app_shortcut_invalid)
        if (!LinuxRuntime.isInstalled(context)) return Resolution.Unavailable(R.string.user_apps_runtime_required)
        val app = UserApps.list(context).singleOrNull { it.key == target.key }
        if (app == null || !isCurrent(context, target)) {
            return Resolution.Unavailable(R.string.linux_app_shortcut_missing)
        }
        if (!UserApps.shortcutExecutableAvailable(context, app)) return Resolution.Unavailable(R.string.user_apps_file_gone)
        return Resolution.Ready(app, target)
    }

    fun launchIntent(context: Context, uri: Uri) = Intent(Intent.ACTION_VIEW, uri, context, FrontEndActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)

    private fun info(context: Context, id: String, name: String, intent: Intent, icon: Icon?): ShortcutInfo {
        val label = name.ifBlank { context.getString(R.string.app_name) }
        return ShortcutInfo.Builder(context, id)
            .setActivity(LauncherIcon.activity(context))
            .setShortLabel(label.take(40)).setLongLabel(label)
            .setIcon(icon ?: Icon.createWithResource(context, R.mipmap.ic_launcher))
            .setIntent(intent).build()
    }

    suspend fun pin(activity: Activity, appKey: String) {
        val manager = activity.getSystemService(ShortcutManager::class.java)
        if (manager == null || runCatching { manager.isRequestPinShortcutSupported }.getOrNull() != true) {
            Toast.makeText(activity, R.string.linux_app_shortcut_unsupported, Toast.LENGTH_LONG).show()
            return
        }
        val appAndTarget = withContext(Dispatchers.IO) {
            runCatching {
                if (!validKey(appKey)) return@runCatching null
                val app = UserApps.list(activity).singleOrNull { it.key == appKey } ?: return@runCatching null
                val id = UserApps.shortcutToken(activity, app.key, create = true) ?: return@runCatching null
                app to Target(appKey, id)
            }.onFailure { Log.w("LinuxAppShortcuts", "Could not read app registration", it) }.getOrNull()
        }
        if (appAndTarget == null) {
            Toast.makeText(activity, R.string.linux_app_shortcut_failed, Toast.LENGTH_LONG).show()
            return
        }
        val (app, target) = appAndTarget
        val icon = app.icon?.let { model ->
            val request = ImageRequest.Builder(activity).data(model).size(256).allowHardware(false).build()
            (activity.imageLoader.execute(request).drawable as? BitmapDrawable)?.bitmap?.let(Icon::createWithBitmap)
        }
        val requested = runCatching {
            manager.requestPinShortcut(info(activity, target.shortcutId, app.name,
                launchIntent(activity, Uri.parse(target.uri)), icon), null)
        }.onFailure { Log.w("LinuxAppShortcuts", "Pin request failed", it) }
            .getOrDefault(false)
        if (!requested) Toast.makeText(activity, R.string.linux_app_shortcut_failed, Toast.LENGTH_LONG).show()
    }
}
