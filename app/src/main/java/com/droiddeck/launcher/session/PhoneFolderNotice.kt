package com.droiddeck.launcher.session

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import com.droiddeck.launcher.R

/** Tells the user what happened to a file a program left in a chosen folder (PhoneFolderBridge.rescue). */
internal object PhoneFolderNotice {
    private const val CHANNEL_ID = "phone_folders"

    fun savedAs(context: Context, folder: String, name: String, savedAs: String) =
        post(context, context.getString(R.string.phone_folder_saved_as_title),
            context.getString(R.string.phone_folder_saved_as, name, folder, savedAs))

    fun kept(context: Context, folder: String, name: String, keptIn: String) =
        post(context, context.getString(R.string.phone_folder_kept_title),
            context.getString(R.string.phone_folder_kept, name, folder, keptIn))

    private fun post(context: Context, title: String, text: String) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        runCatching {
            manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, context.getString(R.string.phone_folder_channel), NotificationManager.IMPORTANCE_DEFAULT))
            manager.notify(text.hashCode(), Notification.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_session)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_STATUS)
                .build())
        }
    }
}
