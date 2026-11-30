package com.droiddeck.launcher.session

import com.droiddeck.launcher.frontend.AddedGames
import java.io.File

object SteamLocalConfig {
    class AppStats(val playtimeMinutes: Long, val lastPlayed: Long)

    fun appStats(steamRoot: File, appId: Int): AppStats? {
        val config = AddedGames.accountConfig(steamRoot) ?: return null
        val text = runCatching { File(config, "localconfig.vdf").readText() }.getOrNull() ?: return null
        return appStats(text, appId)
    }

    internal fun appStats(text: String, appId: Int): AppStats? {
        val apps = blocks(text, "apps").firstNotNullOfOrNull { blocks(it, appId.toString(), topLevel = true).firstOrNull() } ?: return null
        val minutes = PLAYTIME.find(apps)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val last = LAST_PLAYED.find(apps)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        return AppStats(minutes, last)
    }

    /** Writes minutes into the signed-appid block under "apps", creating the block when missing.
     *  Zero only updates an existing block (Steam never starts from a written zero); returns null otherwise. */
    internal fun setPlaytime(text: String, appId: Int, minutes: Long): String? {
        if (minutes < 0) return null
        val apps = blockSpan(text, "apps") ?: return null
        val child = childIndent(text, apps.start - 1) ?: return null
        val content = text.substring(apps.start, apps.end)
        val app = blockSpan(content, appId.toString(), topLevel = true)
        if (app == null) {
            if (minutes == 0L) return null
            return withAppBlock(content, appId.toString(), minutes, child)
                ?.let { text.substring(0, apps.start) + it + text.substring(apps.end) }
        }
        val updated = withPlaytime(content, app, minutes) ?: return null
        return text.substring(0, apps.start) + updated + text.substring(apps.end)
    }

    /** Updates Steam's copy, keeping a .bak next to it, writing through a renamed temp file. */
    fun setPlaytime(steamRoot: File, appId: Int, minutes: Long): Boolean {
        val config = AddedGames.accountConfig(steamRoot) ?: return false
        val file = File(config, "localconfig.vdf")
        val text = runCatching { file.readText() }.getOrNull() ?: return false
        val next = setPlaytime(text, appId, minutes) ?: return false
        if (next == text) return false
        return runCatching {
            runCatching { file.copyTo(File(config, "localconfig.vdf.bak"), overwrite = true) }
            val tmp = File(config, "localconfig.vdf.tmp")
            tmp.writeText(next)
            if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
            true
        }.getOrDefault(false)
    }

    private fun withPlaytime(content: String, app: Span, minutes: Long): String? {
        val body = content.substring(app.start, app.end)
        if (PLAYTIME_VALUE.containsMatchIn(body)) {
            val replaced = PLAYTIME_VALUE.replace(body, "\"Playtime\"\t\t\"$minutes\"")
            return content.substring(0, app.start) + replaced + content.substring(app.end)
        }
        val indent = childIndent(content, app.start - 1) ?: return null
        val at = content.indexOf('\n', app.start).takeIf { it >= 0 } ?: return null
        val line = "$indent\"Playtime\"\t\t\"$minutes\"\n"
        return content.substring(0, at + 1) + line + content.substring(at + 1)
    }

    private fun withAppBlock(content: String, key: String, minutes: Long, child: String): String {
        var end = content.length
        while (end > 0 && content[end - 1] in "\n\t ") end--
        val tail = content.substring(end)
        val head = content.substring(0, end)
        val block = "$child\"$key\"\n$child{\n$child\t\"Playtime\"\t\t\"$minutes\"\n$child}"
        val separator = if (tail.startsWith("\n")) "" else "\n"
        return "$head\n$block$separator$tail"
    }

    /** The tabs before a block's opening brace, plus one more level. */
    private fun childIndent(text: String, braceAt: Int): String? {
        if (braceAt < 0 || braceAt >= text.length) return null
        val lineStart = text.lastIndexOf('\n', braceAt - 1) + 1
        var i = lineStart
        while (i < braceAt && text[i] == '\t') i++
        if (i != braceAt) return null
        return "\t".repeat(i - lineStart + 1)
    }

    private class Span(val start: Int, val end: Int)

    private fun blockSpan(text: String, key: String, topLevel: Boolean = false, from: Int = 0): Span? {
        val quoted = "\"$key\""
        var depth = 0
        var i = from
        while (i < text.length) {
            when (val c = text[i]) {
                '{' -> depth++
                '}' -> depth--
                '"' -> {
                    val end = text.indexOf('"', i + 1).takeIf { it > 0 } ?: return null
                    if ((!topLevel || depth == 0) && text.regionMatches(i, quoted, 0, quoted.length) && end == i + quoted.length - 1) {
                        val open = text.indexOfFirst(end + 1) { !it.isWhitespace() }
                        if (open >= 0 && text[open] == '{') {
                            val close = matching(text, open)
                            if (close > open) return Span(open + 1, close)
                        }
                    }
                    i = end
                }
                else -> if (c == '/' && text.startsWith("//", i)) i = text.indexOf('\n', i).takeIf { it > 0 } ?: text.length
            }
            i++
        }
        return null
    }

    private fun blocks(text: String, key: String, topLevel: Boolean = false): List<String> {
        val out = mutableListOf<String>()
        var from = 0
        while (true) {
            val span = blockSpan(text, key, topLevel, from) ?: return out
            out += text.substring(span.start, span.end)
            from = span.end
        }
    }

    private fun matching(text: String, open: Int): Int {
        var depth = 0
        var i = open
        while (i < text.length) {
            when (text[i]) {
                '{' -> depth++
                '}' -> if (--depth == 0) return i
                '"' -> i = text.indexOf('"', i + 1).takeIf { it > 0 } ?: return -1
            }
            i++
        }
        return -1
    }

    private inline fun String.indexOfFirst(from: Int, predicate: (Char) -> Boolean): Int {
        for (i in from until length) if (predicate(this[i])) return i
        return -1
    }

    private val PLAYTIME = Regex(""""Playtime"\s*"(\d+)"""")
    private val PLAYTIME_VALUE = Regex(""""Playtime"\s*"\d+"""")
    private val LAST_PLAYED = Regex(""""LastPlayed"\s*"(\d+)"""")
}
