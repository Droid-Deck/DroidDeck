package com.droiddeck.launcher

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.os.Build
import android.os.Handler
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.droiddeck.launcher.session.SessionSnapshots
import com.droiddeck.launcher.session.SessionState
import com.droiddeck.launcher.ui.UpdatesActions
import com.droiddeck.launcher.ui.UpdatesState
import com.droiddeck.launcher.update.AppUpdates
import com.droiddeck.launcher.update.SelfInstaller
import com.droiddeck.launcher.update.UpdateLink
import com.droiddeck.launcher.update.UpdateWatch
import java.io.File

internal class UpdatesMenu(
    private val activity: Activity,
    private val ui: Handler,
    private val lookUpLink: (Runnable) -> Unit = { Thread(it, "app-update-link").start() },
    private val refresh: (Context) -> AppUpdates.Catalog = AppUpdates::refresh,
) {
    var catalog by mutableStateOf<AppUpdates.Catalog?>(null)
    var follow by mutableStateOf(AppUpdates.Follow(AppUpdates.Channel.STABLE))
    var checking by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    private val stageState = mutableStateOf<String?>(null)
    var stage: String?
        get() = stageState.value
        set(value) { stageState.value = value; if (value == null) ui.post(::openWaitingLink) }
    var percent by mutableIntStateOf(-1)
    var askPermission by mutableStateOf(false)
    private var pending: AppUpdates.Release? = null
    private data class SaveStateWarning(val file: File, val commit: String, val slots: Set<String>)
    private val saveStateWarningState = mutableStateOf<SaveStateWarning?>(null)
    private var saveStateWarning: SaveStateWarning?
        get() = saveStateWarningState.value
        set(value) { saveStateWarningState.value = value; if (value == null) ui.post(::openWaitingLink) }
    private var lastCheck = 0L
    private var started = false
    private var resumed = false
    private var pendingConfirm: Intent? = null
    private var linked: UpdateLink? = null
    private var request = 0
    @Volatile private var session = -1

    fun state() = UpdatesState(catalog, follow, checking, error, stage, percent, askPermission,
        saveStatesAtRisk = saveStateWarning?.slots?.size ?: 0)

    fun actions() = UpdatesActions(
        onCheck = { check(force = true) },
        onFollow = ::pick,
        onInstall = ::install,
        onAllowInstalls = {
            askPermission = false
            runCatching { activity.startActivity(SelfInstaller.permissionIntent(activity)) }
                .onFailure { error = activity.getString(R.string.upd_unknown_apps_failed); pending = null }
        },
        onDismissPermission = { askPermission = false; pending = null },
        onConfirmSaveStateLoss = {
            saveStateWarning?.let { warning ->
                saveStateWarning = null
                installDownloaded(warning.file, warning.commit, warning.slots)
            }
        },
        onDismissSaveStateWarning = { saveStateWarning = null },
        onSeen = { r -> UpdateWatch.seen(activity, r) },
    )

    val hasUpdate: Boolean get() = AppUpdates.hasUpdate(catalog, follow)

    fun onResume() {
        resumed = true
        pendingConfirm?.let { confirm ->
            pendingConfirm = null
            launchConfirm(confirm)
            return
        }
        pending?.let { r ->
            if (SelfInstaller.canInstall(activity)) { pending = null; install(r) }
        }
        if (!SessionState.running) check(force = false)
    }

    fun onPause() {
        resumed = false
    }

    private fun launchConfirm(safe: Intent) {
        if (runCatching { activity.startActivity(safe) }.isFailure) {
            stage = null
            error = activity.getString(R.string.upd_not_offered)
        }
    }

    fun check(force: Boolean) {
        if (checking || stage != null) return
        val now = System.currentTimeMillis()
        if (!force && now - lastCheck < 60_000) return
        lastCheck = now
        val id = ++request
        checking = true
        Thread({
            val result = runCatching { AppUpdates.refresh(activity) }
            ui.post {
                if (id != request) return@post
                checking = false
                result.onSuccess {
                    catalog = it
                    follow = AppUpdates.follow(activity, it)
                    error = null
                }.onFailure { if (force) error = activity.getString(R.string.upd_couldnt_check, it.message ?: it.javaClass.simpleName) }
            }
        }, "app-updates").start()
    }

    /** Follows the linked build and installs it, after reading the newest catalog so a test link gets the PR's latest push. */
    fun open(link: UpdateLink) {
        // A link that arrives during an install waits for it, so an install the user started is never replaced.
        request++
        checking = false
        if (!started || stage != null || saveStateWarning != null) { linked = link; return }
        linked = null
        pending = null
        askPermission = false
        val id = request
        checking = true
        error = null
        lookUpLink {
            val result = runCatching { refresh(activity) }
            ui.post {
                if (id != request || activity.isFinishing || activity.isDestroyed) return@post
                checking = false
                val fresh = result.getOrElse {
                    error = activity.getString(R.string.upd_couldnt_check, it.message ?: it.javaClass.simpleName)
                    return@post
                }
                catalog = fresh
                lastCheck = System.currentTimeMillis()
                if (stage != null || saveStateWarning != null) { linked = link; return@post }
                val target = link.find(fresh)
                if (target == null) {
                    // An ended test keeps its own page in the Updates tab.
                    if (link is UpdateLink.Test) choose(link.follow())
                    else error = activity.getString(R.string.upd_link_missing, link.build)
                    return@post
                }
                choose(link.follow())
                when {
                    AppUpdates.isRunning(target) -> Unit
                    !AppUpdates.installed().updatable -> error = activity.getString(R.string.upd_signed_detail)
                    else -> install(target)
                }
            }
        }
    }

    private fun openWaitingLink() {
        if (stage == null && saveStateWarning == null) linked?.let { linked = null; open(it) }
    }

    /** A channel the user picks ends a link still being looked up, so the link cannot override it. */
    private fun pick(f: AppUpdates.Follow) {
        request++
        checking = false
        linked = null
        choose(f)
    }

    private fun choose(f: AppUpdates.Follow) {
        AppUpdates.setFollow(activity, f)
        UpdateWatch.sync(activity, f, catalog?.let { AppUpdates.release(it, f) })
        follow = f
        error = null
    }

    private fun install(r: AppUpdates.Release) {
        if (stage != null || saveStateWarning != null) return
        val apk = r.apk ?: run { error = activity.getString(R.string.upd_no_download); return }
        AppUpdates.installBlock(r)?.let { error = it.message(activity); return }
        if (sessionBlocksInstall()) return
        if (!SelfInstaller.canInstall(activity)) { pending = r; askPermission = true; return }
        error = null
        pendingConfirm = null
        session = -1
        stage = activity.getString(R.string.upd_stage_downloading)
        percent = 0
        Thread({
            val result = runCatching {
                val (file, commit) = try {
                    SelfInstaller.download(activity, apk) { pct -> ui.post { percent = pct } } to r.commit
                } catch (e: java.io.IOException) {
                    // Each push replaces a test build's APK, so a list read before the push names a file that is gone.
                    if (r.pr <= 0) throw e
                    val fresh = runCatching { AppUpdates.refresh(activity) }.getOrNull() ?: throw e
                    ui.post { catalog = fresh }
                    val newer = fresh.tests.firstOrNull { it.tag == r.tag && it.apk?.url != apk.url } ?: throw e
                    val newerApk = newer.apk ?: throw e
                    ui.post { percent = 0 }
                    SelfInstaller.download(activity, newerApk) { pct -> ui.post { percent = pct } } to newer.commit
                }
                ui.post { installDownloaded(file, commit) }
            }
            result.onFailure { e -> ui.post { stage = null; error = e.message ?: activity.getString(R.string.upd_failed) } }
        }, "app-update-download").start()
    }

    private fun sessionBlocksInstall(): Boolean {
        if (!SessionState.running && !SessionState.savingSnapshot) return false
        stage = null
        error = activity.getString(R.string.upd_stop_first)
        return true
    }

    private fun installDownloaded(file: File, commit: String, confirmedSlots: Set<String> = emptySet()) {
        if (activity.isFinishing || activity.isDestroyed || sessionBlocksInstall()) return
        val slots = AppUpdates.saveStatesNeedingConfirmation(commit, confirmedSlots) {
            SessionSnapshots.all(activity).map { it.id }.toSet()
        }
        if (slots.isNotEmpty()) {
            stage = null
            saveStateWarning = SaveStateWarning(file, commit, slots)
            return
        }
        pendingConfirm = null
        stage = activity.getString(R.string.upd_stage_installing)
        percent = -1
        Thread({
            runCatching { SelfInstaller.install(activity, file) { id -> session = id } }
                .onFailure { e -> ui.post { stage = null; error = e.message ?: activity.getString(R.string.upd_failed) } }
        }, "app-update-install").start()
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1).let { it < 0 || it != session }) return
            when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    val confirm = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                    else @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_INTENT)
                    val safe = confirm?.let { SelfInstaller.safeConfirmIntent(activity, it) }
                    if (safe == null) { pendingConfirm = null; stage = null; error = activity.getString(R.string.upd_not_offered); return }
                    if (activity.isFinishing || activity.isDestroyed) { pendingConfirm = null; stage = null; return }
                    stage = activity.getString(R.string.upd_stage_confirm)
                    // Background activity launches are silently dropped on Android 10+; defer until resumed.
                    if (resumed) launchConfirm(safe) else pendingConfirm = safe
                }
                PackageInstaller.STATUS_SUCCESS -> {
                    pendingConfirm = null
                    stage = null
                }
                else -> {
                    pendingConfirm = null
                    stage = null
                    error = SelfInstaller.describeFailure(activity, status, intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE))
                }
            }
        }
    }

    fun start() {
        catalog = AppUpdates.cached(activity)
        follow = AppUpdates.follow(activity, catalog)
        val filter = IntentFilter(SelfInstaller.ACTION_STATUS)
        if (Build.VERSION.SDK_INT >= 33) activity.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else activity.registerReceiver(receiver, filter)
        started = true
        linked?.let { linked = null; open(it) }
    }

    fun unregister() {
        request++
        resumed = false
        pendingConfirm = null
        runCatching { activity.unregisterReceiver(receiver) }
    }
}
