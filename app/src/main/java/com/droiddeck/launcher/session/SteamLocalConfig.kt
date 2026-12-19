package com.droiddeck.launcher.session

import android.util.Log
import com.droiddeck.launcher.frontend.AddedGames
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

object SteamLocalConfig {
    private const val TAG = "SteamLocalConfig"
    internal val ROOT = listOf("UserLocalConfigStore")
    internal val STEAM = ROOT + listOf("Software", "Valve", "Steam")

    class AppStats(val playtimeMinutes: Long, val lastPlayed: Long)

    internal fun configFile(steamRoot: File): File? =
        AddedGames.accountConfig(steamRoot)?.let { File(it, "localconfig.vdf") }

    fun appStats(steamRoot: File, appId: Int): AppStats? {
        val file = configFile(steamRoot) ?: return null
        val text = runCatching { file.readText() }.getOrNull() ?: return null
        return appStats(text, appId)
    }

    internal fun appStats(text: String, appId: Int): AppStats? {
        val steam = appSection(text, appId, STEAM)
        val root = appSection(text, appId, ROOT)
        if (steam == null && root == null) return null
        fun stat(key: String): Long = (value(text, steam, key) ?: value(text, root, key))?.toLongOrNull() ?: 0L
        return AppStats(stat("Playtime"), stat("LastPlayed"))
    }

    /** Every app's Playtime in one pass over the file. An app whose counter is present but unreadable maps to null,
     *  so it stays apart from an app that has no counter yet. */
    internal fun playtimes(text: String): Map<Int, Long?> {
        val found = HashMap<Int, Long?>()
        for (base in listOf(ROOT, STEAM)) {
            val apps = section(text, base + "apps") ?: continue
            for (app in entries(text, apps.valueStart, apps.end).filter { it.section }) {
                val id = app.key.toIntOrNull() ?: continue
                val stored = value(text, app, "Playtime") ?: continue
                found[id] = stored.toLongOrNull()
            }
        }
        return found
    }

    internal fun setPlaytime(text: String, appId: Int, minutes: Long): String? {
        if (minutes < 0) return null
        val base = when {
            appValue(text, appId, "Playtime", STEAM) != null -> STEAM
            appValue(text, appId, "Playtime", ROOT) != null -> ROOT
            hasSection(text, STEAM) -> STEAM
            else -> ROOT
        }
        if (minutes == 0L && appSection(text, appId, base) == null) return null
        return withAppValue(text, appId, "Playtime", minutes.toString(), base)
    }

