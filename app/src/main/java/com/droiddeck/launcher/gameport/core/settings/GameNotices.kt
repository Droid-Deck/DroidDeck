package com.droiddeck.launcher.gameport.core.settings

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/settings/GameNotices.kt

import android.content.Context
import com.droiddeck.launcher.gameport.core.device.DeviceProfile
import com.droiddeck.launcher.gameport.core.model.GameNotice
import com.droiddeck.launcher.gameport.core.model.GameNoticeList
import com.droiddeck.launcher.gameport.di.ApplicationContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * The messages the developer shows on the page of a game, apart from its compatibility (kept in the relay, edited in the console): the same way as the list of incompatible games, the
 * last list read is kept on this device and asked again when it is old, and a list that cannot be read never replaces the one in use. A message is told when the game starts until the
 * player presses "Understood" ([told]), and stays on the page of the game.
 */
@Singleton
class GameNotices @Inject constructor(@ApplicationContext private val context: Context, private val device: DeviceProfile) {
    private val prefs = context.getSharedPreferences("gameport_game_notices", Context.MODE_PRIVATE)
    private val _told = MutableStateFlow(prefs.getStringSet(TOLD, emptySet()).orEmpty().toSet())

    private val debuggable = context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
    private val kept = File(context.cacheDir, "notices-relay.json")
    private val lock = Mutex()
    internal var fetch: suspend () -> String? = { download(if (debuggable) "$RELAY/test/notices" else "$RELAY/notices") }
    internal var now: () -> Long = System::currentTimeMillis

    /** What this device is called, to tell the messages limited to some devices from the others: its kind, what it calls itself and its codename. */
    private val deviceNames: Set<String> by lazy { setOfNotNull(device.kind, device.model, device.codename) }

    private fun mine(list: GameNoticeList): GameNoticeList = list.forDevice(deviceNames)

    private val _list = MutableStateFlow(mine(runCatching { kept.readText() }.getOrNull()?.let(GameNoticeList::fromRelay) ?: GameNoticeList()))

    /** The messages in use, as they hold for this device, and what they become when the relay says otherwise. */
    val lists: StateFlow<GameNoticeList> = _list.asStateFlow()

    /** The messages in use now. */
    val list: GameNoticeList get() = _list.value

    /** The messages the player pressed "Understood" on, each as [GameNotice.toldKey]. */
    val told: StateFlow<Set<String>> = _told.asStateFlow()

    /** The message of [appId] still to tell when the game starts, or null. */
    fun pending(appId: Int): GameNotice? = list.pending(appId, _told.value)

    fun acknowledge(notice: GameNotice) {
        val updated = _told.value + notice.toldKey
        prefs.edit().putStringSet(TOLD, updated).apply()
        _told.value = updated
    }

    /** Asks the relay again when what is kept is old (or was never read). Safe to call whenever a page opens. */
    suspend fun refreshIfStale() {
        lock.withLock {
            if (!com.droiddeck.launcher.gameport.core.model.RelayRefresh.due(if (kept.exists()) now() - kept.lastModified() else null, if (debuggable) com.droiddeck.launcher.gameport.core.model.RelayRefresh.DEBUG_MS else com.droiddeck.launcher.gameport.core.model.RelayRefresh.INCOMPATIBLE_MS)) return
            val text = fetch() ?: return
            val read = GameNoticeList.fromRelay(text) ?: return
            runCatching { kept.writeText(text) }
            _list.value = mine(read)
        }
    }

    private suspend fun download(address: String): String? = withContext(Dispatchers.IO) {
        val connection = URL(address).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            if (connection.responseCode == HttpURLConnection.HTTP_OK) connection.inputStream.bufferedReader().use { it.readText() } else null
        } catch (e: java.io.IOException) {
            null
        } finally {
            connection.disconnect()
        }
    }

    private companion object {
        const val RELAY = "https://gameport-relay.gameport.workers.dev"
        const val TIMEOUT_MS = 10_000
        const val TOLD = "told"
    }
}
