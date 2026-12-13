package com.droiddeck.launcher.gameport.core.sync

import com.droiddeck.launcher.R

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/sync/SteadierNotifier.kt

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.util.Log
import com.droiddeck.launcher.gameport.core.model.PerformanceTuning
import com.droiddeck.launcher.gameport.core.model.RunRules
import com.droiddeck.launcher.gameport.core.settings.GameSettingsStore
import com.droiddeck.launcher.gameport.di.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * After a run that stayed under its frame rate most of the time, says in a short pop-up what would make the game steadier (see [RunRules.adviseSteadier]). The pop-up goes by itself:
 * the card on the game's page keeps the advice. A game is told of once for the resolution and the rate it was played with, not after every run, and not when something else sets its graphics.
 */
@Singleton
class SteadierNotifier @Inject constructor(
    @ApplicationContext private val context: Context,
    private val reports: ReportStore,
    private val settings: GameSettingsStore,
    private val device: com.droiddeck.launcher.gameport.core.device.DeviceProfile,
    private val notifications: com.droiddeck.launcher.gameport.core.install.GamePortNotifications,
) {
    fun runEnded(appId: Int, packageName: String) {
        runCatching {
            val stats = reports.runs.value[packageName] ?: return
            val prefs = context.getSharedPreferences(TAG, Context.MODE_PRIVATE)
            val chosen = settings.get(appId)
            val choices = "${chosen.resolutionPercent}/${chosen.refreshRate}"
            if (prefs.getString(packageName, null) == choices) return
            val platform = com.droiddeck.launcher.gameport.core.model.vr.VrPlatforms.byId(device.vrPlatform?.id)
            if (settings.optimizerState(platform, packageName) != com.droiddeck.launcher.gameport.core.settings.OptimizerState.NONE) return
            val exposed = reports.acceptedRates().ifEmpty { settings.displayRates().rates }
            val advice = RunRules.adviseSteadier(stats, PerformanceTuning.offeredRates(exposed, emptyList()), reports.suspected.value[packageName] == Suspicion.CRASH) ?: return
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (!manager.areNotificationsEnabled()) return
            manager.createNotificationChannel(NotificationChannel(CHANNEL, context.getString(R.string.steadier_channel), NotificationManager.IMPORTANCE_HIGH))
            val rate = advice.rate
            val text = if (rate != null) context.getString(R.string.steadier_text_rate, advice.median, advice.target, rate) else context.getString(R.string.steadier_text_resolution, advice.median, advice.target)
            val open = context.packageManager.getLaunchIntentForPackage(context.packageName)
            val notification = notifications.builder(CHANNEL, R.drawable.ic_gameport_alert_bell, headsUp = true)
                .setContentTitle(context.getString(R.string.steadier_title))
                .setContentText(text)
                .setAutoCancel(true)
                .setTimeoutAfter(SHOWN_MS)
                .apply { if (open != null) setContentIntent(PendingIntent.getActivity(context, 0, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)) }
                .build()
            manager.notify(TAG, appId, notification)
            prefs.edit().putString(packageName, choices).apply()
        }.onFailure { Log.w(TAG, "the notification could not be shown", it) }
    }

    private companion object {
        const val TAG = "GPSteadier"
        const val CHANNEL = "steadier"
        const val SHOWN_MS = 15_000L
    }
}
