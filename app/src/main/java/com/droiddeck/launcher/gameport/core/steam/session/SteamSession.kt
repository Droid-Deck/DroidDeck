package com.droiddeck.launcher.gameport.core.steam.session

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/steam/session/SteamSession.kt

import `in`.dragonbra.javasteam.depotdownloader.DepotDownloader
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesClientserver.CMsgClientGamesPlayed
import `in`.dragonbra.javasteam.enums.EResult
import `in`.dragonbra.javasteam.steam.authentication.AuthSessionDetails
import `in`.dragonbra.javasteam.steam.authentication.AuthenticationException
import `in`.dragonbra.javasteam.steam.authentication.IAuthenticator
import `in`.dragonbra.javasteam.steam.authentication.IChallengeUrlChanged
import `in`.dragonbra.javasteam.steam.handlers.steamuser.LogOnDetails
import `in`.dragonbra.javasteam.steam.handlers.steamuser.SteamUser
import `in`.dragonbra.javasteam.steam.handlers.steamuser.callback.LoggedOnCallback
import `in`.dragonbra.javasteam.steam.handlers.steamuser.callback.WalletInfoCallback
import `in`.dragonbra.javasteam.steam.steamclient.SteamClient
import `in`.dragonbra.javasteam.steam.steamclient.callbackmgr.CallbackManager
import `in`.dragonbra.javasteam.steam.steamclient.callbacks.ConnectedCallback
import `in`.dragonbra.javasteam.steam.handlers.steamuser.callback.LoggedOffCallback
import `in`.dragonbra.javasteam.steam.steamclient.callbacks.DisconnectedCallback
import `in`.dragonbra.javasteam.steam.steamclient.configuration.SteamConfiguration
import `in`.dragonbra.javasteam.enums.EOSType
import `in`.dragonbra.javasteam.types.SteamID
import `in`.dragonbra.javasteam.enums.EPersonaState
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesClientserver2.CMsgClientKickPlayingSession
import `in`.dragonbra.javasteam.steam.handlers.steamuser.callback.AccountInfoCallback
import `in`.dragonbra.javasteam.networking.steam3.ProtocolTypes
import android.util.Log
import `in`.dragonbra.javasteam.util.log.LogListener
import `in`.dragonbra.javasteam.util.log.LogManager
import java.util.EnumSet
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.future.await
import `in`.dragonbra.javasteam.steam.handlers.steamapps.License
import `in`.dragonbra.javasteam.steam.handlers.steamapps.SteamApps
import `in`.dragonbra.javasteam.steam.handlers.steamcloud.SteamCloud
import `in`.dragonbra.javasteam.steam.handlers.steamapps.callback.LicenseListCallback
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.TimeUnit

/**
 * How long the account stays declared in a game after its last ticket when the player turned off the counting of the time on Steam: just what a service needs to check a ticket made a
 * moment ago. Steam adds to the account's time all the while the account is declared in the game, so a ticket is not allowed to keep it there for the usual 3 minutes.
 */
const val PLAYING_TICKET_ONLY_MS = 30_000L

/** How long the account stays declared in the game after a ticket: the usual time when the player lets the time count on Steam, [PLAYING_TICKET_ONLY_MS] when they turned that off. */
fun ticketTailMs(countsPlaytimeOnSteam: Boolean): Long = if (countsPlaytimeOnSteam) SteamSession.DEFAULT_TICKET_TAIL_MS else PLAYING_TICKET_ONLY_MS

/** Identity of a signed-in Steam session. */
data class SessionIdentity(val steamId: Long, val displayName: String)

/**
 * Thin wrapper around a JavaSteam client: connection, callback pump, QR authentication and
 * refresh-token log on. It exposes coroutines and knows nothing about Android or UI state.
 */
