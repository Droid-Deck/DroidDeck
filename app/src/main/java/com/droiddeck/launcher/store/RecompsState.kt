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
    private var seq = 0
    private var checked = false
    private var lastSteam: List<Int> = emptyList()
    internal var fixed = false
        private set

    internal fun show(
        list: List<RecompCatalog.Entry>, have: Map<String, RecompInstaller.Installed>, states: Map<String, RecompData.State>,
        newer: Map<String, RecompInstaller.Release>,
    ) {
        fixed = true
        entries = list; installed = have; data = states; updates = newer; loading = false
    }

    fun refresh(context: Context, steamOwned: Collection<Int>, reloadCatalog: Boolean = false) {
        if (fixed) return
        val app = context.applicationContext
        lastSteam = steamOwned.toList()
        RecompAndroid.onChanged = { main.post { refresh(app, lastSteam) } }
        val n = ++seq
        loading = entries.isEmpty()
        Thread({
            val list = runCatching { RecompCatalog.load(app, reloadCatalog) }.getOrDefault(emptyList())
            val have = runCatching { RecompAndroid.installed(app, list) }.getOrDefault(emptyMap()) +
                runCatching { RecompInstaller.installed(app) }.getOrDefault(emptyMap())
            val inputs = runCatching { RecompData.inputs(app, steamOwned) }.getOrNull()
            val states = list.associate { e -> e.id to (inputs?.let { RecompData.resolve(e, it) } ?: RecompData.State.Missing(e.data.stores)) }
            have.forEach { (id, i) -> RecompInstaller.link(i, (states[id] as? RecompData.State.Found)?.guest) }
            main.post {
                if (n != seq) return@post
                entries = list; installed = have; data = states; loading = false
            }
            if (!checked && have.isNotEmpty()) {
                checked = true
                val found = list.filter { it.id in have }.mapNotNull { e ->
                    val i = have.getValue(e.id)
                    val build = RecompCatalog.Platform.of(i.platform.orEmpty())?.let { e.build(it) } ?: return@mapNotNull null
                    val newest = (RecompInstaller.pinned(e, build) ?: runCatching { RecompInstaller.latest(e, build) }.getOrNull())
                        ?.takeIf { RecompInstaller.isNewer(it, i) }
                    newest?.let { e.id to it }
                }.toMap()
                main.post { updates = found }
            }
        }, "recomps-refresh").start()
    }

    fun install(context: Context, entry: RecompCatalog.Entry, steamOwned: Collection<Int>, release: RecompInstaller.Release? = null) {
        val build = installed[entry.id]?.platform?.let { RecompCatalog.Platform.of(it) }?.let { entry.build(it) } ?: entry.preferred() ?: return
        val done = if (build.platform == RecompCatalog.Platform.ANDROID) R.string.recomps_android_started else R.string.recomps_installed
        UserAppsState.run(context, entry.name, done, after = {
            updates = updates - entry.id
            refresh(context, steamOwned)
        }) { app, progress -> RecompInstaller.install(app, entry, build, release, progress) }
    }
}
