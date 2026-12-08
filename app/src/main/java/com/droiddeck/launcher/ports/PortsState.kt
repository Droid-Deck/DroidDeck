package com.droiddeck.launcher.ports

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.droiddeck.launcher.R
import com.droiddeck.launcher.core.Downloader
import com.droiddeck.launcher.stores.Store
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

object PortsState {
    private const val TAG = "Ports"
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "ports").apply { isDaemon = true } }
    private val jobs = Executors.newSingleThreadExecutor { r -> Thread(r, "ports-job").apply { isDaemon = true } }

    var ports by mutableStateOf<List<PortCatalog.Port>>(emptyList())
        private set
    var loading by mutableStateOf(false)
        private set
    var loaded by mutableStateOf(false)
        private set
    var found by mutableStateOf<Map<String, List<PortMatch.Found>>>(emptyMap())
        private set
    var installed by mutableStateOf<Map<String, PortApk.Installed>>(emptyMap())
        private set
    var incompatible by mutableStateOf<Set<String>>(emptySet())
        private set
    var errors by mutableStateOf<Map<String, String>>(emptyMap())
        private set
    // Where each port's game files were last copied, for the "done" line.
    var delivered by mutableStateOf<Map<String, String>>(emptyMap())
        private set

    enum class JobKind { APK, DATA }

    class Job(val portId: String, val kind: JobKind, val label: String, val done: Long = 0, val total: Long = 0, val file: String = "") {
        val fraction: Float? get() = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else null
    }

    private var again = false

    var job by mutableStateOf<Job?>(null)
        private set
    private var cancel = AtomicBoolean(false)

    fun refresh(context: Context, force: Boolean = false, offline: Boolean = false) {
        val app = context.applicationContext
        if (loading) {
            if (!offline) again = true
            return
        }
        loading = true
        PortApk.onChanged = { main.post { refreshInstalled(app) } }
        PortApk.onFailed = { pkg, message -> main.post { ports.firstOrNull { pkg in it.packages }?.let { setError(it.id, message) } } }
        worker.execute {
            val list = runCatching { PortCatalog.load(app, force, offline) }.onFailure { Log.w(TAG, "load: $it") }.getOrDefault(emptyList())
            val copies = runCatching { PortMatch.copies(app) }.getOrDefault(emptyList())
            val index = PortMatch.Index(copies)
            val matches = list.associate { it.id to PortMatch.find(it, index) }.filterValues { it.isNotEmpty() }
            val inst = list.mapNotNull { p -> PortApk.installed(app, p)?.let { p.id to it } }.toMap()
            val bad = PortApk.incompatible(app)
            main.post {
                ports = list; found = matches; installed = inst; incompatible = bad
                loading = false; loaded = loaded || !offline
                if (again) { again = false; refresh(app) }
            }
        }
    }

    // The saved catalog, for the Library's "Android port" button: it shows once the tab has loaded the catalogs.
    fun ensureLoaded(context: Context) {
        if (!loaded && !loading && ports.isEmpty()) refresh(context, offline = true)
    }

    fun refreshInstalled(context: Context) {
        val app = context.applicationContext
        val list = ports
        worker.execute {
            val inst = list.mapNotNull { p -> PortApk.installed(app, p)?.let { p.id to it } }.toMap()
            val bad = PortApk.incompatible(app)
            main.post { installed = inst; incompatible = bad }
        }
    }

    // Ports of the game a Library page shows: by Steam app ID when the catalog names one, else by title.
    fun portsFor(store: Store?, id: String?, title: String?, steamAppId: Int?): List<PortCatalog.Port> {
        if (title.isNullOrBlank() && steamAppId == null) return emptyList()
        val copy = PortMatch.Copy(if (steamAppId != null) Store.STEAM else store ?: Store.STEAM, steamAppId?.toString() ?: id, title.orEmpty(), null, null)
        val index = PortMatch.Index(listOf(copy))
        return ports.filter { PortMatch.find(it, index).isNotEmpty() }
    }

    // A fork that installs over what is there, else the first one with code for this device.
    fun preferredApk(port: PortCatalog.Port): PortCatalog.Apk? {
        val inst = installed[port.id]
        inst?.let { i -> port.apks.firstOrNull { (it.pkg ?: i.pkg) == i.pkg && (i.repo == null || it.repo == i.repo) } ?: port.apks.firstOrNull { it.pkg == i.pkg } }?.let { return it }
        return port.apks.filterNot { it.pkg != null && it.pkg in incompatible }.sortedWith(compareBy({ it.beta }, { -it.downloads })).firstOrNull()
            ?: port.apks.firstOrNull()
    }

    fun update(port: PortCatalog.Port): PortCatalog.Apk? {
        val inst = installed[port.id] ?: return null
        val apk = preferredApk(port) ?: return null
        return apk.takeIf { inst.tag != null && it.tag.isNotEmpty() && (it.pkg ?: inst.pkg) == inst.pkg && it.tag != inst.tag }
    }

    private fun setError(portId: String, message: String?) {
        errors = if (message == null) errors - portId else errors + (portId to message)
    }

    fun cancelJob() { cancel.set(true) }

    private fun start(job: Job): Boolean {
        if (this.job != null) return false
        cancel = AtomicBoolean(false)
        this.job = job
        setError(job.portId, null)
        return true
    }

    private fun progress(update: (Job) -> Job) = main.post { job?.let { job = update(it) } }

    private fun finish(portId: String, error: String?) = main.post {
        job = null
        setError(portId, error)
    }

    fun installApk(context: Context, port: PortCatalog.Port, apk: PortCatalog.Apk) {
        val app = context.applicationContext
        if (!start(Job(port.id, JobKind.APK, port.name))) return
        val flag = cancel
        jobs.execute {
            val dir = File(app.cacheDir, "ports").apply { mkdirs() }
            dir.listFiles()?.forEach { it.delete() }
            val download = File(dir, apk.fileName.replace('/', '_'))
            val error = runCatching {
                val ok = Downloader.downloadFile(apk.url, download, false, apk.sha256, { flag.get() }) { f ->
                    progress { j -> Job(j.portId, j.kind, j.label, (f.coerceAtLeast(0f) * 1000).toLong(), 1000) }
                }
                if (flag.get()) return@runCatching app.getString(R.string.ports_cancelled)
                if (!ok) return@runCatching app.getString(R.string.ports_download_failed)
                val file = if (download.name.endsWith(".zip", ignoreCase = true)) PortApk.unzipApk(download, apk.zipEntry, File(dir, "port.apk")) else download
                PortApk.install(app, port, apk, file)
            }.getOrElse { it.message ?: it.toString() }
            finish(port.id, error)
            if (error == null) main.postDelayed({ refreshInstalled(app) }, 1500)
        }
    }

    fun copyData(context: Context, port: PortCatalog.Port, need: PortCatalog.DataNeed?, source: File, target: File, shape: PortData.Shape) {
        val app = context.applicationContext
        if (!start(Job(port.id, JobKind.DATA, port.name))) return
        val flag = cancel
        jobs.execute {
            var last = 0L
            val error = runCatching {
                val plan = PortData.plan(port, need, source, target, shape)
                val out = PortData.copy(plan, { flag.get() }) { p ->
                    val now = android.os.SystemClock.uptimeMillis()
                    if (now - last >= 200 || p.done == p.total) {
                        last = now
                        progress { j -> Job(j.portId, j.kind, j.label, p.done, p.total, p.file) }
                    }
                }
                main.post { delivered = delivered + (port.id to out.absolutePath) }
                null
            }.getOrElse { e ->
                if (e is InterruptedException) app.getString(R.string.ports_cancelled)
                else app.getString(R.string.ports_copy_failed, e.message ?: e.toString())
            }
            finish(port.id, error)
        }
    }
}
