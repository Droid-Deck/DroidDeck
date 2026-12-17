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

    fun forGame(game: Library.SteamGame): List<Suggestion> {
        if (game.source == Library.SOURCE_STEAM && game.library != Library.ADDED) {
            BY_STEAM_APP_ID[game.appId]?.let { return it }
        }
        game.storeId?.let { id ->
            BY_STORE_ID[game.source to id]?.let { return it }
        }
        val folder = game.gameFiles ?: return emptyList()
        return forFolder(folder)
    }

    internal fun forExePath(exePath: String): List<Suggestion> {
        val name = exePath.replace('\\', '/').substringAfterLast('/').lowercase()
        return BY_EXE_NAME[name].orEmpty()
    }

    internal fun forFolder(folder: File): List<Suggestion> {
        val sidecarExe = runCatching { StoreGameSidecar.read(folder)?.exe }.getOrNull()
        if (sidecarExe != null) {
            forExePath(sidecarExe).takeIf { it.isNotEmpty() }?.let { return it }
        }
        for ((rel, name) in KNOWN_REL_EXES) {
            if (File(folder, rel).isFile) return BY_EXE_NAME.getValue(name)
        }
        return emptyList()
    }

    private data class Token(val raw: String, val start: Int, val end: Int, val quoted: Boolean)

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
            while (i < n) {
                val c = options[i]
                if (quote != null) {
                    if (c == quote) quote = null
                } else if (c == '"' || c == '\'') {
                    quote = c
                    hasQuotes = true
                } else if (c.isWhitespace()) {
                    break
                }
                i++
            }
            tokens += Token(options.substring(start, i), start, i, hasQuotes)
        }
        return tokens
    }

    private fun argStartIndex(tokens: List<Token>): Int {
        val cmd = tokens.indexOfFirst { !it.quoted && it.raw == "%command%" }
        return if (cmd >= 0) cmd + 1 else 0
    }

    fun isEnabled(options: String, flag: String): Boolean {
        val tokens = tokenize(options)
        val from = argStartIndex(tokens)
        for (i in from until tokens.size) {
            val token = tokens[i]
            if (!token.quoted && token.raw.equals(flag, ignoreCase = true)) return true
        }
        return false
    }

    fun toggle(options: String, flag: String): String {
        val trimmed = options.trim()
        val tokens = tokenize(trimmed)
        val from = argStartIndex(tokens)
        val kept = tokens.filterIndexed { index, token ->
            index < from || token.quoted || !token.raw.equals(flag, ignoreCase = true)
        }
        if (kept.size != tokens.size) {
            return kept.joinToString(" ") { it.raw }
        }
        return if (trimmed.isEmpty()) flag else "$trimmed $flag"
    }
}
