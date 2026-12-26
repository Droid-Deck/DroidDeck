package com.droiddeck.launcher.core

import android.app.Application
import android.content.Intent
import android.net.nsd.NsdServiceInfo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WirelessAdbPairingServiceTest {
    @After
    fun tearDown() {
        WirelessAdbPairingService.cancel(RuntimeEnvironment.getApplication())
    }

    @Test
    fun oldServiceDestroyDoesNotResetNewPairingSession() {
        val app = RuntimeEnvironment.getApplication()
        val first = Robolectric.buildService(WirelessAdbPairingService::class.java, Intent(app, WirelessAdbPairingService::class.java))
            .create()
            .startCommand(0, 1)

        assertEquals(WirelessAdbPairingService.Stage.Waiting, WirelessAdbPairingService.stage.value)

        // A new pairing attempt starts before Android finishes destroying the previous instance.
        WirelessAdbPairingService.start(app, enableLimit = false)
        first.destroy()

        assertEquals(WirelessAdbPairingService.Stage.Waiting, WirelessAdbPairingService.stage.value)
    }

    @Test
    fun activeServiceDestroyResetsStageToIdle() {
        val app = RuntimeEnvironment.getApplication()
        val service = Robolectric.buildService(WirelessAdbPairingService::class.java, Intent(app, WirelessAdbPairingService::class.java))
            .create()
            .startCommand(0, 1)

        assertEquals(WirelessAdbPairingService.Stage.Waiting, WirelessAdbPairingService.stage.value)
        service.destroy()

        assertEquals(WirelessAdbPairingService.Stage.Idle, WirelessAdbPairingService.stage.value)
    }

    @Test
    fun serialResolverQueuesConcurrentDiscoveriesAndAdvancesOnFailure() {
        val started = mutableListOf<String>()
        val completions = mutableListOf<() -> Unit>()
        val resolver = WirelessAdbPairingService.SerialServiceResolver(isActive = { true }) { info, complete ->
            started += info.serviceName
            if (info.serviceName == "throwing") throw IllegalStateException("resolve threw")
            completions += complete
        }

        resolver.enqueue(service("stale"))
        resolver.enqueue(service("throwing"))
        resolver.enqueue(service("fresh"))
        resolver.enqueue(service("fresh"))

        assertEquals(listOf("stale"), started)

        completions.removeFirst().invoke()

        assertEquals(listOf("stale", "throwing", "fresh"), started)
        completions.removeFirst().invoke()

        resolver.enqueue(service("fresh"))
        assertEquals(listOf("stale", "throwing", "fresh", "fresh"), started)
    }

    @Test
    fun pairAgainPreservesExistingProcessLimitSetting() {
        val app = RuntimeEnvironment.getApplication()
        WirelessAdbPairingService.start(app, enableLimit = null)
        val repairIntent = shadowOf(app).nextStartedService
        assertFalse(repairIntent.getBooleanExtra(WirelessAdbPairingService.EXTRA_APPLY_LIMIT, true))

        WirelessAdbPairingService.start(app, enableLimit = false)
        val applyIntent = shadowOf(app).nextStartedService
        assertTrue(applyIntent.getBooleanExtra(WirelessAdbPairingService.EXTRA_APPLY_LIMIT, false))
    }

    private fun service(name: String) = NsdServiceInfo().apply { serviceName = name }
}
