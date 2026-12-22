package com.droiddeck.launcher.agent

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import android.os.FileObserver
import android.util.Log
import com.droiddeck.launcher.runtime.LinuxRuntime
import com.droiddeck.launcher.session.SessionEvents
import com.droiddeck.launcher.session.SessionState
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.UUID
import kotlin.math.abs

object AgentGuest {
    private val main by lazy { Handler(Looper.getMainLooper()) }

    var focusRevision by mutableIntStateOf(0)
        @androidx.annotation.VisibleForTesting internal set
    @Volatile var focusedApp: Long? = null
        @androidx.annotation.VisibleForTesting internal set

    /** Called on the observer's thread whenever the window in front of the session changes. */
    @Volatile var focusChanged: (() -> Unit)? = null
    var steamKeyboard by mutableStateOf(false)
        private set
    var desktopTextField by mutableStateOf(false)
        private set
    var keyboardRequests by mutableIntStateOf(0)
        private set
    var gameTextField by mutableStateOf(false)
        private set
    var gameProgram by mutableStateOf<String?>(null)
        private set
    var keyboardDismissals by mutableIntStateOf(0)
        private set
    @Volatile private var keyboardRoute = false
    @Volatile var readyListener: (() -> Unit)? = null
    @Volatile private var routeDir: File? = null
    private const val TAG = "AgentGuest"
    private const val POLL_MS = 50L
    private const val MAX_JSON_BYTES = 1024L * 1024L
    private const val RACY_MTIME_MS = 50L
    private val lock = Any()
    private var observer: FileObserver? = null
    private var lastFocusKey: String? = null
    private data class CachedFocus(
        val path: String,
        val lastModified: FileTime,
        val length: Long,
        val fileKey: Any?,
        val snapshot: JSONObject,
    )
    private var cachedFocus: CachedFocus? = null

    fun dir(context: Context) = File(LinuxRuntime.sessionRoot(context), "agent")

    /**
     * Starts watching the session's agent. [onGameFocus] is told the app id of the program the Steam client reports
     * in front, each time that changes; it belongs to this observer alone, so an earlier session's observer, still
     * reading, cannot reach a later session's.
     */
    fun reset(context: Context, onGameFocus: ((Long) -> Unit)? = null) {
        synchronized(lock) {
            observer?.stopWatching()
            observer = null
            lastFocusKey = null
            cachedFocus = null
            focusedApp = null
            main.post { steamKeyboard = false; desktopTextField = false; gameTextField = false; gameProgram = null }
            val dir = dir(context)
            dir.deleteRecursively()
            dir.mkdirs()
            routeDir = dir
            writeKeyboardRoute(dir, keyboardRoute)
            @Suppress("DEPRECATION")
            observer = object : FileObserver(dir.path, MOVED_TO or CLOSE_WRITE) {
                override fun onEvent(event: Int, path: String?) {
                    when (path) {
                        "hello.json" -> readJson(File(dir, path))?.let {
                            SessionEvents.record("agent.ready", mapOf("pid" to it.optInt("pid"), "focus" to it.optBoolean("focus")))
                            readyListener?.invoke()
                        }
                        "focus.json" -> readFocusFresh(this, File(dir, path))?.let { recordFocus(this, it, onGameFocus) }
                        "keyboard.json" -> readJson(File(dir, path))?.let { recordKeyboard(this, it) }
                        "ime.json" -> readJson(File(dir, path))?.let { recordTextField(this, it) }
                        "wine-ime.json" -> readJson(File(dir, path))?.let { recordGameTextField(this, it) }
                        "keyboard-request.json" -> readJson(File(dir, path))?.let { recordKeyboardRequest(this) }
                        "keyboard-dismiss.json" -> readJson(File(dir, path))?.let { recordKeyboardDismiss(this) }
                    }
                }
            }.also { it.startWatching() }
        }
    }

    fun stop() {
        synchronized(lock) {
            observer?.stopWatching()
            observer = null
            cachedFocus = null
            focusedApp = null
            main.post { steamKeyboard = false; desktopTextField = false; gameTextField = false; gameProgram = null }
        }
    }

