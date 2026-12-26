package com.droiddeck.launcher.stores.ea

import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreAccounts
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.shadows.ShadowLog
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

@RunWith(RobolectricTestRunner::class)
class EaLsxTest {
    private class FakeAccount : EaLsx.Account {
        override var userId: String? = ACCOUNT_ID
        var duringCall: () -> Unit = {}
        override val personaId = "1000000000043"
        override val persona = "SecretPersona"
        val codesAsked = ArrayList<String>()
        var licences = 0
        var tokens = 0
        var failure: Exception? = null
        var rows = listOf(mapOf("id" to "secret-entitlement-1"), mapOf("id" to "secret-entitlement-2"))
        override fun authCode(clientId: String, scope: String?): String {
            failure?.let { throw it }
            codesAsked += clientId
            duringCall()
            return "secret-code"
        }
        override fun license(contentId: String, requestTicket: String, ticketEngine: String): String {
            licences++
            duringCall()
            return "secret-licence"
        }
        override fun entitlements(group: String): List<Map<String, String>> {
            failure?.let { throw it }
            return rows
        }
        override fun token(): String {
            failure?.let { throw it }
            tokens++
            return "secret-token"
        }
    }

    /** A game process on a real loopback connection, served as the endpoint serves it. */
    private class Peer : Closeable {
        private val socket: Socket
        val session: EaLsx.Session
        private val thread: Thread
        private var key: ByteArray? = null

        init {
            ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
                socket = Socket(InetAddress.getLoopbackAddress(), server.localPort).apply { soTimeout = 10_000 }
                val accepted = server.accept()
                session = EaLsx.Session(accepted, accepted.getOutputStream(), false, unverifiable = true)
                check(EaLsx.admit(session))
                thread = Thread { EaLsx.serve(accepted, session) }.apply { isDaemon = true; start() }
            }
            read()
        }

        private fun read(): String {
            val bytes = ByteArrayOutputStream()
            while (true) {
                val b = socket.getInputStream().read()
                check(b >= 0) { "the endpoint closed the connection" }
                if (b == 0) break
                bytes.write(b)
            }
            val text = bytes.toString("UTF-8")
            val k = key ?: return text
            return String(EaCrypto.ecbDecrypt(EaCrypto.unhex(text), k))
        }

        fun ask(body: String): String {
            val xml = "<LSX><Request recipient=\"EbisuSDK\" id=\"5\">$body</Request></LSX>"
            val wire = key?.let { EaCrypto.hex(EaCrypto.ecbEncrypt(xml.toByteArray(), it)) } ?: xml
            socket.getOutputStream().apply { write(wire.toByteArray()); write(0); flush() }
            return read().substringAfter("id=\"5\">").substringBefore("</Response>")
        }

        fun challenge(content: String = "1035052"): Peer {
            val clientKey = "abc"
            ask("<ChallengeResponse response=\"x\" key=\"$clientKey\" version=\"3\"><ContentId>$content</ContentId></ChallengeResponse>")
            key = EaCrypto.lsxKey(EaCrypto.challengeSeed("3", EaCrypto.challengeAnswer(clientKey))!!)
            return this
        }

        fun code(client: String = "GAME-CLIENT") = ask("<GetAuthCode ClientId=\"$client\"/>")
        fun licence() = ask("<RequestLicense RequestTicket=\"t\" TicketEngine=\"e\"/>")

