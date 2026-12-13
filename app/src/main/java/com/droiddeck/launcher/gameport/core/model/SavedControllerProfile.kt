package com.droiddeck.launcher.gameport.core.model

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/model/SavedControllerProfile.kt

/**
 * A named copy of the player's controller choices for one game: what each control was sent to, and the ready-made preset it came from (empty for a mix made
 * by hand). Applying it puts the game back exactly as it was when the profile was saved.
 */
data class SavedControllerProfile(val name: String, val overrides: Map<String, String>, val preset: String = "")

/** The profiles of one game, kept as text: one profile per line, its name, its links and its preset apart by a tab. */
object SavedControllerProfiles {
    const val MAX_NAME = 30

    /** More than this many profiles per game: the oldest goes when a new one is saved. */
    const val MAX = 12

    private val PRESETS = ControllerPreset.entries.map { it.key }.toSet()

    /** A name without the characters that would break the text it is kept in, trimmed and cut. */
    fun cleanName(raw: String): String = raw.filterNot { it == '\t' || it == '\n' || it == '\r' }.trim().take(MAX_NAME)

    fun encode(profiles: List<SavedControllerProfile>): String = profiles.joinToString("\n") {
        listOf(cleanName(it.name), it.overrides.entries.joinToString(";") { entry -> "${entry.key}=${entry.value}" }, it.preset.takeIf { p -> p in PRESETS }.orEmpty()).joinToString("\t")
    }

    fun decode(text: String): List<SavedControllerProfile> = text.lines().mapNotNull { line ->
        val parts = line.split('\t')
        val name = cleanName(parts.getOrNull(0).orEmpty())
        if (name.isEmpty()) return@mapNotNull null
        val overrides = parts.getOrNull(1).orEmpty().split(';').mapNotNull { entry ->
            entry.split('=', limit = 2).takeIf { it.size == 2 && it[0].isNotEmpty() }?.let { it[0] to it[1] }
        }.toMap()
        SavedControllerProfile(name, overrides, parts.getOrNull(2).orEmpty().takeIf { it in PRESETS }.orEmpty())
    }.distinctBy { it.name.lowercase() }.take(MAX)

    /** [profile] saved among [profiles]: a profile of the same name (whatever its case) is replaced where it stands, otherwise it is added at the end. */
    fun with(profiles: List<SavedControllerProfile>, profile: SavedControllerProfile): List<SavedControllerProfile> {
        val named = profile.copy(name = cleanName(profile.name))
        if (named.name.isEmpty()) return profiles
        val index = profiles.indexOfFirst { it.name.equals(named.name, ignoreCase = true) }
        return if (index >= 0) profiles.toMutableList().also { it[index] = named } else (profiles + named).takeLast(MAX)
    }

    fun without(profiles: List<SavedControllerProfile>, name: String): List<SavedControllerProfile> = profiles.filterNot { it.name.equals(name, ignoreCase = true) }
}
