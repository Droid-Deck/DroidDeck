package com.droiddeck.launcher.store

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.droiddeck.launcher.R
import com.droiddeck.launcher.runtime.RecompAndroid
import com.droiddeck.launcher.runtime.RecompCatalog
import com.droiddeck.launcher.runtime.RecompData
import com.droiddeck.launcher.runtime.RecompInstaller

object RecompsState {
    private val main = Handler(Looper.getMainLooper())

    var entries by mutableStateOf<List<RecompCatalog.Entry>>(emptyList())
        private set
    var installed by mutableStateOf<Map<String, RecompInstaller.Installed>>(emptyMap())
        private set
    var data by mutableStateOf<Map<String, RecompData.State>>(emptyMap())
        private set
    var updates by mutableStateOf<Map<String, RecompInstaller.Release>>(emptyMap())
        private set
    var loading by mutableStateOf(false)
        private set
    var incompatible by mutableStateOf<Set<String>>(emptySet())
        private set
    // The last install failure of each recomp, kept on its page until the next attempt.
    var errors by mutableStateOf<Map<String, String>>(emptyMap())
        private set
    private var seq = 0
    private var checked = false
    private var lastSteam: List<Pair<Int, String>> = emptyList()
    internal var fixed = false
        private set

    internal fun show(
        list: List<RecompCatalog.Entry>, have: Map<String, RecompInstaller.Installed>, states: Map<String, RecompData.State>,
        newer: Map<String, RecompInstaller.Release>,
    ) {
        fixed = true
        entries = list; installed = have; data = states; updates = newer; loading = false
    }

    fun refresh(context: Context, steamOwned: Collection<Pair<Int, String>>, reloadCatalog: Boolean = false) {
        if (fixed) return
        val app = context.applicationContext
        lastSteam = steamOwned.toList()
        RecompAndroid.onChanged = { main.post { refresh(app, lastSteam) } }
        RecompAndroid.onFailed = { pkg, message ->
            main.post { entries.filter { it.android?.pkg == pkg }.forEach { errors = errors + (it.id to message) } }
        }
        val n = ++seq
        loading = entries.isEmpty()
        Thread({
          synchronized(refreshLock) {
            if (n != seq) return@Thread
            val list = runCatching { RecompCatalog.load(app, reloadCatalog) }.getOrDefault(emptyList())
            val apps = runCatching { RecompAndroid.installed(app, list) }.getOrDefault(emptyMap())
            val files = runCatching { RecompInstaller.installed(app) }.getOrDefault(emptyMap())
            // Catalogs can rename an entry; an install also belongs to the entry with its repo.
            val byRepo = files.values.filter { it.repo != null }.associateBy { it.repo!!.lowercase() }
            val chosen = choices(app)
            // Installs from before the shortcut work, or whose art download failed, get their cover now.
            list.forEach { e -> (files[e.id] ?: byRepo[e.repo.lowercase()])?.let { inst -> runCatching { com.droiddeck.launcher.runtime.RecompShortcuts.prepare(e, inst) } } }
            val have = list.mapNotNull { e ->
                val both = listOfNotNull(files[e.id] ?: byRepo[e.repo.lowercase()], apps[e.id])
                (both.firstOrNull { it.platform == chosen[e.id] } ?: both.firstOrNull())?.let { e.id to it }
            }.toMap()
            // The list shows as soon as the catalog is read; game-file checks follow without hashing anything new.
            main.post { if (n == seq && entries.isEmpty()) { entries = list; installed = have; loading = false } }
            if (n != seq) return@Thread
            val inputs = runCatching { RecompData.inputs(app, steamOwned, list, cachedOnly = true) }.getOrNull()
            val states = list.associate { e -> e.id to (inputs?.let { RecompData.resolve(e, it) } ?: RecompData.State.BringYourOwn(e.data)) }
            inputs?.done?.invoke()
            val apks = runCatching { RecompAndroid.incompatible(app) }.getOrDefault(emptySet())
            main.post {
                if (n != seq) return@post
                entries = list; installed = have; data = states; incompatible = apks; loading = false
            }
            if (!checked && have.isNotEmpty()) {
                checked = true
                val found = list.filter { it.id in have }.mapNotNull { e ->
                    val i = have.getValue(e.id)
                    val build = RecompCatalog.Platform.of(i.platform.orEmpty())?.let { buildFor(e, it) } ?: return@mapNotNull null
                    val newest = (RecompInstaller.pinned(e, build) ?: runCatching { RecompInstaller.latest(e, build) }.getOrNull())
                        ?.takeIf { RecompInstaller.isNewer(it, i) }
                    newest?.let { e.id to it }
                }.toMap()
                main.post { updates = found }
            }
          }
        }, "recomps-refresh").start()
    }

