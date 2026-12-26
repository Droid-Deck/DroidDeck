package com.droiddeck.launcher.core

import android.content.Context
import android.os.Build
import android.provider.Settings
import com.droiddeck.launcher.R

enum class PhantomProcessStatus {
    NOT_APPLICABLE,
    /** The limit is on, but the session keeps its programs out of Android's count (GuestWorkers). */
    UNCOUNTED,
    DISABLED,
    ENABLED,
    UNSET,
    UNREADABLE,
}

object PhantomProcessLimit {
    private const val SETTING = "settings_enable_monitor_phantom_procs"

    private const val MAX_PHANTOM = "2147483647"
    private const val PREFS = "phantom-process-limit"
    private const val PREF_ANDROID_12_OFF = "android12-off"
    private const val PREF_ENDED_INSTALL = "ended-session-install"
    private const val SIGKILL_EXIT = 137

    fun usesDeviceConfig(sdk: Int = Build.VERSION.SDK_INT): Boolean = sdk == Build.VERSION_CODES.S

    fun shellCommands(enabled: Boolean, sdk: Int = Build.VERSION.SDK_INT): List<String> = when {
        usesDeviceConfig(sdk) && enabled -> listOf(
            "device_config delete activity_manager max_phantom_processes",
            "device_config set_sync_disabled_for_tests none",
            "settings put global $SETTING true",
        )
        usesDeviceConfig(sdk) -> listOf(
            "device_config set_sync_disabled_for_tests persistent",
            "device_config put activity_manager max_phantom_processes $MAX_PHANTOM",
            "settings put global $SETTING false",
        )
        else -> listOf("settings put global $SETTING ${if (enabled) "true" else "false"}")
    }

    fun verifyCommand(sdk: Int = Build.VERSION.SDK_INT): String =
        if (usesDeviceConfig(sdk)) "device_config get activity_manager max_phantom_processes"
        else "settings get global $SETTING"

    fun verified(output: String, enabled: Boolean, sdk: Int = Build.VERSION.SDK_INT): Boolean {
        val value = output.trim()
        return if (usesDeviceConfig(sdk)) (value == MAX_PHANTOM) != enabled
        else value == if (enabled) "true" else "false"
    }

    fun adbCommand(enabled: Boolean, sdk: Int = Build.VERSION.SDK_INT): String =
        shellCommands(enabled, sdk).joinToString(" && ") { "adb shell $it" }

    fun adbCommand(): String = adbCommand(false)

    fun rememberAndroid12(context: Context, off: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(PREF_ANDROID_12_OFF, off).apply()
    }

    fun read(context: Context, sdk: Int = Build.VERSION.SDK_INT): PhantomProcessStatus {
        if (sdk < Build.VERSION_CODES.S) return PhantomProcessStatus.NOT_APPLICABLE
        val status = readSetting(context, sdk)
        return if (status != PhantomProcessStatus.DISABLED && !endedASession(context) &&
            com.droiddeck.launcher.runtime.GuestWorkers.limitHandled(context))
            PhantomProcessStatus.UNCOUNTED else status
    }

    /**
     * A session whose programs run in workers can still pass the limit: programs run by FEX (an x86-64
     * Proton or Steam client) cannot be moved into workers. Android then SIGKILLs the oldest children and
     * the session ends with their status, with no other word to the app, so such an end is remembered and
     * the limit is no longer reported as handled. An app update forgets it.
     */
    fun noteSessionEnd(context: Context, exit: Int, sdk: Int = Build.VERSION.SDK_INT): Boolean {
        if (sdk < Build.VERSION_CODES.S) return false
        val memory = android.app.ActivityManager.MemoryInfo()
        context.getSystemService(android.app.ActivityManager::class.java)?.getMemoryInfo(memory)
        if (!endedByLimit(exit, readSetting(context, sdk),
                com.droiddeck.launcher.runtime.GuestWorkers.sessionRootUncounted == true, memory.lowMemory)) return false
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong(PREF_ENDED_INSTALL, installedAt(context)).apply()
        return true
    }

    fun endedByLimit(exit: Int, setting: PhantomProcessStatus, inWorkers: Boolean, lowMemory: Boolean): Boolean =
        exit == SIGKILL_EXIT && setting != PhantomProcessStatus.DISABLED && inWorkers && !lowMemory

    fun endedASession(context: Context): Boolean {
        val at = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(PREF_ENDED_INSTALL, -1L)
        return at >= 0 && at == installedAt(context)
    }

