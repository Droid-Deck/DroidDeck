package com.droiddeck.launcher.session

import android.content.Intent
import android.os.Looper
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.savedstate.SavedStateRegistryController
import com.droiddeck.launcher.FrontEndActivity
import com.droiddeck.launcher.R
import com.droiddeck.launcher.core.SteamIntegration
import com.droiddeck.launcher.frontend.Library
import com.droiddeck.launcher.runtime.LinuxRuntime
import java.io.File
import java.time.Duration
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowToast
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
@LooperMode(LooperMode.Mode.PAUSED)
class SessionClosingLaunchTest {
    private val work = ArrayDeque<Runnable>()
    private val executor = object : AbstractExecutorService() {
        override fun execute(command: Runnable) { work.addLast(command) }
        override fun shutdown() {}
        override fun shutdownNow(): MutableList<Runnable> = mutableListOf()
        override fun isShutdown() = false
        override fun isTerminated() = false
        override fun awaitTermination(timeout: Long, unit: TimeUnit) = false
    }

    @Before fun setUp() {
        SessionState.running = true
        SessionState.phase = SessionPhase.READY
        SessionState.mode = SessionService.MODE_STEAM
        SessionState.gameId = "42"
        ShadowToast.reset()
    }

    @After fun tearDown() {
        SessionState.running = false
        SessionState.stopRequested = false
        SessionState.snapshotsOn = false
        SessionState.gameLaunchPending = false
        SessionState.closeEndedScreen = null
        SessionState.suspended = false
        SessionState.phase = SessionPhase.IDLE
        SessionState.gameId = null
        work.clear()
    }

    private fun service(): SessionService = Robolectric.buildService(SessionService::class.java).get().also {
        ReflectionHelpers.setField(it, "suspendPolicy", SessionPrefs.SUSPEND_AUTO)
        ReflectionHelpers.setField(it, "nativeSleepReady", true)
        ReflectionHelpers.setField(it, "suspendController", SessionSuspendController(
            sessionRoot = { -1 }, helperRoots = { emptyList() },
            suspendAudio = {}, resumeAudio = {}, executor = executor,
        ))
    }

