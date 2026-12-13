package com.droiddeck.launcher.gameport.core.model

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/model/ObbTroubleshoot.kt

/**
 * The checks of the expansion files of an Unreal game, as plain functions of what lies in its `Android/obb/<package>` folder, for the troubleshooting the player asks for.
 *
 * Which name each file must carry is not decided here: one rule, shared by GamePort and the hook (`com.droiddeck.launcher.gameport.hook.ObbRule`), reads it from the engine of the installed
 * APK. The engines do not all agree: Moss II (UE4) opens `main.<C>` and `patch.<C>`, C being the version code Android gives the installed game, raised or not; Red Matter 1
 * and 2 open `main.<C>`, `patch.0` (a number of its own) and `overflow1` without a number; Unity opens `main.<C>`. No engine asks for the code the game came with as such.
 */
object ObbTroubleshoot {
    /** A file renamed inside the game's folder: [from] is the name it had, [to] the one the game opens. */
    data class Rename(val from: String, val to: String)

    /** Why an Unreal game's expansion files cannot be put right by renaming them: they are not there, or one is empty. */
    enum class ReinstallReason { NO_MAIN_FILE, EMPTY_FILE, REPORTED_MISSING }

    /**
     * Why the game has to be given its expansion files again, or null when nothing says so. [expectsExpansion] is true when the game has expansion files (what Steam lists for it,
     * or what was written down at its install). Only for an Unreal game: another engine's folder is not read here.
     */
    fun reinstallReason(files: Map<String, Long>, packageName: String, original: String?, unreal: Boolean, expectsExpansion: Boolean): ReinstallReason? {
        if (!unreal || !expectsExpansion) return null
        val regex = Regex("^(main|patch|overflow\\d+)(?:\\.(\\d+))?\\.(${listOfNotNull(packageName, original).distinct().joinToString("|") { Regex.escape(it) }})\\.obb$")
        val expansion = files.filterKeys { regex.matches(it) }
        if (expansion.keys.none { it.startsWith("main.") }) return ReinstallReason.NO_MAIN_FILE
        if (expansion.values.any { it == 0L }) return ReinstallReason.EMPTY_FILE
        return null
    }
}
