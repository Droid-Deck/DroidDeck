package com.droiddeck.launcher.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.droiddeck.launcher.R
import com.droiddeck.launcher.agent.AgentGuest
import com.droiddeck.launcher.frontend.AddedGames
import com.droiddeck.launcher.frontend.Trainers
import com.droiddeck.launcher.runtime.GuestWorkers
import com.droiddeck.launcher.session.GuestProcesses
import com.droiddeck.launcher.session.NoSteamLaunch
import com.droiddeck.launcher.session.SessionState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** A window the session can switch to: the game's, a trainer's, or anything else that stayed on screen. */
private class ShownWindow(val id: Int, val title: String, val detail: String, val pid: Int)

@Composable
internal fun TasksPage(track: (String) -> Modifier) {
    val context = LocalContext.current
    val app = context.applicationContext
    val scope = rememberCoroutineScope()
    val colors = MaterialTheme.colorScheme
    var windows by remember { mutableStateOf<List<ShownWindow>>(emptyList()) }
    var processes by remember { mutableStateOf<List<GuestProcesses.Proc>>(emptyList()) }
    var game by remember { mutableStateOf<AddedGames.Game?>(null) }
    var trainers by remember { mutableStateOf<List<Trainers.Trainer>>(emptyList()) }
    var trainerStatus by remember { mutableStateOf("") }
    var runOpen by remember { mutableStateOf(false) }
    var runError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        while (true) {
            val running = SessionState.running
            val pid = SessionState.guestPid
            val roots = mutableListOf<Int>()
            if (pid > 1) roots.add(pid)
            roots.addAll(GuestWorkers.guestPids())
            processes = if (running && roots.isNotEmpty()) withContext(Dispatchers.IO) {
                runCatching { GuestProcesses.snapshot(*roots.toIntArray()) }.getOrDefault(emptyList())
            } else emptyList()
            windows = if (running) withContext(Dispatchers.IO) {
                runCatching { shownWindows(AgentGuest.focus(app)) }.getOrDefault(emptyList())
            } else emptyList()
            val added = withContext(Dispatchers.IO) {
                runCatching { NoSteamLaunch.addedGame(app, SessionState.programArgs) }.getOrNull()
            }
            game = added
            trainers = added?.let { withContext(Dispatchers.IO) {
                runCatching { Trainers.load(app, it.folder.path) }.getOrDefault(emptyList())
            } }.orEmpty()
            trainerStatus = withContext(Dispatchers.IO) {
                runCatching {
                    java.io.File(com.droiddeck.launcher.runtime.LinuxRuntime.sessionRoot(app), "trainers.log")
                        .takeIf { it.isFile }?.readLines()?.lastOrNull { it.isNotBlank() }.orEmpty()
                }.getOrDefault("")
            }
            delay(1_000)
        }
    }

    val switchFailed = stringResource(R.string.tasks_switch_failed)
    val notRunning = stringResource(R.string.tasks_not_running)

    fun switchTo(window: Int) {
        scope.launch {
            val switched = withContext(Dispatchers.IO) {
                runCatching { AgentGuest.switchWindow(app, window) }
                    .map { it.optBoolean("switched", false) }
                    .getOrDefault(false)
            }
            runError = if (switched) null else switchFailed
        }
    }

    fun endProc(exe: String) {
        val leaf = leafName(exe)
        val proc = processes.firstOrNull { it.name.equals(leaf, true) } ?: return
        scope.launch { withContext(Dispatchers.IO) { GuestProcesses.kill(proc) } }
    }

    /** The window an exe owns: its own process's window first, then one whose title or class names it. */
    fun windowFor(exe: String): Int? {
        val leaf = leafName(exe)
        val stem = leaf.substringBeforeLast('.').lowercase()
        val proc = processes.firstOrNull { it.name.equals(leaf, true) }
        return windows.firstOrNull { proc != null && it.pid == proc.pid }?.id
            ?: windows.firstOrNull { (stem.isNotEmpty() && it.title.lowercase().contains(stem)) || it.detail.lowercase().contains(leaf.lowercase()) }?.id
    }

    val added = game
    if (added != null) {
        SettingsGroup(stringResource(R.string.tasks_game)) {
            val window = windowFor(added.guestExe)
            SettingsRow(added.name, leafName(added.guestExe)) {
                if (window != null) SecondaryButton(stringResource(R.string.tasks_switch), compact = true,
                    modifier = track("game:switch")) { switchTo(window) }
            }
        }
        SettingsGroup(stringResource(R.string.trainer_title)) {
            if (trainers.isEmpty()) {
                Text(stringResource(R.string.trainer_none), fontSize = 12.sp, color = colors.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp))
            }
            for (trainer in trainers) key(trainer.exe) {
                val leaf = leafName(trainer.exe)
                val window = windowFor(trainer.exe)
                val proc = processes.firstOrNull { it.name.equals(leaf, true) }
                val hint = when {
                    !trainer.enabled -> stringResource(R.string.trainer_off)
                    window != null || proc != null -> leaf
                    else -> trainerStatus.ifEmpty { notRunning }
                }
                SettingsRow(leaf, hint) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (window != null) SecondaryButton(stringResource(R.string.tasks_switch), compact = true,
                            modifier = track("trainer:switch:${trainer.exe}")) { switchTo(window) }
                        if (proc != null) SecondaryButton(stringResource(R.string.tasks_end), compact = true,
                            modifier = track("trainer:end:${trainer.exe}")) { endProc(leaf) }
                    }
                }
            }
        }
    }

    SettingsGroup(stringResource(R.string.tasks_windows)) {
        if (windows.isEmpty()) {
            Text(stringResource(R.string.tasks_no_windows), fontSize = 12.sp, color = colors.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp))
        }
        for (window in windows) key(window.id) {
            SettingsRow(window.title, window.detail.takeIf { it.isNotEmpty() }) {
                SecondaryButton(stringResource(R.string.tasks_switch), compact = true,
                    modifier = track("window:${window.id}")) { switchTo(window.id) }
            }
        }
    }

    Column(Modifier.fillMaxWidth().padding(top = 12.dp)) {
        SecondaryButton(stringResource(R.string.tasks_run), modifier = track("run").fillMaxWidth()) { runOpen = true }
    }
    runError?.let {
        Text(it, fontSize = 12.sp, color = colors.error, modifier = Modifier.padding(start = 14.dp, top = 8.dp))
    }
    if (runOpen) TextEntryDialog(stringResource(R.string.tasks_run_title), "taskmgr.exe", onDismiss = { runOpen = false }) { value ->
        runOpen = false
        val command = value.trim()
        if (command.isEmpty()) return@TextEntryDialog
        val attach = NoSteamLaunch.attach(SessionState.program, SessionState.programArgs)
        runError = null
        scope.launch {
            runError = withContext(Dispatchers.IO) {
                runCatching { AgentGuest.launch(app, command, attach?.appId, attach?.dir) }
                    .exceptionOrNull()?.message
            }
        }
    }
}

