package com.droiddeck.launcher.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE, application = android.app.Application::class)
class SteamClientPrefetchTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun theGuestCanLookUpHostsBeforeTheFirstSession() {
        val root = folder.newFolder("root").apply { resolve("etc").mkdirs() }
        SteamClientPrefetch.connect(RuntimeEnvironment.getApplication(), root)
        assertEquals(com.droiddeck.launcher.runtime.LinuxNetworkLinkComponent.GUEST_RESOLVER, root.resolve("etc/resolv.conf").readText())
        assertTrue(root.resolve("etc/droiddeck-net").isFile)
        assertFalse("nearby networks are for sessions only", root.resolve("etc/droiddeck-network.json").exists())
    }

    @Test fun readsPercentAndTotalFromTheInstallersStepLine() {
        val line = "== STEP 14:21:07 downloading Steam: bins_linuxarm64.zip (2/5), 120 of 480 MB"
        assertEquals(25 to 480, SteamClientPrefetch.parse(line))
    }

    @Test fun aRetryNoteDoesNotChangeTheReading() {
        val line = "== STEP 14:21:07 downloading Steam: x.zip (1/3), 10 of 40 MB - retrying in 5s"
        assertEquals(25 to 40, SteamClientPrefetch.parse(line))
    }

    @Test fun otherLinesAreIgnored() {
        assertNull(SteamClientPrefetch.parse("== STEP 14:21:07 the Steam client now follows steamdeck_stable"))
        assertNull(SteamClientPrefetch.parse("downloading Steam: x (1/1), 5 of 0 MB"))
    }
}
