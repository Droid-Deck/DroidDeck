package com.droiddeck.launcher.frontend

import androidx.annotation.StringRes
import com.droiddeck.launcher.R
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreGameSidecar
import java.io.File

/**
 * Curated per-game launch flags surfaced as one-tap toggles beside Launch options.
 * Toggling an entry adds or removes the exact flag in the game's launch options string
 * without touching installed game files.
 */
object LaunchOptionSuggestions {
    data class Suggestion(val flag: String, @StringRes val labelRes: Int)

    private val SKIP_INTRO_NOINTRO = listOf(Suggestion("-nointro", R.string.launch_option_skip_intro))

    private val BY_STEAM_APP_ID = mapOf(
        409710 to SKIP_INTRO_NOINTRO,
        409720 to SKIP_INTRO_NOINTRO,
    )

    private val BY_STORE_ID = mapOf(
        (Store.GOG.id to "1076253521") to SKIP_INTRO_NOINTRO,
        (Store.GOG.id to "1482265668") to SKIP_INTRO_NOINTRO,
    )

    private val BY_EXE_NAME = mapOf(
        "bioshockhd.exe" to SKIP_INTRO_NOINTRO,
        "bioshock2hd.exe" to SKIP_INTRO_NOINTRO,
    )

    private val KNOWN_REL_EXES = listOf(
        "Build/Final/Bioshock2HD.exe" to "bioshock2hd.exe",
        "Build/Final/BioshockHD.exe" to "bioshockhd.exe",
    )

    fun forGame(game: Library.SteamGame, selectedExe: String? = null): List<Suggestion> {
        if (game.source == Library.SOURCE_STEAM && game.library != Library.ADDED) {
            BY_STEAM_APP_ID[game.appId]?.let { return it }
        }
        game.storeId?.let { id ->
            BY_STORE_ID[game.source to id]?.let { return it }
        }
        val folder = game.gameFiles ?: return emptyList()
        return forFolder(folder, selectedExe)
    }

    internal fun forExePath(exePath: String): List<Suggestion> {
        val name = exePath.replace('\\', '/').substringAfterLast('/').lowercase()
        return BY_EXE_NAME[name].orEmpty()
    }

    internal fun forFolder(folder: File, selectedExe: String? = null): List<Suggestion> {
        if (!selectedExe.isNullOrEmpty()) {
            forExePath(selectedExe).takeIf { it.isNotEmpty() }?.let { return it }
        }
        val sidecarExe = runCatching { StoreGameSidecar.read(folder)?.exe }.getOrNull()
        if (sidecarExe != null) {
            forExePath(sidecarExe).takeIf { it.isNotEmpty() }?.let { return it }
        }
        for ((rel, name) in KNOWN_REL_EXES) {
            if (File(folder, rel).isFile) return BY_EXE_NAME.getValue(name)
        }
        val direct = folder.listFiles()?.firstOrNull { it.isFile && it.name.lowercase() in BY_EXE_NAME }
        if (direct != null) return BY_EXE_NAME.getValue(direct.name.lowercase())
        return emptyList()
    }

    private data class Token(val raw: String, val decoded: String, val start: Int, val end: Int, val plain: Boolean)
    private data class Parsed(val tokens: List<Token>, val malformed: Boolean)

    private fun isRunnerSpace(c: Char): Boolean = c == ' ' || c == '\t' || c == '\r' || c == '\n'

    private fun parse(options: String): Parsed {
        val tokens = mutableListOf<Token>()
        var i = 0
        val n = options.length
        var malformed = false
        while (i < n) {
            while (i < n && isRunnerSpace(options[i])) i++
            if (i >= n) break
            val start = i
            val decoded = StringBuilder()
            var quote: Char? = null
            var hasQuotes = false
            var hasEscape = false
            while (i < n) {
                val c = options[i]
                if (quote == '"') {
                    if (c == '\\' && i + 1 < n && (options[i + 1] == '"' || options[i + 1] == '\\')) {
                        hasEscape = true
                        decoded.append(options[i + 1])
                        i += 2
                        continue
                    }
                    if (c == '"') quote = null else decoded.append(c)
                } else if (quote == '\'') {
                    if (c == '\'') quote = null else decoded.append(c)
                } else if (c == '\\') {
                    if (i + 1 >= n) {
                        malformed = true
                        hasEscape = true
                        i++
                        break
                    }
                    hasEscape = true
                    decoded.append(options[i + 1])
                    i += 2
                    continue
                } else if (c == '"' || c == '\'') {
                    quote = c
                    hasQuotes = true
                } else if (isRunnerSpace(c)) {
                    break
                } else {
                    decoded.append(c)
                }
                i++
            }
            if (quote != null) malformed = true
            tokens += Token(options.substring(start, i), decoded.toString(), start, i, !hasQuotes && !hasEscape)
        }
        return Parsed(tokens, malformed)
    }

