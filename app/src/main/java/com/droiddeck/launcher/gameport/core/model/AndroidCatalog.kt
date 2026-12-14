package com.droiddeck.launcher.gameport.core.model

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/model/AndroidCatalog.kt

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * A Steam app that has an Android build, as the catalog repository publishes it (see its README). Every field but the ids has a default, so a file
 * from a later version that drops or adds one is still read.
 */
@Serializable
data class AndroidApp(
    val appid: Int,
    val name: String,
    /** `game`, `demo` or `beta`. */
    val type: String = "game",
    val parent: Int? = null,
    val vr: Boolean = false,
    /** `only`, `supported` or `none`. */
    val vrMode: String = "none",
    /** `ready`: a build is published; `unreleased`: an Android depot exists but nothing can be installed yet. */
    val android: String = "unreleased",
    val installable: Boolean = false,
    val runtime: String? = null,
    val release: String? = null,
    val developer: List<String> = emptyList(),
    val reviewPercent: Int? = null,
    val controller: String? = null,
    val tags: List<Int> = emptyList(),
    /** The catalog says Steam files it as sexual content, from all its tags and its content descriptors (a demo that has no tags included). Absent means no. */
    val adult: Boolean = false,
    val store: String? = null,
    val cover: String? = null,
    val header: String? = null,
    val capsule: String? = null,
    val installBytes: Long = 0,
    val downloadBytes: Long = 0,
) {
    /** The catalog marks it adult, or one of the tags that tell it holds nudity or sexual content is among the ones it keeps (an older file has no mark). */
    val isAdult: Boolean get() = adult || tags.any { it in ADULT_TAGS }

    companion object {
        /** The store tags of adult content: Nudity, Sexual Content, NSFW and Hentai. */
        val ADULT_TAGS = setOf(6650, 12095, 24904, 9130)
    }
}

@Serializable
data class AndroidCatalog(
    val v: Int = 1,
    val count: Int = 0,
    val apps: List<AndroidApp> = emptyList(),
) {
    fun of(appId: Int): AndroidApp? = apps.firstOrNull { it.appid == appId }

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        /** The file, or null when it cannot be read or is not a catalog this version understands. */
        fun parse(text: String?): AndroidCatalog? =
            runCatching { json.decodeFromString(serializer(), text.orEmpty()) }.getOrNull()?.takeIf { it.v == 1 && it.apps.isNotEmpty() }
    }
}
