package com.droiddeck.launcher.frontend

import android.content.Context
import com.droiddeck.launcher.input.SteamTouchConfig
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.session.SessionState
import java.io.File

object SteamInputOverride {
    private const val CONFIG_KEY = "UseSteamControllerConfig"
    private const val DEFAULT_VALUE = "1"

    enum class Mode(val value: String?) {
        DEFAULT(null), ENABLED("2"), DISABLED("0");

        companion object {
            fun from(value: String): Mode? = when (value) {
                DEFAULT_VALUE -> DEFAULT
                "2" -> ENABLED
                "0" -> DISABLED
                else -> null
            }
        }
    }

    enum class Saved { YES, NO, RUNNING }

    fun current(context: Context, appId: Int): Mode? =
        SteamLaunchOptions.steamAppSetting(
            SessionPrefs.activeSteamRoot(context), appId, CONFIG_KEY, DEFAULT_VALUE,
        )?.let(Mode::from)

    fun set(context: Context, appId: Int, mode: Mode, shown: Mode): Saved {
        if (SessionState.running) return Saved.RUNNING
        val saved = SteamLaunchOptions.writeSteamAppSetting(
            SessionPrefs.activeSteamRoot(context), appId, CONFIG_KEY,
            shown.value ?: DEFAULT_VALUE, mode.value, DEFAULT_VALUE,
        )
        return if (saved) Saved.YES else Saved.NO
    }

    fun clearEmptyGamepadOverrides(context: Context, appId: Int) {
        if (appId <= 0) return
        val dir = SteamTouchConfig.configDir(context) ?: return
        val key = Integer.toUnsignedString(appId)
        dir.listFiles()?.filter { isGamepadConfigSet(it) }?.forEach { file ->
            runCatching {
                val text = file.readText()
                val updated = withoutEmptyTemplateEntry(text, key)
                if (updated != text) {
                    val tmp = File(file.path + ".tmp")
                    tmp.writeText(updated)
                    if (!tmp.renameTo(file)) tmp.delete()
                }
            }
        }
    }

    internal fun isGamepadConfigSet(file: File): Boolean = file.isFile && isGamepadConfigSetName(file.name)

    internal fun isGamepadConfigSetName(name: String): Boolean =
        name.startsWith("configset_controller_") && name.endsWith(".vdf") &&
            !name.equals("configset_controller_mobile_touch.vdf", true)

    internal fun withoutEmptyTemplateEntry(text: String, key: String): String {
        val block = Regex("""\n\s*"${Regex.escape(key)}"\s*\{[^}]*\}""", RegexOption.IGNORE_CASE)
        return block.replace(text) { m ->
            val body = m.value
            val template = Regex(""""template"\s+"([^"]+)"""", RegexOption.IGNORE_CASE).find(body)?.groupValues?.get(1)
            if (template != null && isEmptyGamepadTemplate(template)) "" else body
        }
    }

    private fun isEmptyGamepadTemplate(name: String): Boolean {
        val base = name.substringAfterLast('/').substringAfterLast('\\')
        return base.equals("empty.vdf", true) || base.equals("controller_generic_empty.vdf", true)
    }
}
