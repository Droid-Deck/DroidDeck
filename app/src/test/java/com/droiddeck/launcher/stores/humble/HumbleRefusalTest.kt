package com.droiddeck.launcher.stores.humble

import android.app.Application
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [33], application = Application::class)
class HumbleRefusalTest {
    private fun accept(answer: HumbleApi.Answer, signedOut: Boolean) = HumbleApi.requireAccepted(answer, "the library") { signedOut }

    @Test fun aRefusalWhileStillSignedInDoesNotEndTheSession() {
        val e = assertThrows(IllegalStateException::class.java) { accept(HumbleApi.Answer(403, ""), signedOut = false) }
        assertFalse(e is HumbleApi.SessionExpired)
        assertEquals("Humble answered 403 for the library", e.message)
    }

    @Test fun aBrowserCheckNeverEndsTheSession() {
        val e = assertThrows(IllegalStateException::class.java) { accept(HumbleApi.Answer(403, "", challenged = true), signedOut = true) }
        assertFalse(e is HumbleApi.SessionExpired)
        assertEquals("Humble answered 403 (browser check) for the library", e.message)
    }

    @Test fun aSignedOutAccountEndsTheSession() {
        assertThrows(HumbleApi.SessionExpired::class.java) { accept(HumbleApi.Answer(403, ""), signedOut = true) }
        assertThrows(HumbleApi.SessionExpired::class.java) { accept(HumbleApi.Answer(401, ""), signedOut = false) }
    }

    @Test fun acceptedAnswersPassWithoutAskingForTheSession() {
        HumbleApi.requireAccepted(HumbleApi.Answer(200, ""), "the library") { throw AssertionError() }
        HumbleApi.requireAccepted(HumbleApi.Answer(500, ""), "the library") { throw AssertionError() }
    }

    private fun run(answers: List<HumbleApi.Answer>, ids: List<String?> = listOf("old", "new"), signedOut: Boolean = false, used: MutableList<String> = mutableListOf()): JSONObject {
        val nextId = ids.iterator()
        val nextAnswer = answers.iterator()
        return HumbleApi.retried("search", { nextId.next() ?: throw IllegalStateException("Humble action not found") }, { used += "forgotten" }, { true },
            { used += it; nextAnswer.next() }) { answer ->
            accept(answer, signedOut)
            if (answer.ok) JSONObject(answer.text) else null
        }
    }

    @Test fun aRefusedOldActionIsLookedUpAgain() {
        for (code in listOf(401, 403, 404, 500)) {
            val used = mutableListOf<String>()
            assertTrue(run(listOf(HumbleApi.Answer(code, ""), HumbleApi.Answer(200, """{"found":true}""")), used = used).getBoolean("found"))
            assertEquals(listOf("old", "forgotten", "new"), used)
        }
    }

    @Test fun aRefusalThatStaysIsReported() {
        val refused = listOf(HumbleApi.Answer(403, ""), HumbleApi.Answer(403, ""))
        assertThrows(HumbleApi.SessionExpired::class.java) { run(refused, signedOut = true) }
        assertEquals("Humble answered 403 for the library", assertThrows(IllegalStateException::class.java) { run(refused) }.message)
        assertEquals("Humble action search failed (500)",
            assertThrows(IllegalStateException::class.java) { run(listOf(HumbleApi.Answer(500, ""), HumbleApi.Answer(500, ""))) }.message)
    }

    @Test fun aSignOutIsSeenWhenTheActionCannotBeLookedUpAgain() {
        assertThrows(HumbleApi.SessionExpired::class.java) { run(listOf(HumbleApi.Answer(403, "")), listOf("old", null), signedOut = true) }
        val failed = assertThrows(IllegalStateException::class.java) { run(listOf(HumbleApi.Answer(500, "")), listOf("old", null)) }
        assertEquals("Humble action search failed (500)", failed.message)
        assertEquals("Humble action not found", failed.cause?.message)
    }

    @Test fun aBrowserCheckKeepsTheActionThatWorks() {
        for (code in listOf(401, 403, 429, 503)) {
            val used = mutableListOf<String>()
            val e = assertThrows(IllegalStateException::class.java) { run(listOf(HumbleApi.Answer(code, "", challenged = true)), signedOut = true, used = used) }
            assertFalse(e is HumbleApi.SessionExpired)
            assertEquals("Humble answered $code (browser check) for the library", e.message)
            assertEquals(listOf("old"), used)
        }
    }

    @Test fun anotherRefusalKeepsItsStatusForTheFinalError() {
        assertEquals("Humble action search failed (500)", HumbleApi.actionFailed("search", HumbleApi.Answer(500, "")).message)
        assertEquals("Humble action search failed (429 (browser check))", HumbleApi.actionFailed("search", HumbleApi.Answer(429, "", challenged = true)).message)
        assertEquals("Humble action search failed", HumbleApi.actionFailed("search", HumbleApi.Answer(200, "")).message)
        assertEquals("Humble action search failed", HumbleApi.actionFailed("search", HumbleApi.Answer(0, "")).message)
    }

