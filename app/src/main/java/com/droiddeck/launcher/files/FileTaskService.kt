package com.droiddeck.launcher.files

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import com.droiddeck.launcher.FrontEndActivity
import com.droiddeck.launcher.R
import com.droiddeck.launcher.stores.download.StoreDownloadService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Keeps long file tasks alive with the app in the background, and shows how far they are. */
class FileTaskService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var wake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.fx_tasks_channel), NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) },
        )
        scope.launch {
            FileTasks.tasks.collect {
                refresh()
                delay(500)
            }
        }
        scope.launch { LanShare.session.collect { refresh() } }
        // The wake lock ends by itself, and one long step tells nothing about how far it is.
        scope.launch {
            while (true) {
                delay(WAKE_MS / 2)
                refresh()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val note = build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) startForeground(ID, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) else startForeground(ID, note)
        val id = intent?.getLongExtra(EXTRA_ID, -1L) ?: -1L
        // Numbers start over with the app, so a button from an earlier run may name something else by now.
        if (intent?.data?.schemeSpecificPart == RUN) when (intent.action) {
            ACTION_PAUSE -> FileTasks.pause(id)
            ACTION_RESUME -> FileTasks.resume(id)
            ACTION_CANCEL -> FileTasks.cancel(id)
            ACTION_STOP_SHARE -> LanShare.stop(id)
        }
        refresh()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        wake?.let { if (it.isHeld) it.release() }
        if (instance === this) instance = null
        super.onDestroy()
    }

    private fun refresh() {
        val active = FileTasks.active()
        val sharing = LanShare.session.value != null
        if (active.isEmpty() && !sharing) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        val working = sharing || active.any { it.state == TaskState.RUNNING }
        val lock = wake ?: getSystemService(PowerManager::class.java)!!.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DroidDeck:files")
            .apply { setReferenceCounted(false) }.also { wake = it }
        if (working) lock.acquire(WAKE_MS) else if (lock.isHeld) lock.release()
        runCatching { getSystemService(NotificationManager::class.java)?.notify(ID, build()) }
    }

    private fun build(): Notification {
        val active = FileTasks.active()
        val first = active.firstOrNull { it.state == TaskState.ASKING } ?: active.firstOrNull { it.state == TaskState.RUNNING } ?: active.firstOrNull()
        val open = PendingIntent.getActivity(this, ID, Intent(this, FrontEndActivity::class.java).putExtra(StoreDownloadService.EXTRA_NAV, "files")
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val note = Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.stat_notify_sync).setOngoing(true).setOnlyAlertOnce(true).setContentIntent(open)
        val share = LanShare.session.value
        if (first == null && share != null) return note.setContentTitle(getString(R.string.fx_share_on, share.root.name)).setContentText(share.address)
            .addAction(action(ACTION_STOP_SHARE, share.id, R.string.fx_share_stop)).build()
        if (first == null) return note.setContentTitle(getString(R.string.fx_tasks_channel)).build()
        note.setContentTitle(if (active.size > 1) getString(R.string.fx_tasks_many, active.size) else TaskText.title(this, first))
        note.setContentText(TaskText.progress(this, first))
        if (first.fraction >= 0) note.setProgress(1000, (first.fraction * 1000).toInt(), false) else note.setProgress(0, 0, first.state == TaskState.RUNNING)
        if (first.state == TaskState.PAUSED) note.addAction(action(ACTION_RESUME, first.id, R.string.stores_dl_resume))
        else if (first.state == TaskState.RUNNING) note.addAction(action(ACTION_PAUSE, first.id, R.string.stores_dl_pause))
        note.addAction(action(ACTION_CANCEL, first.id, R.string.stores_dl_cancel))
        return note.build()
    }

    private fun action(name: String, id: Long, text: Int): Notification.Action {
        val intent = Intent(this, FileTaskService::class.java).setAction(name).setData(android.net.Uri.fromParts("run", RUN, null)).putExtra(EXTRA_ID, id)
        val pending = PendingIntent.getForegroundService(this, (id * 4 + name.length).toInt(), intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Action.Builder(null, getString(text), pending).build()
    }

    companion object {
        private const val TAG = "FileTaskService"
        private const val CHANNEL = "file_tasks"
        private const val ID = 9140
        private const val WAKE_MS = 10 * 60_000L
        private const val EXTRA_ID = "id"
        private val RUN = java.util.UUID.randomUUID().toString()
        private const val ACTION_PAUSE = "droiddeck.files.PAUSE"
        private const val ACTION_RESUME = "droiddeck.files.RESUME"
        private const val ACTION_STOP_SHARE = "droiddeck.files.STOP_SHARE"
        private const val ACTION_CANCEL = "droiddeck.files.CANCEL"
        @Volatile private var instance: FileTaskService? = null

        internal fun start(context: Context) {
            if (instance != null || FileTasks.active().isEmpty()) return
            try {
                context.startForegroundService(Intent(context, FileTaskService::class.java))
            } catch (e: Exception) {
                Log.w(TAG, "could not start: ${e.message}")
            }
        }

        /** Keeps the service up for files another app sent, or for sharing. Another app's grant ends with the activity it was given to, unless a running service holds it too. False when it does not. */
        internal fun hold(context: Context, uris: List<android.net.Uri> = emptyList()): Boolean {
            val clip = uris.firstOrNull()?.let { android.content.ClipData.newRawUri(null, it) }
            uris.drop(1).forEach { clip?.addItem(android.content.ClipData.Item(it)) }
            return try {
                context.startForegroundService(Intent(context, FileTaskService::class.java).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION).apply { clipData = clip }) != null
            } catch (e: Exception) {
                Log.w(TAG, "could not hold the files: ${e.message}")
                false
            }
        }

        internal fun sync(context: Context) {
            val service = instance ?: return
            android.os.Handler(context.mainLooper).post { if (instance === service) service.refresh() }
        }
    }
}

