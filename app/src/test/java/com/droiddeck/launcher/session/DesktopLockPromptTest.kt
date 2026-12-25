package com.droiddeck.launcher.session

import android.content.Intent
import android.os.Bundle
import android.os.Looper
import com.droiddeck.launcher.FrontEndActivity
import com.droiddeck.launcher.SessionActivity
import com.droiddeck.launcher.input.SecondScreenMode
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
@LooperMode(LooperMode.Mode.PAUSED)
class DesktopLockPromptTest {
    private val request = DesktopLock.Handoff(SessionService.MODE_STEAM, "desktop", "steam://open/main", "source")

    @Test fun submittedHandoffSurvivesStopAndRecreationWithoutSavingPin() {
        val activity = launcher()
        call(activity, "askHandoff", request)
        submit(activity, "2468")
        assertEquals(request, pending(activity))
        val state = Bundle()
        call(activity, "saveLauncherState", state)
        assertFalse(state.keySet().any { state.get(it)?.toString()?.contains("2468") == true })
        call(activity, "stopPinPrompt")
        awaitWork()
        assertNull(prompt(activity))
        assertEquals(request, pending(activity))
        val restored = launcher()
        call(restored, "restorePendingUnlock", state)
        assertEquals(request, pending(restored))
        assertNotNull(prompt(restored))
        submit(restored, "0000")
        awaitWork()
        assertNull(pending(restored))
    }

    @Test fun stoppedPromptIsRearmedAndCancellationClearsHandoff() {
        val activity = launcher()
        call(activity, "askHandoff", request)
        val original = prompt(activity)
        call(activity, "stopPinPrompt")
        assertNull(prompt(activity))
        call(activity, "resumePinPrompt")
        assertNotNull(prompt(activity))
        assertNotSame(original, prompt(activity))
        val ask = prompt(activity)!!
        call(activity, "setPinAsk", null)
        (call(ask, "getOnCancel") as Function0<*>).invoke()
        assertNull(pending(activity))
        call(activity, "resumePinPrompt")
        assertNull(prompt(activity))
    }

    @Test fun replacementDiscardsQueuedApprovalAndAcceptsNewHandoff() {
        val activity = launcher()
        call(activity, "askHandoff", request)
        submit(activity, "2468")
        call(activity, "supersedeUncommittedLaunch")
        assertNull(prompt(activity))
        assertNull(pending(activity))
        val replacement = request.copy(source = "replacement")
        call(activity, "askHandoff", replacement)
        val ask = prompt(activity)
        awaitWork()
        assertSame(ask, prompt(activity))
        assertEquals(replacement, pending(activity))
        assertTrue(DesktopLock.matches(activity, "2468"))
    }

    @Test fun ordinaryApprovalCannotRunAfterStopOrReplacement() {
        for (event in listOf("stopPinPrompt", "supersedeUncommittedLaunch")) {
            val activity = launcher()
            var launches = 0
            call(activity, "whenUnlocked", { launches++ })
            submit(activity, "2468")
            call(activity, event)
            awaitWork()
            assertEquals(0, launches)
            assertNull(prompt(activity))
            assertNull(pending(activity))
        }
    }

    @Test fun ordinaryApprovalStillRunsAndSettingsAreUnchanged() {
        val activity = launcher()
        var launches = 0
        call(activity, "whenUnlocked", { launches++ })
        submit(activity, "2468")
        awaitWork()
        assertEquals(1, launches)
        assertTrue(DesktopLock.enabled(activity))
        assertTrue(DesktopLock.matches(activity, "2468"))
        call(activity, "supersedeUncommittedLaunch")
        assertEquals(1, launches)
    }

