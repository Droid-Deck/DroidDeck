package com.droiddeck.launcher.frontend

import android.content.Context
import android.os.Build
import com.droiddeck.launcher.agent.AgentAdb
import com.droiddeck.launcher.core.WirelessAdbFix
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.zip.CRC32

internal object AndroidSteamApps {
    const val MIN_ANDROID = 35
    private const val LAUNCHER = "/usr/local/bin/droiddeck-android-app"
    private val packagePattern = Regex("[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+")

    private fun prefs(context: Context) =
        context.getSharedPreferences("android-steam-apps", Context.MODE_PRIVATE)

    fun contains(context: Context, pkg: String): Boolean = prefs(context).contains(pkg)

    fun set(context: Context, pkg: String, enabled: Boolean) {
        require(packagePattern.matches(pkg))
        val editor = prefs(context).edit()
        if (enabled) editor.putBoolean(pkg, true) else editor.remove(pkg)
        editor.apply()
    }

    fun supports(pkg: String): Boolean = Build.VERSION.SDK_INT >= MIN_ANDROID && packagePattern.matches(pkg)

    fun sessionEnvironment(context: Context, sessionDir: File): List<String> {
        if (Build.VERSION.SDK_INT < MIN_ANDROID) return emptyList()
        val packages = prefs(context).all.keys.sorted()
        val apps = JSONArray()
        val appIds = mutableListOf<Long>()
        for (pkg in packages) {
            if (!supports(pkg)) continue
            val pm = context.packageManager
            val launch = pm.getLaunchIntentForPackage(pkg) ?: continue
            val component = launch.component ?: continue
            val label = runCatching {
                pm.getActivityInfo(component, 0).loadLabel(pm).toString()
            }.getOrDefault(pkg).ifBlank { pkg }
            val id = CRC32().apply { update("droiddeck-android-app:$pkg".toByteArray()) }.value or 0x80000000L
            appIds.add(id)
            apps.put(JSONObject().put("name", label).put("appid", id)
                .put("exe", LAUNCHER).put("dir", "/usr/local/bin").put("launch", pkg).put("native", true))
        }
        if (apps.length() == 0) return emptyList()
        val listing = File(sessionDir, "android-apps.json").apply { writeText(apps.toString()) }
        val env = mutableListOf("DD_ANDROID_APPS=${listing.absolutePath}",
            "DD_ANDROID_APP_IDS=${appIds.joinToString(" ")}")
        if (WirelessAdbFix.hasSavedPairing(context)) {
            val link = AgentAdb.prepare(context)
            if (link.paired) {
                env.add("DD_ANDROID_ADB_SERIAL=${link.serial}")
                env.add("DD_ANDROID_ADB_KEY=${link.vendorKeys}")
            }
        }
        return env
    }
}