        override fun close() {
            socket.close()
            thread.join(10_000)
            check(!thread.isAlive)
            synchronized(EaLsx.sessions) { EaLsx.sessions -= session }
        }
    }

    private companion object {
        const val ACCOUNT_ID = "1000000000042"
        const val OTHER_ID = "2000000000099"
        const val CHANGED = "refused, the EA account changed since launch"
        const val NO_TOKEN = "<AuthToken value=\"\"/>"
        const val NO_LICENCE = "<RequestLicenseResponse License=\"\"/>"
        const val LICENCE = "<RequestLicenseResponse License=\"secret-licence\"/>"
        const val NO_ROWS = "<QueryEntitlementsResponse></QueryEntitlementsResponse>"
    }

    private val account = FakeAccount()
    private val peers = ArrayList<Peer>()
    private val granted = "<AuthCode value=\"secret-code\"/>"
    private val refused = "<AuthCode value=\"invalid\"/>"

    @Before fun launch() {
        ShadowLog.clear()
        newLaunch()
    }

    @After fun end() {
        peers.forEach { it.close() }
        EaLsx.stop()
    }

    private fun newLaunch(launchToken: String = "", userId: String = ACCOUNT_ID) {
        EaLsx.stop()
        EaLsx.game = EaLsx.Game("Origin.OFR.50.0003424", "1035052", "Game", "1", "en_US", null, 1, launchToken, Long.MAX_VALUE, userId = userId)
        EaLsx.account = account
    }

    private fun connect() = Peer().also(peers::add)

    /** The activation layer: the first session, which asks for the licence and stays. */
    private fun activation() = connect().challenge().also { it.licence() }

    private fun logged() = ShadowLog.getLogsForTag("Stores").map { it.msg }

    private fun loggedWith(text: String) = logged().count { text in it }

    @Test fun theGamesSecondSessionGetsCodesAndEntitlementsButNoTokenOrLicence() {
        val first = activation()
        val game = connect().challenge()
        assertEquals(granted, game.code())
        assertEquals("<AuthToken value=\"\"/>", game.ask("<GetAuthToken/>"))
        assertEquals(0, account.tokens)
        assertEquals(1, loggedWith("session ${game.session.number} GetAuthToken refused, only the first session gets a token"))
        assertEquals(0, loggedWith("session ${game.session.number} GetAuthToken refused as untrusted"))
        assertEquals("<AuthToken value=\"secret-token\"/>", first.ask("<GetAuthToken/>"))
        val rows = game.ask("<QueryEntitlements Group=\"g\"/>")
        assertTrue(rows, rows.contains("EntitlementId=\"secret-entitlement-2\""))
        assertEquals("<RequestLicenseResponse License=\"\"/>", game.licence())
        assertEquals(1, account.licences)
    }

    @Test fun theLaunchTokenGoesToTheFirstSessionOnly() {
        newLaunch("secret-launch-token")
        val first = activation()
        val game = connect().challenge()
        assertEquals("<AuthToken value=\"\"/>", game.ask("<GetAuthToken/>"))
        assertEquals("<AuthToken value=\"secret-launch-token\"/>", first.ask("<GetAuthToken/>"))
        first.close()
        assertEquals("<AuthToken value=\"\"/>", game.ask("<GetAuthToken/>"))
        assertEquals(granted, game.code())
    }

    @Test fun aThirdSessionIsRefused() {
        val first = activation()
        val game = connect().challenge()
        val third = connect().challenge()
        assertEquals(refused, third.code())
        assertEquals("<AuthToken value=\"\"/>", third.ask("<GetAuthToken/>"))
        assertEquals("<QueryEntitlementsResponse></QueryEntitlementsResponse>", third.ask("<QueryEntitlements Group=\"g\"/>"))
        assertEquals("<RequestLicenseResponse License=\"\"/>", third.licence())
        assertEquals(granted, game.code())
        assertEquals(granted, first.code())
        assertEquals(1, account.licences)
        assertEquals(1, loggedWith("session ${third.session.number} GetAuthCode (client GAME-CLIENT) refused as untrusted"))
        assertEquals(1, loggedWith("session ${third.session.number} GetAuthToken refused as untrusted"))
        assertEquals(1, loggedWith("session ${third.session.number} QueryEntitlements refused as untrusted"))
        assertEquals(1, loggedWith("matches, but other sessions hold this launch"))
    }

    @Test fun withoutALicenceRequestThereIsNoSecondTrustedSession() {
        val first = connect().challenge()
        val second = connect().challenge()
        assertEquals(granted, first.code())
        assertEquals(refused, second.code())
        assertEquals(1, loggedWith("matches, but the first session has not asked for a licence"))
    }

    @Test fun aSessionClaimingAnotherGameIsRefused() {
        activation()
        val other = connect().challenge("999")
        assertEquals(refused, other.code())
        assertEquals("<AuthToken value=\"\"/>", other.ask("<GetAuthToken/>"))
        assertEquals(granted, connect().challenge().code())
    }

    @Test fun aSessionFromAnOlderLaunchIsRefused() {
        val old = connect()
        newLaunch()
        activation()
        assertEquals(refused, old.challenge().code())
        assertEquals(granted, connect().challenge().code())
    }

    @Test fun aNewLaunchRevokesBothSessionsAndFreesTheirPlaces() {
        val first = activation()
        val game = connect().challenge()
        newLaunch()
        assertFalse(first.session.trusted)
        assertFalse(game.session.trusted)
        activation()
        assertEquals(granted, connect().challenge().code())
    }

    @Test fun theSecondPlaceIsFreedOnDisconnect() {
        activation()
        val game = connect().challenge()
        assertEquals(refused, connect().challenge().code())
        game.close()
        assertEquals(granted, connect().challenge().code())
    }

    @Test fun anAccountChangeRefusesBothSessions() {
        val first = activation()
        val game = connect().challenge()
        for (now in listOf(OTHER_ID, "", null)) {
            account.userId = now
            for (peer in listOf(first, game)) {
                assertEquals(refused, peer.code())
                assertEquals(NO_ROWS, peer.ask("<QueryEntitlements Group=\"g\"/>"))
                assertEquals(NO_TOKEN, peer.ask("<GetAuthToken/>"))
                assertEquals(NO_LICENCE, peer.licence())
            }
        }
        assertEquals(emptyList<String>(), account.codesAsked)
        assertEquals(0, account.tokens)
        assertEquals(1, account.licences)
        for (request in listOf("GetAuthCode (client GAME-CLIENT)", "QueryEntitlements")) {
            for (peer in listOf(first, game)) assertEquals(3, loggedWith("session ${peer.session.number} $request $CHANGED"))
        }
        assertEquals(3, loggedWith("session ${first.session.number} GetAuthToken $CHANGED"))
        assertEquals(3, loggedWith("session ${first.session.number} RequestLicense $CHANGED"))
        val all = logged().joinToString("\n")
        assertFalse(all, ACCOUNT_ID in all || OTHER_ID in all)
    }

    @Test fun whatEaReturnsIsDroppedIfTheAccountChangesMeanwhile() {
        val first = activation()
        account.duringCall = { account.userId = OTHER_ID }
        assertEquals(refused, first.code())
        account.userId = ACCOUNT_ID
        assertEquals(NO_LICENCE, first.licence())
    }

    @Test fun aTokenRefreshIsNotAnAccountChange() {
        val app = RuntimeEnvironment.getApplication()
        fun save(userId: String) = StoreAccounts.write(
            app, Store.EA,
            JSONObject().put("access_token", "a").put("expires_at", System.currentTimeMillis() + 3_600_000).put("user_id", userId),
        )
        fun session(launchUserId: String): Peer {
            newLaunch("secret-launch-token", launchUserId)
            EaLsx.account = EaLsx.AppAccount(app)
            return connect().challenge()
        }
        val token = "<AuthToken value=\"secret-launch-token\"/>"
        try {
            save(ACCOUNT_ID)
            val known = session(ACCOUNT_ID)
            assertTrue(EaAuth.storeRefreshed(app, "b", 3600, "r2"))
            assertEquals(token, known.ask("<GetAuthToken/>"))
            EaAuth.signOut(app)
            assertEquals(NO_TOKEN, known.ask("<GetAuthToken/>"))
            save(OTHER_ID)
            assertEquals(NO_TOKEN, known.ask("<GetAuthToken/>"))
            save(ACCOUNT_ID)
            assertEquals(token, known.ask("<GetAuthToken/>"))

            save("")
            val unnamed = session("")
            assertEquals(token, unnamed.ask("<GetAuthToken/>"))
            assertTrue(EaAuth.storeRefreshed(app, "c", 3600, "r3", EaApi.Player(ACCOUNT_ID, "p", "name", "id")))
            assertEquals(token, unnamed.ask("<GetAuthToken/>"))
            EaAuth.signOut(app)
            save(OTHER_ID)
            assertEquals(NO_TOKEN, unnamed.ask("<GetAuthToken/>"))
        } finally {
            EaAuth.signOut(app)
        }
    }

    @Test fun aRepeatedChallengeKeepsBothSessionsTrusted() {
        val first = activation()
        val game = connect().challenge()
        first.challenge()
        game.challenge()
        assertEquals(granted, first.code())
        assertEquals(LICENCE, first.licence())
        assertEquals("<AuthToken value=\"secret-token\"/>", first.ask("<GetAuthToken/>"))
        assertEquals(granted, game.code())
        assertEquals(NO_TOKEN, game.ask("<GetAuthToken/>"))
        assertEquals(refused, connect().challenge().code())
    }

    @Test fun aRepeatedChallengeForAnotherGameDropsTrustAndFreesThePlace() {
        val first = activation()
        val game = connect().challenge()
        game.challenge("999")
        assertEquals(refused, game.code())
        assertEquals(granted, connect().challenge().code())
        first.challenge("999")
        assertEquals(refused, first.code())
        val replacement = connect().challenge()
        assertEquals(LICENCE, replacement.licence())
        assertEquals(granted, replacement.code())
    }

    @Test fun theSecondSessionKeepsItsCodesWhenTheFirstIsReplaced() {
        val first = activation()
        val game = connect().challenge()
        first.close()
        game.challenge()
        assertEquals(granted, game.code())
        val replacement = activation()
        assertEquals(LICENCE, replacement.licence())
        assertEquals(granted, game.code())
        assertEquals(NO_TOKEN, game.ask("<GetAuthToken/>"))
    }

    @Test fun aReplacementFirstSessionMustAskForALicenceBeforeASecondIsTrusted() {
        activation().close()
        val replacement = connect().challenge()
        assertEquals(refused, connect().challenge().code())
        replacement.licence()
        assertEquals(granted, connect().challenge().code())
    }

    @Test fun noCodeIsMintedForEaLauncherClients() {
        val first = activation()
        val game = connect().challenge()
        for (client in listOf(EaAuth.CLIENT_ID, "juno_pc_client", "ORIGIN_PC", "ORIGIN_JS_SDK", "ORIGIN_SPA_ID", "", " JUNO_PC_CLIENT", "a b")) {
            assertEquals(client, refused, game.code(client))
            assertEquals(client, refused, first.code(client))
        }
        assertEquals(emptyList<String>(), account.codesAsked)
        assertEquals(2, loggedWith("GetAuthCode (client ${EaAuth.CLIENT_ID}) refused, client id not allowed"))
    }

    @Test fun everyResultIsLoggedWithoutWhatEaReturned() {
        val first = activation()
        val game = connect().challenge()
        val n = game.session.number
        val f = first.session.number
        repeat(2) {
            game.code()
            first.ask("<GetAuthToken/>")
            game.ask("<QueryEntitlements Group=\"g\"/>")
        }
        assertEquals(2, loggedWith("session $n GetAuthCode (client GAME-CLIENT) granted"))
        assertEquals(2, loggedWith("session $f GetAuthToken granted"))
        assertEquals(2, loggedWith("session $n QueryEntitlements granted, 2 rows"))

        account.failure = EaFailure("HTTP 400 invalid_client")
        assertEquals(refused, game.code())
        assertEquals("<AuthToken value=\"\"/>", first.ask("<GetAuthToken/>"))
        assertEquals("<QueryEntitlementsResponse></QueryEntitlementsResponse>", game.ask("<QueryEntitlements Group=\"g\"/>"))
        assertEquals(1, loggedWith("session $n GetAuthCode (client GAME-CLIENT) failed at EA (HTTP 400 invalid_client)"))
        assertEquals(1, loggedWith("session $f GetAuthToken failed at EA (HTTP 400 invalid_client)"))
        assertEquals(1, loggedWith("session $n QueryEntitlements failed at EA (HTTP 400 invalid_client)"))

        account.failure = java.net.UnknownHostException("https://accounts.ea.com/connect/auth?access_token=secret-token")
        game.code()
        assertEquals(1, loggedWith("failed at EA (UnknownHostException)"))

        val all = logged().joinToString("\n")
        for (secret in listOf("secret-", ACCOUNT_ID, account.personaId, account.persona)) assertFalse(secret, secret in all)
    }

    @Test fun mintingSaysWhyEaGaveNothing() {
        val app = RuntimeEnvironment.getApplication()
        val replies = ArrayDeque(
            listOf(
                "302 Found\r\nLocation: http://127.0.0.1/success?code=the-code" to "",
                "302 Found\r\nLocation: https://signin.ea.com/p/juno/login?fid=1" to "",
                "302 Found\r\nLocation: http://127.0.0.1/success?error=login_required" to "",
                "400 Bad Request\r\nContent-Type: application/json" to """{"error":"invalid_client"}""",
                "503 Service Unavailable\r\nContent-Type: text/plain" to "busy",
                "503 Service Unavailable\r\nContent-Type: text/plain" to "busy",
            ),
        )
        fun reason() = runCatching { EaAuth.mintOrThrow(app, "GAME-CLIENT", "code") }.fold({ it }, ::safeReason)
        ServerSocket(0, 8, InetAddress.getLoopbackAddress()).use { server ->
            Thread {
                runCatching {
                    while (replies.isNotEmpty()) server.accept().use { socket ->
                        val input = socket.getInputStream()
                        val head = StringBuilder()
                        while (!head.endsWith("\r\n\r\n")) head.append(input.read().takeIf { it >= 0 }?.toChar() ?: break)
                        val (status, body) = replies.removeFirst()
                        socket.getOutputStream().write("HTTP/1.1 $status\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body".toByteArray())
                    }
                }
            }.apply { isDaemon = true; start() }
            try {
                StoreAccounts.write(app, Store.EA, JSONObject().put("access_token", "a").put("expires_at", System.currentTimeMillis() + 3_600_000))
                EaAuth.mintUrl = "http://127.0.0.1:${server.localPort}/"
                assertEquals("the-code", reason())
                assertEquals("HTTP 302 needs a new sign-in", reason())
                assertEquals("HTTP 302 login_required", reason())
                assertEquals("HTTP 400 invalid_client", reason())
                assertEquals("HTTP 503", reason())
                assertEquals(null, EaAuth.mint(app, "GAME-CLIENT", "code"))
                EaAuth.signOut(app)
                assertEquals("no EA session", reason())
            } finally {
                EaAuth.mintUrl = EaAuth.AUTH_URL
                EaAuth.signOut(app)
            }
        }
    }
}
