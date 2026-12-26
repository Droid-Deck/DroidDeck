package com.droiddeck.launcher

import android.app.Activity
import android.app.ActivityOptions
import android.app.role.RoleManager
import android.graphics.Bitmap
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.LauncherApps
import android.content.pm.ShortcutInfo
import android.graphics.Rect
import android.os.Process
import android.os.UserHandle
import android.os.UserManager
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.graphics.drawable.toBitmap
import com.droiddeck.launcher.core.AppUiPrefs
import com.droiddeck.launcher.session.SessionService
import com.droiddeck.launcher.session.SessionState
import kotlin.math.roundToInt

object HomeApp {
    private const val ICON_DP = 72
    private const val GAME_SPACE = "cn.nubia.gamelauncher"
    private const val GAME_SPACE_ADD = "cn.nubia.gamelauncher.action.GAME_MANAGER"
    private val GAME_SPACE_GAMES = Uri.parse("content://cn.nubia.gamelauncher.db.AppAddProvider/appadd")

    data class LaunchableApp(
        val label: String,
        val packageName: String,
        val className: String,
        val icon: Bitmap?,
        val system: Boolean = false,
        val game: Boolean = false,
        val installedAt: Long = 0L,
        val updatedAt: Long = 0L,
        val user: UserHandle? = null,
        val userSerial: Long = 0L,
    ) {
        val component get() = ComponentName(packageName, className)
        val key get() = appKey(packageName, className, userSerial)
        val work get() = userSerial != 0L
    }

    fun isHomeScreenEnabled(context: Context): Boolean =
        context.packageManager.getComponentEnabledSetting(ComponentName(context, HomeActivity::class.java)) ==
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED

    fun setHomeScreenEnabled(context: Context, enabled: Boolean) {
        context.packageManager.setComponentEnabledSetting(
            ComponentName(context, HomeActivity::class.java),
            if (enabled) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            PackageManager.DONT_KILL_APP,
        )
    }

    fun hasGameSpace(context: Context): Boolean =
        runCatching { context.packageManager.getPackageInfo(GAME_SPACE, 0) }.isSuccess

    fun inGameSpace(context: Context): Boolean =
        runCatching {
            context.contentResolver.query(GAME_SPACE_GAMES, arrayOf("component"), null, null, null)?.use { rows ->
                val prefix = context.packageName + ","
                generateSequence { if (rows.moveToNext()) rows.getString(0) else null }.any { it.startsWith(prefix) }
            }
        }.getOrNull() ?: true

    fun gameSpaceAddIntent(): Intent = Intent(GAME_SPACE_ADD).setPackage(GAME_SPACE)

    fun releaseUnusedHomeEntry(context: Context) {
        if (isHomeScreenEnabled(context) && !isDefault(context) && hasGameSpace(context))
            setHomeScreenEnabled(context, false)
    }

