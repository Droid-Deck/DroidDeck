package com.droiddeck.launcher.gpu

import android.content.Context
import com.droiddeck.launcher.agent.AgentGuest
import org.json.JSONObject
import java.io.File

object SteamVr {
    const val APP_ID = "250820"

    enum class Status {
        UNAVAILABLE,
        NOT_INSTALLED,
        INSTALLING,
        READY,
        RUNNING,
    }

    internal fun liveSceneFocus(state: File, proc: File = File("/proc")): JSONObject? = runCatching {
        if (!state.isFile || state.length() > 4096) return@runCatching null
        val focus = JSONObject(state.readText())
        val server = focus.getInt("serverPid")
        focus.takeIf { server > 0 && File(proc, "$server/comm").readText().trim() == "vrserver" }
    }.getOrNull()

    internal data class Server(val pid: Int, val startTicks: Long)

    private fun sameUid(entry: File) = android.system.Os.stat(entry.path).st_uid == android.os.Process.myUid()

    private fun server(proc: File, pid: Int, ours: (File) -> Boolean): Server? = runCatching {
        val entry = File(proc, pid.toString())
        if (!ours(entry)) return null
        val stat = File(entry, "stat").readText()
        if (!stat.startsWith("$pid (vrserver) ")) return null
        // Field 22 is the start time in clock ticks. A PID can be reused during a status outage.
        val fields = stat.substringAfterLast(')').trim().split(' ')
        if (fields.first() in listOf("Z", "X")) return null
        Server(pid, fields[19].toLong())
    }.getOrNull()

    internal fun sceneServer(state: File, proc: File = File("/proc"), ours: (File) -> Boolean = ::sameUid): Server? {
        val pid = liveSceneFocus(state, proc)?.getInt("serverPid") ?: return null
        return server(proc, pid, ours)
    }

    internal fun ownerRunning(owner: Server?, proc: File = File("/proc"), ours: (File) -> Boolean = ::sameUid): Boolean? {
        if (owner != null && server(proc, owner.pid, ours) == owner) return true
        // Only a conclusive absence of servers permits automatic restore.
        return if (serverRunning(proc, ours) == false) false else null
    }

    internal fun serverRunning(proc: File = File("/proc"), ours: (File) -> Boolean = ::sameUid): Boolean? {
        val entries = proc.listFiles() ?: return null
        var inspected = false
        var incomplete = false
        for (entry in entries) {
            if (entry.name.toIntOrNull() == null) continue
            val stat = runCatching {
                if (!ours(entry)) return@runCatching null
                File(entry, "stat").readText()
            }.getOrElse {
                if (entry.exists()) incomplete = true
                null
            } ?: continue
            val end = stat.lastIndexOf(')')
            val state = stat.getOrNull(end + 2)
            if (end < 0 || state == null) {
                incomplete = true
                continue
            }
            inspected = true
            if (stat.substringBeforeLast(')').substringAfter('(') == "vrserver" && state != 'Z' && state != 'X') return true
        }
        return if (inspected && !incomplete) false else null
    }

    internal fun shouldPoll(status: Status?, cardboardEnabled: Boolean, pictureSwitched: Boolean,
                            glassesControl: Boolean, requested: Boolean): Boolean =
        requested || cardboardEnabled || pictureSwitched || glassesControl ||
            status == Status.RUNNING || status == Status.INSTALLING

    internal fun autoAction(
        status: Status, requested: Boolean, loading: Boolean, steamSession: Boolean,
        startTried: Boolean, installTried: Boolean,
    ): String? {
        if (!requested || loading || !steamSession || startTried) return null
        return when (status) {
            Status.READY -> "start"
            Status.NOT_INSTALLED -> if (installTried) null else "install"
            else -> null
        }
    }

    data class Report(val status: Status, val percent: Int? = null)

    fun status(context: Context): Status = report(context).status

    fun report(context: Context): Report = runCatching {
        report(AgentGuest.call(context, JSONObject().put("kind", "vr").put("action", "status"), STATUS_TIMEOUT_MS))
    }.getOrDefault(Report(Status.UNAVAILABLE))

    fun report(answer: JSONObject): Report {
        val status = parse(answer)
        val size = answer.optLong("size", 0L)
        val done = answer.optLong("downloaded", -1L)
        val percent = if (status == Status.INSTALLING && size > 0 && done in 0 until size) (done * 100 / size).toInt() else null
        return Report(status, percent)
    }

    fun run(context: Context, action: String): Boolean = runCatching {
        require(action in setOf("install", "start", "stop"))
        succeeded(action, AgentGuest.call(context, JSONObject().put("kind", "vr").put("action", action), ACTION_TIMEOUT_MS))
    }.getOrDefault(false)

    fun succeeded(action: String, answer: JSONObject): Boolean = when {
        !answer.optBoolean("ok", false) -> false
        action == "install" -> answer.optBoolean("started", false)
        else -> answer.optInt("exitCode", -1) == 0
    }

    fun parse(answer: JSONObject): Status = when {
        !answer.optBoolean("ok", false) -> Status.UNAVAILABLE
        answer.optInt("exitCode", 0) != 0 -> Status.UNAVAILABLE
        answer.optBoolean("installing") -> Status.INSTALLING
        !answer.optBoolean("driver") -> Status.UNAVAILABLE
        !answer.optBoolean("installed") -> Status.NOT_INSTALLED
        answer.optBoolean("running") -> Status.RUNNING
        else -> Status.READY
    }

    private const val STATUS_TIMEOUT_MS = 10_000L
    private const val ACTION_TIMEOUT_MS = 40_000L
}
