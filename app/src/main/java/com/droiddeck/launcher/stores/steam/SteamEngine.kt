package com.droiddeck.launcher.stores.steam

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.stores.StoresNative
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Blocking calls into the Rust engine; they reach the network, so never on the main thread. */
internal object SteamEngine {
    private const val TAG = "SteamEngine"
    const val MISSING = "engine_missing"
    const val MISSING_TEXT = "Steam: the store engine is not available"

    private const val RETRY_MS = 60_000L
    /** After Steam refuses sign-ins for coming too often, wait well past its limit. */
    private const val THROTTLED_MS = 30 * 60_000L
    private const val LOCK_POLL_MS = 250L
    private const val CANCELLED = "cancelled"

    internal val lock = ReentrantLock()
    @Volatile private var signedIn = false
    /** The saved login the last sign-in attempt read, so a refusal rejects that login and not one saved since. */
    @Volatile var attempted: String? = null
        private set
    private var failed: JSONObject? = null
    private var failedAt = 0L

    fun failure(error: String): JSONObject = JSONObject().put("ok", false).put("error", error)

    private fun call(op: String, block: () -> String): JSONObject {
        if (!StoresNative.ensureLoaded()) return failure(MISSING)
        val text = try {
            block()
        } catch (e: UnsatisfiedLinkError) {
            Log.w(TAG, "$op: not in this engine build")
            return failure(MISSING)
        } catch (t: Throwable) {
            Log.w(TAG, "$op: ${t.javaClass.simpleName}")
            return failure(t.javaClass.simpleName)
        }
        return runCatching { JSONObject(text) }.getOrElse { failure("$op: unreadable answer") }
    }

    /** Runs [block] under the lock; [stopped] once [cancelled], which also ends the wait for another job's sign-in. */
    private fun <T> locked(cancelled: AtomicBoolean?, stopped: () -> T, block: () -> T): T {
        try {
            while (!lock.tryLock(LOCK_POLL_MS, TimeUnit.MILLISECONDS)) if (cancelled?.get() == true) return stopped()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return stopped()
        }
        try {
            return if (cancelled?.get() == true) stopped() else block()
        } finally {
            lock.unlock()
        }
    }

    fun signIn(context: Context, cancelled: AtomicBoolean? = null): JSONObject =
        locked(cancelled, { failure(CANCELLED) }) { signInLocked(context, cancelled) }

    private fun signInLocked(context: Context, cancelled: AtomicBoolean?): JSONObject {
        // Asked again each time: the engine keeps a live connection, and signs in anew when the network dropped it.
        failed?.takeIf { SystemClock.elapsedRealtime() - failedAt < waitAfter(it) }?.let { return it }
        val roots = JSONArray()
            .put(SessionPrefs.steamRoot(context, "arm64").absolutePath)
            .put(SessionPrefs.steamRoot(context, SteamClient.X86_64).absolutePath)
        val registry = SteamClient.registry(context).absolutePath
        attempted = SteamStore.fingerprint(context)
        val answer = call("signIn") { SteamNative.nativeSignIn(roots.toString(), registry, "", cancelled) }
        signedIn = answer.optBoolean("ok")
        // A cancelled attempt says nothing about the next one.
        if (answer.optString("error") == CANCELLED) return answer
        failed = if (signedIn) null else answer
        failedAt = SystemClock.elapsedRealtime()
        if (!signedIn) Log.w(TAG, "sign-in: ${answer.optString("error")}")
        return answer
    }

    private fun waitAfter(failure: JSONObject): Long {
        val error = failure.optString("error")
        return if ("RateLimitExceeded" in error || "Throttle" in error) THROTTLED_MS else RETRY_MS
    }

    /**
     * Drops a remembered connection failure, and the connection unless another install or export uses it: a connection
     * the network dropped is replaced by the next sign-in anyway. A throttled sign-in stays waited out.
     */
    fun reconnect(cancelled: AtomicBoolean? = null) {
        locked(cancelled, {}) {
            if (failed?.let { waitAfter(it) == THROTTLED_MS } == true) return@locked
            failed = null
            if (!signedIn) return@locked
            try {
                if (SteamNative.nativeSignOutIfIdle()) signedIn = false
            } catch (t: Throwable) {
                Log.w(TAG, "sign-out: ${t.javaClass.simpleName}")
            }
        }
    }

    fun forget() {
        lock.withLock {
            failed = null
            if (!signedIn) return
            signedIn = false
            try {
                SteamNative.nativeSignOut()
            } catch (t: Throwable) {
                Log.w(TAG, "sign-out: ${t.javaClass.simpleName}")
            }
        }
    }

    /**
     * Signs in and starts a native run under one lock, so no [reconnect] drops the session before the run has claimed
     * its app. The answer is the run's handle, or why it was not started.
     */
    fun start(context: Context, cancelled: AtomicBoolean, run: () -> Long): Pair<Long, JSONObject?> =
        locked<Pair<Long, JSONObject?>>(cancelled, { 0L to failure(CANCELLED) }) {
            val signIn = signInLocked(context, cancelled)
            when {
                !signIn.optBoolean("ok") -> 0L to signIn
                cancelled.get() -> 0L to failure(CANCELLED)
                else -> run() to null
            }
        }

    private fun signedCall(context: Context, op: String, cancelled: AtomicBoolean? = null, block: () -> String): JSONObject =
        locked(cancelled, { failure(CANCELLED) }) {
            val signIn = signInLocked(context, cancelled)
            if (!signIn.optBoolean("ok")) return@locked signIn
            val answer = call(op, block)
            val error = answer.optString("error").lowercase()
            if (!answer.optBoolean("ok") && listOf("logon", "sign", "session", "connect").any { it in error }) signedIn = false
            answer
        }

    fun library(context: Context): JSONObject = signedCall(context, "library") { SteamNative.nativeLibrary() }

    /** The plan of a download of another OS's build or branch, with the app's branches. */
    fun planFor(context: Context, appId: Int, language: String, os: String, branch: String, stop: AtomicBoolean? = null): JSONObject =
        signedCall(context, "planFor", stop) { SteamNative.nativePlanFor(appId, language, os, branch, stop) }

    fun plan(context: Context, appId: Int, language: String, stop: AtomicBoolean? = null): JSONObject =
        signedCall(context, "plan", stop) { SteamNative.nativePlan(appId, language, stop) }

    fun uninstall(appId: Int, steamRoot: String, host: String, guest: String, roots: String): JSONObject {
        lock.withLock {
            return call("uninstall") { SteamNative.nativeUninstall(appId, steamRoot, host, guest, roots) }
        }
    }
}