    fun isDefault(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val roles = context.getSystemService(RoleManager::class.java)
            if (roles?.isRoleAvailable(RoleManager.ROLE_HOME) == true) {
                return roles.isRoleHeld(RoleManager.ROLE_HOME)
            }
        }
        val home = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_HOME)
            .addCategory(Intent.CATEGORY_DEFAULT)
        return context.packageManager.resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY)
            ?.activityInfo?.packageName == context.packageName
    }

    fun defaultLabel(context: Context): String? {
        val pm = context.packageManager
        val home = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_HOME)
            .addCategory(Intent.CATEGORY_DEFAULT)
        val resolved = pm.resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY) ?: return null
        val activity = resolved.activityInfo ?: return null
        val label = runCatching { pm.getApplicationLabel(activity.applicationInfo).toString() }.getOrNull()
        return label?.trim()?.takeIf { it.isNotEmpty() }
            ?: resolved.loadLabel(pm)?.toString()?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun appKey(packageName: String, className: String, userSerial: Long) =
        "$packageName/$className" + if (userSerial != 0L) "#$userSerial" else ""

    fun roleRequestIntent(context: Context): Intent? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val roles = context.getSystemService(RoleManager::class.java) ?: return null
        if (!roles.isRoleAvailable(RoleManager.ROLE_HOME) || roles.isRoleHeld(RoleManager.ROLE_HOME)) return null
        return roles.createRequestRoleIntent(RoleManager.ROLE_HOME)
    }

    fun settingsIntent(): Intent = Intent(Settings.ACTION_HOME_SETTINGS)

    fun launchableApps(context: Context): List<LaunchableApp> {
        val launcher = context.getSystemService(LauncherApps::class.java)
        val users = context.getSystemService(UserManager::class.java)
        val pm = context.packageManager
        val own = Process.myUserHandle()
        val iconPx = (ICON_DP * context.resources.displayMetrics.density).roundToInt()
        val densityDpi = context.resources.displayMetrics.densityDpi
        val pack = IconPack.active(context)
        val appColors = IconPack.appColors(context)
        HomeIcons.load(context)
        val overrides = HomeIcons.overrides
        val apps = users.userProfiles.flatMap { user ->
            val serial = if (user == own) 0L else users.getSerialNumberForUser(user)
            runCatching { launcher.getActivityList(null, user) }.getOrDefault(emptyList()).mapNotNull { info ->
                val component = info.componentName
                if (component.packageName == context.packageName && user == own) return@mapNotNull null
                val label = info.label?.toString()?.trim().orEmpty().ifEmpty { component.packageName }
                val icon = runCatching {
                    (overrides[appKey(component.packageName, component.className, serial)]
                        ?.let { IconPack.drawable(context, it.pack, it.drawable, densityDpi) }
                        ?: pack?.icon(component, densityDpi)
                        ?: pack?.plated(info.getIcon(0), iconPx, densityDpi, appColors))
                        ?.let { pm.getUserBadgedIcon(it, user) }
                        ?.toBitmap(iconPx, iconPx)
                }.getOrNull() ?: runCatching { info.getBadgedIcon(0).toBitmap(iconPx, iconPx) }.getOrNull()
                val app = info.applicationInfo
                val updated = if (user == own) runCatching { pm.getPackageInfo(component.packageName, 0).lastUpdateTime }.getOrNull() else null
                @Suppress("DEPRECATION")
                val game = app.category == ApplicationInfo.CATEGORY_GAME || app.flags and ApplicationInfo.FLAG_IS_GAME != 0
                LaunchableApp(
                    label, component.packageName, component.className, icon,
                    system = app.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0,
                    game = game,
                    installedAt = info.firstInstallTime,
                    updatedAt = updated ?: info.firstInstallTime,
                    user = user,
                    userSerial = serial,
                )
            }
        }
        return apps.distinctBy { it.key }.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.label })
    }

    fun launch(context: Context, app: LaunchableApp, displayId: Int? = null, bounds: Rect? = null) {
        val options = displayId?.let { ActivityOptions.makeBasic().setLaunchDisplayId(it).toBundle() }
        val launcher = context.getSystemService(LauncherApps::class.java)
        launcher.startMainActivity(app.component, app.user ?: Process.myUserHandle(), bounds, options)
    }

    fun launchBeside(activity: Activity, app: LaunchableApp) {
        activity.startActivity(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setComponent(app.component)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT),
        )
    }

    fun canUseShortcuts(context: Context): Boolean =
        runCatching { context.getSystemService(LauncherApps::class.java).hasShortcutHostPermission() }.getOrDefault(false)

    fun shortcuts(context: Context, app: LaunchableApp): List<ShortcutInfo> {
        if (!canUseShortcuts(context)) return emptyList()
        val query = LauncherApps.ShortcutQuery()
            .setPackage(app.packageName)
            .setActivity(app.component)
            .setQueryFlags(LauncherApps.ShortcutQuery.FLAG_MATCH_DYNAMIC or LauncherApps.ShortcutQuery.FLAG_MATCH_MANIFEST)
        return runCatching { context.getSystemService(LauncherApps::class.java).getShortcuts(query, app.user ?: Process.myUserHandle()) }
            .getOrNull().orEmpty()
            .filter { it.isEnabled }
            .sortedWith(compareBy<ShortcutInfo> { if (it.isDeclaredInManifest) 0 else 1 }.thenBy { it.rank })
            .take(5)
    }

    fun shortcutIcon(context: Context, info: ShortcutInfo, px: Int = (ICON_DP * context.resources.displayMetrics.density).roundToInt()): Bitmap? = runCatching {
        context.getSystemService(LauncherApps::class.java)
            .getShortcutIconDrawable(info, context.resources.displayMetrics.densityDpi)?.toBitmap(px, px)
    }.getOrNull()

    fun trackActivities(app: android.app.Application) {
        app.registerActivityLifecycleCallbacks(object : android.app.Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: android.app.Activity, savedInstanceState: android.os.Bundle?) =
                com.droiddeck.launcher.session.PipGuard.watch(activity, savedInstanceState)
            override fun onActivityStarted(activity: android.app.Activity) = Unit
            override fun onActivityResumed(activity: android.app.Activity) = syncRecents(activity)
            override fun onActivityPaused(activity: android.app.Activity) { if (activity is FrontEndActivity) syncRecents(activity) }
            override fun onActivityStopped(activity: android.app.Activity) = Unit
            override fun onActivitySaveInstanceState(activity: android.app.Activity, outState: android.os.Bundle) = Unit
            override fun onActivityDestroyed(activity: android.app.Activity) = com.droiddeck.launcher.session.PipGuard.destroyed(activity)
        })
    }

    private fun syncRecents(activity: android.app.Activity) =
        keepOutOfRecents(
            activity,
            activity is FrontEndActivity && !SessionState.running && isDefault(activity) && AppUiPrefs.hideHomeFromRecents(activity),
        )

    internal enum class RecentsStep { HIDE, SHOW, FORGET, NONE }

    internal fun recentsStep(hidden: Boolean, owned: Boolean, excluded: Boolean): RecentsStep = when {
        hidden && !excluded -> RecentsStep.HIDE
        !hidden && owned && excluded -> RecentsStep.SHOW
        !hidden && owned -> RecentsStep.FORGET
        else -> RecentsStep.NONE
    }

    fun keepOutOfRecents(activity: android.app.Activity, hidden: Boolean) {
        val prefs = activity.getSharedPreferences("home-recents", Context.MODE_PRIVATE)
        val owned = prefs.getStringSet("tasks", null).orEmpty()
        val id = activity.taskId.toString()
        if (!hidden && id !in owned) return
        runCatching {
            val tasks = activity.getSystemService(android.app.ActivityManager::class.java).appTasks
            val task = tasks.firstOrNull { idOf(it) == activity.taskId } ?: return
            val excluded = task.taskInfo.baseIntent.flags and Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS != 0
            val step = recentsStep(hidden, id in owned, excluded)
            if (step == RecentsStep.NONE) return
            if (step != RecentsStep.FORGET) task.setExcludeFromRecents(step == RecentsStep.HIDE)
            val live = tasks.map { idOf(it).toString() }.toSet()
            val next = owned.filter { it in live && it != id }.toMutableSet()
            if (step == RecentsStep.HIDE) next += id
            prefs.edit().putStringSet("tasks", next).apply()
        }
    }

    @Suppress("DEPRECATION")
    private fun idOf(task: android.app.ActivityManager.AppTask) =
        if (Build.VERSION.SDK_INT >= 29) task.taskInfo.taskId else task.taskInfo.persistentId

    fun startShortcut(context: Context, info: ShortcutInfo) {
        val task = generateSequence(context) { (it as? android.content.ContextWrapper)?.baseContext }
            .filterIsInstance<android.app.Activity>().firstOrNull()?.taskId
        task?.let { com.droiddeck.launcher.ui.DualScreenPanel.yieldTo(it, true) }
        try {
            context.getSystemService(LauncherApps::class.java).startShortcut(info, null, null)
        } catch (e: Exception) {
            task?.let { com.droiddeck.launcher.ui.DualScreenPanel.yieldTo(it, false) }
            throw e
        }
    }

    fun openAppInfo(context: Context, app: LaunchableApp) {
        context.getSystemService(LauncherApps::class.java)
            .startAppDetailsActivity(app.component, app.user ?: Process.myUserHandle(), null, null)
    }

    fun canUninstall(app: LaunchableApp): Boolean = !app.system && !app.work

    fun uninstall(context: Context, app: LaunchableApp) {
        context.startActivity(
            Intent(Intent.ACTION_DELETE, Uri.fromParts("package", app.packageName, null))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    fun isActiveSteamSession(): Boolean =
        SessionState.running && SessionState.mode == SessionService.MODE_STEAM

    /** The front end's own task, never the caller's: a floating session can sit in a task the front end started. */
    internal fun frontEndTask(context: Context, onTop: Boolean): android.app.ActivityManager.AppTask? {
        val frontEnd = FrontEndActivity::class.java.name
        val callerTask = (context as? android.app.Activity)?.taskId
        val tasks = runCatching { context.getSystemService(android.app.ActivityManager::class.java)?.appTasks }.getOrNull().orEmpty()
        return tasks.firstOrNull { task ->
            runCatching {
                val base = task.taskInfo.baseIntent.component
                idOf(task) != callerTask && base != null && (!onTop || task.taskInfo.topActivity?.className == frontEnd) &&
                    // The launcher icon starts the front end by its alias, and the task keeps that name.
                    context.packageManager.getActivityInfo(base, PackageManager.MATCH_DISABLED_COMPONENTS)
                        .run { targetActivity ?: name } == frontEnd
            }.getOrDefault(false)
        }
    }

    fun showFrontEnd(context: Context, intent: Intent = Intent(context, FrontEndActivity::class.java)) {
        val own = frontEndTask(context, onTop = true)
        val launch = Intent(intent).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (own != null && runCatching { own.startActivity(context, launch, null) }.isSuccess) return
        // The session task shares the front end's affinity, so without MULTIPLE_TASK the front end lands inside the session's PiP window.
        context.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK))
    }

    fun openSystemHomeSettings(context: Context) {
        try {
            context.startActivity(settingsIntent())
        } catch (_: Exception) {
            val request = roleRequestIntent(context)
            if (request != null) context.startActivity(request)
        }
    }
}