    private val refreshLock = Any()

    // Checks one recomp's game files against the catalog's hashes, which can take a while for large files.
    fun verify(context: Context, entry: RecompCatalog.Entry, steamOwned: Collection<Pair<Int, String>>) {
        if (fixed || !entry.pc || data[entry.id].let { it is RecompData.State.Found && it.checked }) return
        val app = context.applicationContext
        Thread({
            val inputs = runCatching { RecompData.inputs(app, steamOwned, listOf(entry)) }.getOrNull() ?: return@Thread
            val state = RecompData.resolve(entry, inputs)
            inputs.done()
            main.post { data = data + (entry.id to state) }
        }, "recomps-verify").start()
    }

    // [chosen] is a build the player picked; it is installed as it is, without swapping in an arm64 twin.
    fun install(
        context: Context, entry: RecompCatalog.Entry, steamOwned: Collection<Pair<Int, String>>, release: RecompInstaller.Release? = null,
        chosen: RecompCatalog.Build? = null,
    ) {
        val build = chosen ?: installed[entry.id]?.platform?.let { RecompCatalog.Platform.of(it) }?.let { buildFor(entry, it) }
            ?: entry.preferred(incompatible) ?: return
        errors = errors - entry.id
        val done = if (build.platform == RecompCatalog.Platform.ANDROID) R.string.recomps_android_started else R.string.recomps_installed
        if (chosen != null) choose(context, entry.id, chosen.platform)
        UserAppsState.run(context, entry.name, done, after = {
            updates = updates - entry.id
            UserAppsState.lastError?.takeIf { it.startsWith(entry.name + ":") }?.let { errors = errors + (entry.id to it.removePrefix(entry.name + ":").trim()) }
            refresh(context, steamOwned)
            com.droiddeck.launcher.frontend.AddedGamesPublisher.later(context) { com.droiddeck.launcher.runtime.RecompShortcuts.addLive(context.applicationContext, entry.id) }
        }) { app, progress -> RecompInstaller.install(app, entry, build, release, progress, allowTwin = chosen == null) }
    }

    // Removes an installed recomp and, once it is gone, its non-Steam shortcut.
    fun remove(context: Context, entry: RecompCatalog.Entry, steamOwned: Collection<Pair<Int, String>>, inst: RecompInstaller.Installed) {
        val app = context.applicationContext
        if (inst.appKey.startsWith("android:")) {
            RecompAndroid.uninstall(app, inst.appKey.removePrefix("android:"))
            return
        }
        val shortcut = runCatching { com.droiddeck.launcher.runtime.RecompShortcuts.all(app).firstOrNull { it.appKey == inst.appKey }?.appId }.getOrNull()
        UserAppsState.run(app, entry.name, R.string.recomps_removed, after = {
            refresh(app, steamOwned)
            com.droiddeck.launcher.frontend.AddedGamesPublisher.later(app) { shortcut?.let { com.droiddeck.launcher.runtime.RecompShortcuts.removeLive(app, it) } }
        }) { c, p ->
            if (inst.appKey.startsWith("added:")) { RecompInstaller.remove(c, inst); null }
            else com.droiddeck.launcher.runtime.UserApps.list(c).firstOrNull { it.key == inst.appKey }?.let { com.droiddeck.launcher.runtime.UserApps.remove(c, it, p) }
        }
    }

    private fun choicesFile(context: Context) = java.io.File(java.io.File(context.filesDir, "recomps").apply { mkdirs() }, "choices.json")

    private fun choices(context: Context): Map<String, String> = runCatching {
        val o = org.json.JSONObject(choicesFile(context).readText())
        o.keys().asSequence().associateWith { o.getString(it) }
    }.getOrDefault(emptyMap())

    // The build the player last picked shows on the card when two builds of a recomp are installed.
    private fun choose(context: Context, id: String, platform: RecompCatalog.Platform) {
        val o = runCatching { org.json.JSONObject(choicesFile(context).readText()) }.getOrDefault(org.json.JSONObject())
        com.droiddeck.launcher.core.FileUtils.writeString(choicesFile(context), o.put(id, platform.key).toString())
    }

    // An arm64 install found as the twin of an x86-64 Linux release updates through that release.
    private fun buildFor(entry: RecompCatalog.Entry, platform: RecompCatalog.Platform) =
        entry.build(platform) ?: entry.build(RecompCatalog.Platform.LINUX_X64).takeIf { platform == RecompCatalog.Platform.LINUX_ARM64 }
}
