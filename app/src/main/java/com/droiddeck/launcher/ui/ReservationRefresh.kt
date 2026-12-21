package com.droiddeck.launcher.ui

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import com.droiddeck.launcher.R

class ReservationRefresh : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        BuildWatermark.reload(context)
    }

    companion object {
        const val CHANNEL = "device-reservations"
        private const val ID = 42190

        internal fun notify(context: Context, state: DeviceReservation?) {
            val manager = context.getSystemService(NotificationManager::class.java)
            val lease = state?.agent
            if (state == null || lease == null || state.claim.isEmpty()) {
                manager.cancel(ID)
                return
            }
            if (!manager.areNotificationsEnabled()) return
            val remaining = lease.getLong("until") * 1000 - SystemClock.elapsedRealtime()
            if (remaining <= 0) return
            manager.createNotificationChannel(NotificationChannel(CHANNEL,
                context.getString(R.string.reservations_title), NotificationManager.IMPORTANCE_LOW))
            val open = PendingIntent.getActivity(context, 0,
                Intent(context, ReservationActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE)
            val take = PendingIntent.getBroadcast(context, 0,
                Intent(context, ReservationTakeover::class.java)
                    .setData(Uri.fromParts("reservation", state.claim, null)), PendingIntent.FLAG_IMMUTABLE)
            manager.notify(ID, Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_session)
                .setContentTitle(context.getString(if (state.pending) R.string.reservations_pending else R.string.reservations_busy))
                .setContentText(lease.optString("owner"))
                .setVisibility(Notification.VISIBILITY_SECRET)
                .setWhen(System.currentTimeMillis() + remaining)
                .setUsesChronometer(true).setChronometerCountDown(true)
                .setTimeoutAfter(remaining).setOngoing(true).setOnlyAlertOnce(true)
                .setContentIntent(open)
                .addAction(Notification.Action.Builder(null, context.getString(R.string.reservations_take), take).build())
                .build())
        }
    }
}

class ReservationTakeover : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        runCatching {
            val state = DeviceReservation.read(context)
            if (state.claim.isNotEmpty() && state.claim == intent.data?.schemeSpecificPart) {
                state.save(context, DeviceReservation.Action.RESERVE)
            } else BuildWatermark.reload(context)
        }.onFailure {
            android.widget.Toast.makeText(context, R.string.reservations_error, android.widget.Toast.LENGTH_LONG).show()
        }
    }
}
