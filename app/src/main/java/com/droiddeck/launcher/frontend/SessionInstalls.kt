package com.droiddeck.launcher.frontend

import android.content.Context
import android.util.Log
import com.droiddeck.launcher.runtime.LinuxRuntime
import com.droiddeck.launcher.session.ComponentsManager
import com.droiddeck.launcher.session.GameStorage
import com.droiddeck.launcher.session.SessionState
import com.droiddeck.launcher.session.ShaderPrecompManager
import com.droiddeck.launcher.session.SteamGameProcess
import java.io.File

object SessionInstalls {
    private const val TAG = "SessionInstalls"
    private const val POLL_MS = 5_000L

    class Manifest(val appId: Int, val name: String, val installDir: String, val installed: Boolean, val steamapps: File, val buildId: String = "")

    class Changes(val installed: List<Manifest>, val updated: List<Manifest>)

    private val APPID = Regex("\"appid\"\\s*\"(\\d+)\"", RegexOption.IGNORE_CASE)
    private val NAME = Regex("\"name\"\\s*\"([^\"]*)\"", RegexOption.IGNORE_CASE)
    private val DIR = Regex("\"installdir\"\\s*\"([^\"]*)\"", RegexOption.IGNORE_CASE)
    private val STATE = Regex("\"StateFlags\"\\s*\"(\\d+)\"", RegexOption.IGNORE_CASE)
    private val BUILD = Regex("\"buildid\"\\s*\"(\\d+)\"", RegexOption.IGNORE_CASE)

    internal fun parse(file: File): Manifest? = runCatching {
        val text = file.readText()
        val id = APPID.find(text)?.groupValues?.get(1)?.toInt() ?: return null
        Manifest(id, NAME.find(text)?.groupValues?.get(1).orEmpty(), DIR.find(text)?.groupValues?.get(1).orEmpty(),
            STATE.find(text)?.groupValues?.get(1)?.toIntOrNull() == 4, file.parentFile!!, BUILD.find(text)?.groupValues?.get(1).orEmpty())
    }.getOrNull()

    internal fun steamappsDirs(context: Context): List<File> = (
        if (com.droiddeck.launcher.session.SessionPrefs.activeSteamClientArch(context) == "x86_64")
            listOfNotNull(
                File(com.droiddeck.launcher.session.SessionPrefs.activeSteamRoot(context), "steamapps"),
                GameStorage.x64CardLibrary(context)?.let { File(it, "steamapps") },
            )
        else listOfNotNull(
            File(LinuxRuntime.rootDir(context), "root/.local/share/Steam/steamapps"),
            GameStorage.effective(context)?.let { File(it.path, "steamapps") },
        )
    ).filter { it.isDirectory }

    internal class Watch(private val dirs: () -> List<File>) {
        private val seen = HashMap<String, Pair<Long, Manifest?>>()
        private var first = true

        fun poll(): Changes {
            val fresh = ArrayList<Manifest>()
            val updated = ArrayList<Manifest>()
            for (dir in dirs()) for (f in dir.listFiles { x -> x.isFile && x.name.startsWith("appmanifest_") && x.name.endsWith(".acf") }.orEmpty()) {
                val before = seen[f.path]
                if (before != null && before.first == f.lastModified()) continue
                val now = parse(f)
                seen[f.path] = f.lastModified() to now
                val was = before?.second
                if (first || now == null || !now.installed) continue
                when {
                    was == null || !was.installed -> fresh.add(now)
                    was.buildId.isNotEmpty() && now.buildId.isNotEmpty() && was.buildId != now.buildId -> updated.add(now)
                }
            }
            first = false
            return Changes(fresh, updated)
        }
    }

    internal fun gameOf(m: Manifest): Library.SteamGame =
        Library.SteamGame(m.appId, m.name.ifEmpty { m.appId.toString() }, null, m.steamapps.parentFile?.path ?: "steam",
            gameFiles = File(m.steamapps, "common/${m.installDir}"), source = Library.SOURCE_STEAM)

    internal fun isProton(m: Manifest): Boolean = ComponentsManager.isProtonTree(File(m.steamapps, "common/${m.installDir}"))

    private fun applyQueued(context: Context) {
        runCatching { ComponentsManager.applyQueued(context) }
            .onSuccess { if (it.isNotEmpty()) Log.i(TAG, "applied queued components: ${it.joinToString(", ")}") }
            .onFailure { Log.w(TAG, "queued components", it) }
    }

    fun watch(context: Context) {
        val app = context.applicationContext
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            val watch = Watch { steamappsDirs(app) }
            try {
                var waited = 0L
                while (!SessionState.running && waited < 120_000L) { Thread.sleep(POLL_MS); waited += POLL_MS }
                watch.poll()
                ShaderPrecompManager.request(app)
                var playing = false
                while (SessionState.running) {
                    val changes = watch.poll()
                    if ((changes.installed + changes.updated).any(::isProton)) ComponentsManager.settleAutoDxvk(app)
                    for (m in changes.installed) {
                        Log.i(TAG, "wincomp: ${m.name} (${m.appId}) finished installing in the session")
                        AutoComponents.queueInSession(app, gameOf(m))
                    }
                    val now = SteamGameProcess.running()
                    if (changes.installed.isNotEmpty() || (playing && !now)) ShaderPrecompManager.request(app)
                    if (!now) applyQueued(app)
                    playing = now
                    Thread.sleep(POLL_MS)
                }
            } catch (e: InterruptedException) {
            } catch (e: Exception) {
                Log.w(TAG, "install watch: ${e.message}")
            }
        }, "session-installs").apply { isDaemon = true }.start()
    }
}
