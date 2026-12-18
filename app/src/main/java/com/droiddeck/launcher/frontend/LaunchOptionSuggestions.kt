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

    private data class Token(val raw: String, val start: Int, val end: Int, val plain: Boolean)

    private fun tokenize(options: String): List<Token> {
        val tokens = mutableListOf<Token>()
        var i = 0
        val n = options.length
        while (i < n) {
            while (i < n && options[i].isWhitespace()) i++
            if (i >= n) break
            val start = i
            var quote: Char? = null
            var hasQuotes = false
            var hasEscape = false
            while (i < n) {
                val c = options[i]
                if (quote == '"') {
                    if (c == '\\' && i + 1 < n && (options[i + 1] == '"' || options[i + 1] == '\\')) {
                        hasEscape = true
                        i += 2
                        continue
                    }
                    if (c == '"') quote = null
                } else if (quote == '\'') {
                    if (c == '\'') quote = null
                } else if (c == '\\' && i + 1 < n) {
                    hasEscape = true
                    i += 2
                    continue
                } else if (c == '"' || c == '\'') {
                    quote = c
                    hasQuotes = true
                } else if (c.isWhitespace()) {
                    break
                }
                i++
            }
            tokens += Token(options.substring(start, i), start, i, !hasQuotes && !hasEscape)
        }
        return tokens
    }

    private fun argStartIndex(tokens: List<Token>): Int {
        val cmd = tokens.indexOfFirst { it.plain && it.raw == "%command%" }
        return if (cmd >= 0) cmd + 1 else 0
    }

    fun isEnabled(options: String, flag: String): Boolean {
        val tokens = tokenize(options)
        val from = argStartIndex(tokens)
        for (i in from until tokens.size) {
            val token = tokens[i]
            if (token.plain && token.raw.equals(flag, ignoreCase = true)) return true
        }
        return false
    }

    fun toggle(options: String, flag: String): String {
        val tokens = tokenize(options)
        if (tokens.isEmpty()) return flag
        val from = argStartIndex(tokens)
        val remove = HashSet<Int>()
        for (i in from until tokens.size) {
            val token = tokens[i]
            if (token.plain && token.raw.equals(flag, ignoreCase = true)) remove += i
        }
        if (remove.isEmpty()) {
            return "${options.substring(0, tokens.last().end)} $flag"
        }
        val kept = tokens.indices.filter { it !in remove }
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
        return out.toString()
    }
}
