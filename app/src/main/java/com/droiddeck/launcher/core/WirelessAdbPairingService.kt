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
import com.droiddeck.launcher.FrontEndActivity
import com.droiddeck.launcher.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.ArrayDeque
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
    private var pairingServiceName: String? = null
    private var pairingHost: String? = null
    private var pairingPort: Int? = null
    private val keypad = WirelessPairingKeypad()
    private var keypadToken = UUID.randomUUID().toString()
    @Volatile private var working = false
    @Volatile private var limitEnabled = false
    @Volatile private var applyLimit = true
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
                enableLimit = intent?.getBooleanExtra(EXTRA_ENABLE_LIMIT, false) == true,
                shouldApplyLimit = intent?.getBooleanExtra(EXTRA_APPLY_LIMIT, true) != false,
            )
            else -> if (discovery == null && !working) stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    private fun begin(enableLimit: Boolean, shouldApplyLimit: Boolean) {
        if (working) return
        activeInstance = this
        session++
        resetKeypad()
        limitEnabled = enableLimit
        applyLimit = shouldApplyLimit
        pairingServiceName = null
        pairingHost = null
        pairingPort = null
        working = false
        publish(Stage.Waiting)
        getSystemService(NotificationManager::class.java)?.cancel(KEYPAD_NOTIFICATION_ID)
        startForeground(NOTIFICATION_ID, notification(Stage.Waiting))
        startDiscovery()
        main.removeCallbacks(timeout)
        main.postDelayed(timeout, TIMEOUT_MS)
    }

    internal class SerialServiceResolver(
        private val isActive: () -> Boolean,
        private val resolve: (NsdServiceInfo, onComplete: () -> Unit) -> Unit,
    ) {
        private val queue = ArrayDeque<NsdServiceInfo>()
        private var resolving = false
        private val lock = Any()

        fun enqueue(serviceInfo: NsdServiceInfo) {
            synchronized(lock) {
                if (queue.none { it.serviceName == serviceInfo.serviceName }) queue.addLast(serviceInfo)
            }
            drain()
        }

        private fun drain() {
            val next = synchronized(lock) {
                if (!isActive() || resolving || queue.isEmpty()) null
                else queue.removeFirst().also { resolving = true }
            } ?: return
            var completed = false
            val complete = {
                val shouldDrain = synchronized(lock) {
                    if (completed) false else {
                        completed = true
                        resolving = false
                        true
                    }
                }
                if (shouldDrain) drain()
            }
            runCatching { resolve(next, complete) }.onFailure { complete() }
        }
    }

    private fun startDiscovery() {
        stopDiscovery()
        val owner = session
        val manager = getSystemService(Context.NSD_SERVICE) as NsdManager
        val resolver = SerialServiceResolver(isActive = { owner == session }) { info, complete ->
            runCatching { manager.resolveService(info, resolveListener(owner, complete)) }.onFailure {
                Log.w(TAG, "Could not start pairing service resolution")
                complete()
            }
        }

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) { Log.i(TAG, "Pairing discovery started") }
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (serviceInfo.serviceType?.contains(PAIRING_TYPE) != true) return
                resolver.enqueue(serviceInfo)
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

    private fun resolveListener(owner: Int, onComplete: () -> Unit): NsdManager.ResolveListener {
        return object : NsdManager.ResolveListener {
        override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
            Log.w(TAG, "Pairing service resolution failed: $errorCode")
            onComplete()
        }
        override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
            val address = serviceInfo.host
            val port = serviceInfo.port
            val serviceName = serviceInfo.serviceName
            onComplete()
            if (address == null || port !in 1..65535 || !WirelessAdbFix.isLocalAddress(address)) return
            main.post {
                if (owner != session || working || current.value == Stage.Done) return@post
                val endpointChanged = pairingServiceName != serviceName || pairingHost != address.hostAddress || pairingPort != port
                pairingServiceName = serviceName
                pairingHost = address.hostAddress
                pairingPort = port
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
        working = true
        resetKeypad()
        val owner = session
        val enable = limitEnabled
        val shouldApplyLimit = applyLimit
        show(Stage.Working(getString(R.string.adbpair_pairing)))
        Thread({
            val paired = runCatching { kotlinx.coroutines.runBlocking { WirelessAdbFix.pair(this@WirelessAdbPairingService, WirelessAdbFix.LOOPBACK, port, code) } }
            if (paired.isFailure) {
                main.post {
                    working = false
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
                if (shouldApplyLimit) {
                    main.post { if (owner == session) show(Stage.Working(getString(R.string.adbpair_applying))) }
                    WirelessAdbFix.setChildProcessLimit(this, WirelessAdbFix.LOOPBACK, connectPort, enable)
                } else {
                    WirelessAdbFix.verifyConnection(this, WirelessAdbFix.LOOPBACK, connectPort)
                }
            }
            main.post {
                working = false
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

    private fun finish(stage: Stage) {
        if (activeInstance === this) activeInstance = null
        session++
        resetKeypad()
        main.removeCallbacks(timeout)
        stopDiscovery()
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
        val owned = activeInstance === this
        if (owned) activeInstance = null
        getSystemService(NotificationManager::class.java)?.cancel(KEYPAD_NOTIFICATION_ID)
        main.removeCallbacks(timeout)
        stopDiscovery()
        if (owned && current.value.let { it is Stage.Waiting || it is Stage.CodeNeeded || it is Stage.Working }) publish(Stage.Idle)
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
        internal const val EXTRA_APPLY_LIMIT = "apply_limit"
        private const val TIMEOUT_MS = 5 * 60_000L

        @Volatile private var activeInstance: WirelessAdbPairingService? = null
        private val current = MutableStateFlow<Stage>(Stage.Idle)
        val stage: StateFlow<Stage> = current

        private fun publish(stage: Stage) { current.value = stage }

        fun start(context: Context, enableLimit: Boolean? = false) {
            activeInstance = null
            context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
            publish(Stage.Waiting)
            val intent = Intent(context, WirelessAdbPairingService::class.java)
                .putExtra(EXTRA_APPLY_LIMIT, enableLimit != null)
                .putExtra(EXTRA_ENABLE_LIMIT, enableLimit == true)
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent) else context.startService(intent)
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
