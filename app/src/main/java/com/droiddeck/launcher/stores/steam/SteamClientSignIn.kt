package com.droiddeck.launcher.stores.steam

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.util.Log
import android.widget.Toast
import com.droiddeck.launcher.R
import com.droiddeck.launcher.FrontEndActivity
import com.droiddeck.launcher.session.SessionPhase
import com.droiddeck.launcher.session.SessionState
import java.util.UUID

interface SteamClientSignInHost {
    fun startSteamStoreSignIn(): Boolean
}

internal object SteamClientSignIn {
    const val ACTION_OPEN = "com.droiddeck.launcher.OPEN_STEAM_STORE_SIGN_IN"
    const val EXTRA_STORE_SIGN_IN = "com.droiddeck.launcher.extra.STEAM_STORE_SIGN_IN"
    private const val EXTRA_OPEN_REQUEST = "com.droiddeck.launcher.extra.STEAM_STORE_SIGN_IN_REQUEST"

    private const val TAG = "SteamClientSignIn"
    private const val PREFS = "stores"
    private const val PENDING = "steam_client_sign_in_pending"
    private const val DISPATCHED = "steam_client_sign_in_dispatched"
    private const val BASELINE_SESSION = "steam_client_sign_in_baseline"
    private const val TARGET_SESSION = "steam_client_sign_in_target"
    private const val CLIENT_ACCOUNT_SWITCH_AUTHORIZED = "steam_client_account_switch_authorized"
    private const val CLIENT_ACCOUNT_SWITCH_SESSION = "steam_client_account_switch_session"
    private const val OPEN_REQUEST = "steam_client_sign_in_open_request"
    private val openRequestLock = Any()
    private val accountSwitchLock = Any()
    private val ended = setOf(SessionPhase.IDLE, SessionPhase.FAILED)

    fun open(context: Context): Boolean {
        findHost(context)?.let { return it.startSteamStoreSignIn() }
        val request = UUID.randomUUID().toString()
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        synchronized(openRequestLock) {
            if (!prefs.edit().putString(OPEN_REQUEST, request).commit()) {
                Toast.makeText(context.applicationContext, R.string.stores_login_error_generic, Toast.LENGTH_LONG).show()
                return false
            }
        }
        val intent = Intent(context, FrontEndActivity::class.java)
            .setAction(ACTION_OPEN)
            .putExtra(EXTRA_OPEN_REQUEST, request)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val started = runCatching { context.startActivity(intent); true }.getOrElse {
            Log.w(TAG, "could not open the Steam client (${it.javaClass.simpleName})")
            false
        }
        if (!started) synchronized(openRequestLock) {
            if (prefs.getString(OPEN_REQUEST, null) == request) prefs.edit().remove(OPEN_REQUEST).commit()
        }
        if (!started) Toast.makeText(context.applicationContext, R.string.stores_login_error_generic, Toast.LENGTH_LONG).show()
        return started
    }

    fun consumeOpenRequest(context: Context, intent: Intent?): Boolean {
        if (intent?.action != ACTION_OPEN) return false
        val request = intent.getStringExtra(EXTRA_OPEN_REQUEST)?.takeIf { it.isNotBlank() } ?: return false
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return synchronized(openRequestLock) {
            if (!openRequestMatches(intent.action, request, prefs.getString(OPEN_REQUEST, null))) return@synchronized false
            prefs.edit().remove(OPEN_REQUEST).commit()
        }
    }

    internal fun openRequestMatches(action: String?, request: String?, storedRequest: String?): Boolean =
        action == ACTION_OPEN && !request.isNullOrBlank() && request == storedRequest

    private fun findHost(context: Context): SteamClientSignInHost? {
        var current: Context? = context
        while (current != null) {
            if (current is SteamClientSignInHost) return current
            current = (current as? ContextWrapper)?.baseContext
        }
        return null
    }