class SteamSession(private val cellId: Int = 0, private val onAccountRegion: (currency: String?, country: String?) -> Unit = { _, _ -> }) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val traffic = ConcurrentHashMap<Int, AtomicLong>()

    /**
     * Bytes received from the network so far for these depots: what a download really fetched, not what it verified
     * on disk. Counted per depot, so two games downloading at once each see their own figure.
     */
    fun receivedBytes(depotIds: Collection<Int>): Long = depotIds.sumOf { traffic[it]?.get() ?: 0L }

    private val okHttp = httpClient(traffic)

    internal val client = SteamClient(
        SteamConfiguration.create {
            it.withProtocolTypes(EnumSet.of(ProtocolTypes.WEB_SOCKET))
            it.withConnectionFactory { _, _ -> OkHttpWebSocketConnection(okHttp) }
            it.withHttpClient(okHttp)
            // The region downloads are served from, when the player chose one (0: Steam decides).
            if (cellId > 0) it.withCellID(cellId)
        },
    )
    private val callbacks = CallbackManager(client)
    private val user = client.getHandler(SteamUser::class.java)!!

    val apps: SteamApps = client.getHandler(SteamApps::class.java)!!
    val cloud: SteamCloud = client.getHandler(SteamCloud::class.java)!!

    internal val connectTokens = GameConnectTokens().also { client.addHandler(it) }

    /** Steam allows one playing session per account: set while it says another session plays (see [PlayingElsewhere]). */
    val playingElsewhere: kotlinx.coroutines.flow.StateFlow<PlayingElsewhere?> get() = connectTokens.playingElsewhere
    internal val storeStatsResponses = StoreStatsResponses().also { client.addHandler(it) }

    @Volatile internal var loggedOnAtMillis: Long = System.currentTimeMillis()
        private set
    private val connectionCount = java.util.concurrent.atomic.AtomicInteger()

    internal fun nextConnectionCount(): Int = connectionCount.incrementAndGet()

    private val authSequenceCounter = java.util.concurrent.atomic.AtomicInteger()
    internal val authSequence: Int get() = authSequenceCounter.get()
    internal fun nextAuthSequence(): Int = authSequenceCounter.incrementAndGet()

    /** The tickets Steam was told of on this connection: every list sent to Steam holds them all (see [ActiveTickets]). */
    internal val activeTickets = ActiveTickets()

    /** An arbitrary Steam pipe handle, as the ticket list wants one per ticket. */
    internal val pipeHandle: Int = 1 + java.util.Random().nextInt(0x3fffffff)

    @Volatile private var playingApp = 0

    /** The process of the game that Steam was last told of (the one of GamePort itself until the game says its own). */
    @Volatile private var playingProcess = 0

    /** When the account was last declared as playing a game, to tell a refusal (Steam drops the connection at once) from an ordinary loss. */
    @Volatile private var playingSentAt = 0L
    @Volatile private var playingJob: kotlinx.coroutines.Job? = null

    /** The game the player is playing right now, held for as long as it is on screen so Steam counts its time. */
    @Volatile private var sessionApp = 0

    /** The Steam build id of each game that was asked about, kept for the session. */
    private val buildIds = java.util.concurrent.ConcurrentHashMap<Int, Int>()

    /** The build Steam publishes today on the public branch of [appId], or 0 when it cannot be told: part of what Steam's own clients say when a game starts. */
    private suspend fun buildIdOf(appId: Int): Int = buildIds[appId] ?: runCatching {
        // Never holds up the message for long: the game is starting, and a ticket waits for it.
        kotlinx.coroutines.withTimeoutOrNull(BUILD_ID_WAIT_MS) {
            val tokens = apps.picsGetAccessTokens(listOf(appId), emptyList()).await().appTokens
            val info = apps.picsGetProductInfo(listOf(`in`.dragonbra.javasteam.steam.handlers.steamapps.PICSRequest(appId, tokens[appId] ?: 0L)), emptyList()).await()
            info.results.flatMap { it.apps.values }.firstOrNull { it.id == appId }?.keyValues?.get("depots")?.get("branches")?.get("public")?.get("buildid")?.asInteger(0)
        } ?: 0
    }.getOrDefault(0).also { if (it != 0) buildIds[appId] = it }

    /**
     * The build of [appId] Steam was last said to be on, from what is already known. A ticket waits for this message and the game for its ticket, so the lookup is never
     * waited for here: when it is not known yet it is started, and a later message has it ([waitForBuild] is for a message nobody is waiting on).
     */
    private suspend fun knownBuildId(appId: Int, waitForBuild: Boolean): Int {
        buildIds[appId]?.let { return it }
        if (waitForBuild) return buildIdOf(appId)
        scope.launch { buildIdOf(appId) }
        return 0
    }

    private suspend fun sendPlaying(appId: Int, processId: Int = 0, waitForBuild: Boolean = false) {
        val message = `in`.dragonbra.javasteam.base.ClientMsgProtobuf<CMsgClientGamesPlayed.Builder>(
            CMsgClientGamesPlayed::class.java,
            `in`.dragonbra.javasteam.enums.EMsg.ClientGamesPlayedWithDataBlob,
        )
        val buildId = if (appId != 0) knownBuildId(appId, waitForBuild) else 0
        val gameProcess = processId.takeIf { it > 0 } ?: android.os.Process.myPid()
        fillPlaying(message.body, appId, accountId.toInt(), gameProcess, android.os.Process.myPid(), buildId)
        Log.i("GPSteamTicket", if (appId == 0) "told Steam the account is in no game" else "told Steam the account is in $appId (process $gameProcess, build $buildId)")
        // What Steam answers is written down for a few seconds: it is how a refused playing session shows (see [PlayingElsewhere]).
        if (appId != 0) {
            connectTokens.traceFor(TRACE_MS)
            playingSentAt = android.os.SystemClock.elapsedRealtime()
        }
        client.send(message)
        playingApp = appId
        playingProcess = if (appId != 0) gameProcess else 0
    }

    /** Whether this connection told Steam it is online: a connection that never does is not seen by the account's other devices as a place where a game is played. */
    @Volatile private var announcedOnline = false

    /** Tells Steam the account is in [appId] until [releasePlaying]: the time it runs is counted. The account shows as online while GamePort holds the game, as Steam's own clients do. */
    suspend fun holdPlaying(appId: Int, processId: Int = 0) {
        sessionApp = appId
        playingJob?.cancel()
        if (!announcedOnline) {
            announcedOnline = client.getHandler(`in`.dragonbra.javasteam.steam.handlers.steamfriends.SteamFriends::class.java)?.let { friends ->
                friends.setPersonaState(EPersonaState.Online)
                Log.i("GPSteamTicket", "told Steam this connection is online")
                true
            } ?: false
        }
        // A ticket may have said the game first, with GamePort's process: Steam is told again when the game's own process is known.
        if (playingApp != appId || (processId > 0 && processId != playingProcess)) sendPlaying(appId, processId, waitForBuild = true)
    }

    /** The game left the screen: Steam is told the account is no longer in it. */
    suspend fun releasePlaying(appId: Int) {
        if (sessionApp == appId) sessionApp = 0
        playingJob?.cancel()
        if (playingApp == appId) sendPlaying(0)
    }

    /**
     * Steam only honours a session ticket while the account is in the game it is for, so the account
     * is marked as playing [appId] before a ticket is made. When nothing holds the game (see
     * [holdPlaying]), it is released [tailMs] after the last ticket: [PLAYING_TIMEOUT_MS] (3 minutes, which covers a service that checks the ticket a little later) when the player lets
     * the time count on Steam, and only [PLAYING_TICKET_ONLY_MS] when they turned that off, since Steam adds to the account's time all the while it is declared in the game.
     */
    private suspend fun markPlaying(appId: Int, tailMs: Long = DEFAULT_TICKET_TAIL_MS) {
        if (playingApp != appId) {
            sendPlaying(appId)
            // Let Steam register the state before a ticket depends on it.
            kotlinx.coroutines.delay(PLAYING_SETTLE_MS)
        }
        if (sessionApp == appId) return
        playingJob?.cancel()
        playingJob = scope.launch {
            kotlinx.coroutines.delay(tailMs)
            if (sessionApp == 0) sendPlaying(0)
        }
    }

    /** A session ticket for [appId] that its servers can verify against Steam; see [AuthTicket]. Each one is good for a single use. With an [identity], the ticket is the one for a web service of that name. */
    suspend fun authSessionTicket(appId: Int, identity: String? = null, tailMs: Long = DEFAULT_TICKET_TAIL_MS): ByteArray {
        markPlaying(appId, tailMs)
        // Steam refuses a second playing session: the ticket would not be honoured, and it is for the player to say what to do.
        playingElsewhere.value?.takeIf { !it.kicked }?.let { throw PlayingBlockedException(it) }
        return AuthTicket.build(this, appId, identity)
    }

    /**
     * The encrypted app ticket of [appId], asked from Steam as its client does (`ISteamUser::RequestEncryptedAppTicket`): made with the signed-in account and encrypted by Steam with the key
     * the game's publisher keeps, so that the game's own service can verify it. mod.io is one: a game that lets its players sign in there with Steam sends it, and the service answers
     * `STEAM_APP_TICKET_INVALID` to the placeholder the game's stand-in makes on its own. [userdata] is what the game asked to have put in it (it can be empty).
     *
     * Returns the ticket as the game's Steam library hands it out (`GetEncryptedAppTicket`): the serialized message Steam answered with. Throws [EncryptedTicketRefusedException] when Steam
     * answers something else than success (an app whose publisher set up no key, an account that does not own it), and [PlayingBlockedException] when another session plays, as for a session ticket.
     */
    suspend fun encryptedAppTicket(appId: Int, userdata: ByteArray?, tailMs: Long = DEFAULT_TICKET_TAIL_MS): ByteArray {
        markPlaying(appId, tailMs)
        playingElsewhere.value?.takeIf { !it.kicked }?.let { throw PlayingBlockedException(it) }
        val answer = kotlinx.coroutines.withTimeout(ENCRYPTED_TICKET_WAIT_MS) {
            apps.requestEncryptedAppTicket(appId, userdata?.takeIf { it.isNotEmpty() }).await()
        }
        val ticket = answer.encryptedAppTicket
        if (answer.result != EResult.OK || ticket == null) throw EncryptedTicketRefusedException(answer.result ?: EResult.Fail)
        return ticket.toByteArray()
    }

    /**
     * Asks Steam whether the account may play [appId] here, for at most [waitMs]: declares it, and says what Steam answers. Null when Steam
     * says nothing against it. The playing state is released again.
     */
    suspend fun probePlaying(appId: Int, waitMs: Long, tailMs: Long = DEFAULT_TICKET_TAIL_MS): PlayingElsewhere? {
        sendPlaying(appId)
        val answer = kotlinx.coroutines.withTimeoutOrNull(waitMs) { playingElsewhere.first { it != null && !it.kicked } }
        if (answer != null) {
            sendPlaying(0)
        } else if (sessionApp != appId) {
            // Nothing says against it: the game goes on, and the ticket it asked for follows. Nothing holds the game yet, so it is released [tailMs] later, as after a ticket.
            playingJob?.cancel()
            playingJob = scope.launch {
                kotlinx.coroutines.delay(tailMs)
                if (sessionApp == 0) sendPlaying(0)
            }
        }
        return answer
    }

    /**
     * Takes the playing session from the other device, as Steam's own client does when the player chooses to play here: the game that runs there
     * is stopped, then this one is declared. True when Steam no longer says another session plays.
     */
    suspend fun takePlaying(appId: Int): Boolean {
        val kick = `in`.dragonbra.javasteam.base.ClientMsgProtobuf<CMsgClientKickPlayingSession.Builder>(
            CMsgClientKickPlayingSession::class.java,
            `in`.dragonbra.javasteam.enums.EMsg.ClientKickPlayingSession,
        )
        kick.body.setOnlyStopGame(true)
        connectTokens.traceFor(TRACE_MS)
        client.send(kick)
        // The other session needs a moment to stop its game before this one can be declared.
        kotlinx.coroutines.delay(KICK_SETTLE_MS)
        sendPlaying(appId)
        // Refused again, Steam drops the connection within a moment (see [PlayingElsewhere]); still there after that, the session is ours.
        kotlinx.coroutines.delay(TAKE_WAIT_MS)
        return isAlive && playingElsewhere.value == null
    }

    private val _licenses = MutableStateFlow<List<License>?>(null)

    private val _personaNames = MutableStateFlow<Map<Long, String>>(emptyMap())

    /** The names Steam gave to accounts of the family, by account id, as they are asked for with [requestPersonaNames]. */
    val personaNames: StateFlow<Map<Long, String>> = _personaNames.asStateFlow()

    /** Asks Steam the names of these accounts (account ids); they arrive in [personaNames]. */
    fun requestPersonaNames(accountIds: Collection<Long>) {
        val missing = accountIds.filter { it !in _personaNames.value }
        if (missing.isEmpty()) return
        val friends = client.getHandler(`in`.dragonbra.javasteam.steam.handlers.steamfriends.SteamFriends::class.java) ?: return
        runCatching {
            friends.requestFriendInfo(missing.map { SteamID(it, `in`.dragonbra.javasteam.enums.EUniverse.Public, `in`.dragonbra.javasteam.enums.EAccountType.Individual) })
        }
    }

    /** Licenses of the signed-in account (own and family-shared); null until Steam sent them. */
    val licenses: StateFlow<List<License>?> = _licenses.asStateFlow()

    /** Account id (lower 32 bits of the SteamID) of the signed-in user; 0 before log on. */
    @Volatile var accountId: Long = 0L
        private set

    /** What the session was opened with, kept to make the cookies of the web pages of Steam without asking for a password again (see [webCookies]). */
    @Volatile private var openedWith: String? = null
    @Volatile private var steamId64: Long = 0L

    /**
     * What steamcommunity.com needs to see the signed-in account: an access token made from the refresh token the session was opened with, as Steam's own apps do for their web pages.
     * No password and no Steam Guard code is asked for. Null when the session was not opened by [logOn].
     */
    suspend fun webCookies(): WebCookies? {
        val token = openedWith ?: return null
        if (steamId64 == 0L) return null
        val result = client.authentication.generateAccessTokenForApp(SteamID(steamId64), token, false).await()
        return result.accessToken.takeIf { it.isNotEmpty() }?.let { WebCookies(steamId64, it) }
    }

    /** Set once Steam dropped the connection: the session is then dead and cannot be used again. */
    @Volatile private var lost = false

    @Volatile private var closedOnPurpose = false

    /**
     * Steam ended this session because the same account logged on somewhere else (another GamePort, another device): that one has the session now,
     * and taking it back at once would only make it take it back in turn.
     */
    @Volatile var wasReplaced = false
        private set

    /** False once the connection to Steam is gone (network change, sleep, Steam closing it): requests would fail at once. */
    val isAlive: Boolean get() = !lost && client.isConnected

    /** Called when Steam drops the connection on its own, not when GamePort closes the session. */
    @Volatile var onLost: (() -> Unit)? = null

    @Volatile private var connected: CompletableDeferred<Unit>? = null
    @Volatile private var loggedOn: CompletableDeferred<LoggedOnCallback>? = null
    @Volatile private var accountName: CompletableDeferred<String>? = null

    init {
        SteamLogging.install()
        callbacks.subscribe(ConnectedCallback::class.java) { connected?.complete(Unit) }
        callbacks.subscribe(DisconnectedCallback::class.java) {
            connected?.completeExceptionally(IllegalStateException("Disconnected from Steam"))
            loggedOn?.completeExceptionally(IllegalStateException("Disconnected from Steam"))
            lost = true
            if (!closedOnPurpose) onLost?.invoke()
        }
        callbacks.subscribe(LoggedOnCallback::class.java) {
            if (it.result == EResult.OK) onAccountRegion(null, it.ipCountryCode)
            loggedOn?.complete(it)
        }
        callbacks.subscribe(LoggedOffCallback::class.java) {
            if (it.result == EResult.LogonSessionReplaced) wasReplaced = true
            // Right after the account was declared as playing, it is Steam saying another session plays: it does not accept a second one.
            val justDeclared = playingApp != 0 && android.os.SystemClock.elapsedRealtime() - playingSentAt < REFUSAL_WINDOW_MS
            android.util.Log.i("GPSteamTicket", "Steam logged this connection off: ${it.result}" + if (justDeclared) " (just after playing was declared)" else "")
            if (justDeclared) connectTokens.refusedPlaying()
        }
        // The wallet tells what the account is billed in, which decides the prices shown.
        callbacks.subscribe(WalletInfoCallback::class.java) { if (it.isHasWallet) onAccountRegion(it.currency?.name, null) }
        callbacks.subscribe(LicenseListCallback::class.java) { _licenses.value = it.licenseList }
        callbacks.subscribe(`in`.dragonbra.javasteam.steam.handlers.steamfriends.callback.PersonaStateCallback::class.java) {
            val name: String? = it.playerName
            if (!name.isNullOrBlank() && it.friendId.accountType == `in`.dragonbra.javasteam.enums.EAccountType.Individual) {
                _personaNames.value = _personaNames.value + (it.friendId.accountID to name)
            }
        }
        callbacks.subscribe(AccountInfoCallback::class.java) { accountName?.complete(it.personaName) }
        scope.launch {
            while (isActive) {
                runCatching { callbacks.runWaitCallbacks(PUMP_TIMEOUT_MS) }
            }
        }
    }

    /** A depot downloader bound to this session; the caller closes it. */
    fun newDepotDownloader(): DepotDownloader =
        // More parallel chunks than before: a slow cache server held a slot until it timed out, and four slots
        // left the link idle (measured on device: 2.8 MB/s on a connection above 400 Mbit/s, CPU mostly idle).
        DepotDownloader(client, _licenses.value.orEmpty(), maxDownloads = MAX_PARALLEL_DOWNLOADS, maxDecompress = MAX_PARALLEL_DECOMPRESS)

    suspend fun connect() {
        if (client.isConnected) return
        val deferred = CompletableDeferred<Unit>().also { connected = it }
        client.connect()
        withTimeout(CONNECT_TIMEOUT_MS) { deferred.await() }
    }

    /**
     * Runs the QR flow: [onChallengeUrl] receives the URL to render (and each refreshed one);
     * returns the account name and refresh token once the user approved the sign-in in the Steam mobile app.
     */
    suspend fun authenticateWithQr(deviceName: String, onChallengeUrl: (String) -> Unit): StoredCredentials {
        connect()
        val details = AuthSessionDetails().apply {
            deviceFriendlyName = deviceName
            clientOSType = EOSType.AndroidUnknown
        }
        val session = client.authentication.beginAuthSessionViaQR(details).await() ?: error("Steam returned no QR session")
        session.challengeUrlChanged = IChallengeUrlChanged { changed -> changed?.let { onChallengeUrl(it.challengeUrl) } }
        onChallengeUrl(session.challengeUrl)
        val result = session.pollingWaitForResult().await()
        if (result.refreshToken.isEmpty()) throw AuthenticationException("No refresh token received", EResult.Fail)
        return StoredCredentials(result.accountName, result.refreshToken)
    }

    /**
     * Runs the account name and password flow. Steam Guard is answered through [authenticator]; the password
     * goes to Steam encrypted and is not kept. Returns the same credentials as the QR flow: the refresh token.
     */
    suspend fun authenticateWithCredentials(deviceName: String, username: String, password: String, authenticator: IAuthenticator): StoredCredentials {
        connect()
        val details = AuthSessionDetails().apply {
            this.username = username
            this.password = password
            this.authenticator = authenticator
            persistentSession = true
            deviceFriendlyName = deviceName
            clientOSType = EOSType.AndroidUnknown
        }
        val session = client.authentication.beginAuthSessionViaCredentials(details).await() ?: error("Steam returned no sign-in session")
        val result = session.pollingWaitForResult().await()
        if (result.refreshToken.isEmpty()) throw AuthenticationException("No refresh token received", EResult.Fail)
        return StoredCredentials(result.accountName, result.refreshToken)
    }

    /** Logs on with a refresh token; throws [AuthenticationException] when Steam rejects it. */
    suspend fun logOn(accountName: String, refreshToken: String, deviceName: String): SessionIdentity {
        connect()
        val result = CompletableDeferred<LoggedOnCallback>().also { loggedOn = it }
        val name = CompletableDeferred<String>().also { this.accountName = it }
        user.logOn(
            LogOnDetails(
                username = accountName,
                accessToken = refreshToken,
                shouldRememberPassword = true,
                machineName = deviceName,
                clientOSType = EOSType.AndroidUnknown,
            ).also { details -> if (cellId > 0) details.cellID = cellId },
        )
        val logon = withTimeout(CONNECT_TIMEOUT_MS) { result.await() }
        if (logon.result != EResult.OK) throw AuthenticationException("Log on failed", logon.result)
        loggedOnAtMillis = System.currentTimeMillis()
        val displayName = runCatching { withTimeout(ACCOUNT_INFO_TIMEOUT_MS) { name.await() } }.getOrDefault("")
        val steamId = logon.clientSteamID!!
        accountId = steamId.accountID
        openedWith = refreshToken
        steamId64 = steamId.convertToUInt64()
        return SessionIdentity(steamId.convertToUInt64(), displayName)
    }

    fun disconnect() {
        closedOnPurpose = true
        if (client.isConnected) client.disconnect()
    }

    companion object {
        /** How long the account stays declared in the game after its last ticket when the time counts on Steam: 3 minutes, which covers a service that checks the ticket a little later. */
        const val DEFAULT_TICKET_TAIL_MS = 3 * 60 * 1_000L

        private const val PUMP_TIMEOUT_MS = 1_000L
        private const val PLAYING_SETTLE_MS = 700L

        /** How long Steam has to answer a request for an encrypted app ticket: the game waits for it, so it does not wait long. */
        private const val ENCRYPTED_TICKET_WAIT_MS = 8_000L
        private const val KICK_SETTLE_MS = 1_500L
        private const val REFUSAL_WINDOW_MS = 10_000L
        private const val TAKE_WAIT_MS = 3_000L
        private const val PLAYING_TIMEOUT_MS = DEFAULT_TICKET_TAIL_MS
        private const val MAX_PARALLEL_DOWNLOADS = 12
        private const val MAX_PARALLEL_DECOMPRESS = 3
        private const val CONNECT_TIMEOUT_MS = 30_000L
        private const val ACCOUNT_INFO_TIMEOUT_MS = 5_000L
    }
}