/** Every window on the session's displays, with the focusable list for one it leaves out. */
private fun shownWindows(focus: JSONObject?): List<ShownWindow> {
    if (focus == null) return emptyList()
    val out = ArrayList<ShownWindow>()
    val seen = HashSet<Int>()
    fun add(window: Int, title: String?, klass: String?, appId: Long, pid: Int) {
        if (window <= 0 || !seen.add(window)) return
        val detail = buildList {
            if (!klass.isNullOrBlank()) add(klass)
            if (appId > 0) add("app $appId")
        }.joinToString(" · ")
        out.add(ShownWindow(window, title?.takeIf { it.isNotBlank() } ?: klass?.takeIf { it.isNotBlank() }
            ?: "Window $window", detail, pid))
    }
    focus.optJSONObject("displays")?.let { displays ->
        for (name in displays.keys()) displays.optJSONArray(name)?.let { arr ->
            for (index in 0 until arr.length()) arr.optJSONObject(index)?.let { obj ->
                add(obj.optInt("window", 0), obj.optString("title").takeIf { it.isNotBlank() },
                    obj.optString("class").takeIf { it.isNotBlank() }, obj.optLong("appId", 0), obj.optInt("pid", 0))
            }
        }
    }
    focus.optJSONArray("focusableWindows")?.let { arr ->
        for (index in 0 until arr.length()) arr.optJSONObject(index)?.let { obj ->
            add(obj.optInt("window", 0), null, null, obj.optLong("appId", 0), obj.optInt("pid", 0))
        }
    }
    return out
}

/** The last segment of a Windows or Linux path. */
private fun leafName(path: String): String =
    path.replace('\\', '/').substringAfterLast('/').substringAfter(':').trim()
