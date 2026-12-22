package com.droiddeck.launcher.frontend

import android.content.Context
import android.util.Log
import com.droiddeck.launcher.input.KeyValues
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
            try {
                val text = file.readText()
                val updated = withoutEmptyTemplateEntry(text, key)
                if (updated != text) {
                    val tmp = File.createTempFile(file.name, ".tmp", file.parentFile)
                    try {
                        tmp.writeText(updated)
                        if (!tmp.renameTo(file)) tmp.delete()
                    } finally {
                        tmp.delete()
                    }
                }
            } catch (e: Exception) {
                Log.w("SteamInputOverride", "clear ${file.name} failed", e)
            }
        }
    }

    internal fun isGamepadConfigSet(file: File): Boolean = file.isFile && isGamepadConfigSetName(file.name)

    internal fun isGamepadConfigSetName(name: String): Boolean =
        name.startsWith("configset_controller_") && name.endsWith(".vdf") &&
            !name.equals(SteamTouchConfig.CONFIGSET, true) && !name.equals(SteamTouchConfig.DEVICE_CONFIGSET, true)

    internal fun withoutEmptyTemplateEntry(text: String, key: String): String {
        val entry = KeyValues.parse(text).child("controller_config")?.child(key) ?: return text
        val template = entry.string("template") ?: return text
        if (!isEmptyGamepadTemplate(template)) return text
        val start = Regex("""(^|\n)[ \t]*"${Regex.escape(key)}"\s*\{""", RegexOption.IGNORE_CASE).find(text) ?: return text
        var depth = 1
        var end = start.range.last + 1
        var inString = false
        var escaped = false
        val topLevel = mutableListOf<String>()
        var awaitingValue = false
        val current = StringBuilder()
        fun token(value: String) {
            if (awaitingValue) awaitingValue = false else {
                topLevel += value
                awaitingValue = true
            }
        }
        while (end < text.length && depth > 0) {
            val c = text[end]
            when {
                escaped -> escaped = false
                inString && c == '\\' -> escaped = true
                inString && c == '"' -> {
                    inString = false
                    if (depth == 1) token(current.toString())
                }
                inString -> if (depth == 1) current.append(c)
                c == '"' -> {
                    inString = true
                    current.setLength(0)
                }
                c == '/' && end + 1 < text.length && text[end + 1] == '/' -> {
                    while (end < text.length && text[end] != '\n') end++
                    continue
                }
                c != '{' && c != '}' && !c.isWhitespace() -> {
                    val from = end
                    while (end < text.length && !text[end].isWhitespace() && text[end] != '{' && text[end] != '}' && text[end] != '"') end++
                    val bare = text.substring(from, end)
                    if (depth == 1 && !(bare.startsWith("[") && bare.endsWith("]"))) token(bare)
                    continue
                }
                c == '{' -> {
                    if (depth == 1) awaitingValue = false
                    depth++
                }
                c == '}' -> depth--
            }
            end++
        }
        if (depth != 0) return text
        if (topLevel.any { it.equals("autosave", true) || it.equals("workshop", true) }) return text
        return text.removeRange(start.range.first + start.groupValues[1].length, end).replace(Regex("\n[ \\t]*\n(?=[ \\t]*[\"}])"), "\n")
    }

    private fun isEmptyGamepadTemplate(name: String): Boolean {
        val base = name.substringAfterLast('/').substringAfterLast('\\')
        return base.equals("empty.vdf", true) || base.equals("controller_generic_empty.vdf", true)
    }
}