    fun routeKeyboard(context: Context, bottom: Boolean) {
        synchronized(lock) {
            if (keyboardRoute == bottom) return
            keyboardRoute = bottom
            writeKeyboardRoute(routeDir ?: dir(context), bottom)
        }
    }

    private fun writeKeyboardRoute(dir: File, bottom: Boolean) {
        val file = File(dir, "keyboard-route")
        runCatching {
            if (!bottom) file.delete()
            else if (dir.isDirectory) {
                val temp = File(dir, "keyboard-route.tmp")
                temp.writeText("bottom")
                if (!temp.renameTo(file)) temp.delete()
            }
        }.onFailure { Log.w(TAG, "keyboard route not written", it) }
    }

    private fun recordKeyboardRequest(source: FileObserver) {
        synchronized(lock) {
            if (source !== observer) return
            main.post { keyboardRequests++ }
        }
        SessionEvents.record("keyboard.requested", emptyMap())
    }

    private fun recordKeyboardDismiss(source: FileObserver) {
        synchronized(lock) {
            if (source !== observer) return
            main.post { keyboardDismissals++ }
        }
        SessionEvents.record("keyboard.dismissed", emptyMap())
    }

    private fun recordKeyboard(source: FileObserver, snapshot: JSONObject) {
        val showing = snapshot.optBoolean("steamKeyboard")
        synchronized(lock) {
            if (source !== observer) return
            main.post { steamKeyboard = showing }
        }
        SessionEvents.record("keyboard.changed", mapOf("steamKeyboard" to showing, "seq" to snapshot.optInt("seq")))
    }

    private fun recordTextField(source: FileObserver, snapshot: JSONObject) {
        val focused = snapshot.optBoolean("textField")
        synchronized(lock) {
            if (source !== observer) return
            main.post { desktopTextField = focused }
        }
        SessionEvents.record("ime.changed", mapOf("textField" to focused, "seq" to snapshot.optInt("seq")))
    }

    private fun recordGameTextField(source: FileObserver, snapshot: JSONObject) {
        val focused = snapshot.optBoolean("textField")
        val program = snapshot.optString("program").takeIf { it.isNotEmpty() }
        synchronized(lock) {
            if (source !== observer) return
            main.post { gameProgram = program; gameTextField = focused }
        }
        SessionEvents.record("game.ime.changed", mapOf("textField" to focused, "program" to program, "seq" to snapshot.optInt("seq")))
    }

    internal fun nextFocusedApp(current: Long?, hasFocused: Boolean, focused: Long?): Long? =
        if (hasFocused) focused else current

    private fun recordFocus(source: FileObserver, snapshot: JSONObject, onGameFocus: ((Long) -> Unit)?) {
        val fields = linkedMapOf<String, Any?>(
            "focusedApp" to snapshot.opt("focusedApp"),
            "focusableApps" to snapshot.optJSONArray("focusableApps")?.toString(),
            "baselayerAppIds" to snapshot.optJSONArray("baselayerAppIds")?.toString(),
        )
        val key = fields.values.joinToString("|")
        val hasFocused = snapshot.has("focusedApp")
        val focused = snapshot.optLong("focusedApp").takeIf { hasFocused && !snapshot.isNull("focusedApp") }
        synchronized(lock) {
            // a read that finished after the next session's agent was started is that session's no longer
            if (source !== observer) return
            if (key == lastFocusKey) return
            lastFocusKey = key
            focusedApp = nextFocusedApp(focusedApp, hasFocused, focused)
        }
        main.post { focusRevision++ }
        focusChanged?.invoke()
        SessionEvents.record("focus.changed", fields + ("seq" to snapshot.optInt("seq")))
        if (snapshot.has("focusedApp")) snapshot.optLong("focusedApp").takeIf { it > 0 }?.let { onGameFocus?.invoke(it) }
    }

    fun hello(context: Context): JSONObject? {
        if (!SessionState.running) return null
        val hello = readJson(File(dir(context), "hello.json")) ?: return null
        val pid = hello.optInt("pid", -1)
        return hello.takeIf { pid > 1 && File("/proc/$pid").exists() }
    }

    fun focus(context: Context): JSONObject? =
        if (SessionState.running) readFocus(File(dir(context), "focus.json")) else null

