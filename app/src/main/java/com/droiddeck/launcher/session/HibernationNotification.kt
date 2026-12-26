package com.droiddeck.launcher.session

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.droiddeck.launcher.R
import com.droiddeck.launcher.SessionActivity

internal object HibernationNotification {
    private const val ID = 1002

    fun restoreIntent(context: Context, slot: String) = Intent(context, SessionActivity::class.java)
        .putExtra(SessionService.EXTRA_MODE, SessionService.MODE_STEAM)
        .putExtra(SessionService.EXTRA_RESTORE_SNAPSHOT, true)
        .putExtra(SessionService.EXTRA_SNAPSHOT_SLOT, slot)

    fun show(context: Context, saved: SessionSnapshots.Saved) {
        val resume = PendingIntent.getActivity(context, ID, restoreIntent(context, saved.id),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notification = Notification.Builder(context, SessionService.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_session)
            .setContentTitle(context.getString(R.string.hibernated_title, saved.gameTitle ?: "Steam"))
            .setContentText(context.getString(R.string.hibernated_resume))
            .setContentIntent(resume)
            .setAutoCancel(true)
            .build()
        context.getSystemService(NotificationManager::class.java)?.notify(saved.id, ID, notification)
    }

    fun cancel(context: Context, slot: String) {
        context.getSystemService(NotificationManager::class.java)?.cancel(slot, ID)
    }

    fun cancelAll(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.activeNotifications.filter { it.id == ID }.forEach { manager.cancel(it.tag, ID) }
    }
}