    private fun returnAfterGame(service: SessionService) {
        ReflectionHelpers.callInstanceMethod<Void>(service, "returnAfterGame",
            ClassParameter.from(String::class.java, "42"),
            ClassParameter.from(Int::class.java, ReflectionHelpers.getField<Int>(service, "sessionGen")),
            ClassParameter.from(Int::class.java, ReflectionHelpers.getField<Int>(service, "gameExitWatchToken")),
            ClassParameter.from(Long::class.java, 0L))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3))
    }

    private fun stopFile(service: SessionService) =
        File(LinuxRuntime.sessionRoot(service).apply { mkdirs() }, "steam-stop").also { it.delete() }

    private fun screen(): FrontEndActivity = Robolectric.buildActivity(FrontEndActivity::class.java).get().also {
        ReflectionHelpers.getField<SavedStateRegistryController>(it, "mSavedStateRegistryController").performRestore(null)
        (it.lifecycle as LifecycleRegistry).currentState = Lifecycle.State.RESUMED
    }

    private fun play(activity: FrontEndActivity, appId: Int): Boolean {
        val ticket = ReflectionHelpers.callInstanceMethod<Any>(activity, "beginUiLaunch")
        return FrontEndActivity::class.java.declaredMethods.single { it.name == "startGame" }.apply { isAccessible = true }
            .invoke(activity, Library.SteamGame(appId, "Game $appId", null, ""), false, {}, ticket) as Boolean
    }

    private fun pass(seconds: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(seconds))

    private fun endSession() {
        SessionState.running = false
        SessionState.stopRequested = false
        SessionState.phase = SessionPhase.IDLE
    }

    @Test fun askingTheClientToExitMarksTheSessionAsClosing() {
        val service = service()
        val stop = stopFile(service)
        returnAfterGame(service)
        assertTrue(stop.exists())
        assertTrue(SessionState.closing)
    }

    @Test fun aLaunchOnItsWayKeepsTheSessionOpen() {
        val service = service()
        val stop = stopFile(service)
        SessionState.gameLaunchPending = true
        returnAfterGame(service)
        assertFalse(stop.exists())
        assertFalse(SessionState.closing)
    }

    @Test fun aSuspendedSessionIsResumedSoItCanClose() {
        val service = service()
        stopFile(service)
        SessionState.suspended = true
        returnAfterGame(service)
        assertTrue(SessionState.closing)
        assertTrue(SessionState.resuming)
        assertEquals(1, work.size)
    }

    @Test fun aClosingSessionIsNotSaved() {
        val service = service()
        stopFile(service)
        SessionState.snapshotsOn = true
        returnAfterGame(service)
        SessionSnapshots.pendingFrame = byteArrayOf(1)
        val answered = SessionState.snapshotSaves
        ReflectionHelpers.callInstanceMethod<Void>(service, "saveSnapshot")
        assertEquals(answered + 1, SessionState.snapshotSaves)
        assertNull(SessionSnapshots.pendingFrame)
        assertNotNull(SessionState.snapshotFailure)
        SessionState.snapshotFailure = null
        assertFalse(SessionState.savingSnapshot)
        assertFalse(ReflectionHelpers.getField(service, "snapshotSaving"))
    }

    @Test fun onlyASaveOfThisSessionHoldsItsClose() {
        val service = service()
        val stop = stopFile(service)
        val gen = ReflectionHelpers.getField<Int>(service, "sessionGen")
        ReflectionHelpers.setField(service, "snapshotSaving", true)
        ReflectionHelpers.setField(service, "savingGen", gen)
        returnAfterGame(service)
        assertFalse(stop.exists())
        ReflectionHelpers.setField(service, "savingGen", gen - 1)
        pass(3)
        assertTrue(stop.exists())
    }

    @Test fun aHiddenClosingSessionIsNotSuspended() {
        val service = service()
        ReflectionHelpers.setField(service, "activityVisible", false)
        SessionState.stopRequested = true
        ReflectionHelpers.callInstanceMethod<Void>(service, "updateSuspendPolicy")
        assertNull(ReflectionHelpers.getField<String>(service, "nativeSleepToken"))
        SessionState.stopRequested = false
        ReflectionHelpers.callInstanceMethod<Void>(service, "updateSuspendPolicy")
        assertNotNull(ReflectionHelpers.getField<String>(service, "nativeSleepToken"))
    }

    @Test fun aClosingSessionTakesNoLaunchAndAnOpenOneDoes() {
        val activity = screen()
        SessionState.stopRequested = true
        assertFalse(SessionService.launchGame(activity, "43"))
        assertFalse(SessionState.gameLaunchPending)
        SessionState.stopRequested = false
        assertTrue(SessionService.launchGame(activity, "43"))
        assertTrue(SessionState.gameLaunchPending)
    }

    @Test fun playWaitsForTheClosingSessionAndStartsOnce() {
        val activity = screen()
        SessionState.stopRequested = true
        assertTrue(play(activity, 42))
        assertTrue(play(activity, 43))
        pass(20)
        assertNull(shadowOf(activity).nextStartedActivity)
        endSession()
        pass(5)
        assertEquals("steam://rungameid/43", started(activity)?.getStringExtra(SessionService.EXTRA_STEAM_URL))
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test fun playWhileTheEndedSessionIsTornDownWaits() {
        val activity = screen()
        SessionState.running = false
        SessionState.stopRequested = false
        SessionState.phase = SessionPhase.STOPPING
        assertTrue(play(activity, 42))
        pass(5)
        assertNull(shadowOf(activity).nextStartedActivity)
        endSession()
        pass(1)
        assertEquals("steam://rungameid/42", started(activity)?.getStringExtra(SessionService.EXTRA_STEAM_URL))
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test fun playWaitsUntilTheEndedScreenIsGone() {
        val activity = screen()
        var closes = 0
        SessionState.stopRequested = true
        play(activity, 42)
        endSession()
        SessionState.closeEndedScreen = { closes++ }
        pass(2)
        assertTrue(closes > 0)
        assertNull(shadowOf(activity).nextStartedActivity)
        SessionState.closeEndedScreen = null
        pass(1)
        assertNotNull(started(activity))
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test fun playAfterTheEndClosesTheEndedScreenFirst() {
        val activity = screen()
        endSession()
        SessionState.closeEndedScreen = { SessionState.closeEndedScreen = null }
        assertTrue(play(activity, 42))
        assertNull(shadowOf(activity).nextStartedActivity)
        pass(1)
        assertEquals("steam://rungameid/42", started(activity)?.getStringExtra(SessionService.EXTRA_STEAM_URL))
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test fun aCancelledWaitStartsNothing() {
        val activity = screen()
        SessionState.stopRequested = true
        play(activity, 42)
        ReflectionHelpers.callInstanceMethod<Void>(activity, "clearUncommittedUiLaunch")
        endSession()
        pass(5)
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test fun aSessionThatNeverEndsShowsTheNormalFailure() {
        val activity = screen()
        SessionState.stopRequested = true
        play(activity, 42)
        pass(125)
        assertEquals(activity.getString(R.string.game_link_session_busy), ShadowToast.getTextOfLatestToast())
        endSession()
        pass(5)
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test fun anEndedScreenThatNeverClosesShowsTheNormalFailure() {
        val activity = screen()
        endSession()
        SessionState.closeEndedScreen = {}
        play(activity, 42)
        pass(125)
        assertEquals(activity.getString(R.string.game_link_session_busy), ShadowToast.getTextOfLatestToast())
        SessionState.closeEndedScreen = null
        pass(5)
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test fun anotherRequestReplacesTheWaitingLaunch() {
        val activity = screen()
        SessionState.stopRequested = true
        play(activity, 42)
        activity.intent = Intent(SteamIntegration.ACTION_SETUP)
        ReflectionHelpers.callInstanceMethod<Void>(activity, "supersedeUncommittedLaunch")
        endSession()
        pass(5)
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test fun bringingTheLauncherForwardKeepsTheWaitingLaunch() {
        val activity = screen()
        SessionState.stopRequested = true
        play(activity, 42)
        activity.intent = Intent(Intent.ACTION_MAIN)
        ReflectionHelpers.callInstanceMethod<Void>(activity, "supersedeUncommittedLaunch")
        endSession()
        pass(5)
        assertNotNull(started(activity))
    }

    @Test fun aLaunchCannotBeAcceptedWhileTheSessionDecidesToClose() {
        val activity = screen()
        val accepted = java.util.concurrent.atomic.AtomicReference<Boolean>()
        val launch = Thread { accepted.set(SessionService.launchGame(activity, "43")) }
        synchronized(SessionState.launchLock) {
            launch.start()
            while (launch.state != Thread.State.BLOCKED && launch.isAlive) Thread.yield()
            assertNull(accepted.get())
            SessionState.stopRequested = true
        }
        launch.join(5_000)
        assertEquals(false, accepted.get())
        assertFalse(SessionState.gameLaunchPending)
    }

    @Test fun aWaitingLaunchStaysBehindOtherApps() {
        val activity = screen()
        SessionState.stopRequested = true
        play(activity, 42)
        (activity.lifecycle as LifecycleRegistry).currentState = Lifecycle.State.CREATED
        endSession()
        pass(5)
        assertNull(shadowOf(activity).nextStartedActivity)
        (activity.lifecycle as LifecycleRegistry).currentState = Lifecycle.State.RESUMED
        pass(1)
        assertNotNull(started(activity))
    }

    @Test fun anOpenSessionStillTakesTheLaunchAtOnce() {
        val activity = screen()
        assertTrue(play(activity, 42))
        assertEquals(SessionService.ACTION_RESUME, started(activity)?.action)
        assertTrue(SessionState.gameLaunchPending)
    }

    private fun started(activity: FrontEndActivity): Intent? = shadowOf(activity).nextStartedActivity
}
