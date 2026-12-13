package com.droiddeck.launcher.gameport.core.model

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/model/AndroidAlerts.kt

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** How the alerts about new Android games show: the bell alone (the default), the bell and a card on the home, or nothing. */
enum class AlertDisplay(val id: String) {
    BELL("bell"),
    BELL_AND_CARD("bell_card"),
    OFF("off"),
    ;

    companion object {
        fun of(id: String?): AlertDisplay = entries.firstOrNull { it.id == id } ?: BELL
    }
}

/** A game the player owns or wishes for, which now has an Android version: why it is told ([wishlist], [library]) and when it was found. */
@Serializable
data class AndroidAlert(val appId: Int, val wishlist: Boolean, val library: Boolean, val foundAt: Long, val read: Boolean = false)

/**
 * The alerts about games that get an Android version, as plain data so the rules are tested without a device. [known] are the apps the catalog already listed the last time it was looked at:
 * the first look only learns them (a whole catalog is not news), and from then on every app that is new in the catalog and that the account owns or has on its wishlist is an alert.
 */
@Serializable
data class AlertBook(val known: Set<Int> = emptySet(), val alerts: List<AndroidAlert> = emptyList(), val maybe: Set<Int> = emptySet()) {
    val unread: List<AndroidAlert> get() = alerts.filter { !it.read }

    /**
     * Looks at the catalog again. [android] is every app the catalog lists, [owned] the apps of the account and [wished] its wishlist, each null when it could not be read. An app new in the
     * catalog that is in neither list is looked at once more the next time, because a list read in part (a library still being scanned, a wishlist answered badly) would make it look
     * unwanted for good: only when it is still in neither is it forgotten. One that cannot be told because a list is missing is looked at again next time, never lost.
     */
    fun checked(android: Set<Int>, owned: Set<Int>?, wished: Set<Int>?, now: Long): AlertBook {
        if (android.isEmpty()) return this
        if (known.isEmpty()) return copy(known = android)
        val told = alerts.mapTo(HashSet()) { it.appId }
        val found = ArrayList<AndroidAlert>()
        val decided = HashSet<Int>()
        val doubtful = HashSet<Int>()
        for (appId in android - known) {
            val inLibrary = owned?.contains(appId)
            val onWishlist = wished?.contains(appId)
            val yes = inLibrary == true || onWishlist == true
            if (yes && appId !in told) found += AndroidAlert(appId, wishlist = onWishlist == true, library = inLibrary == true, foundAt = now)
            when {
                yes -> decided += appId
                inLibrary != null && onWishlist != null -> if (appId in maybe) decided += appId else doubtful += appId
            }
        }
        return copy(known = known + decided, alerts = (alerts + found).takeLast(MAX_ALERTS), maybe = (maybe + doubtful - decided).intersect(android))
    }

    /** The player looked at the alert of this game. */
    fun read(appId: Int): AlertBook = copy(alerts = alerts.map { if (it.appId == appId) it.copy(read = true) else it })

    fun readAll(): AlertBook = copy(alerts = alerts.map { it.copy(read = true) })

    /** The alert is taken off the list (the player has the game, or no longer wants to hear of it). */
    fun dismissed(appId: Int): AlertBook = copy(alerts = alerts.filter { it.appId != appId })

    fun toJson(): String = json.encodeToString(serializer(), this)

    companion object {
        /** The oldest alerts go first: a list that was never looked at does not grow for ever. */
        const val MAX_ALERTS = 50

        private val json = Json { ignoreUnknownKeys = true }

        fun fromJson(text: String?): AlertBook = runCatching { json.decodeFromString(serializer(), text.orEmpty()) }.getOrDefault(AlertBook())
    }
}