    @Test
    @Config(shadows = [com.droiddeck.launcher.input.SessionInputPointerTest.WriterShadow::class])
    fun lockedDesktopResolvesBeforeStorageWithoutChangingSavedPanel() {
        val previousMode = SessionState.secondScreenMode
        SessionState.secondScreenMode = SecondScreenMode.DESKTOP
        val activity = Robolectric.buildActivity(SessionActivity::class.java).get()
        DesktopLock.set(activity, "2468")
        SessionPrefs.setSecondScreenPanel(activity, false, SecondScreenMode.DESKTOP.id)
        try {
            call(activity, "refreshAvailablePanel")
            assertEquals(SecondScreenMode.KEYBOARD_TRACKPAD, SessionState.secondScreenMode)
            assertEquals(SecondScreenMode.KEYBOARD_TRACKPAD, call(activity, "getSecondScreenMode"))
            call(activity, "panelMode", SecondScreenMode.DESKTOP)
            assertEquals(SecondScreenMode.KEYBOARD_TRACKPAD, SessionState.secondScreenMode)
        } finally {
            SessionState.secondScreenMode = previousMode
        }
        assertEquals(SecondScreenMode.KEYBOARD_TRACKPAD, call(activity, "availablePanel", SecondScreenMode.DESKTOP))
        for (mode in SecondScreenMode.entries.filter { it != SecondScreenMode.DESKTOP }) {
            assertEquals(mode, call(activity, "availablePanel", mode))
        }
        assertEquals(SecondScreenMode.DESKTOP.id, SessionPrefs.secondScreenPanel(activity, false))
        assertTrue(DesktopLock.clear(activity, "2468"))
        assertEquals(SecondScreenMode.DESKTOP.id, SessionPrefs.secondScreenPanel(activity, false))
    }

    @Test fun newerLaunchDiscardsApprovalStillBeingVerified() {
        val activity = launcher()
        var launches = 0
        call(activity, "whenUnlocked", { launches++ })
        submit(activity, "2468")
        call(activity, "beginUiLaunch")
        awaitWork()
        assertEquals(0, launches)
        call(activity, "askHandoff", request)
        submit(activity, "2468")
        call(activity, "beginUiLaunch")
        awaitWork()
        assertNull(pending(activity))
    }

    @Test fun approvedActionMayItselfBeginALaunchAndReplacesEarlierOnes() {
        val activity = launcher()
        val earlier = call(activity, "beginUiLaunch")
        var launches = 0
        call(activity, "whenUnlocked", { call(activity, "beginUiLaunch"); launches++ })
        assertFalse(isCurrent(activity, earlier))
        submit(activity, "2468")
        awaitWork()
        assertEquals(1, launches)
    }

    @Test fun handoffNotIssuedByTheRunningSessionIsIgnored() {
        val activity = launcher()
        val running = SessionState.running
        val instance = SessionState.instanceId
        SessionState.running = true
        SessionState.instanceId = "issued"
        try {
            for (source in listOf(null, "forged")) {
                call(activity, "acceptHandoff", request.copy(source = source).put(Intent()))
                assertNull(prompt(activity))
            }
            call(activity, "acceptHandoff", request.copy(source = "issued").put(Intent()))
            assertNotNull(prompt(activity))
        } finally {
            SessionState.running = running
            SessionState.instanceId = instance
        }
    }

    @Test fun refusedSuccessorKeepsTheRunningSession() {
        val activity = launcher()
        val running = SessionState.running
        val instance = SessionState.instanceId
        SessionState.running = true
        SessionState.instanceId = "source"
        val app = shadowOf(RuntimeEnvironment.getApplication())
        app.clearStartedServices()
        try {
            SessionState.installing = "package"
            call(activity, "askHandoff", request)
            submit(activity, "2468")
            awaitWork()
            assertNull(app.nextStartedService)
            SessionState.installing = null
            call(activity, "askHandoff", request)
            submit(activity, "2468")
            awaitWork()
            assertEquals(SessionService.ACTION_STOP, app.nextStartedService?.action)
        } finally {
            SessionState.installing = null
            SessionState.running = running
            SessionState.instanceId = instance
        }
    }

    @Test fun toggleResyncsWhenTheWriteOutlivesItsPrompt() {
        val activity = launcher()
        assertTrue(DesktopLock.clear(activity, "2468"))
        call(activity, "toggleDesktopLock", true)
        submit(activity, "2468")
        submit(activity, "2468")
        call(activity, "stopPinPrompt")
        awaitWork()
        assertEquals(true, call(activity, "getDesktopLock"))
    }