    internal fun readFocus(file: File, nowMs: Long = System.currentTimeMillis()): JSONObject? {
        val attrs = statFile(file)
        if (attrs == null || !attrs.isRegularFile) {
            synchronized(lock) {
                if (cachedFocus?.path == file.path) cachedFocus = null
            }
            return null
        }
        val len = attrs.size()
        if (len > MAX_JSON_BYTES) return null
        val mtime = attrs.lastModifiedTime()
        val key = attrs.fileKey()
        val stable = abs(nowMs - mtime.toMillis()) >= RACY_MTIME_MS
        if (stable) {
            synchronized(lock) {
                cachedFocus?.let { cached ->
                    if (cached.path == file.path
                        && cached.lastModified == mtime
                        && cached.length == len
                        && cached.fileKey == key
                    ) {
                        return cached.snapshot
                    }
                }
            }
        }
        val parsed = readJson(file)
        if (parsed == null) {
            synchronized(lock) {
                if (cachedFocus?.path == file.path) cachedFocus = null
            }
            return null
        }
        val after = statFile(file)
        val afterStable = stable && after != null && after.isRegularFile
            && after.lastModifiedTime() == mtime
            && after.size() == len
            && after.fileKey() == key
        synchronized(lock) {
            if (afterStable) {
                cachedFocus = CachedFocus(file.path, mtime, len, key, parsed)
            } else if (cachedFocus?.path == file.path) {
                cachedFocus = null
            }
        }
        return parsed
    }

    internal fun clearFocusCache() {
        synchronized(lock) { cachedFocus = null }
    }

    private fun readFocusFresh(source: FileObserver, file: File): JSONObject? =
        readFocusFresh(file, isCurrent = { source === observer })

    internal fun readFocusFresh(
        file: File,
        isCurrent: () -> Boolean = { true },
        nowMs: () -> Long = System::currentTimeMillis,
        read: (File) -> JSONObject? = ::readJson,
    ): JSONObject? {
        val attrs = statFile(file) ?: return null
        if (!attrs.isRegularFile || attrs.size() > MAX_JSON_BYTES) return null
        val beforeStable = abs(nowMs() - attrs.lastModifiedTime().toMillis()) >= RACY_MTIME_MS
        val parsed = read(file) ?: return null
        val after = statFile(file)
        val afterStable = beforeStable && after != null && after.isRegularFile
            && after.lastModifiedTime() == attrs.lastModifiedTime()
            && after.size() == attrs.size()
            && after.fileKey() == attrs.fileKey()
            && abs(nowMs() - after.lastModifiedTime().toMillis()) >= RACY_MTIME_MS
        synchronized(lock) {
            if (isCurrent()) {
                if (afterStable) {
                    cachedFocus = CachedFocus(file.path, after!!.lastModifiedTime(), after.size(), after.fileKey(), parsed)
                } else if (cachedFocus?.path == file.path) {
                    cachedFocus = null
                }
            }
        }
        return parsed
    }

    private fun statFile(file: File): BasicFileAttributes? = try {
        Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
    } catch (_: Exception) {
        null
    }

    fun selectedSteamAppId(context: Context): Long? {
        val result = call(context, JSONObject().put("kind", "steam-selection"), 6_000)
        if (!result.optBoolean("ok") || result.isNull("appId")) return null
        return result.optLong("appId").takeIf { it in 1..4_294_967_295L }
    }

    fun activeSteamAppId(context: Context, installedAppIds: Set<Long>): Long? {
        val snapshot = focus(context) ?: return null
        val focusedAppId = snapshot.optLong("focusedApp").takeIf { snapshot.has("focusedApp") }
        val focusableAppIds = snapshot.optJSONArray("focusableApps")?.let { apps ->
            buildList {
                for (index in 0 until apps.length()) {
                    apps.optLong(index).takeIf { it > 0 }?.let(::add)
                }
            }
        }.orEmpty()
        val baselayerAppIds = snapshot.optJSONArray("baselayerAppIds")?.let { apps ->
            buildList {
                for (index in 0 until apps.length()) {
                    apps.optLong(index).takeIf { it > 0 }?.let(::add)
                }
            }
        }.orEmpty()
        return activeInstalledSteamAppId(focusedAppId, focusableAppIds, installedAppIds, baselayerAppIds)
    }