/** Routes JavaSteam's internal logs to logcat (tag "JavaSteam"). */
private object SteamLogging : LogListener {
    private var installed = false

    fun install() {
        if (installed) return
        installed = true
        LogManager.addListener(this)
    }

    override fun onLog(clazz: Class<*>, message: String?, throwable: Throwable?) {
        Log.d(TAG, "${clazz.simpleName}: $message", throwable)
    }

    override fun onError(clazz: Class<*>, message: String?, throwable: Throwable?) {
        Log.e(TAG, "${clazz.simpleName}: $message", throwable)
    }

    private const val TAG = "JavaSteam"
}

/**
 * The HTTP client JavaSteam downloads depot chunks with. Over HTTP/2 every chunk of a cache server shares one
 * connection, and a few requests per host are allowed at once: a single slow stream then holds the whole
 * link back. One connection per request, and room for many at once, lets the parallel chunks fill the line.
 */
private fun httpClient(traffic: ConcurrentHashMap<Int, AtomicLong>): OkHttpClient {
    val dispatcher = Dispatcher().apply {
        maxRequests = HTTP_MAX_REQUESTS
        maxRequestsPerHost = HTTP_MAX_REQUESTS_PER_HOST
    }
    return OkHttpClient.Builder()
        .protocols(listOf(Protocol.HTTP_1_1))
        .addNetworkInterceptor { chain ->
            val response = chain.proceed(chain.request())
            val body = response.body ?: return@addNetworkInterceptor response
            // Cache servers address a depot as /depot/<id>/...
            val segments = chain.request().url.pathSegments
            val depot = segments.getOrNull(1)?.toIntOrNull()?.takeIf { segments.firstOrNull() == "depot" }
                ?: return@addNetworkInterceptor response
            val counter = traffic.getOrPut(depot) { AtomicLong() }
            val counting = object : ForwardingSource(body.source()) {
                override fun read(sink: Buffer, byteCount: Long): Long =
                    super.read(sink, byteCount).also { if (it > 0) counter.addAndGet(it) }
            }
            response.newBuilder().body(counting.buffer().asResponseBody(body.contentType(), body.contentLength())).build()
        }
        .dispatcher(dispatcher)
        .connectionPool(ConnectionPool(HTTP_MAX_REQUESTS, 1, TimeUnit.MINUTES))
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        // Keeps the Steam websocket alive while nothing is downloading.
        .pingInterval(15, TimeUnit.SECONDS)
        .build()
}

