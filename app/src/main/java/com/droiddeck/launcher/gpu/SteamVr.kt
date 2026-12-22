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

    internal enum class MenuResult { DONE, LOCK_TIMEOUT, STOP_REFUSED, FAILED }

    internal fun menuAction(context: Context, action: String, requestedAtNs: Long, session: String): MenuResult = runCatching {
        val request = menuRequest(action, requestedAtNs, AgentGuest.hello(context)) {
            context.assets.open("linuxfs/usr/local/bin/droiddeck-agent").bufferedReader().use { it.readText() }
        }
        if (SessionState.sessionId != session) return MenuResult.FAILED
        val bundled = request.getString("kind") == "exec"
        val result = AgentGuest.call(context, request, ACTION_TIMEOUT_MS, trusted = bundled)
        menuResult(action, bundled, result)
    }.getOrDefault(MenuResult.FAILED)

    internal fun menuRequest(action: String, requestedAtNs: Long, hello: JSONObject?, bundledAgent: () -> String): JSONObject {
        require(action in setOf("install", "start", "stop"))
        val command = if (action == "stop") "stop-before" else action
        val request = JSONObject().put("kind", "vr").put("action", command)
        if (action == "install") return request
        require(requestedAtNs > 0)
        // Older agents silently drop Start timestamps, so negotiate ordering before issuing either command.
        if (hello?.optBoolean("orderedVrMenu") == true) return request.put("requestedAtNs", requestedAtNs)
        val argv = JSONArray().put("python3").put("-I").put("-")
            .put("--steamvr-$command").put(requestedAtNs.toString())
        return JSONObject().put("kind", "exec").put("argv", argv)
            .put("stdin", bundledAgent()).put("timeout", 36)
    }

    internal fun menuResult(action: String, bundled: Boolean, answer: JSONObject): MenuResult = when {
        succeeded(action, answer) -> MenuResult.DONE
        action == "stop" && answer.optBoolean("ok") && answer.optInt("exitCode", -1) == 75 -> MenuResult.STOP_REFUSED
        action == "stop" && answer.optBoolean("ok") && answer.optInt("exitCode", -1) == 76 &&
            (bundled || answer.optBoolean("lockTimedOut")) -> MenuResult.LOCK_TIMEOUT
        else -> MenuResult.FAILED
    }

    internal fun menuFailureMessage(action: String, status: Status, result: MenuResult) = when {
        action != "stop" -> R.string.cardboard_steamvr_failed
        status == Status.RUNNING -> R.string.steamvr_retry_stop
        result == MenuResult.STOP_REFUSED -> R.string.steamvr_stop_after_start
        else -> R.string.steamvr_cleanup_unconfirmed
    }

    internal fun runMenu(session: String, now: () -> Long, attempt: () -> MenuResult,
        pending: () -> Unit, enqueueRetry: (Runnable) -> Unit, complete: (MenuResult) -> Unit) {
        val deadline = now() + 60_000L
        var announced = false
        fun runAttempt() {
            if (SessionState.sessionId != session) return
            val result = if (now() < deadline) attempt() else MenuResult.FAILED
            if (SessionState.sessionId != session) return
            if (result == MenuResult.LOCK_TIMEOUT && now() < deadline) {
                if (!announced) pending()
                announced = true
                enqueueRetry(Runnable { runAttempt() })
            } else complete(result)
        }
        runAttempt()
    }

    // The first agent advertising orderedVrMenu already supported both owned XR commands.
    internal fun supportsOwnedXr(hello: JSONObject?): Boolean =
        hello?.optBoolean("ownedXr", hello.optBoolean("orderedVrMenu")) == true

    internal fun xrAgentReady(context: Context): Boolean {
        val hello = AgentGuest.hello(context)
        if (supportsOwnedXr(hello)) return true
        android.util.Log.w("DroidDeckXR", "Immersive SteamVR requires a running guest agent with XR ownership support")
        android.widget.Toast.makeText(context, R.string.steamvr_restart_and_retry, android.widget.Toast.LENGTH_LONG).show()
        return false
    }

    internal enum class QuestHelper(val message: Int) {
        READY(0), UNAVAILABLE(R.string.steamvr_launch_not_ready), INCOMPATIBLE_OVERRIDE(R.string.steamvr_quest_helper_override)
    }

    internal fun questHelperResult(answer: JSONObject): QuestHelper = when {
        !answer.optBoolean("ok") || answer.optString("action") != "check-quest" -> QuestHelper.UNAVAILABLE
        answer.optBoolean("compatible") && answer.optString("lifecycle") == "ordered-v3" -> QuestHelper.READY
        answer.optBoolean("override") -> QuestHelper.INCOMPATIBLE_OVERRIDE
        else -> QuestHelper.UNAVAILABLE
    }

    internal fun questHelper(context: Context): QuestHelper = runCatching {
        if (!supportsOwnedXr(AgentGuest.hello(context)) ||
            !com.droiddeck.launcher.session.SessionFiles.xrGuestReady(context, requireClockReaders = false))
            return QuestHelper.UNAVAILABLE
        val request = JSONObject().put("kind", "vr").put("action", "check-quest")
        questHelperResult(AgentGuest.call(context, request, STATUS_TIMEOUT_MS))
    }.getOrDefault(QuestHelper.UNAVAILABLE)

    internal enum class XrStart {
        STARTED, BUSY, LOCK_TIMEOUT, REJECTED, FAILED;

        // A failed request can time out after the guest has acquired this launch.
        val needsCleanup: Boolean get() = this == STARTED || this == FAILED

        fun canRetryNewerStart(attempted: Long, latest: Long): Boolean =
            !needsCleanup && latest > attempted
    }

    internal inline fun awaitXrStart(now: () -> Long = { System.nanoTime() / 1_000_000L }, start: () -> XrStart): XrStart {
        val deadline = now() + 60_000L
        repeat(4) {
            val result = start()
            if (result != XrStart.LOCK_TIMEOUT || now() >= deadline) return result
        }
        return XrStart.LOCK_TIMEOUT
    }

    internal fun xrStartResult(answer: JSONObject): XrStart = when {
        !answer.optBoolean("ok") -> XrStart.REJECTED
        answer.optInt("exitCode", -1) == 75 -> XrStart.BUSY
        answer.optInt("exitCode", -1) == 76 -> XrStart.LOCK_TIMEOUT
        succeeded("start-android-xr", answer) -> XrStart.STARTED
        else -> XrStart.FAILED
    }

    private val xrProcess = java.util.UUID.randomUUID().toString()

    internal fun startAndroidXr(context: Context, owner: String, requestedAtNs: Long): XrStart =
        launchAndroidXr(context, owner) { startXr(context, "start-android-xr", requestedAtNs, owner) }

    internal fun launchAndroidXr(context: Context, owner: String, start: () -> XrStart): XrStart {
        val pending = pendingStops(context)
        // The guest can outlive the Android process even before the Start reply arrives.
        if (!pending.edit().putString(owner, xrProcess).commit()) {
            pending.edit().remove(owner).apply()
            return XrStart.REJECTED
        }
        val result = runCatching(start).getOrDefault(XrStart.FAILED)
        if (!result.needsCleanup) pending.edit().remove(owner).commit()
        return result
    }

    internal fun startQuest(context: Context, owner: String, requestedAtNs: Long): XrStart =
        startXr(context, "start-quest", requestedAtNs, owner)

    private fun startXr(context: Context, action: String, requestedAtNs: Long, owner: String): XrStart = runCatching {
        val request = JSONObject().put("kind", "vr").put("action", action).put("requestedAtNs", requestedAtNs)
            .put("owner", owner)
        if (action == "start-quest") request.put("claimedAtNs", android.os.SystemClock.elapsedRealtimeNanos())
        xrStartResult(AgentGuest.call(context, request, ACTION_TIMEOUT_MS))
    }.getOrDefault(XrStart.FAILED)

    private fun pendingStops(context: Context) = context.getSharedPreferences("android_xr_cleanup", Context.MODE_PRIVATE)

    internal fun rememberAndroidXrStop(context: Context, owner: String) {
        if (!pendingStops(context).edit().putBoolean(owner, true).commit())
            android.util.Log.w("DroidDeckXR", "Could not persist pending SteamVR shutdown")
    }

    internal fun recoverAndroidXrStops(context: Context, stop: (String) -> Boolean = {
        stopOwner(context, "stop-android-xr", it)
    }) {
        val pending = pendingStops(context)
        for ((owner, process) in pending.all) {
            if (process != xrProcess && stop(owner)) pending.edit().remove(owner).commit()
        }
    }

    internal fun stopAndroidXr(context: Context, owner: String, sessionId: String?, completed: (Boolean) -> Unit) {
        rememberAndroidXrStop(context, owner)
        stopXr(context, sessionId, "stop-android-xr", owner) { confirmed ->
            if (confirmed) pendingStops(context).edit().remove(owner).commit()
            completed(confirmed)
        }
    }

    internal fun stopQuest(context: Context, owner: String, sessionId: String?) =
        stopXr(context, sessionId, "stop-quest", owner)

    private fun stopOwner(context: Context, action: String, owner: String) = runCatching {
        succeeded(action, AgentGuest.stopOwnedXr(context, action, owner, ACTION_TIMEOUT_MS))
    }.getOrDefault(false)

    private fun stopXr(context: Context, sessionId: String?, action: String, owner: String,
                       completed: (Boolean) -> Unit = {}) {
        fun stop() = stopOwner(context, action, owner)
        fun current() = sessionId != null && SessionState.sessionId == sessionId &&
            SessionState.running && !SessionState.stopRequested
        // The guest matches the launch owner, even if the Android session ended during the start RPC.
        if (stop()) return completed(true)
        android.util.Log.w("DroidDeckXR", "Retrying SteamVR shutdown and preference restoration")
        Thread({
            val finished = retryXrCleanup(
                current = ::current,
                wait = { Thread.sleep(it) }, stop = ::stop,
            )
            completed(finished)
            if (!finished) {
                android.util.Log.e("DroidDeckXR", "SteamVR shutdown unconfirmed. Preference restoration may be pending.")
                android.os.Handler(context.mainLooper).post {
                    android.widget.Toast.makeText(context, R.string.steamvr_cleanup_unconfirmed, android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }, "xr-steamvr-cleanup").start()
    }

    internal fun retryXrCleanup(current: () -> Boolean, wait: (Long) -> Unit, stop: () -> Boolean): Boolean {
        for (delay in listOf(500L, 2000L)) {
            wait(delay)
            if (!current()) return false
            if (stop()) return true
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
