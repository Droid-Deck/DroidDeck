package com.droiddeck.launcher.stores.humble

import android.app.Application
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

    @Test fun aChallengedSessionCheckSaysNothingAboutTheSignIn() {
        assertFalse(HumbleAuth.read(HumbleApi.Answer(403, "", challenged = true)).reached)
        assertTrue(HumbleAuth.read(HumbleApi.Answer(401, "")).reached)
        assertEquals("a@b.c", HumbleAuth.read(HumbleApi.Answer(200, """{"active":true,"identity":{"traits":{"email":"a@b.c"}}}""")).email)
    }
}