/**
 * What Steam's own clients put in the message that says which game the account is in: the game, a process, who owns it, how it was started and on what
 * kind of system. With the game alone Steam records the time played, but the other devices of the account do not show the game as played recently.
 * Nothing is said for 0 (the account is in no game). [buildId] is the build Steam publishes, 0 when not known.
 */
internal fun fillPlaying(body: CMsgClientGamesPlayed.Builder, appId: Int, accountId: Int, processId: Int, parentProcessId: Int = 0, buildId: Int = 0) {
    body.setClientOsType(`in`.dragonbra.javasteam.enums.EOSType.AndroidUnknown.code())
    if (appId == 0) return
    val game = CMsgClientGamesPlayed.GamePlayed.newBuilder()
        .setGameId(appId.toLong())
        .setProcessId(processId)
        .setOwnerId(accountId)
        .setLaunchSource(PLAYING_LAUNCH_SOURCE)
        // The process of the game, started by GamePort as Steam's client would start it.
        .addProcessIdList(CMsgClientGamesPlayed.ProcessInfo.newBuilder().setProcessId(processId).setProcessIdParent(parentProcessId).setParentIsSteam(true))
    if (buildId != 0) game.setGameBuildId(buildId)
    body.addGamesPlayed(game)
}

/** The value GameNative sends as the launch source of a game started by the app itself; Steam's meaning for it is not documented. */
private const val PLAYING_LAUNCH_SOURCE = 100

private const val BUILD_ID_WAIT_MS = 2_000L

private const val HTTP_MAX_REQUESTS = 64
private const val HTTP_MAX_REQUESTS_PER_HOST = 16

/** How long after a game is declared as played the messages of Steam are written to the log. */
private const val TRACE_MS = 15_000L
