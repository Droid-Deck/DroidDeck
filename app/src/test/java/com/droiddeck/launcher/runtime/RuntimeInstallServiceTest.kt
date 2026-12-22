package com.droiddeck.launcher.runtime

import android.app.Application
import android.content.Intent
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
import org.robolectric.shadows.ShadowPowerManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE, application = Application::class)
class RuntimeInstallServiceTest {
    private val context get() = RuntimeEnvironment.getApplication()

    private fun until(what: String, check: () -> Boolean) {
        val end = System.nanoTime() + 5_000_000_000L
        while (!check()) {
            assertTrue(what, System.nanoTime() < end)
            Thread.sleep(20)
        }
    }

    private fun startedIntent(): Intent = shadowOf(context).nextStartedService

    @Test fun theLastWorkEndsTheServiceAndTheWakeLock() {
        val first = RuntimeInstallService.holdForPackage(context, "Setup")
        val service = Robolectric.buildService(RuntimeInstallService::class.java, startedIntent()).create().startCommand(0, 1)
        val shadow = shadowOf(service.get())
        until("wake lock") { ShadowPowerManager.getLatestWakeLock()?.isHeld == true }

        val second = RuntimeInstallService.holdForPackage(context, "Setup")
        assertEquals("a running service is joined, not started again", null, shadowOf(context).nextStartedService)
        first()
        Thread.sleep(800)
        assertFalse(shadow.isStoppedBySelf)
        assertFalse(shadow.isForegroundStopped)

        second()
        until("service stops") { shadow.isStoppedBySelf }
        assertTrue(shadow.isForegroundStopped)
        assertFalse(ShadowPowerManager.getLatestWakeLock().isHeld)
        service.destroy()
    }

    @Test fun aNewHoldAfterTheEndStartsTheServiceAgain() {
        RuntimeInstallService.holdForPackage(context, "Setup")()
        shadowOf(context).nextStartedService
        val again = RuntimeInstallService.holdForPackage(context, "Setup")
        assertTrue(shadowOf(context).nextStartedService != null)
        again()
    }
}