    private fun installedAt(context: Context): Long =
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime }.getOrDefault(0L)

    /** What Android reads, in its order: the global setting, else the property the developer switch writes. */
    fun rawValues(context: Context): String {
        val global = runCatching { GlobalSettings.read(context, SETTING) ?: "unset" }.getOrDefault("unreadable")
        val override = systemProperty(OVERRIDE_PROPERTY)?.ifEmpty { "unset" } ?: "unreadable"
        return "global=$global, developer switch=$override"
    }

    private fun readSetting(context: Context, sdk: Int): PhantomProcessStatus {
        if (usesDeviceConfig(sdk)) {
            val off = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(PREF_ANDROID_12_OFF, false)
            val global = try {
                GlobalSettings.read(context, SETTING)
            } catch (_: Exception) {
                null
            }
            return android12Status(off, global, systemProperty(OVERRIDE_PROPERTY))
        }
        val global = try {
            GlobalSettings.read(context, SETTING)
        } catch (_: Exception) {
            return PhantomProcessStatus.UNREADABLE
        }
        return status(global, systemProperty(OVERRIDE_PROPERTY))
    }

    fun android12Status(rememberedOff: Boolean, global: String?, override: String?): PhantomProcessStatus =
        when (status(global, override)) {
            PhantomProcessStatus.DISABLED -> PhantomProcessStatus.DISABLED
            PhantomProcessStatus.ENABLED -> PhantomProcessStatus.ENABLED
            else -> if (rememberedOff) PhantomProcessStatus.DISABLED else PhantomProcessStatus.UNREADABLE
        }

    fun status(global: String?, override: String?): PhantomProcessStatus {
        val value = global?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            ?: override?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        return when (value) {
            "false", "0" -> PhantomProcessStatus.DISABLED
            null -> PhantomProcessStatus.UNSET
            else -> PhantomProcessStatus.ENABLED
        }
    }

    private const val OVERRIDE_PROPERTY = "persist.sys.fflag.override.$SETTING"

    private fun systemProperty(name: String): String? = try {
        Class.forName("android.os.SystemProperties")
            .getMethod("get", String::class.java)
            .invoke(null, name) as? String
    } catch (_: Exception) {
        null
    }

    fun hasDeveloperToggle(sdk: Int = Build.VERSION.SDK_INT): Boolean = sdk >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE

    fun blocksSteam(status: PhantomProcessStatus): Boolean =
        status != PhantomProcessStatus.NOT_APPLICABLE && status != PhantomProcessStatus.DISABLED &&
            status != PhantomProcessStatus.UNCOUNTED

    fun title(context: Context, status: PhantomProcessStatus): String = context.getString(when (status) {
        PhantomProcessStatus.ENABLED -> R.string.phantom_title_on
        PhantomProcessStatus.UNSET -> R.string.phantom_title_unset
        PhantomProcessStatus.UNREADABLE -> R.string.phantom_title_unreadable
        PhantomProcessStatus.DISABLED -> R.string.phantom_title_off
        PhantomProcessStatus.NOT_APPLICABLE -> R.string.phantom_title_not_required
        PhantomProcessStatus.UNCOUNTED -> R.string.phantom_title_uncounted
    })

    fun instructions(context: Context, status: PhantomProcessStatus): String = when (status) {
        PhantomProcessStatus.ENABLED, PhantomProcessStatus.UNSET, PhantomProcessStatus.UNREADABLE ->
            context.getString(R.string.phantom_instructions_fix, fixSentence(context))
        PhantomProcessStatus.DISABLED -> context.getString(R.string.phantom_instructions_off)
        PhantomProcessStatus.NOT_APPLICABLE -> context.getString(R.string.phantom_instructions_not_applicable)
        PhantomProcessStatus.UNCOUNTED -> context.getString(R.string.phantom_instructions_uncounted)
    }

    fun gateInstructions(context: Context, status: PhantomProcessStatus): String = when (status) {
        PhantomProcessStatus.ENABLED, PhantomProcessStatus.UNSET, PhantomProcessStatus.UNREADABLE -> fixSentence(context)
        else -> instructions(context, status)
    }

    fun fixSentence(context: Context, sdk: Int = Build.VERSION.SDK_INT): String =
        context.getString(if (hasDeveloperToggle(sdk)) R.string.phantom_fix_toggle else R.string.phantom_fix_no_toggle)

    fun reportValue(status: PhantomProcessStatus): String = when (status) {
        PhantomProcessStatus.DISABLED -> "disabled (good - the OS will not kill the session's children)"
        PhantomProcessStatus.ENABLED -> "ENABLED (the OS may kill the session with no log; turn off Restrict child processes)"
        PhantomProcessStatus.UNSET -> "not set (ROM default applies; DroidDeck requires an explicit disabled value)"
        PhantomProcessStatus.UNREADABLE -> "unreadable (DroidDeck could not verify the setting)"
        PhantomProcessStatus.NOT_APPLICABLE -> "not applicable before Android 12"
        PhantomProcessStatus.UNCOUNTED -> "on, not needed (most of the session's programs run in uncounted worker processes)"
    }
}