    @Synchronized
    internal fun writeConfig(config: File, text: String, updated: String): Boolean {
        var staged: File? = null
        return try {
            if (updated == text) return config.readText() == text
            staged = File.createTempFile(config.name, ".staged", config.parentFile)
            staged.writeText(updated)
            if (config.readText() != text) return false
            Files.move(staged.toPath(), config.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            true
        } catch (e: Exception) {
            Log.w(TAG, "could not write Steam settings to ${config.path}", e)
            false
        } finally {
            staged?.delete()
        }
    }

    internal fun hasSection(text: String, path: List<String>): Boolean = section(text, path) != null

    private fun appSection(text: String, appId: Int, base: List<String>): Entry? =
        section(text, base + "apps" + appId.toString())

    private fun value(text: String, app: Entry?, key: String): String? {
        app ?: return null
        return entries(text, app.valueStart, app.end).firstOrNull { !it.section && it.key.equals(key, true) }
            ?.let { unescape(text.substring(it.valueStart + 1, it.end)) }
    }

    internal fun appValue(text: String, appId: Int, key: String, base: List<String> = STEAM): String? =
        value(text, appSection(text, appId, base), key)

    internal fun withAppValue(text: String, appId: Int, key: String, rawValue: String, base: List<String> = STEAM): String? {
        val newline = if (text.contains("\r\n")) "\r\n" else "\n"
        var updated = text
        var path = base
        for (pathPart in listOf("apps", appId.toString())) {
            updated = withSection(updated, section(updated, path) ?: return null, pathPart, newline) ?: return null
            path = path + pathPart
        }
        val app = section(updated, path) ?: return null
        val value = "\"" + escape(rawValue) + "\""
        entries(updated, app.valueStart, app.end).firstOrNull { !it.section && it.key.equals(key, true) }?.let {
            return updated.replaceRange(it.valueStart, it.end + 1, value)
        }
        closingLine(updated, app)?.let { lineStart ->
            val indent = updated.substring(lineStart, app.end) + "\t"
            return updated.substring(0, lineStart) + indent + "\"${escape(key)}\"\t\t" + value + newline + updated.substring(lineStart)
        }
        val pad = if (app.end > 0 && !updated[app.end - 1].isWhitespace()) " " else ""
        return updated.substring(0, app.end) + "$pad\"${escape(key)}\" $value " + updated.substring(app.end)
    }

    internal fun withoutAppValue(text: String, appId: Int, key: String, base: List<String> = STEAM): String {
        val app = appSection(text, appId, base) ?: return text
        val entry = entries(text, app.valueStart, app.end).firstOrNull { !it.section && it.key.equals(key, true) } ?: return text
        val lineStart = text.lastIndexOf('\n', entry.start - 1) + 1
        val lineEnd = text.indexOf('\n', entry.end + 1).let { if (it < 0) text.length else it }
        val onlyEntryOnLine = text.substring(lineStart, entry.start).all(Char::isWhitespace) &&
            text.substring(entry.end + 1, lineEnd).all(Char::isWhitespace)
        return if (onlyEntryOnLine) {
            text.removeRange(lineStart, if (lineEnd < text.length) lineEnd + 1 else lineEnd)
        } else {
            text.removeRange(entry.start, entry.end + 1)
        }
    }

    private class Entry(val key: String, val start: Int, val valueStart: Int, val end: Int, val section: Boolean)

    private fun section(text: String, path: List<String>): Entry? {
        var found: Entry? = null
        for (key in path) {
            found = entries(text, found?.valueStart ?: -1, found?.end ?: text.length)
                .firstOrNull { it.section && it.key.equals(key, true) } ?: return null
        }
        return found
    }

    private fun entries(text: String, open: Int, close: Int): List<Entry> {
        val found = ArrayList<Entry>()
        var key: String? = null
        var keyStart = -1
        var i = open + 1
        while (i < close) {
            when {
                text[i] == '"' -> {
                    val end = stringEnd(text, i) ?: return found
                    if (key == null) {
                        key = unescape(text.substring(i + 1, end))
                        keyStart = i
                    } else {
                        found += Entry(key, keyStart, i, end, false)
                        key = null
                        keyStart = -1
                    }
                    i = end + 1
                }
                text[i] == '{' -> {
                    val end = sectionEnd(text, i) ?: return found
                    key?.let { found += Entry(it, keyStart, i, end, true) }
                    key = null
                    keyStart = -1
                    i = end + 1
                }
                text.startsWith("//", i) -> i = text.indexOf('\n', i).let { if (it < 0) close else it }
                else -> i++
            }
        }
        return found
    }

    private fun stringEnd(text: String, open: Int): Int? {
        var i = open + 1
        while (i < text.length) {
            when (text[i]) {
                '\\' -> i += 2
                '"' -> return i
                else -> i++
            }
        }
        return null
    }

    private fun sectionEnd(text: String, open: Int): Int? {
        var depth = 0
        var i = open
        while (i < text.length) {
            when (text[i]) {
                '"' -> i = stringEnd(text, i) ?: return null
                '/' -> if (text.startsWith("//", i)) i = text.indexOf('\n', i).takeIf { it >= 0 } ?: return null
                '{' -> depth++
                '}' -> if (--depth == 0) return i
            }
            i++
        }
        return null
    }

    private fun withSection(text: String, parent: Entry, key: String, newline: String): String? {
        if (entries(text, parent.valueStart, parent.end).any { it.section && it.key.equals(key, true) }) return text
        closingLine(text, parent)?.let { lineStart ->
            val indent = text.substring(lineStart, parent.end) + "\t"
            return text.substring(0, lineStart) + "$indent\"$key\"$newline$indent{$newline$indent}$newline" + text.substring(lineStart)
        }
        val pad = if (parent.end > 0 && !text[parent.end - 1].isWhitespace()) " " else ""
        return text.substring(0, parent.end) + "$pad\"$key\" { } " + text.substring(parent.end)
    }

    private fun closingLine(text: String, section: Entry): Int? {
        val lineStart = text.lastIndexOf('\n', section.end - 1) + 1
        return lineStart.takeIf { lineStart > section.valueStart && text.substring(lineStart, section.end).all { it == '\t' || it == ' ' } }
    }

    private fun escape(value: String) = value.replace("\\", "\\\\").replace("\"", "\\\"")

    private fun unescape(value: String) = value.replace(Regex("\\\\(.)"), "$1")
}
