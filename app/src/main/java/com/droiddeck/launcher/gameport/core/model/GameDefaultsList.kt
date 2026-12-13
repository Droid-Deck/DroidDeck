package com.droiddeck.launcher.gameport.core.model

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/model/GameDefaultsList.kt

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * What the developer's console tells the app about the games, as the relay publishes it (see its README): the games that declare the headset's passthrough
 * ([passthrough]), the controls Automatic gives a game ([controls]), the workarounds with their words and the games they are on for, by family ([workarounds], [workaroundsMeta], [workaroundsPico]) and the arguments to start a game with ([launchArgs], empty for no argument; a game that is not there has nothing said; see [LaunchOptions.isListLine]). Both apply where the
 * player did not choose. A setting this version does not know is left out, and so is a value it does not know.
 */
data class GameDefaultsList(
    val passthrough: Set<Int> = emptySet(),
    val launchArgs: Map<Int, String> = emptyMap(),
    val controls: Map<Int, PresentedControllers> = emptyMap(),
    val mappingQuest: Map<Int, String> = emptyMap(),
    val mappingPico: Map<Int, String> = emptyMap(),
    val workarounds: Map<String, WorkaroundText> = emptyMap(),
    val workaroundsMeta: Map<Int, Set<String>> = emptyMap(),
    val workaroundsPico: Map<Int, Set<String>> = emptyMap(),
) {
    /** The workarounds the list switches on for [appId] on a device of [family] (`meta`, `pico`). */
    fun workaroundsFor(appId: Int, family: String?): Set<String> = when (family) {
        "meta" -> workaroundsMeta[appId]
        "pico" -> workaroundsPico[appId]
        else -> null
    }.orEmpty()

    /** The mapping named for [appId] on a device of [family] (`meta`, `pico`): a preset's key or links, empty when none. */
    fun mappingFor(appId: Int, family: String?): String = when (family) {
        "meta" -> mappingQuest[appId]
        "pico" -> mappingPico[appId]
        else -> null
    }.orEmpty()

    /** What Automatic gives [appId]; [PresentedControllers.AUTO] when the list says nothing. */
    fun controlsFor(appId: Int): PresentedControllers = controls[appId] ?: PresentedControllers.AUTO

    companion object {
        private val json = Json { ignoreUnknownKeys = true }
        private val WORKAROUND_ID = Regex("[a-z][a-z0-9_]{0,31}")

        /** The relay's answer, or null when it is not one: a bad answer never replaces the list in use. */
        fun fromRelay(text: String?): GameDefaultsList? = runCatching {
            val root = json.parseToJsonElement(text.orEmpty()).jsonObject
            require(root.getValue("v").jsonPrimitive.int == 1)
            val games = root.getValue("games").jsonObject.mapNotNull { (id, settings) -> id.toIntOrNull()?.let { it to settings.jsonObject } }
            fun mappings(key: String) = games.mapNotNull { (id, settings) ->
                val text = (settings[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
                text?.takeIf { word -> ControllerPreset.entries.any { it.key == word } || ControllerFingerprint.parse(word) != null }?.let { id to it }
            }.toMap()
            fun ids(key: String) = games.mapNotNull { (id, settings) ->
                val words = (settings[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.split(',')?.filter(WORKAROUND_ID::matches)?.toSet()
                words?.takeIf { it.isNotEmpty() }?.let { id to it }
            }.toMap()
            // Read apart from the rest: a block that is not as expected leaves the other settings as they are.
            val told = runCatching {
                root["workarounds"]?.jsonObject.orEmpty().mapNotNull { (id, words) ->
                    fun said(key: String) = (words.jsonObject[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()
                    val text = WorkaroundText(said("name_en"), said("name_fr"), said("text_en"), said("text_fr"))
                    (id to text).takeIf { WORKAROUND_ID.matches(id) && listOf(text.nameEn, text.nameFr).none { it.isEmpty() } }
                }.toMap()
            }.getOrDefault(emptyMap())
            GameDefaultsList(
                workarounds = told,
                workaroundsMeta = ids("workarounds_meta"),
                workaroundsPico = ids("workarounds_pico"),
                mappingQuest = mappings("mapping_quest"),
                mappingPico = mappings("mapping_pico"),
                controls = games.mapNotNull { (id, settings) ->
                    val word = (settings["controls"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                    PresentedControllers.of(word).takeIf { it != PresentedControllers.AUTO }?.let { id to it }
                }.toMap(),
                passthrough = games.filter { (_, settings) -> settings["passthrough"]?.jsonPrimitive?.contentOrNull == "on" }.map { it.first }.toSet(),
                launchArgs = games.mapNotNull { (id, settings) ->
                    (settings["launch_args"] as? JsonPrimitive)?.takeIf { it.isString && LaunchOptions.isListLine(it.content) }?.let { id to it.content.trim() }
                }.toMap(),
            )
        }.getOrNull()
    }
}