    @Test fun onlyARealSignOutCountsAsSignedOut() {
        for (code in listOf(0, 403, 404, 429, 500, 503)) assertFalse(HumbleAuth.read(HumbleApi.Answer(code, "")).reached)
        val inactive = HumbleAuth.read(HumbleApi.Answer(200, """{"active":false}"""))
        assertTrue(inactive.reached)
        assertEquals(null, inactive.email)
    }

    @Test fun aBrowserCheckIsToldApartFromARefusal() {
        assertTrue(assertThrows(IllegalStateException::class.java) { accept(HumbleApi.Answer(403, "", challenged = true), false) } is HumbleApi.BrowserCheck)
        assertFalse(assertThrows(IllegalStateException::class.java) { accept(HumbleApi.Answer(403, ""), false) } is HumbleApi.BrowserCheck)
    }

    @Test fun aChangedAccountStopsTheRequest() {
        for ((changedAfter, sent) in listOf(0 to 0, 1 to 1, 2 to 1, 3 to 2)) {
            var calls = 0
            var checks = 0
            val refused = assertThrows(HumbleApi.AccountChanged::class.java) {
                HumbleApi.retried("library", { "id" }, {}, { checks++ < changedAfter }, { calls++; HumbleApi.Answer(if (calls == 1) 403 else 200, "") }) { if (it.ok) JSONObject() else null }
            }
            assertTrue(refused.message.orEmpty().endsWith("the account changed"))
            assertEquals(sent, calls)
            assertEquals(changedAfter + 1, checks)
        }
    }

    @Test fun anAnswerFetchedForAnotherAccountIsNotUsed() {
        var current = true
        var read = false
        val refused = assertThrows(IllegalStateException::class.java) {
            HumbleApi.retried("links", { "id" }, {}, { current }, { current = false; HumbleApi.Answer(200, "{}") }) { read = true; JSONObject() }
        }
        assertTrue(refused.message.orEmpty().endsWith("the account changed"))
        assertFalse(read)
    }

    @Test fun aChallengedSessionCheckSaysNothingAboutTheSignIn() {
        for (code in listOf(401, 403)) assertFalse(HumbleAuth.read(HumbleApi.Answer(code, "", challenged = true)).reached)
        assertTrue(HumbleAuth.read(HumbleApi.Answer(401, "")).reached)
        assertEquals("a@b.c", HumbleAuth.read(HumbleApi.Answer(200, """{"active":true,"identity":{"traits":{"email":"a@b.c"}}}""")).email)
    }

    private fun answered(status: String, body: String, end: String = ""): HumbleApi.Answer =
        java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress()).use { server ->
            val worker = Thread {
                runCatching {
                    server.accept().use { socket ->
                        val lines = socket.getInputStream().bufferedReader()
                        while (!lines.readLine().isNullOrEmpty()) Unit
                        socket.getOutputStream().write("HTTP/1.1 $status\r\ncf-mitigated: challenge\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n4\r\n$body\r\n$end".toByteArray())
                    }
                }
            }.apply { start() }
            HumbleApi.request(null, "http://127.0.0.1:${server.localPort}/", quiet = true).also { worker.join(5_000) }
        }

    @Test fun aBrokenRefusalPageKeepsItsStatus() {
        val answer = answered("403 Forbidden", "half")
        assertEquals(403, answer.code)
        assertTrue(answer.challenged)
        assertEquals("page", answered("403 Forbidden", "page", end = "0\r\n\r\n").text)
    }

    @Test fun aBrokenAnswerIsATransportFailure() {
        assertEquals(0, answered("200 OK", "half").code)
    }

    @Test fun aDownloadAsksAgainWithTheNewSignIn() {
        var generation = 1
        val asked = mutableListOf<Int>()
        val link = HumbleApi.withCurrentSession({ generation }) {
            asked += it
            if (it == 1) {
                generation = 2
                throw HumbleApi.SessionExpired()
            }
            "link"
        }
        assertEquals("link", link)
        assertEquals(listOf(1, 2), asked)
    }

    @Test fun aRefusalOfTheSameSignInEndsTheDownload() {
        var asked = 0
        assertThrows(HumbleApi.SessionExpired::class.java) { HumbleApi.withCurrentSession({ 1 }) { asked++; throw HumbleApi.SessionExpired() } }
        assertEquals(1, asked)
    }

    @Test fun aSignInThatKeepsChangingEndsTheDownload() {
        var generation = 0
        var asked = 0
        assertThrows(IllegalStateException::class.java) { HumbleApi.withCurrentSession({ generation }) { asked++; generation++; throw HumbleApi.SessionExpired() } }
        assertEquals(3, asked)
    }
}
