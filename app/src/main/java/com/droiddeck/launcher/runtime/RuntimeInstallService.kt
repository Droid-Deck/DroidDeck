package com.droiddeck.launcher.runtime

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import com.droiddeck.launcher.FrontEndActivity
import com.droiddeck.launcher.R

class RuntimeInstallService : Service() {
    override fun attachBaseContext(newBase: android.content.Context) =
        super.attachBaseContext(com.droiddeck.launcher.core.AppLanguage.wrap(newBase))

    override fun onBind(intent: Intent?): IBinder? = null

    private val lock = Any()
    private var works = 0
    private var latestStart = 0
    private var holding = false
    @Volatile private var inForeground = false
    private var wake: PowerManager.WakeLock? = null
    private var awakeAt = 0L

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        synchronized(lock) { releaseWake() }
        super.onDestroy()
    }

    /** One step under the lock: work that ends meanwhile must not stop the service with this start's id. */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = synchronized(lock) { begin(intent, startId) }

    private fun begin(intent: Intent?, startId: Int): Int {
        latestStart = startId
        if (intent?.action == ACTION_PACKAGE) return holdPackage(startId)
        val removal = intent?.action == ACTION_REMOVE
        val release = intent?.let(::releaseFrom)
        val foreground = enterForeground(notification(getString(if (LinuxRuntimeInstaller.isMaintaining()) R.string.desktop_removing else if (removal) R.string.rtinst_removing else R.string.user_apps_starting), -1))
        if (release == null && !removal) {
            if (works == 0) stopSelf(startId)
            return START_NOT_STICKY
        }
        run(foreground, release)
        // Setup whose own start was refused in the background is covered from here on.
        if (foreground && packageHolds.get() > 0) hold()
        return START_NOT_STICKY
    }

    /** Foreground status stays until the last work ends: Android refuses to give it back once the app is in the background. */
    private fun begin() = synchronized(lock) {
        works++
        awakeAt = 0L
        keepAwake()
    }

    private fun end() = synchronized(lock) {
        works--
        if (works > 0) return@synchronized
        releaseWake()
        inForeground = false
        @Suppress("DEPRECATION")
        stopForeground(true)
        stopSelf(latestStart)
    }

    private fun keepAwake() {
        val now = android.os.SystemClock.elapsedRealtime()
        if (awakeAt != 0L && now - awakeAt < WAKE_LIMIT_MS / 2) return
        awakeAt = now
        val held = wake ?: getSystemService(PowerManager::class.java)?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DroidDeck:setup")
            ?.apply { setReferenceCounted(false) }?.also { wake = it }
        held?.acquire(WAKE_LIMIT_MS)
    }

    /** A hold that only waits for a better network lets the phone sleep; the network's return wakes it. */
    private fun settleWake() = synchronized(lock) {
        if (packageIdle && works == 1 && packageHolds.get() <= 1) {
            releaseWake()
            awakeAt = 0L
        } else if (works > 0) keepAwake()
    }

    private fun releaseWake() {
        wake?.let { if (it.isHeld) it.release() }
        wake = null
    }

    private fun run(foreground: Boolean, release: LinuxRuntimeInstaller.Release?) {
        begin()
        Thread({
            val manager = getSystemService(NotificationManager::class.java)
            var shown = ""
            val progress = LinuxRuntimeInstaller.ProgressListener { stage, percent ->
                synchronized(lock) { if (works > 0) keepAwake() }
                if (foreground && packageHolds.get() == 0 && "$stage:$percent" != shown) {
                    shown = "$stage:$percent"
                    manager?.notify(NOTIFICATION_ID, notification(stage, percent))
                }
            }
            try {
                if (release == null) LinuxRuntimeInstaller.attach(progress)
                else LinuxRuntimeInstaller.install(applicationContext, release, progress)
            } finally {
                end()
            }
        }, "runtime-install").start()
    }

    /** Adds to the work of a service that is already in the foreground, which needs no new start. */
    private fun join(release: LinuxRuntimeInstaller.Release?): Boolean = synchronized(lock) {
        if (works == 0 || !inForeground) return@synchronized false
        if (release == null) hold() else run(true, release)
        true
    }

    private fun holdPackage(startId: Int): Int {
        if (!enterForeground(notification(packageStage, packagePercent, packageTitle))) {
            if (works == 0) stopSelf(startId)
            return START_NOT_STICKY
        }
        hold()
        return START_NOT_STICKY
    }

    private fun hold() {
        if (holding) return
        holding = true
        begin()
        Thread({
            val manager = getSystemService(NotificationManager::class.java)
            var shown = ""
            while (true) {
                synchronized(lock) {
                    if (packageHolds.get() == 0) {
                        holding = false
                        end()
                        return@Thread
                    }
                    settleWake()
                }
                val now = "$packageStage:$packagePercent"
                if (now != shown) {
                    shown = now
                    manager?.notify(NOTIFICATION_ID, notification(packageStage, packagePercent, packageTitle))
                }
                Thread.sleep(500)
            }
        }, "package-install").start()
    }

    /** Android 12+ refuses a foreground start while the app is in the background; the work then goes on without the notification. */
    private fun enterForeground(notification: Notification): Boolean = try {
        startForeground(NOTIFICATION_ID, notification)
        inForeground = true
        true
    } catch (e: IllegalStateException) {
        android.util.Log.w("RuntimeInstallService", "running without a foreground service: $e")
        false
    }

    private fun notification(stage: String, percent: Int, title: String? = null): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager?.createNotificationChannel(NotificationChannel(CHANNEL_ID, getString(R.string.setup_runtime),
            NotificationManager.IMPORTANCE_LOW).apply {
            description = getString(R.string.rtinst_channel_description)
            setShowBadge(false)
            setSound(null, null)
            enableVibration(false)
        })
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, FrontEndActivity::class.java).setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
            PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_session)
            .setContentTitle(title ?: getString(if (LinuxRuntimeInstaller.isMaintaining()) R.string.desktop_removing else if (LinuxRuntimeInstaller.isRemoving()) R.string.rtinst_title_removing else R.string.rtinst_title_installing))
            .setContentText(stage)
            .setProgress(100, percent.coerceIn(0, 100), percent < 0)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "runtime-install"
        private const val NOTIFICATION_ID = 2
        private const val ACTION_REMOVE = "com.droiddeck.launcher.REMOVE_RUNTIME"
        private const val ACTION_PACKAGE = "com.droiddeck.launcher.INSTALL_PACKAGE"
        private const val WAKE_LIMIT_MS = 10 * 60_000L
        @Volatile private var instance: RuntimeInstallService? = null
        private val packageHolds = java.util.concurrent.atomic.AtomicInteger()
        @Volatile private var packageTitle = ""
        @Volatile private var packageStage = ""
        @Volatile private var packagePercent = -1
        @Volatile private var packageIdle = false
        private const val EXTRA_VERSION = "version"
        private const val EXTRA_URL = "url"
        private const val EXTRA_SHA256 = "sha256"
        private const val EXTRA_SIZE = "size"

        fun start(context: Context, release: LinuxRuntimeInstaller.Release) {
            if (instance?.join(release) == true) return
            val intent = Intent(context, RuntimeInstallService::class.java)
                .putExtra(EXTRA_VERSION, release.version)
                .putExtra(EXTRA_URL, release.url)
                .putExtra(EXTRA_SHA256, release.sha256)
                .putExtra(EXTRA_SIZE, release.size)
            try {
                if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent) else context.startService(intent)
            } catch (e: IllegalStateException) {
                android.util.Log.w("RuntimeInstallService", "runtime install runs without a foreground service: $e")
            }
        }

        /** Whether the service runs in the foreground, so more work can join it while the app is in the background. */
        fun inForeground(): Boolean = instance?.inForeground == true

        fun keepRemovalAlive(context: Context) {
            val intent = Intent(context, RuntimeInstallService::class.java).setAction(ACTION_REMOVE)
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent) else context.startService(intent)
        }

        fun holdForPackage(context: Context, title: String): () -> Unit {
            packageTitle = title
            packageStage = title
            packagePercent = -1
            packageIdle = false
            packageHolds.incrementAndGet()
            startHold(context)
            val released = java.util.concurrent.atomic.AtomicBoolean()
            return { if (released.compareAndSet(false, true)) packageHolds.decrementAndGet() }
        }

        /** Asks again for a foreground service that Android refused to work under way. */
        fun cover(context: Context) {
            if (packageHolds.get() > 0 && !inForeground()) startHold(context)
        }

        private fun startHold(context: Context) {
            val intent = Intent(context, RuntimeInstallService::class.java).setAction(ACTION_PACKAGE)
            if (instance?.join(null) != true) runCatching { if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent) else context.startService(intent) }
                .onFailure { android.util.Log.w("RuntimeInstallService", "package install runs without a foreground service: $it") }
        }

        fun packageIdle(idle: Boolean) {
            if (idle == packageIdle) return
            packageIdle = idle
            instance?.takeIf { it.holding }?.settleWake()
        }

        fun packageProgress(stage: String, percent: Int) {
            packageStage = stage
            packagePercent = percent
        }

        private fun releaseFrom(intent: Intent): LinuxRuntimeInstaller.Release? {
            val version = intent.getStringExtra(EXTRA_VERSION) ?: return null
            val url = intent.getStringExtra(EXTRA_URL) ?: return null
            val sha256 = intent.getStringExtra(EXTRA_SHA256) ?: return null
            return LinuxRuntimeInstaller.Release(version, url, sha256, intent.getLongExtra(EXTRA_SIZE, 0L))
        }
    }
}
