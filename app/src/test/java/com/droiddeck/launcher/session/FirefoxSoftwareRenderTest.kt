package com.droiddeck.launcher.session

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class FirefoxSoftwareRenderTest {
    @Test
    fun usesSoftwareRenderForActiveXclipseRadvDriver() {
        assertTrue(SessionService.usesFirefoxSoftwareRender(bridge = false, venus = false, systemDriverSteamPath = false, xclipseRadv = true))
    }

    @Test
    fun skipsWhenSystemDriverSteamPathIsActive() {
        assertFalse(SessionService.usesFirefoxSoftwareRender(bridge = false, venus = false, systemDriverSteamPath = true, xclipseRadv = true))
    }

    @Test
    fun skipsWhenBridgeTakesPrecedence() {
        assertFalse(SessionService.usesFirefoxSoftwareRender(bridge = true, venus = false, systemDriverSteamPath = false, xclipseRadv = true))
    }

    @Test
    fun skipsWhenVenusTakesPrecedence() {
        assertFalse(SessionService.usesFirefoxSoftwareRender(bridge = false, venus = true, systemDriverSteamPath = false, xclipseRadv = true))
    }

    @Test
    fun skipsForNonXclipseDriver() {
        assertFalse(SessionService.usesFirefoxSoftwareRender(bridge = false, venus = false, systemDriverSteamPath = false, xclipseRadv = false))
    }
}
