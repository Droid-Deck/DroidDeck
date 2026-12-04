package com.droiddeck.launcher.stores.steam

import com.droiddeck.launcher.session.WebCookie
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SteamAccountTest {
    @Test fun promotesCookiesFromTheUsualSteamSession() {
        val session = SteamAccount.fromWebCookies(
            listOf(
                WebCookie("steamcommunity.com", "steamLoginSecure=76561198000000001%7C%7Cold; Path=/"),
                WebCookie("store.steampowered.com", "steamLoginSecure=76561198012345678%7C%7Csecret; Path=/"),
                WebCookie("store.steampowered.com", "sessionid=abc123; Path=/"),
            ),
        )

        assertEquals("76561198012345678", session?.steamId)
        assertEquals("steamLoginSecure=76561198012345678%7C%7Csecret; sessionid=abc123", session?.cookieHeader)
    }

    @Test fun readsSteamIdAndSessionFromWebViewCookies() {
        val session = SteamAccount.fromCookieHeader(
            "sessionid=abc123; steamLoginSecure=76561198012345678%7C%7Csecret; path=/",
        )

        assertEquals("76561198012345678", session?.steamId)
        assertEquals("abc123", session?.sessionId)
        assertEquals("steamLoginSecure=76561198012345678%7C%7Csecret; sessionid=abc123", session?.cookieHeader)
    }

    @Test fun rejectsCookiesWithoutSteamLoginSecureIdentity() {
        assertNull(SteamAccount.fromCookieHeader("sessionid=abc123"))
        assertNull(SteamAccount.fromCookieHeader("steamLoginSecure=not-a-steam-id||secret"))
    }

    @Test fun keepsAStoredWebAccountWhenTheRememberedClientUsesAnotherAccount() {
        assertEquals(true, shouldKeepStoredSteamWebAccount("account-b", "account-b", "account-a"))
        assertEquals(false, shouldKeepStoredSteamWebAccount("account-b", "account-b", "account-b"))
        assertEquals(false, shouldKeepStoredSteamWebAccount("account-b", null, "account-a"))
        assertEquals(false, shouldKeepStoredSteamWebAccount(null, null, "account-a"))
    }

    @Test fun usesAClientWebSessionForAnotherAccountOnlyAfterExplicitSignIn() {
        assertEquals(false, canUseSteamClientWebSession("account-b", "account-a", accountSwitchAuthorized = false))
        assertEquals(true, canUseSteamClientWebSession("account-b", "account-a", accountSwitchAuthorized = true))
        assertEquals(true, canUseSteamClientWebSession("account-b", "account-b", accountSwitchAuthorized = false))
        assertEquals(true, canUseSteamClientWebSession(null, "account-a", accountSwitchAuthorized = false))
    }
}
