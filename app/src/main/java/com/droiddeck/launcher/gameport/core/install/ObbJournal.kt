package com.droiddeck.launcher.gameport.core.install

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/install/ObbJournal.kt

import android.content.Context
import java.io.File

/**
 * The last thing the expansion-file naming rule saw and did for each game, on each side: GamePort's ([APP]) and the hook's in the game ([HOOK]), with the signals the
 * game wrote about its files ([SIGNALS]). Kept in GamePort's own storage, one short text per side, and read back by a problem report.
 */
object ObbJournal {
    const val APP = "app"
    const val HOOK = "hook"
    const val SIGNALS = "signals"

    private const val MAX_CHARS = 400_000
    private val SAFE_PACKAGE = Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)*")

    private fun file(context: Context, packageName: String, side: String): File? =
        if (SAFE_PACKAGE.matches(packageName) && side in setOf(APP, HOOK, SIGNALS)) File(context.filesDir, "obb-journal/$packageName.$side.txt") else null

    fun write(context: Context, packageName: String, side: String, text: String) {
        val target = file(context, packageName, side) ?: return
        runCatching {
            target.parentFile?.mkdirs()
            target.writeText(text.take(MAX_CHARS))
        }
    }

    fun read(context: Context, packageName: String, side: String): String? = runCatching { file(context, packageName, side)?.takeIf { it.isFile }?.readText() }.getOrNull()

    /** Every side of [packageName]'s journal in one text, for a report; null when nothing was written. */
    fun report(context: Context, packageName: String): String? {
        val parts = listOf(APP to "GamePort", HOOK to "hook in the game", SIGNALS to "signals of the game").mapNotNull { (side, title) ->
            read(context, packageName, side)?.let { "== $title ==\n$it" }
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString("\n\n")
    }
}
