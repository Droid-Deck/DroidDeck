package com.droiddeck.launcher.gameport.core.steam

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/steam/JavaSteamAuthRepository.kt

import android.os.Build
import android.os.SystemClock
import com.droiddeck.launcher.gameport.core.model.AuthState
import com.droiddeck.launcher.gameport.core.model.SteamConnection
import com.droiddeck.launcher.gameport.core.model.SteamAccount
import com.droiddeck.launcher.gameport.core.steam.session.CachedIdentity
import com.droiddeck.launcher.gameport.core.steam.session.SessionIdentity
import com.droiddeck.launcher.gameport.core.steam.session.SteamIdentityStore
import `in`.dragonbra.javasteam.enums.EResult
import `in`.dragonbra.javasteam.steam.authentication.AuthenticationException
import com.droiddeck.launcher.gameport.core.steam.session.SteamSession
import com.droiddeck.launcher.gameport.core.steam.session.SteamSessionHolder
import com.droiddeck.launcher.gameport.core.steam.session.TokenStore
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.asStateFlow

@Singleton
class JavaSteamAuthRepository @Inject constructor(
    private val tokenStore: TokenStore,
    private val sessions: SteamSessionHolder,
    private val identities: SteamIdentityStore,
) : SteamAuthRepository {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val state = MutableStateFlow<AuthState>(AuthState.Connecting)
    override val authState: StateFlow<AuthState> = state.asStateFlow()

    private val _offline = MutableStateFlow(false)
    override val offline: StateFlow<Boolean> = _offline.asStateFlow()

    private val _connection = MutableStateFlow(SteamConnection.ONLINE)
    override val connection: StateFlow<SteamConnection> = _connection.asStateFlow()

    private fun setConnection(value: SteamConnection) {
        if (_connection.value != value) android.util.Log.i(TAG, "connection to Steam: ${_connection.value} -> $value")
        _connection.value = value
        _offline.value = value != SteamConnection.ONLINE
    }

    private var reconnectJob: kotlinx.coroutines.Job? = null

    // When Steam last gave this account's session to another logon (0: never).
    @Volatile private var replacedAt = 0L

    private val restoreLock = Mutex()
    private var session: SteamSession? = null
    private val deviceName = "GamePort (${Build.MODEL})"

    override suspend fun restoreSession() = withContext(Dispatchers.IO) {
        restoreLock.withLock { restoreOnce() }
    }

    override suspend fun resume() = withContext(Dispatchers.IO) {
        replacedAt = 0L
        restoreLock.withLock { restoreOnce() }
    }

    override suspend fun release() = withContext(Dispatchers.IO) {
        restoreLock.withLock {
            if (state.value !is AuthState.SignedIn || session == null) return@withLock
            reconnectJob?.cancel()
            closeSession()
            android.util.Log.i(TAG, "nothing needs Steam now: the connection is closed until it is needed again")
        }
    }

    // Safe to call from several places (the UI, the save sync): the first one does the work.
    private suspend fun restoreOnce() {
        val current = session
        if (state.value is AuthState.SignedIn) {
            if (current?.isAlive == true) return
            // Signed in, but Steam may have dropped the connection since: every request would then fail until restart.
            // One that was taken by another GamePort or device is left to it for a while: taking it back would have it take it back again.
            if (current != null) {
                if (current.wasReplaced && recentlyReplaced(SystemClock.elapsedRealtime(), replacedAt)) return
                reviveOnce(current)
                return
            }
        }
        val stored = tokenStore.load()
        if (stored == null) {
            state.value = AuthState.SignedOut
            return
        }
        val known = identities.identity()
        try {
            val identity = newSession().logOn(stored.accountName, stored.refreshToken, deviceName)
            sessions.set(session)
            session?.let(::watch)
            identities.save(CachedIdentity(identity.steamId, identity.displayName))
            setConnection(SteamConnection.ONLINE)
            state.value = AuthState.SignedIn(identity.toAccount())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            closeSession()
            android.util.Log.w(TAG, "log on with the saved token failed: $e")
            // Steam refusing the token means signed out; not reaching Steam only means offline.
            if (known == null || (e is AuthenticationException && e.result !in TRANSIENT_RESULTS)) state.value = AuthState.SignedOut else goOffline(known)
        }
    }

    /** Keeps the account without a connection: the saved identity stands in for the session. */
    private fun goOffline(identity: CachedIdentity) {
        closeSession()
        state.value = AuthState.SignedIn(SteamAccount(identity.steamId, identity.displayName))
        // Steam could not be reached: keep trying in the background.
        startReconnect(null)
    }

    /** Reconnects by itself when Steam drops the connection of [steam]. */
    private fun watch(steam: SteamSession) {
        steam.onLost = { if (session === steam) startReconnect(steam) }
    }

    /**
     * Tries to get back to Steam in the background, with growing pauses: [dead] is the session that was lost, or
     * null when GamePort never got connected. Gives up after the last pause; the next request tries again.
     */
    private fun startReconnect(dead: SteamSession?) {
        if (reconnectJob?.isActive == true) return
        val replaced = dead?.wasReplaced == true
        if (replaced) replacedAt = SystemClock.elapsedRealtime()
        android.util.Log.i(TAG, when {
            replaced -> "Steam gave the session to another logon of the account: waiting before taking it back"
            dead != null -> "the connection to Steam was lost: reconnecting"
            else -> "Steam could not be reached: trying again"
        })
        setConnection(SteamConnection.CONNECTING)
        reconnectJob = scope.launch {
            for (pause in reconnectPauses(replaced)) {
                delay(pause)
                val done = restoreLock.withLock { if (dead != null) reviveOnce(dead) else retryLogOn() }
                if (done) return@launch
            }
            setConnection(SteamConnection.UNREACHABLE)
        }
    }

    /** One more try at logging on with the saved token when there is no session at all. */
    private suspend fun retryLogOn(): Boolean {
        if (session?.isAlive == true) return true
        val stored = tokenStore.load() ?: return true
        return try {
            val identity = newSession().logOn(stored.accountName, stored.refreshToken, deviceName)
            sessions.set(session)
            session?.let(::watch)
            identities.save(CachedIdentity(identity.steamId, identity.displayName))
            setConnection(SteamConnection.ONLINE)
            state.value = AuthState.SignedIn(identity.toAccount())
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            closeSession()
            false
        }
    }

    /** Logs on again with the saved token on a new connection and swaps it in. False if that did not work. */
    private suspend fun reviveOnce(dead: SteamSession): Boolean {
        if (session !== dead) return true
        val stored = tokenStore.load() ?: return false
        val fresh = SteamSession()
        return try {
            val identity = fresh.logOn(stored.accountName, stored.refreshToken, deviceName)
            session = fresh
            sessions.set(fresh)
            watch(fresh)
            dead.disconnect()
            setConnection(SteamConnection.ONLINE)
            state.value = AuthState.SignedIn(identity.toAccount())
            true
        } catch (e: CancellationException) {
            fresh.disconnect()
            throw e
        } catch (e: Exception) {
            fresh.disconnect()
            false
        }
    }

    private fun newSession(): SteamSession {
        closeSession()
        return SteamSession().also { session = it }
    }

    private fun closeSession() {
        sessions.set(null)
        session?.disconnect()
        session = null
    }

    private fun SessionIdentity.toAccount() = SteamAccount(steamId = steamId, displayName = displayName)
}

private const val TAG = "GPConnection"

/** Results that mean Steam could not answer right now, not that the saved sign-in is no longer valid. */
private val TRANSIENT_RESULTS = setOf(EResult.ServiceUnavailable, EResult.Timeout, EResult.TryAnotherCM, EResult.Busy, EResult.NoConnection)

