package com.droiddeck.launcher.stores.steam

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.stores.StoresNative
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/** Blocking calls into the Rust engine; they reach the network, so never on the main thread. */
internal object SteamEngine {
    private const val TAG = "SteamEngine"
    const val MISSING = "engine_missing"
    const val MISSING_TEXT = "Steam: the store engine is not available"

    private const val RETRY_MS = 60_000L
    /** After Steam refuses sign-ins for coming too often, wait well past its limit. */
    private const val THROTTLED_MS = 30 * 60_000L

    private val lock = Any()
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

    fun signIn(context: Context): JSONObject {
        synchronized(lock) {
            // Asked again each time: the engine keeps a live connection, and signs in anew when the network dropped it.
            failed?.takeIf { SystemClock.elapsedRealtime() - failedAt < waitAfter(it) }?.let { return it }
            val roots = JSONArray()
                .put(SessionPrefs.steamRoot(context, "arm64").absolutePath)
                .put(SessionPrefs.steamRoot(context, SteamClient.X86_64).absolutePath)
            val registry = SteamClient.registry(context).absolutePath
            attempted = SteamStore.fingerprint(context)
            val answer = call("signIn") { SteamNative.nativeSignIn(roots.toString(), registry, "") }
            signedIn = answer.optBoolean("ok")
            failed = if (signedIn) null else answer
            failedAt = SystemClock.elapsedRealtime()
            if (!signedIn) Log.w(TAG, "sign-in: ${answer.optString("error")}")
            return answer
        }
    }

    private fun waitAfter(failure: JSONObject): Long {
        val error = failure.optString("error")
        return if ("RateLimitExceeded" in error || "Throttle" in error) THROTTLED_MS else RETRY_MS
    }

    /**
     * Drops a remembered connection failure, and the connection unless another install or export uses it: a connection
     * the network dropped is replaced by the next sign-in anyway. A throttled sign-in stays waited out.
     */
    fun reconnect() {
        synchronized(lock) {
            if (failed?.let { waitAfter(it) == THROTTLED_MS } == true) return
            failed = null
            if (!signedIn) return
            try {
                if (SteamNative.nativeSignOutIfIdle()) signedIn = false
            } catch (t: Throwable) {
                Log.w(TAG, "sign-out: ${t.javaClass.simpleName}")
            }
        }
    }

    fun forget() {
        synchronized(lock) {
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
     * its app. The answer is the run's handle, or the sign-in failure.
     */
    fun start(context: Context, run: () -> Long): Pair<Long, JSONObject?> {
        synchronized(lock) {
            val signIn = signIn(context)
            return if (signIn.optBoolean("ok")) run() to null else 0L to signIn
        }
    }

    private fun signedCall(context: Context, op: String, block: () -> String): JSONObject {
        synchronized(lock) {
            val signIn = signIn(context)
            if (!signIn.optBoolean("ok")) return signIn
            val answer = call(op, block)
            val error = answer.optString("error").lowercase()
            if (!answer.optBoolean("ok") && listOf("logon", "sign", "session", "connect").any { it in error }) signedIn = false
            return answer
        }
    }

    fun library(context: Context): JSONObject = signedCall(context, "library") { SteamNative.nativeLibrary() }

    /** The plan of a download of another OS's build or branch, with the app's branches. */
    fun planFor(context: Context, appId: Int, language: String, os: String, branch: String, stop: AtomicBoolean? = null): JSONObject =
        signedCall(context, "planFor") { SteamNative.nativePlanFor(appId, language, os, branch, stop) }

    fun plan(context: Context, appId: Int, language: String, stop: AtomicBoolean? = null): JSONObject =
        signedCall(context, "plan") { SteamNative.nativePlan(appId, language, stop) }

    fun uninstall(appId: Int, steamRoot: String, host: String, guest: String, roots: String): JSONObject {
        synchronized(lock) {
            return call("uninstall") { SteamNative.nativeUninstall(appId, steamRoot, host, guest, roots) }
        }
    }
}
