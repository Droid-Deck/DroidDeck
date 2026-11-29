package com.droiddeck.launcher.session

import com.droiddeck.launcher.gpu.SteamVr
import org.junit.Assert.assertEquals
import org.junit.Test

class QuestSteamVrLaunchTest {
    @Test fun aLibraryRequestOpensTheImmersiveViewOnlyWhenSteamVrIsInstalled() {
        assertEquals(
            setOf(SteamVr.Status.READY, SteamVr.Status.RUNNING),
            SteamVr.Status.values().filter { QuestSteamVrLaunch.opensDirectly(it) }.toSet(),
        )
        assertEquals(false, QuestSteamVrLaunch.opensDirectly(null))
    }

    @Test fun aRequestThatHasToInstallSteamVrGoesThroughTheAutomaticInstallThenStart() {
        assertEquals("install", SteamVr.autoAction(SteamVr.Status.NOT_INSTALLED, requested = true, loading = false,
            steamSession = true, startTried = false, installTried = false))
        assertEquals(null, SteamVr.autoAction(SteamVr.Status.INSTALLING, requested = true, loading = false,
            steamSession = true, startTried = false, installTried = true))
        assertEquals("start", SteamVr.autoAction(SteamVr.Status.READY, requested = true, loading = false,
            steamSession = true, startTried = false, installTried = true))
    }
}
