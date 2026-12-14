package com.droiddeck.launcher

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.os.Build
import android.os.Handler
import android.util.Log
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
import com.droiddeck.launcher.artifact.RepositorySources
import com.droiddeck.launcher.artifact.GitHubArtifacts
import com.droiddeck.launcher.core.FileUtils
import com.droiddeck.launcher.update.UpdateWatch
import java.io.File

internal class UpdatesMenu(private val activity: Activity, private val ui: Handler) {
    var catalog by mutableStateOf<AppUpdates.Catalog?>(null)
    var follow by mutableStateOf(AppUpdates.Follow(AppUpdates.Channel.STABLE))
    var checking by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    var stage by mutableStateOf<String?>(null)
    var percent by mutableIntStateOf(-1)
    var askPermission by mutableStateOf(false)
    var sources by mutableStateOf<List<RepositorySources.Source>>(emptyList())
    private var pending: AppUpdates.Release? = null
    private data class Download(val file: File, val commit: String, val sourceId: String, val generation: Long)
    private data class SaveStateWarning(val download: Download, val slots: Set<String>)
    private var saveStateWarning by mutableStateOf<SaveStateWarning?>(null)
    private var lastCheck = 0L
    private var lastRateLimitPopup = 0L
    private var request = 0
    @Volatile private var session = -1

    fun state() = UpdatesState(catalog, follow, checking, error, stage, percent, askPermission,
        sources = sources, selectedSourceId = follow.sourceId.ifEmpty { null },
        saveStatesAtRisk = saveStateWarning?.slots?.size ?: 0)

    fun actions() = UpdatesActions(
        onCheck = { check(force = true) },
        onFollow = ::choose,
        onInstall = ::install,
        onAllowInstalls = {
            askPermission = false
            runCatching { activity.startActivity(SelfInstaller.permissionIntent(activity)) }
                .onFailure { error = activity.getString(R.string.upd_unknown_apps_failed); pending = null }
        },
        onDismissPermission = { askPermission = false; pending = null },
        onSourcesChanged = ::sourcesChanged,
        onSource = ::chooseSource,
        onConfirmSaveStateLoss = {
            saveStateWarning?.let { warning ->
                saveStateWarning = null
                installDownloaded(warning.download, warning.slots)
            }
        },
        onDismissSaveStateWarning = { saveStateWarning = null },
        onSeen = { r -> UpdateWatch.seen(activity, r) },
    )

    val hasUpdate: Boolean get() = AppUpdates.hasUpdate(catalog, follow)

    fun onResume() {
        pending?.let { r ->
            if (SelfInstaller.canInstall(activity)) { pending = null; install(r) }
        }
        if (!SessionState.running) check(force = false)
    }