    private fun argStartIndex(tokens: List<Token>): Int {
        val cmd = tokens.indexOfFirst { it.decoded == "%command%" }
        return if (cmd >= 0) cmd + 1 else 0
    }

    fun canEdit(options: String): Boolean = !parse(options).malformed

    fun isEnabled(options: String, flag: String): Boolean {
        val parsed = parse(options)
        if (parsed.malformed) return false
        val tokens = parsed.tokens
        val from = argStartIndex(tokens)
        for (i in from until tokens.size) {
            val token = tokens[i]
            if (token.plain && token.raw.equals(flag, ignoreCase = true)) return true
        }
        return false
    }

    private fun protectTrimmedWhitespace(text: String): String =
        protectLeadingTrimmedWhitespace(protectTrailingTrimmedWhitespace(text))

    private fun protectLeadingTrimmedWhitespace(text: String): String {
        var start = 0
        while (start < text.length && isRunnerSpace(text[start])) start++
        if (start >= text.length || !text[start].isWhitespace()) return text
        var end = start
        while (end < text.length && text[end].isWhitespace() && !isRunnerSpace(text[end])) end++
        return "${text.substring(0, start)}\"${text.substring(start, end)}\"${text.substring(end)}"
    }

    private fun protectTrailingTrimmedWhitespace(text: String): String {
        val last = parse(text).tokens.lastOrNull() ?: return text
        if (last.end == 0 || !text[last.end - 1].isWhitespace()) return text
        var pos = last.start
        var quote: Char? = null
        val trailingWs = mutableListOf<Pair<Int, Char>>()
        while (pos < last.end) {
            val c = text[pos]
            if (quote == '"') {
                trailingWs.clear()
                if (c == '\\' && pos + 1 < last.end && (text[pos + 1] == '"' || text[pos + 1] == '\\')) {
                    pos += 2; continue
                }
                if (c == '"') quote = null
            } else if (quote == '\'') {
                trailingWs.clear()
                if (c == '\'') quote = null
            } else if (c == '\\' && pos + 1 < last.end) {
                if (text[pos + 1].isWhitespace()) trailingWs += pos to text[pos + 1]
                else trailingWs.clear()
                pos += 2; continue
            } else if (c == '"' || c == '\'') {
                trailingWs.clear()
                quote = c
            } else if (c.isWhitespace()) {
                trailingWs += pos to c
            } else {
                trailingWs.clear()
            }
            pos++
        }
        if (trailingWs.isEmpty()) return text
        val cut = trailingWs.first().first
        val ws = buildString { for ((_, ch) in trailingWs) append(ch) }
        return "${text.substring(0, cut)}\"$ws\"${text.substring(last.end)}"
    }

    fun setEnabled(options: String, flag: String, enabled: Boolean): String {
        val parsed = parse(options)
        if (parsed.malformed) return options
        val tokens = parsed.tokens
        val from = argStartIndex(tokens)
        val matches = HashSet<Int>()
        for (i in from until tokens.size) {
            val token = tokens[i]
            if (token.plain && token.raw.equals(flag, ignoreCase = true)) matches += i
        }
        if (enabled) {
            if (matches.isNotEmpty()) return options
            if (tokens.isEmpty()) return flag
            return protectLeadingTrimmedWhitespace("${options.substring(0, tokens.last().end)} $flag")
        }
        if (matches.isEmpty()) return options
        val kept = tokens.indices.filter { it !in matches }
        if (kept.isEmpty()) return ""
        val out = StringBuilder(options.length)
        if (kept.first() == 0) out.append(options, 0, tokens[0].start)
        for (k in kept.indices) {
            val idx = kept[k]
            val token = tokens[idx]
            if (k > 0) {
                val prevIdx = kept[k - 1]
                val gapEnd = if (idx == prevIdx + 1) token.start else tokens[prevIdx + 1].start
                out.append(options, tokens[prevIdx].end, gapEnd)
            }
            out.append(options, token.start, token.end)
        }
        if (kept.last() == tokens.lastIndex) out.append(options, tokens.last().end, options.length)
        return protectTrimmedWhitespace(out.toString())
    }

    fun toggle(options: String, flag: String): String =
        setEnabled(options, flag, !isEnabled(options, flag))
}
