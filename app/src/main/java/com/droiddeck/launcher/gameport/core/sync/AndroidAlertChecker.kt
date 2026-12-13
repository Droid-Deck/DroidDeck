package com.droiddeck.launcher.gameport.core.sync

import com.droiddeck.launcher.R

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/sync/AndroidAlertChecker.kt

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.util.Log
import com.droiddeck.launcher.gameport.core.model.AlertDisplay
import com.droiddeck.launcher.gameport.core.settings.AndroidAlertStore
import com.droiddeck.launcher.gameport.core.steam.SteamLibraryRepository
import com.droiddeck.launcher.gameport.core.steam.WishlistRepository
import com.droiddeck.launcher.gameport.di.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Looks for the games of the account, owned or on its wishlist, that now have an Android version: the catalog is asked again when it is old, its installable apps are compared with the ones
 * already known ([com.droiddeck.launcher.gameport.core.model.AlertBook.checked]), and what is new becomes an alert in the bell (and a notification when the device shows them). Nothing leaves the device.
 * A headset stops GamePort by force when a game is left, which clears what Android would have run later: so this runs when GamePort starts and whenever its home opens, never in the background.
 */
@Singleton
class AndroidAlertChecker @Inject constructor(
    @ApplicationContext private val context: Context,
    private val catalog: AndroidCatalogRepository,
    private val library: SteamLibraryRepository,
    private val wishlist: WishlistRepository,
    private val store: AndroidAlertStore,
    private val notifications: com.droiddeck.launcher.gameport.core.install.GamePortNotifications,
) {
    private val lock = Mutex()
    internal var now: () -> Long = System::currentTimeMillis

    suspend fun check() {
        lock.withLock {
            if (store.display.value == AlertDisplay.OFF) return
            attempt { catalog.refreshIfStale() }
            val ids = catalog.installableIds() ?: return
            val owned = withTimeoutOrNull(OWNED_WAIT_MS) { library.observeLibrary().first { it.ownedAppIds.isNotEmpty() }.ownedAppIds }
            // An empty answer is not trusted: Steam gives the same one for a private or limited list, so it never settles a game as unwanted.
            val wished = attempt { wishlist.all() }?.takeIf { it.isNotEmpty() }
            val before = store.book.value.unread.mapTo(HashSet()) { it.appId }
            store.update { it.checked(ids, owned, wished, now()) }
            val fresh = store.book.value.unread.filter { it.appId !in before }
            Log.i(TAG, "alerts: ${ids.size} installable apps, owned ${owned?.size}, wishlist ${wished?.size}, ${fresh.size} new")
            // The names are the catalog's as the age rules let it be shown: an app they hide is told by nothing.
            val names = catalog.installableApps().orEmpty()
            val shown = fresh.mapNotNull { names[it.appId] }
            if (shown.isNotEmpty()) announce(shown, shown.size)
        }
    }

    /** One notification for what was found: the game when there is one, how many when there are several. Nothing when the device does not show notifications. */
    private fun announce(names: List<String>, count: Int) = runCatching {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (!manager.areNotificationsEnabled()) return@runCatching
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, context.getString(R.string.alert_channel), NotificationManager.IMPORTANCE_DEFAULT).apply { description = context.getString(R.string.alert_channel_description) },
        )
        val text = if (count == 1 && names.size == 1) context.getString(R.string.alert_text_one, names[0]) else context.getString(R.string.alert_text_many, count)
        val open = context.packageManager.getLaunchIntentForPackage(context.packageName)
        val notification = notifications.builder(CHANNEL, R.drawable.ic_gameport_alert_bell, headsUp = true)
            .setContentTitle(context.getString(R.string.alert_title))
            .setContentText(text)
            .setAutoCancel(true)
            .apply { if (open != null) setContentIntent(PendingIntent.getActivity(context, 0, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)) }
            .build()
        manager.notify(NOTIFICATION_ID, notification)
    }.onFailure { Log.w(TAG, "the notification could not be shown", it) }

    /** What [block] gives, or null when it fails; an annulation is never taken for a failure. */
    private suspend fun <T> attempt(block: suspend () -> T): T? = try {
        block()
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    private companion object {
        const val TAG = "GPAlerts"
        const val CHANNEL = "android_alerts"
        const val NOTIFICATION_ID = 0x41_4c
        const val OWNED_WAIT_MS = 3_000L
    }
}
