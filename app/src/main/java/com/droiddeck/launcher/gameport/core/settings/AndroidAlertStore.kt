package com.droiddeck.launcher.gameport.core.settings

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/settings/AndroidAlertStore.kt

import android.content.Context
import com.droiddeck.launcher.gameport.core.model.AlertBook
import com.droiddeck.launcher.gameport.core.model.AlertDisplay
import com.droiddeck.launcher.gameport.di.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The alerts about games that get an Android version (see [AlertBook] for the rules), how they show, and whether the card of the home is folded: all kept on this device. Nothing here
 * leaves it.
 */
@Singleton
class AndroidAlertStore @Inject constructor(@ApplicationContext context: Context) {
    private val prefs = context.getSharedPreferences("gameport_android_alerts", Context.MODE_PRIVATE)
    private val _book = MutableStateFlow(AlertBook.fromJson(prefs.getString(BOOK, null)))
    private val _display = MutableStateFlow(AlertDisplay.of(prefs.getString(DISPLAY, null)))
    private val _folded = MutableStateFlow(prefs.getBoolean(FOLDED, false))

    val book: StateFlow<AlertBook> = _book.asStateFlow()

    /** How the alerts show: the bell alone by default. */
    val display: StateFlow<AlertDisplay> = _display.asStateFlow()

    /** The card of the home is folded to the bell. */
    val folded: StateFlow<Boolean> = _folded.asStateFlow()

    @Synchronized
    fun update(change: (AlertBook) -> AlertBook) {
        val next = change(_book.value)
        if (next == _book.value) return
        prefs.edit().putString(BOOK, next.toJson()).apply()
        _book.value = next
    }

    fun setDisplay(value: AlertDisplay) {
        prefs.edit().putString(DISPLAY, value.id).apply()
        _display.value = value
    }

    fun setFolded(value: Boolean) {
        prefs.edit().putBoolean(FOLDED, value).apply()
        _folded.value = value
    }

    private companion object {
        const val BOOK = "book"
        const val DISPLAY = "display"
        const val FOLDED = "folded"
    }
}