    @Test fun recoveryOfAGatedLaunchAsksForThePinOnce() {
        val activity = launcher()
        DesktopLock.recover(Intent().putExtra(SessionService.EXTRA_MODE, SessionService.MODE_DESKTOP))
        call(activity, "readRecovery")
        assertNotNull(prompt(activity))
        assertNull(DesktopLock.takeRecovery())
        assertTrue(DesktopLock.gated(Intent().putExtra(DesktopLock.EXTRA_GATED, true)))
        assertFalse(DesktopLock.gated(Intent().putExtra(SessionService.EXTRA_MODE, SessionService.MODE_RUN)))
    }

    @Test
    @Config(shadows = [com.droiddeck.launcher.input.SessionInputPointerTest.WriterShadow::class])
    fun enablingTheLockRefreshesAnOpenDesktopPanel() {
        val previousMode = SessionState.secondScreenMode
        SessionState.secondScreenMode = SecondScreenMode.DESKTOP
        val activity = Robolectric.buildActivity(SessionActivity::class.java).get()
        @Suppress("UNCHECKED_CAST")
        val listener = SessionActivity::class.java.getDeclaredField("desktopLockChanged")
            .apply { isAccessible = true }.get(activity) as () -> Unit
        DesktopLock.addListener(listener)
        try {
            DesktopLock.set(activity, "2468")
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(SecondScreenMode.KEYBOARD_TRACKPAD, SessionState.secondScreenMode)
        } finally {
            DesktopLock.removeListener(listener)
            SessionState.secondScreenMode = previousMode
        }
    }

    @Test
    @Config(shadows = [com.droiddeck.launcher.input.SessionInputPointerTest.WriterShadow::class])
    fun retryOfALockedDesktopGoesBackThroughTheLauncher() {
        val app = shadowOf(RuntimeEnvironment.getApplication())
        for ((mode, gated) in listOf(SessionService.MODE_DESKTOP to true, SessionService.MODE_STEAM to false)) {
            val activity = Robolectric.buildActivity(SessionActivity::class.java,
                Intent().putExtra(SessionService.EXTRA_MODE, mode)).get()
            DesktopLock.set(activity, "2468")
            app.clearNextStartedActivities()
            call(activity, "retrySession")
            val started = app.nextStartedActivity.component?.className
            assertEquals(if (gated) FrontEndActivity::class.java.name else null,
                started.takeIf { it == FrontEndActivity::class.java.name })
            assertEquals(gated, DesktopLock.takeRecovery() != null)
        }
    }

    private fun isCurrent(activity: FrontEndActivity, ticket: Any?): Boolean {
        val coordinator = FrontEndActivity::class.java.getDeclaredField("launchCoordinator").apply { isAccessible = true }.get(activity)
        return call(coordinator!!, "isCurrent", ticket) as Boolean
    }

    private fun launcher(): FrontEndActivity = Robolectric.buildActivity(FrontEndActivity::class.java).get().also {
        DesktopLock.set(it, "2468")
    }

    private fun pending(activity: FrontEndActivity): Any? =
        FrontEndActivity::class.java.getDeclaredField("pendingUnlock").apply { isAccessible = true }.get(activity)

    private fun prompt(activity: FrontEndActivity) = call(activity, "getPinAsk")

    private fun submit(activity: FrontEndActivity, pin: String) {
        val ask = prompt(activity)!!
        call(activity, "setPinAsk", null)
        @Suppress("UNCHECKED_CAST")
        (call(ask, "getOnPin") as (String) -> Unit)(pin)
    }

    private fun call(target: Any, name: String, vararg args: Any?): Any? =
        target.javaClass.declaredMethods.single { it.name == name && it.parameterCount == args.size }
            .apply { isAccessible = true }.invoke(target, *args)

    private fun awaitWork() {
        Thread.getAllStackTraces().keys.filter { it.name == "desktop-pin" }.forEach {
            it.join(5_000)
            assertFalse("PIN verification did not finish", it.isAlive)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }
}
