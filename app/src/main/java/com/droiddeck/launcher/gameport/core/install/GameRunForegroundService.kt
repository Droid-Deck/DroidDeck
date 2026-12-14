package com.droiddeck.launcher.gameport.core.install

import com.droiddeck.launcher.R

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/install/GameRunForegroundService.kt

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder

/**
 * Keeps GamePort awake while a game runs. A game asks GamePort for its Steam tickets and sends its saves through it, and a headset puts an app that went to the background to sleep
 * (seen on a Quest: a ticket asked a few seconds after the start waited 18 seconds, the game gave up and its online login failed). It does no work itself and holds no lock: the game keeps
 * the device awake. [GameInstallRepository.holdForRunningGame] starts it when a game is there and stops it when the game is gone.
 */
class GameRunForegroundService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, getString(R.string.game_run_channel_name), NotificationManager.IMPORTANCE_LOW))
        val notification = GamePortNotifications(applicationContext, com.droiddeck.launcher.gameport.core.device.DeviceProfile(applicationContext)).builder(CHANNEL_ID, R.drawable.ic_gameport_notification)
            .setContentTitle(getString(R.string.install_notification_title))
            .setContentText(getString(R.string.game_run_notification_text))
            .setOngoing(true)
            .build()
        // Announced even when it is asked to stop: stopping a foreground service that did not announce itself ends the whole app.
        startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        if (intent?.action == ACTION_STOP) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    companion object {
        internal const val ACTION_STOP = "com.droiddeck.launcher.gameport.core.install.STOP_GAME_RUN_SERVICE"
        private const val CHANNEL_ID = "game_run"
        private const val NOTIFICATION_ID = 2
    }
}
