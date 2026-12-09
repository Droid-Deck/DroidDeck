package com.droiddeck.launcher.stores

import com.droiddeck.launcher.stores.gog.GogAuth
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WebCookiesTest {
    @Test fun gogLoginCookiesAreExpiredOnTheLoginHostAndTheDomain() {
        val lines = WebCookies.expired("galaxy-login-s=a; galaxy-login-tsa=b; galaxy-login-al=c", GogAuth.COOKIE_DOMAIN, listOf("/"), "login.gog.com")
        assertEquals(9, lines.size)
        assertTrue(lines.contains("galaxy-login-al=; Max-Age=0; Path=/; Secure"))
        assertTrue(lines.contains("galaxy-login-al=; Max-Age=0; Path=/; Secure; Domain=.gog.com"))
        assertTrue(lines.contains("galaxy-login-al=; Max-Age=0; Path=/; Secure; Domain=login.gog.com"))
        assertTrue(lines.none { it.startsWith("galaxy-login-al=c") })
        assertEquals(emptyList<String>(), WebCookies.expired(null, GogAuth.COOKIE_DOMAIN, listOf("/"), "login.gog.com"))
    }

    @Test fun cookiesScopedUnderTheSignInPathAreExpiredAtThatPath() {
        val paths = WebCookies.scopes("https://accounts.ea.com/connect/auth", listOf("/"))
        assertEquals(listOf("/", "/connect", "/connect/auth"), paths)
        val lines = WebCookies.expired("sid=a; remid=b", ".ea.com", paths, "accounts.ea.com")
        assertTrue(lines.contains("sid=; Max-Age=0; Path=/connect; Secure"))
        assertTrue(lines.contains("remid=; Max-Age=0; Path=/connect; Secure; Domain=accounts.ea.com"))
        assertEquals(listOf("/p", "/", "/p/juno", "/p/juno/login"), WebCookies.scopes("https://signin.ea.com/p/juno/login", listOf("/p", "/")))
    }

    @Test fun rootSignInUrlsKeepOnlyTheGivenPaths() {
        assertEquals(listOf("/"), WebCookies.scopes("https://login.gog.com/", listOf("/")))
        assertEquals(listOf("/"), WebCookies.scopes("https://connect.ubisoft.com", listOf("/")))
        assertEquals(listOf("/", "/id", "/id/login"), WebCookies.scopes("https://www.epicgames.com/id/login", listOf("/", "/id")))
    }
}
