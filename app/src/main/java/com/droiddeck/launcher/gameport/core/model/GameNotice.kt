package com.droiddeck.launcher.gameport.core.model

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/model/GameNotice.kt

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * A message the developer shows on the page of one game (kept in the relay, edited in the console), apart from its compatibility: a game with a message is neither incompatible nor
 * flagged. [tone] is "warning" (in orange: something to do or to know first) or "info". [devices] limits it to some devices (none: every device), [codes] are the model codes of the
 * named ones. The player is told when the game starts until they press "Understood"; the message stays on the page of the game.
 */
@Serializable
data class GameNotice(
    val appId: Int,
    val id: String,
    val name: String = "",
    val tone: String = "warning",
    val devices: List<String> = emptyList(),
    val codes: List<String> = emptyList(),
    val title: Localized,
    val text: Localized,
) {
    val isInfo: Boolean get() = tone == "info"

    /** Whether the message holds for a device that goes by these names. */
    fun appliesTo(names: Set<String>): Boolean = heldOnDevice(devices, codes, names)

    /** What is kept when the player acknowledges the message: the game and the message. Another id is another message, told again. */
    val toldKey: String get() = GameNoticeList.toldKey(appId, id)
}

/** The messages of every game, as the relay publishes them (`/notices`). */
@Serializable
data class GameNoticeList(val notices: List<GameNotice> = emptyList()) {
    private val byGame = notices.groupBy { it.appId }

    /** The messages of one game, in the order the relay gives them. */
    fun forGame(appId: Int): List<GameNotice> = byGame[appId].orEmpty()

    /** The list as it holds for a device that goes by these names: a message limited to other devices is left out. */
    fun forDevice(names: Set<String>): GameNoticeList = GameNoticeList(notices.filter { it.appliesTo(names) })

    /** The first message of the game the player has not been told yet when starting it, or null. [told] holds [toldKey] of each one acknowledged. */
    fun pending(appId: Int, told: Set<String>): GameNotice? = forGame(appId).firstOrNull { it.toldKey !in told }

    /** What is wrong with the list, one sentence each: a missing language, a semicolon (the texts are written with commas and periods). Empty when it is fine. */
    fun problems(languages: List<String>): List<String> {
        val found = mutableListOf<String>()
        notices.groupBy { it.appId to it.id }.filter { it.value.size > 1 }.keys.forEach { found += "the message ${it.second} is listed twice for ${it.first}" }
        for (notice in notices) {
            for ((where, text) in listOf("title" to notice.title, "text" to notice.text)) {
                for (language in languages) {
                    val value = text[language]
                    if (value.isNullOrBlank()) found += "${notice.name} ${notice.id} $where: no text in $language"
                    else if (';' in value) found += "${notice.name} ${notice.id} $where ($language): a semicolon"
                }
            }
        }
        return found
    }

    companion object {
        private val relayJson = Json { ignoreUnknownKeys = true }

        /** How an acknowledged message is kept. */
        fun toldKey(appId: Int, id: String): String = "$appId:$id"

        /** The list the relay publishes, or null when the text is not that list, so a bad answer never replaces a good one. */
        fun fromRelay(text: String): GameNoticeList? = runCatching {
            val read = relayJson.decodeFromString(Relay.serializer(), text)
            if (read.v != 1) return null
            GameNoticeList(read.notices)
        }.getOrNull()
    }

    @Serializable
    private class Relay(val v: Int = 0, val notices: List<GameNotice> = emptyList())
}