    fun arm(context: Context, baselineSessionId: String? = null, targetSessionId: String? = null): Boolean =
        synchronized(accountSwitchLock) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .remove(CLIENT_ACCOUNT_SWITCH_AUTHORIZED)
                .remove(CLIENT_ACCOUNT_SWITCH_SESSION)
                .putBoolean(PENDING, true)
                .putBoolean(DISPATCHED, false)
                .putString(BASELINE_SESSION, baselineSessionId)
                .putString(TARGET_SESSION, targetSessionId)
                .commit()
        }

    fun markDispatched(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(PENDING, false)) prefs.edit().putBoolean(DISPATCHED, true).commit()
    }

    fun clear(context: Context) {
        clearPending(context, allowAccountSwitch = false)
    }

    fun finishIfSessionEnded(context: Context): Boolean {
        val shouldSync = synchronized(accountSwitchLock) {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (!readyToFinish(
                    prefs.getBoolean(PENDING, false), prefs.getBoolean(DISPATCHED, false),
                    SessionState.running, SessionState.phase,
                )) return false

            val sync = shouldSync(
                baselineSessionId = prefs.getString(BASELINE_SESSION, null),
                targetSessionId = prefs.getString(TARGET_SESSION, null),
                currentSessionId = SessionState.sessionId,
            )
            clearPending(context, allowAccountSwitch = sync, completedSessionId = SessionState.sessionId)
            sync
        }
        if (shouldSync) {
            val app = context.applicationContext
            Thread({ SteamBackend.syncLibrary(app, force = true) }, "steam-store-sign-in-sync").start()
        }
        return shouldSync
    }

    private fun clearPending(context: Context, allowAccountSwitch: Boolean, completedSessionId: String? = null) = synchronized(accountSwitchLock) {
        val edit = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove(PENDING)
            .remove(DISPATCHED)
            .remove(BASELINE_SESSION)
            .remove(TARGET_SESSION)
        if (allowAccountSwitch && completedSessionId != null) {
            edit.putBoolean(CLIENT_ACCOUNT_SWITCH_AUTHORIZED, true).putString(CLIENT_ACCOUNT_SWITCH_SESSION, completedSessionId)
        } else {
            edit.remove(CLIENT_ACCOUNT_SWITCH_AUTHORIZED).remove(CLIENT_ACCOUNT_SWITCH_SESSION)
        }
        edit.commit()
    }

    internal fun clientAccountSwitchAuthorized(context: Context): Boolean = synchronized(accountSwitchLock) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val authorized = prefs.getBoolean(CLIENT_ACCOUNT_SWITCH_AUTHORIZED, false) &&
            accountSwitchAuthorizationMatches(prefs.getString(CLIENT_ACCOUNT_SWITCH_SESSION, null), SessionState.sessionId)
        if (!authorized) prefs.edit().remove(CLIENT_ACCOUNT_SWITCH_AUTHORIZED).remove(CLIENT_ACCOUNT_SWITCH_SESSION).apply()
        authorized
    }

    internal fun consumeClientAccountSwitchAuthorization(context: Context): Boolean = synchronized(accountSwitchLock) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val authorized = prefs.getBoolean(CLIENT_ACCOUNT_SWITCH_AUTHORIZED, false) &&
            accountSwitchAuthorizationMatches(prefs.getString(CLIENT_ACCOUNT_SWITCH_SESSION, null), SessionState.sessionId)
        if (!authorized) {
            prefs.edit().remove(CLIENT_ACCOUNT_SWITCH_AUTHORIZED).remove(CLIENT_ACCOUNT_SWITCH_SESSION).commit()
            return@synchronized false
        }
        prefs.edit().remove(CLIENT_ACCOUNT_SWITCH_AUTHORIZED).remove(CLIENT_ACCOUNT_SWITCH_SESSION).commit()
    }

    internal fun targetSessionId(context: Context): String? =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(TARGET_SESSION, null)

    internal fun delayedResumeStillTargetsCurrentSession(
        isStoreSignIn: Boolean,
        isResume: Boolean,
        targetSessionId: String?,
        sessionRunning: Boolean,
        currentSessionId: String?,
    ): Boolean = !isStoreSignIn || !isResume ||
        (targetSessionId != null && sessionRunning && targetSessionId == currentSessionId)

    internal fun shouldSync(
        baselineSessionId: String?,
        targetSessionId: String?,
        currentSessionId: String?,
    ): Boolean = if (targetSessionId != null) {
        currentSessionId == targetSessionId
    } else {
        currentSessionId != baselineSessionId
    }

    internal fun accountSwitchAuthorizationMatches(authorizedSessionId: String?, currentSessionId: String?): Boolean =
        !authorizedSessionId.isNullOrBlank() && authorizedSessionId == currentSessionId

    internal fun readyToFinish(pending: Boolean, dispatched: Boolean, running: Boolean, phase: SessionPhase): Boolean =
        pending && dispatched && !running && phase in ended
}
