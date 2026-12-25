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

    @Test fun setupIsInTheForegroundOnlyOnceTheServiceIs() {
        val hold = RuntimeInstallService.holdForPackage(context, "Setup")
        assertFalse("asking for the service is not enough", RuntimeInstallService.inForeground())
        val service = Robolectric.buildService(RuntimeInstallService::class.java, startedIntent()).create().startCommand(0, 1)
        assertTrue(RuntimeInstallService.inForeground())
        hold()
        until("service stops") { shadowOf(service.get()).isStoppedBySelf }
        assertFalse(RuntimeInstallService.inForeground())
        service.destroy()
    }

    @Test fun aRefusedStartDoesNotThrow() {
        val refusing = object : android.content.ContextWrapper(context) {
            override fun startForegroundService(service: Intent) = throw IllegalStateException("not allowed from the background")
        }
        RuntimeInstallService.start(refusing, LinuxRuntimeInstaller.Release("r1", "http://127.0.0.1:1/r1", "a".repeat(64), 1L))
        RuntimeInstallService.holdForPackage(refusing, "Setup")()
    }

    @Test fun aRefusedHoldIsCoveredOnceTheAppIsBack() {
        val refusing = object : android.content.ContextWrapper(context) {
            override fun startForegroundService(service: Intent) = throw IllegalStateException("not allowed from the background")
        }
        val hold = RuntimeInstallService.holdForPackage(refusing, "Setup")
        assertEquals(null, shadowOf(context).nextStartedService)
        RuntimeInstallService.cover(context)
        val service = Robolectric.buildService(RuntimeInstallService::class.java, startedIntent()).create().startCommand(0, 1)
        assertTrue(RuntimeInstallService.inForeground())
        RuntimeInstallService.cover(context)
        assertEquals("a covered hold asks for nothing", null, shadowOf(context).nextStartedService)
        hold()
        until("service stops") { shadowOf(service.get()).isStoppedBySelf }
        RuntimeInstallService.cover(context)
        assertEquals(null, shadowOf(context).nextStartedService)
        service.destroy()
    }

    @Test fun aHoldThatOnlyWaitsLetsThePhoneSleep() {
        val hold = RuntimeInstallService.holdForPackage(context, "Setup")
        val service = Robolectric.buildService(RuntimeInstallService::class.java, startedIntent()).create().startCommand(0, 1)
        until("awake") { ShadowPowerManager.getLatestWakeLock()?.isHeld == true }
        val lock = ShadowPowerManager.getLatestWakeLock()
        RuntimeInstallService.packageIdle(true)
        assertFalse(lock.isHeld)
        Thread.sleep(700)
        assertFalse(ShadowPowerManager.getLatestWakeLock().isHeld)
        assertTrue("still able to start work", RuntimeInstallService.inForeground())
        RuntimeInstallService.packageIdle(false)
        assertTrue(ShadowPowerManager.getLatestWakeLock().isHeld)
        val other = RuntimeInstallService.holdForPackage(context, "Desktop")
        RuntimeInstallService.packageIdle(true)
        assertTrue("another install keeps the phone awake", ShadowPowerManager.getLatestWakeLock().isHeld)
        other()
        hold()
        until("service stops") { shadowOf(service.get()).isStoppedBySelf }
        assertFalse(ShadowPowerManager.getLatestWakeLock().isHeld)
        service.destroy()
    }

    @Test fun aStrayStartLeavesRunningWorkAlone() {
        val hold = RuntimeInstallService.holdForPackage(context, "Setup")
        val service = Robolectric.buildService(RuntimeInstallService::class.java, startedIntent()).create().startCommand(0, 1)
        service.get().onStartCommand(Intent(), 0, 2)
        assertFalse(shadowOf(service.get()).isStoppedBySelf)
        hold()
        until("service stops") { shadowOf(service.get()).isStoppedBySelf }
        service.destroy()
    }
}