internal object TaskText {
    fun title(context: Context, task: TaskView): String {
        val what = if (task.count > 1 || task.name.isEmpty()) context.resources.getQuantityString(R.plurals.fm_items, task.count, task.count) else task.name
        return context.getString(
            when (task.kind) {
                TaskKind.COPY -> R.string.fx_task_copy
                TaskKind.MOVE -> R.string.fx_task_move
                TaskKind.TRASH -> R.string.fx_task_trash
                TaskKind.DELETE -> R.string.fx_task_delete
                TaskKind.RESTORE -> R.string.fx_task_restore
                TaskKind.RENAME -> R.string.fx_task_rename
                TaskKind.EXTRACT -> R.string.fx_task_extract
                TaskKind.COMPRESS -> R.string.fx_task_compress
            }, what,
        )
    }

    fun progress(context: Context, task: TaskView): String = when (task.state) {
        TaskState.QUEUED -> context.getString(R.string.stores_dl_queued)
        TaskState.PAUSED -> context.getString(R.string.stores_dl_paused)
        TaskState.ASKING -> context.getString(R.string.fx_task_needs_you)
        TaskState.DONE -> context.getString(R.string.fx_task_done)
        TaskState.CANCELLED -> context.getString(R.string.fx_task_cancelled)
        TaskState.FAILED -> context.resources.getQuantityString(R.plurals.fx_task_left_out, task.failures.size, task.failures.size)
        TaskState.RUNNING -> buildList {
            if (task.totalBytes > 0) add("${FileOps.formatBytes(context, task.doneBytes)} / ${FileOps.formatBytes(context, task.totalBytes)}")
            else if (task.doneBytes > 0) add(FileOps.formatBytes(context, task.doneBytes))
            else if (task.totalItems > 0) add("${task.doneItems} / ${task.totalItems}")
            if (task.speed > 0) add(com.droiddeck.launcher.stores.formatSpeed(task.speed))
            if (task.secondsLeft >= 0) add(com.droiddeck.launcher.stores.download.DownloadNotificationText.eta(task.secondsLeft))
        }.joinToString(" · ").ifEmpty { task.current }
    }
}