    fun check(force: Boolean) {
        if (checking || stage != null) return
        val now = System.currentTimeMillis()
        if (!force && now - lastCheck < 60_000) return
        lastCheck = now
        val id = ++request
        val selectedSource = follow.sourceId
        checking = true
        Thread({
            val result = runCatching { AppUpdates.refresh(activity, selectedSource) }
            ui.post {
                if (id != request) return@post
                checking = false
                result.onSuccess {
                    catalog = it
                    follow = AppUpdates.follow(activity, it).let { selected ->
                        if (selected.sourceId.isEmpty()) selected.copy(sourceId = selectedSource) else selected
                    }
                    error = null
                }.onFailure {
                    Log.w("UpdatesMenu", "update source refresh", it)
                    val rateLimited = GitHubArtifacts.isRateLimited(it)
                    if (force || rateLimited) {
                        error = GitHubArtifacts.failureMessage(activity, it).let { message ->
                            if (rateLimited) message else activity.getString(R.string.upd_couldnt_check, message)
                        }
                        val popupAt = System.currentTimeMillis()
                        if (rateLimited && (force || popupAt - lastRateLimitPopup >= 3 * 60_000)) {
                            lastRateLimitPopup = popupAt
                            android.widget.Toast.makeText(activity, error, android.widget.Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
        }, "app-updates").start()
    }

    private fun choose(f: AppUpdates.Follow) {
        val selected = f.copy(sourceId = follow.sourceId)
        AppUpdates.setFollow(activity, selected)
        follow = selected
        UpdateWatch.sync(activity, selected, catalog?.let { AppUpdates.release(it, selected) })
        error = null
    }

    private fun sourcesChanged() {
        request++
        checking = false
        pending = null
        saveStateWarning = null
        askPermission = false
        sources = RepositorySources.visible(activity, AppUpdates.SOURCE_SCOPE, AppUpdates.sourceBuiltIns())
        if (sources.none { it.id == follow.sourceId }) {
            catalog = null
            error = null
        } else {
            catalog = AppUpdates.cached(activity, follow.sourceId)
            error = null
            check(force = true)
        }
    }

    private fun chooseSource(sourceId: String) {
        if (stage != null || sources.none { it.id == sourceId } || sourceId == follow.sourceId) return
        request++
        checking = false
        pending = null
        saveStateWarning = null
        askPermission = false
        follow = follow.copy(sourceId = sourceId)
        AppUpdates.setFollow(activity, follow)
        catalog = AppUpdates.cached(activity, sourceId)
        error = null
        check(force = true)
    }

    private fun install(r: AppUpdates.Release) {
        if (stage != null || saveStateWarning != null) return
        val selectedCatalog = catalog
        if (selectedCatalog == null || selectedCatalog.sourceId != follow.sourceId ||
            sources.none { it.id == follow.sourceId } || !AppUpdates.canOfferDownload(selectedCatalog, follow, r)) {
            error = activity.getString(R.string.upd_no_download)
            return
        }
        val apk = r.apk ?: run { error = activity.getString(R.string.upd_no_download); return }
        AppUpdates.installBlock(r)?.let { error = it.message(activity); return }
        if (sessionBlocksInstall()) return
        if (!SelfInstaller.canInstall(activity)) { pending = r; askPermission = true; return }
        error = null
        val sourceId = follow.sourceId
        val sourceGeneration = RepositorySources.generation(activity, AppUpdates.SOURCE_SCOPE, AppUpdates.sourceBuiltIns())
        fun currentSource() = RepositorySources.isCurrent(
            activity, AppUpdates.SOURCE_SCOPE, AppUpdates.sourceBuiltIns(), sourceId, sourceGeneration,
        )
        if (!currentSource()) {
            error = activity.getString(R.string.upd_no_download)
            return
        }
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
                    val fresh = runCatching { AppUpdates.refresh(activity, sourceId) }.getOrNull() ?: throw e
                    val replacement = fresh.tests.firstOrNull { it.tag == r.tag && it.pr == r.pr } ?: throw e
                    AppUpdates.installBlock(replacement)?.let { throw e }
                    val newerApk = replacement.apk?.takeIf { it.url != apk.url || it.sha256 != apk.sha256 } ?: throw e
                    ui.post { if (follow.sourceId == sourceId && currentSource()) catalog = fresh }
                    ui.post { percent = 0 }
                    SelfInstaller.download(activity, newerApk) { pct -> ui.post { percent = pct } } to replacement.commit
                }
                ui.post { installDownloaded(Download(file, commit, sourceId, sourceGeneration)) }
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

    private fun installDownloaded(download: Download, confirmedSlots: Set<String> = emptySet()) {
        val (file, commit, sourceId, generation) = download
        fun currentSource() = RepositorySources.isCurrent(
            activity, AppUpdates.SOURCE_SCOPE, AppUpdates.sourceBuiltIns(), sourceId, generation,
        )
        if (sourceId != follow.sourceId || !currentSource()) {
            stage = null
            error = activity.getString(R.string.upd_no_download)
            return
        }
        if (activity.isFinishing || activity.isDestroyed || sessionBlocksInstall()) return
        val slots = AppUpdates.saveStatesNeedingConfirmation(commit, confirmedSlots) {
            SessionSnapshots.all(activity).map { it.id }.toSet()
        }
        if (slots.isNotEmpty()) {
            stage = null
            saveStateWarning = SaveStateWarning(download, slots)
            return
        }
        stage = activity.getString(R.string.upd_stage_installing)
        percent = -1
        Thread({
            runCatching {
                if (!currentSource()) {
                    FileUtils.delete(file)
                    throw java.io.IOException("Update source changed while downloading")
                }
                SelfInstaller.install(activity, file) { id -> session = id }
            }.onFailure { e -> ui.post { stage = null; error = e.message ?: activity.getString(R.string.upd_failed) } }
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
                    if (safe == null) { stage = null; error = activity.getString(R.string.upd_not_offered); return }
                    stage = activity.getString(R.string.upd_stage_confirm)
                    if (runCatching { activity.startActivity(safe) }.isFailure) { stage = null; error = activity.getString(R.string.upd_not_offered) }
                }
                PackageInstaller.STATUS_SUCCESS -> stage = null
                else -> {
                    stage = null
                    error = SelfInstaller.describeFailure(activity, status, intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE))
                }
            }
        }
    }

    fun start() {
        sources = RepositorySources.visible(activity, AppUpdates.SOURCE_SCOPE, AppUpdates.sourceBuiltIns())
        follow = AppUpdates.follow(activity, null)
        catalog = AppUpdates.cached(activity, follow.sourceId)
        follow = AppUpdates.follow(activity, catalog)
        val filter = IntentFilter(SelfInstaller.ACTION_STATUS)
        if (Build.VERSION.SDK_INT >= 33) activity.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else activity.registerReceiver(receiver, filter)
    }

    fun unregister() {
        runCatching { activity.unregisterReceiver(receiver) }
    }
}
