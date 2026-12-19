package com.droiddeck.launcher.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.util.TypedValue
import android.widget.RemoteViews
import android.widget.Toast
import androidx.annotation.MainThread
import com.droiddeck.launcher.FrontEndActivity
import com.droiddeck.launcher.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.UUID

class WirelessAdbPairingService : Service() {
    override fun attachBaseContext(newBase: android.content.Context) =
        super.attachBaseContext(com.droiddeck.launcher.core.AppLanguage.wrap(newBase))

    sealed interface Stage {
        data object Idle : Stage
        data object Waiting : Stage
        data class CodeNeeded(val error: String? = null) : Stage
        data class Working(val step: String) : Stage
        data object Done : Stage
        data class Failed(val error: String) : Stage
    }

    private val main = Handler(Looper.getMainLooper())
    private var nsd: NsdManager? = null
    private var discovery: NsdManager.DiscoveryListener? = null
    private var pairingHost: String? = null
    private var pairingPort: Int? = null
    private val keypad = WirelessPairingKeypad()
    private var keypadToken = UUID.randomUUID().toString()
    private val working get() = current.value is Stage.Working
    @Volatile private var limitEnabled = false
    @Volatile private var recoverLegacySync = false
    private var operation = WirelessAdbFix.Operation()
    @Volatile private var session = 0
    private val timeout = Runnable {
        Log.w(TAG, "Pairing timed out in ${current.value.javaClass.simpleName}")
        finish(Stage.Failed(getString(R.string.adbpair_timed_out)))
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_KEYPAD -> {
                if (intent.data?.host == keypadToken && current.value is Stage.CodeNeeded && !working) {
                    val key = intent.data?.lastPathSegment?.toIntOrNull()
                    if (key == WirelessPairingKeypad.SUBMIT) {
                        if (keypad.ready && pairingPort != null) onCode(keypad.digits)
                    } else if (key != null && keypad.press(key)) {
                        show(current.value, quietUpdate = true)
                    }
                } else if (current.value == Stage.Idle) {
                    stopSelf(startId)
                }
            }
            ACTION_REPLY -> {
                if (intent.data?.host == keypadToken && current.value is Stage.CodeNeeded && pairingPort != null && !working) {
                    val reply = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(KEY_REPLY)
                    val code = WirelessPairingKeypad.parseReply(reply)
                    Log.i(TAG, "Standard pairing reply received; valid format=${code != null}")
                    if (code == null) show(Stage.CodeNeeded(getString(R.string.adbpair_six_digits)))
                    else onCode(code)
                } else if (current.value == Stage.Idle) {
                    stopSelf(startId)
                }
            }
            ACTION_CANCEL -> finish(Stage.Idle)
            null -> begin(
                intent?.getBooleanExtra(EXTRA_ENABLE_LIMIT, false) == true,
                intent?.getBooleanExtra(EXTRA_RECOVER_LEGACY_SYNC, false) == true,
            )
            else -> if (discovery == null && !working) stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    private fun begin(enableLimit: Boolean, recoverSync: Boolean) {
        if (working) return
        operation.cancel()
        operation = WirelessAdbFix.Operation()
        session++
        resetKeypad()
        ordinaryPairing = !enableLimit && !recoverSync
        limitEnabled = enableLimit
        recoverLegacySync = enableLimit && recoverSync
        pairingHost = null
        pairingPort = null
        publish(Stage.Waiting)
        getSystemService(NotificationManager::class.java)?.cancel(KEYPAD_NOTIFICATION_ID)
        startForeground(NOTIFICATION_ID, notification(Stage.Waiting))
        startDiscovery()
        main.removeCallbacks(timeout)
        main.postDelayed(timeout, TIMEOUT_MS)
    }

    private fun startDiscovery() {
        stopDiscovery()
        val owner = session
        val manager = getSystemService(Context.NSD_SERVICE) as NsdManager
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) { Log.i(TAG, "Pairing discovery started") }
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (serviceInfo.serviceType?.contains(PAIRING_TYPE) != true) return
                runCatching { manager.resolveService(serviceInfo, resolveListener(owner)) }
                    .onFailure { Log.w(TAG, "Could not start pairing service resolution") }
            }
            override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "Pairing discovery start failed: $errorCode")
                main.post { if (owner == session) finish(Stage.Failed(getString(R.string.adbpair_discovery_failed_code, errorCode))) }
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
        }
        runCatching { manager.discoverServices("$PAIRING_TYPE.", NsdManager.PROTOCOL_DNS_SD, listener) }
            .onSuccess { nsd = manager; discovery = listener }
            .onFailure {
                Log.w(TAG, "Could not start pairing discovery")
                finish(Stage.Failed(getString(R.string.adbpair_discovery_failed, it.localizedMessage.toString())))
            }
    }

    private fun resolveListener(owner: Int): NsdManager.ResolveListener {
        return object : NsdManager.ResolveListener {
        override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
            Log.w(TAG, "Pairing service resolution failed: $errorCode")
        }
        override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
            val address = serviceInfo.host ?: return
            if (!WirelessAdbFix.isLocalAddress(address)) return
            main.post {
                if (owner != session || working || current.value == Stage.Done) return@post
                val endpointChanged = pairingHost != address.hostAddress || pairingPort != serviceInfo.port
                pairingHost = address.hostAddress
                pairingPort = serviceInfo.port
                if (endpointChanged) {
                    Log.i(TAG, "Local pairing service resolved; entering CodeNeeded")
                    resetKeypad()
                    show(Stage.CodeNeeded())
                }
            }
        }
        }
    }

    private fun onCode(code: String) {
        val host = pairingHost
        val port = pairingPort
        if (working) return
        if (host == null || port == null) {
            show(Stage.Waiting)
            return
        }
        if (code.length != WirelessPairingKeypad.LENGTH) {
            show(Stage.CodeNeeded(getString(R.string.adbpair_six_digits)))
            return
        }
        resetKeypad()
        val owner = session
        val enable = limitEnabled
        val recoverSync = recoverLegacySync
        val currentOperation = operation
        show(Stage.Working(getString(R.string.adbpair_pairing)))
        Thread({
            val paired = runCatching { kotlinx.coroutines.runBlocking { WirelessAdbFix.pair(this@WirelessAdbPairingService, WirelessAdbFix.LOOPBACK, port, code) } }
            if (paired.isFailure) {
                main.post {
                    if (owner != session) return@post
                    pairingPort = null
                    show(Stage.CodeNeeded(getString(R.string.adbpair_code_rejected)))
                }
                return@Thread
            }
            main.post {
                if (owner != session) return@post
                stopDiscovery()
                show(Stage.Working(getString(R.string.adbpair_connecting)))
            }
            val result = runCatching {
                val connectPort = WirelessAdbFix.localConnectPort(this)
                    ?: error(getString(R.string.adbpair_port_not_found))
                main.post { if (owner == session) show(Stage.Working(getString(R.string.adbpair_applying))) }
                WirelessAdbFix.setChildProcessLimit(this, WirelessAdbFix.LOOPBACK, connectPort, enable, recoverSync, currentOperation)
            }
            main.post {
                if (owner != session) return@post
                finish(result.exceptionOrNull()?.let { Stage.Failed(it.localizedMessage ?: getString(R.string.adbpair_command_failed)) } ?: Stage.Done)
            }
        }, "wireless-adb-pairing").start()
    }

    private fun show(stage: Stage, quietUpdate: Boolean = false) {
        publish(stage)
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (stage is Stage.CodeNeeded) {
            // A new high-priority notification can pop over Settings. Updating the
            // quiet foreground-service notification can leave the keypad in the shade.
            // End any previous indeterminate progress even if this is a code retry.
            if (!quietUpdate) {
                manager.notify(NOTIFICATION_ID, notification(stage, foregroundCodeEntry = true))
                val keypadImportance = manager.getNotificationChannel(CHANNEL_ID)?.importance
                val statusImportance = manager.getNotificationChannel(PROGRESS_CHANNEL_ID)?.importance
                Log.i(TAG, "CodeNeeded notifications: keypad importance=$keypadImportance, status importance=$statusImportance, reply=${pairingPort != null}")
            }
            manager.notify(KEYPAD_NOTIFICATION_ID, notification(stage, quietUpdate))
        } else {
            manager.cancel(KEYPAD_NOTIFICATION_ID)
            manager.notify(NOTIFICATION_ID, notification(stage, quietUpdate))
        }
    }

    private fun resetKeypad() {
        keypad.clear()
        keypadToken = UUID.randomUUID().toString()
    }

    private fun endSession(onIdle: () -> Unit) {
        val owner = ++session
        main.removeCallbacks(timeout)
        stopDiscovery()
        operation.cancel {
            if (Looper.myLooper() == main.looper) onIdle()
            else main.post { if (owner == session) onIdle() }
        }
    }

    private fun finish(stage: Stage) {
        resetKeypad()
        endSession { publishResult(stage) }
    }

    private fun publishResult(stage: Stage) {
        publish(stage)
        val manager = getSystemService(NotificationManager::class.java)
        manager?.cancel(KEYPAD_NOTIFICATION_ID)
        if (stage is Stage.Done || stage is Stage.Failed) {
            manager?.notify(NOTIFICATION_ID, notification(stage))
            stopForeground(STOP_FOREGROUND_DETACH)
        } else {
            stopForeground(STOP_FOREGROUND_REMOVE)
            manager?.cancel(NOTIFICATION_ID)
        }
        stopSelf()
    }

    private fun stopDiscovery() {
        val listener = discovery ?: return
        runCatching { nsd?.stopServiceDiscovery(listener) }
        discovery = null
    }

    override fun onDestroy() {
        getSystemService(NotificationManager::class.java)?.cancel(KEYPAD_NOTIFICATION_ID)
        endSession {
            if (current.value.let { it is Stage.Waiting || it is Stage.CodeNeeded || it is Stage.Working }) publish(Stage.Idle)
        }
        super.onDestroy()
    }

    private fun notification(
        stage: Stage, quietUpdate: Boolean = false, foregroundCodeEntry: Boolean = false,
    ): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager?.createNotificationChannel(NotificationChannel(CHANNEL_ID, getString(R.string.adbpair_channel_name),
            NotificationManager.IMPORTANCE_HIGH).apply {
            description = getString(R.string.adbpair_channel_description)
            setShowBadge(false)
            setSound(null, null)
            enableVibration(false)
        })
        manager?.createNotificationChannel(NotificationChannel(PROGRESS_CHANNEL_ID, getString(R.string.adbpair_progress_channel_name),
            NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) })
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, FrontEndActivity::class.java).setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
            PendingIntent.FLAG_IMMUTABLE)
        val cancel = PendingIntent.getService(this, 1,
            Intent(this, WirelessAdbPairingService::class.java).setAction(ACTION_CANCEL), PendingIntent.FLAG_IMMUTABLE)
        val terminalStatusFallback = (stage == Stage.Done || stage is Stage.Failed) &&
            manager?.getNotificationChannel(CHANNEL_ID)?.importance == NotificationManager.IMPORTANCE_NONE
        val quiet = foregroundCodeEntry || stage == Stage.Waiting || stage == Stage.Idle ||
            stage is Stage.Working || terminalStatusFallback
        val builder = Notification.Builder(this, if (quiet) PROGRESS_CHANNEL_ID else CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_session)
            .setContentIntent(open)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_STATUS)
        when (stage) {
            Stage.Waiting, Stage.Idle -> builder
                .setContentTitle(getString(R.string.adbpair_title_pair))
                .setContentText(getString(R.string.adbpair_waiting_text))
                .setStyle(Notification.BigTextStyle().bigText(getString(R.string.adbpair_waiting_long)))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .addAction(Notification.Action.Builder(null, getString(R.string.common_cancel), cancel).build())
            is Stage.CodeNeeded -> {
                builder
                    .setContentTitle(getString(if (foregroundCodeEntry) R.string.adbpair_title_pair
                        else if (stage.error == null) R.string.adbpair_title_code else R.string.adbpair_title_retry))
                    .setContentIntent(null)
                    .setVisibility(Notification.VISIBILITY_SECRET)
                    .setLocalOnly(true)
                    .setOngoing(true)
                    .setOnlyAlertOnce(foregroundCodeEntry || quietUpdate)
                if (foregroundCodeEntry) {
                    val message = stage.error ?: getString(R.string.adbpair_title_code)
                    builder.setContentText(message)
                    if (stage.error != null) builder.setStyle(Notification.BigTextStyle().bigText(message))
                    if (pairingPort != null) builder.addAction(codeReplyAction())
                    builder.addAction(Notification.Action.Builder(null, getString(R.string.common_cancel), cancel).build())
                } else {
                    // Keep the keypad separate from status/install notifications. Android owns
                    // the heads-up timeout; the drawer remains usable without expanding a group.
                    builder.setGroup(KEYPAD_GROUP)
                        .addAction(Notification.Action.Builder(null, getString(R.string.common_cancel), cancel).build())
                    if (stage.error != null && pairingPort == null) {
                        builder.setContentText(stage.error)
                            .setStyle(Notification.BigTextStyle().bigText(stage.error))
                    } else {
                        builder.setStyle(Notification.DecoratedCustomViewStyle())
                            .setCustomBigContentView(pairingKeypad())
                            .setCustomHeadsUpContentView(pairingKeypad(keyHeightDp = 24))
                        if (Build.VERSION.SDK_INT >= 31) {
                            builder.setCustomContentView(pairingKeypad(keyHeightDp = 21))
                        }
                    }
                }
            }
            is Stage.Working -> builder
                .setContentTitle(getString(R.string.adbpair_title_working))
                .setContentText(stage.step)
                .setProgress(0, 0, true)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
            Stage.Done -> builder
                .setContentTitle(getString(R.string.adbpair_title_done))
                .setContentText(getString(R.string.adbpair_done_text))
                .setStyle(Notification.BigTextStyle().bigText(getString(R.string.adbpair_done_text)))
                .setAutoCancel(true)
            is Stage.Failed -> builder
                .setContentTitle(getString(R.string.adbpair_title_failed))
                .setContentText(stage.error)
                .setStyle(Notification.BigTextStyle().bigText(stage.error))
                .setAutoCancel(true)
        }
        return builder.build()
    }

    private fun codeReplyAction(): Notification.Action {
        // SystemUI must fill in RemoteInput results. Keep the mutable intent explicit
        // and bind it to this pairing attempt, just like the keypad's intents.
        val intent = Intent(this, WirelessAdbPairingService::class.java)
            .setAction(ACTION_REPLY)
            .setData(Uri.Builder().scheme("droiddeck-pairing").authority(keypadToken).appendPath("reply").build())
        val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val reply = PendingIntent.getService(this, 2, intent, flags)
        val input = RemoteInput.Builder(KEY_REPLY).setLabel(getString(R.string.adbpair_code_label)).build()
        return Notification.Action.Builder(null, getString(R.string.adbpair_reply_action), reply)
            .addRemoteInput(input)
            .setAllowGeneratedReplies(false)
            .build()
    }

    private fun pairingKeypad(keyHeightDp: Int? = null): RemoteViews = RemoteViews(packageName, R.layout.wireless_pairing_keypad).apply {
        val ids = intArrayOf(R.id.pair_key_0, R.id.pair_key_1, R.id.pair_key_2, R.id.pair_key_3, R.id.pair_key_4,
            R.id.pair_key_5, R.id.pair_key_6, R.id.pair_key_7, R.id.pair_key_8, R.id.pair_key_9,
            R.id.pair_key_delete, R.id.pair_key_submit)
        ids.forEachIndexed { key, id ->
            if (keyHeightDp != null && Build.VERSION.SDK_INT >= 31) {
                // Fit both rows inside the system template's heads-up or collapsed height.
                setViewLayoutHeight(id, keyHeightDp.toFloat(), TypedValue.COMPLEX_UNIT_DIP)
                setViewLayoutMargin(id, RemoteViews.MARGIN_TOP, 1f, TypedValue.COMPLEX_UNIT_DIP)
                setViewLayoutMargin(id, RemoteViews.MARGIN_BOTTOM, 1f, TypedValue.COMPLEX_UNIT_DIP)
                setTextViewTextSize(id, TypedValue.COMPLEX_UNIT_SP, if (keyHeightDp < 24) 14f else 15f)
            }
            val intent = Intent(this@WirelessAdbPairingService, WirelessAdbPairingService::class.java)
                .setAction(ACTION_KEYPAD)
                .setData(Uri.Builder().scheme("droiddeck-pairing").authority(keypadToken).appendPath(key.toString()).build())
            val press = PendingIntent.getService(this@WirelessAdbPairingService, key, intent, PendingIntent.FLAG_IMMUTABLE)
            setOnClickPendingIntent(id, press)
        }
        setTextViewText(R.id.pair_key_code, keypad.display)
        setContentDescription(R.id.pair_key_code, getString(R.string.adbpair_keypad_entered, keypad.digits.length))
        setBoolean(R.id.pair_key_delete, "setEnabled", keypad.digits.isNotEmpty())
        setBoolean(R.id.pair_key_submit, "setEnabled", keypad.ready && pairingPort != null)
    }

    companion object {
        private const val CHANNEL_ID = "wireless-adb-pairing"
        private const val PROGRESS_CHANNEL_ID = "wireless-adb-pairing-progress"
        private const val NOTIFICATION_ID = 3
        private const val KEYPAD_NOTIFICATION_ID = 3403
        private const val KEYPAD_GROUP = "wireless-adb-keypad"
        private const val PAIRING_TYPE = "_adb-tls-pairing._tcp"
        private const val ACTION_KEYPAD = "com.droiddeck.launcher.action.WIRELESS_ADB_KEYPAD"
        private const val TAG = "WirelessAdbPairing"
        private const val ACTION_REPLY = "com.droiddeck.launcher.action.WIRELESS_ADB_REPLY"
        private const val KEY_REPLY = "pairing_code"
        private const val ACTION_CANCEL = "com.droiddeck.launcher.action.WIRELESS_ADB_CANCEL"
        private const val EXTRA_ENABLE_LIMIT = "enable_limit"
        private const val EXTRA_RECOVER_LEGACY_SYNC = "recover_legacy_sync"
        private const val TIMEOUT_MS = 5 * 60_000L

        private var ordinaryPairing = false
        private val current = MutableStateFlow<Stage>(Stage.Idle)
        val stage: StateFlow<Stage> = current

        private fun publish(stage: Stage) { current.value = stage }

        @MainThread
        fun start(context: Context, enableLimit: Boolean = false, recoverLegacySync: Boolean = false): Boolean {
            val previous = current.value
            val ordinary = !enableLimit && !recoverLegacySync
            if (ordinary && ordinaryPairing && (previous is Stage.Waiting || previous is Stage.CodeNeeded)) return true
            if (previous is Stage.Waiting || previous is Stage.CodeNeeded || previous is Stage.Working) {
                Toast.makeText(context, R.string.adbpair_busy, Toast.LENGTH_LONG).show()
                return false
            }
            val intent = Intent(context, WirelessAdbPairingService::class.java)
                .putExtra(EXTRA_ENABLE_LIMIT, enableLimit)
                .putExtra(EXTRA_RECOVER_LEGACY_SYNC, enableLimit && recoverLegacySync)
            val service = if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent) else context.startService(intent)
            if (service == null) return false
            ordinaryPairing = ordinary
            context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
            publish(Stage.Waiting)
            return true
        }

        fun cancel(context: Context) {
            if (current.value.let { it is Stage.Done || it is Stage.Failed || it is Stage.Idle }) {
                publish(Stage.Idle)
                return
            }
            context.startService(Intent(context, WirelessAdbPairingService::class.java).setAction(ACTION_CANCEL))
        }

        fun notificationsEnabled(context: Context): Boolean =
            context.getSystemService(NotificationManager::class.java)?.areNotificationsEnabled() != false && !channelBlocked(context)

        /** Either the keypad or the standard reply channel can submit a pairing code. */
        fun channelBlocked(context: Context): Boolean {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return false
            return manager.getNotificationChannel(CHANNEL_ID)?.importance == NotificationManager.IMPORTANCE_NONE &&
                manager.getNotificationChannel(PROGRESS_CHANNEL_ID)?.importance == NotificationManager.IMPORTANCE_NONE
        }

        fun channelId(): String = CHANNEL_ID
    }
}