    internal fun focusedInstalledSteamAppId(focusedAppId: Long?, installedAppIds: Set<Long>): Long? =
        focusedAppId?.takeIf { it in installedAppIds }

    internal fun activeInstalledSteamAppId(
        focusedAppId: Long?,
        focusableAppIds: List<Long>,
        installedAppIds: Set<Long>,
        baselayerAppIds: List<Long> = emptyList(),
    ): Long? = focusedInstalledSteamAppId(focusedAppId, installedAppIds)
        ?: focusableAppIds.filter { it in installedAppIds }.distinct().singleOrNull()
        ?: baselayerAppIds.filter { it in installedAppIds }.distinct().singleOrNull()

    internal fun preferredInstalledSteamAppId(
        selectedAppId: Long?,
        activeAppId: Long?,
        installedAppIds: Set<Long>,
    ): Long? = selectedAppId?.takeIf { it in installedAppIds }
        ?: activeAppId?.takeIf { it in installedAppIds }

    internal fun selectedOrActiveInstalledSteamAppId(
        selectedAppId: Result<Long?>,
        activeAppId: Long?,
        installedAppIds: Set<Long>,
    ): Long? {
        preferredInstalledSteamAppId(selectedAppId.getOrNull(), activeAppId, installedAppIds)?.let { return it }
        selectedAppId.exceptionOrNull()?.let { throw it }
        return null
    }

    fun steamEval(context: Context, expression: String, timeoutMs: Long): JSONObject =
        call(context, JSONObject().put("kind", "cdp").put("expression", expression).put("timeout", timeoutMs / 1000.0),
            timeoutMs + 2_000, trusted = true)

    fun setGamescopeConvar(context: Context, name: String, value: Int): Boolean {
        val request = JSONObject()
            .put("kind", "exec")
            .put("argv", org.json.JSONArray(listOf("gamescopectl", name, value.toString())))
            .put("timeout", 5.0)
        val result = runCatching { call(context, request, 8_000, trusted = true) }
        val answer = result.getOrNull()
        val applied = answer?.optBoolean("ok") == true
            && answer.optInt("exitCode", -1) == 0
            && !answer.optBoolean("timedOut")
        if (!applied) Log.w(TAG, "gamescope did not take $name $value: ${result.exceptionOrNull() ?: answer}")
        return applied
    }

    fun call(context: Context, request: JSONObject, timeoutMs: Long, trusted: Boolean = false): JSONObject {
        if (!trusted && request.optString("kind") in setOf("exec", "cdp")) AgentAccess.requireCommands(context)
        if (!SessionState.running) throw AgentException("NO_ACTIVE_SESSION", "There is no running session")
        hello(context) ?: throw AgentException("AGENT_UNAVAILABLE", "The guest agent is not running in this session (yet)")
        val dir = dir(context)
        val requests = File(dir, "req").apply { mkdirs() }
        val answers = File(dir, "resp").apply { mkdirs() }
        val id = UUID.randomUUID().toString()
        val staged = File(requests, "$id.json.tmp")
        val published = File(requests, "$id.json")
        val answer = File(answers, "$id.json")
        staged.writeText(request.toString())
        if (!staged.renameTo(published)) {
            staged.delete()
            throw AgentException("AGENT_UNAVAILABLE", "Could not hand the request to the guest agent")
        }
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (answer.isFile) {
                if (answer.length() > 1024 * 1024) {
                    answer.delete()
                    throw AgentException("RESPONSE_TOO_LARGE", "The guest response exceeds 1 MiB")
                }
                val result = readJson(answer)
                answer.delete()
                return result ?: throw AgentException("INVALID_AGENT_RESPONSE", "The guest agent's answer was not JSON")
            }
            Thread.sleep(POLL_MS)
        }
        published.delete()
        Log.w(TAG, "no answer to ${request.optString("kind")} in ${timeoutMs}ms")
        throw AgentException("TIMEOUT", "The guest agent did not answer within ${timeoutMs / 1000}s")
    }

    private fun readJson(file: File): JSONObject? = try {
        if (file.isFile && file.length() <= 1024 * 1024) JSONObject(file.readText()) else null
    } catch (e: Exception) {
        null
    }
}
