package com.droiddeck.launcher.gameport.feature.library

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): feature/library/app/gameport/feature/library/AlertsViewModel.kt

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.droiddeck.launcher.gameport.core.model.AlertDisplay
import com.droiddeck.launcher.gameport.core.install.GameFootprints
import com.droiddeck.launcher.gameport.core.settings.AndroidAlertStore
import com.droiddeck.launcher.gameport.core.sync.AndroidAlertChecker
import com.droiddeck.launcher.gameport.core.sync.AndroidCatalogRepository
import com.droiddeck.launcher.gameport.di.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One game of the bell: its name (the catalog's), why it is told, and whether the player has looked at it. */
data class AlertItem(val appId: Int, val name: String, val wishlist: Boolean, val library: Boolean, val unread: Boolean)

/**
 * What the bell and the card of the home show. [lowStorageBytes] is the free space of this device when it is nearly full, else null: it concerns the whole device, not a game, so it has
 * its own line and counts as one thing to look at for as long as it lasts.
 */
data class AlertsUi(
    val display: AlertDisplay = AlertDisplay.BELL,
    val items: List<AlertItem> = emptyList(),
    val folded: Boolean = false,
    val lowStorageBytes: Long? = null,
) {
    val unreadGames: Int get() = items.count { it.unread }
    val unread: Int get() = unreadGames + if (lowStorageBytes != null) 1 else 0
}

/** Below this much free space, a game that is installed can fail to start or to save (its files and caches have no room). */
const val LOW_STORAGE_BYTES = 2_000_000_000L

/** The bell next to the Discord button: the games of the library and the wishlist that got an Android version, looked for when the home opens. */
@HiltViewModel
class AlertsViewModel @Inject constructor(
    private val store: AndroidAlertStore,
    private val checker: AndroidAlertChecker,
    private val catalog: AndroidCatalogRepository,
    private val footprints: GameFootprints,
) : ViewModel() {
    private val lowStorage = MutableStateFlow<Long?>(null)

    val ui: StateFlow<AlertsUi> = combine(store.book, store.display, store.folded, catalog.observe(), lowStorage) { book, display, folded, android, low ->
        val names = android?.apps?.associate { it.appid to it.name }.orEmpty()
        // Newest first; a game the catalog no longer names has nothing to show.
        // With the alerts about games turned off none of them is shown or counted; the device's own line (storage) is not one of them.
        val items = if (display == AlertDisplay.OFF) emptyList() else book.alerts.asReversed().mapNotNull { alert ->
            names[alert.appId]?.let { AlertItem(alert.appId, it, alert.wishlist, alert.library, !alert.read) }
        }
        AlertsUi(display, items, folded, low)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), AlertsUi(store.display.value, emptyList(), store.folded.value))

    init {
        // Looked for when the home is first made (the app starts), and again when the setting leaves "off".
        viewModelScope.launch {
            store.display.map { it != AlertDisplay.OFF }.distinctUntilChanged().filter { it }.collect {
                try {
                    checker.check()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Nothing to tell: the next start looks again.
                }
            }
        }
    }

    /** Measures the free space again: when the home is shown, since the player may have cleared some. */
    fun refreshStorage() {
        viewModelScope.launch {
            val free = withContext(Dispatchers.IO) { footprints.freeBytes() }
            lowStorage.value = free.takeIf { it < LOW_STORAGE_BYTES }
        }
    }

    fun onRead(appId: Int) = store.update { it.read(appId) }

    fun onReadAll() = store.update { it.readAll() }

    fun onFold(folded: Boolean) = store.setFolded(folded)
}
