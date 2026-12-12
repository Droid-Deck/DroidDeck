package com.droiddeck.launcher.ports

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Install results for ports' APKs; not exported, so only DroidDeck's own PendingIntents reach it. */
class PortInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == PortApk.ACTION_STATUS) PortApk.onStatus(context, intent)
    }
}
