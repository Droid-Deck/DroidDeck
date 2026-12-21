package com.droiddeck.launcher.gpu

import android.content.Context
import com.droiddeck.launcher.R
import com.droiddeck.launcher.agent.AgentGuest
import com.droiddeck.launcher.session.SessionState
import org.json.JSONArray
import org.json.JSONObject

object SteamVr {
    const val APP_ID = "250820"
    internal const val XR_REQUEST_NS = "steamvr_requested_at_ns"

    internal fun xrRequestTime(intent: android.content.Intent, now: Long = android.os.SystemClock.elapsedRealtimeNanos()): Long =
        intent.getLongExtra(XR_REQUEST_NS, 0L).takeIf { it in 1..now } ?: now

    enum class Status {
        UNAVAILABLE,
        NOT_INSTALLED,
        INSTALLING,
        READY,
        RUNNING,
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

    fun status(context: Context): Status = runCatching {
        parse(AgentGuest.call(context, JSONObject().put("kind", "vr").put("action", "status"), STATUS_TIMEOUT_MS))
    }.getOrDefault(Status.UNAVAILABLE)

    fun run(context: Context, action: String, requestedAtNs: Long): Boolean = runCatching {
        require(action in setOf("install", "start", "stop"))
        val request = JSONObject().put("kind", "vr").put("action", action)
        if (action == "start") request.put("requestedAtNs", requestedAtNs)
        succeeded(action, AgentGuest.call(context, request, ACTION_TIMEOUT_MS))
    }.getOrDefault(false)

    internal enum class XrStart {
        STARTED, BUSY, LOCK_TIMEOUT, REJECTED, FAILED;

        // A failed request can time out after the guest has acquired this launch.
        val needsCleanup: Boolean get() = this == STARTED || this == FAILED

        fun canRetryNewerStart(attempted: Long, latest: Long): Boolean =
            !needsCleanup && latest > attempted
    }

    internal inline fun awaitXrStart(start: () -> XrStart): XrStart {
        while (true) {
            val result = start()
            if (result != XrStart.LOCK_TIMEOUT) return result
        }
    }

    internal fun stopBefore(context: Context, requestedAtNs: Long, session: String?): Boolean = runCatching {
        if (session == null) return false
        stopBefore(requestedAtNs, {
            context.assets.open("linuxfs/usr/local/bin/droiddeck-agent").bufferedReader().use { it.readText() }
        }, session) { request ->
            AgentGuest.call(context, request, ACTION_TIMEOUT_MS, trusted = true)
        }
    }.getOrDefault(false)

    internal inline fun stopBefore(requestedAtNs: Long, bundledAgent: () -> String, session: String,
        call: (JSONObject) -> JSONObject): Boolean {
        require(requestedAtNs > 0)
        if (SessionState.sessionId != session) return false
        var request = JSONObject().put("kind", "vr").put("action", "stop-before").put("requestedAtNs", requestedAtNs)
        var result = call(request)
        val error = result.optJSONObject("error")
        // Either guest file can be stale. Run the APK's ordering checks in the selected helper's environment.
        val legacyAgent = !result.optBoolean("ok") && error?.optString("code") == "INVALID_REQUEST" &&
            error.optString("message") == "vr action must be one of status, install, start, stop"
        if (legacyAgent) {
            val argv = JSONArray().put("python3").put("-I").put("-")
                .put("--steamvr-stop-before").put(requestedAtNs.toString())
            request = JSONObject().put("kind", "exec").put("argv", argv)
                .put("stdin", bundledAgent()).put("timeout", 36)
            if (SessionState.sessionId != session) return false
            result = call(request)
        }
        while (result.optBoolean("ok") && result.optInt("exitCode", -1) == 76 &&
            (legacyAgent || result.optBoolean("lockTimedOut")) && SessionState.sessionId == session) {
            result = call(request)
        }
        return succeeded("stop-before", result)
    }

    internal fun xrStartResult(answer: JSONObject): XrStart = when {
        !answer.optBoolean("ok") -> XrStart.REJECTED
        answer.optInt("exitCode", -1) == 75 -> XrStart.BUSY
        answer.optInt("exitCode", -1) == 76 -> XrStart.LOCK_TIMEOUT
        succeeded("start-android-xr", answer) -> XrStart.STARTED
        else -> XrStart.FAILED
    }

    internal fun startAndroidXr(context: Context, owner: String, requestedAtNs: Long): XrStart =
        startXr(context, "start-android-xr", requestedAtNs, owner)

    internal fun startQuest(context: Context, owner: String, requestedAtNs: Long): XrStart =
        startXr(context, "start-quest", requestedAtNs, owner)

    private fun startXr(context: Context, action: String, requestedAtNs: Long, owner: String): XrStart = runCatching {
        val request = JSONObject().put("kind", "vr").put("action", action).put("requestedAtNs", requestedAtNs)
            .put("owner", owner)
        if (action == "start-quest") request.put("claimedAtNs", android.os.SystemClock.elapsedRealtimeNanos())
        xrStartResult(AgentGuest.call(context, request, ACTION_TIMEOUT_MS))
    }.getOrDefault(XrStart.FAILED)

    internal fun stopAndroidXr(context: Context, owner: String, sessionId: String?) =
        stopXr(context, sessionId, JSONObject().put("action", "stop-android-xr").put("owner", owner))

    internal fun stopQuest(context: Context, owner: String, sessionId: String?) =
        stopXr(context, sessionId, JSONObject().put("action", "stop-quest").put("owner", owner))

    private fun stopXr(context: Context, sessionId: String?, request: JSONObject) {
        request.put("kind", "vr")
        fun stop() = runCatching {
            succeeded(request.getString("action"), AgentGuest.call(context, request, ACTION_TIMEOUT_MS))
        }.getOrDefault(false)
        if (stop()) return
        android.util.Log.w("DroidDeckXR", "Retrying SteamVR shutdown and preference restoration")
        Thread({
            val finished = retryXrCleanup(
                current = { sessionId != null && SessionState.sessionId == sessionId &&
                    SessionState.running && !SessionState.stopRequested },
                wait = { Thread.sleep(it) }, stop = ::stop,
            )
            if (!finished) {
                android.util.Log.e("DroidDeckXR", "SteamVR shutdown or preference restoration failed after retries")
                android.os.Handler(context.mainLooper).post {
                    android.widget.Toast.makeText(context, R.string.cardboard_steamvr_failed, android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }, "xr-steamvr-cleanup").start()
    }

    internal fun retryXrCleanup(current: () -> Boolean, wait: (Long) -> Unit, stop: () -> Boolean): Boolean {
        for (delay in listOf(500L, 2000L)) {
            wait(delay)
            if (!current() || stop()) return true
        }
        return false
    }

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
