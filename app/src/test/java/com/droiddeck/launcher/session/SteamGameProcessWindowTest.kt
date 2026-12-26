package com.droiddeck.launcher.session

import android.content.Intent
import com.droiddeck.launcher.agent.AgentGuest
import com.droiddeck.launcher.gpu.ScreenEffects
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
class SteamGameProcessWindowTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun focus(vararg windows: Triple<Long, Long, Long>) = JSONObject().put("focusableWindows", JSONArray().apply {
        windows.forEach { (window, appId, pid) -> put(JSONObject().put("window", window).put("appId", appId).put("pid", pid)) }
    })

    @Test fun aGameWindowWhoseProcessRunsIsTheGame() {
        val proc = tmp.newFolder("proc")
        proc.resolve("28857").mkdir()
        assertTrue(SteamGameProcess.windowOpen("3405340", focus(Triple(4194305L, 769L, 9000L), Triple(6291457L, 3405340L, 28857L)), proc))
    }

    @Test fun sameGameWithOnlyALiveWindowResumesWithoutRestartingItsRecorder() {
        val proc = tmp.newFolder("proc")
        val pid = proc.resolve("28857").apply { mkdir() }
        val window = focus(Triple(6291457L, 3405340L, 28857L))
        val app = RuntimeEnvironment.getApplication()
        val tracker = SessionHealthRecorder.Tracker(app)
        val first = tracker.begin("3405340", 0)
        assertFalse(SteamGameProcess.running("3405340", proc))
        val resume = SteamGameProcess.alreadyRunning("3405340", "3405340", proc) { window }
        assertTrue(resume)
        assertSame(first, tracker.reattach("3405340", token = 2))
        assertNull(SessionHealthRecorder.last(app, "3405340"))
        assertFalse(SteamGameProcess.alreadyRunning("3405340", "769", proc) { window })
        pid.delete()
        assertFalse(SteamGameProcess.alreadyRunning("3405340", "3405340", proc) { window })
    }

    @Implements(ScreenEffects::class, isInAndroidSdk = false)
    class EffectsShadow {
        @Implementation fun push(upscaler: Int) = Unit
    }

    @Config(sdk = [33], shadows = [EffectsShadow::class])
    @Test fun returningToLiveWindowWhileAnotherGameIsPendingKeepsSamplesAndWatchOwnership() {
        val service = Robolectric.buildService(SessionService::class.java).get()
        val tracker = ReflectionHelpers.getField<SessionHealthRecorder.Tracker>(service, "health")
        val first = tracker.begin("3405340", 0, token = 0)
        val pid = File("/proc/self").canonicalFile.name.toLong()
        val window = focus(Triple(6291457L, 3405340L, pid))
        File(AgentGuest.dir(service).apply { mkdirs() }, "focus.json").writeText(window.toString())
        fun request(id: String) {
            val intent = Intent(SessionService.ACTION_LAUNCH_GAME).putExtra(SessionService.EXTRA_GAME_ID, id)
            service.onStartCommand(intent, 0, 1)
        }
        SessionState.mode = SessionService.MODE_STEAM
        SessionState.running = true
        SessionState.gameId = "3405340"
        try {
            for (i in 1..4) first.sample(i * 5_000L, i * 100L, false, true, 0)
            request("769")
            assertEquals("769", SessionState.gameId)
            assertEquals("769", ReflectionHelpers.getField<String>(service, "pendingSteamGameId"))
            assertEquals(SteamGameProcess.LaunchAction.RESTORE, SteamGameProcess.launchAction(
                "3405340", SessionState.gameId, tracker.current?.scope, queued = false,
            ) { window })
            request("3405340")
            assertEquals("3405340", SessionState.gameId)
            assertNull(ReflectionHelpers.getField<String?>(service, "pendingSteamGameId"))
            assertSame(first, tracker.current)
            assertFalse(tracker.watching(first, 0))
            assertTrue(tracker.watching(first, ReflectionHelpers.getField(service, "gameExitWatchToken")))
            assertNull(SessionHealthRecorder.last(service, "3405340"))
            for (i in 5..7) tracker.current!!.sample(i * 5_000L, i * 100L, false, true, 0)
            tracker.end(first, null, false, 40_000)
            assertEquals(SessionHealthRecorder.Outcome.SLOW, SessionHealthRecorder.last(service, "3405340"))
        } finally {
            SessionState.running = false
            SessionState.gameId = null
            tracker.end(tracker.current, null, true, 40_000)
        }
    }

    @Test fun aWindowLeftInTheSnapshotAfterItsProcessEndedIsNot() {
        val proc = tmp.newFolder("proc")
        assertFalse(SteamGameProcess.windowOpen("3405340", focus(Triple(6291457L, 3405340L, 28857L)), proc))
    }

    @Test fun anotherAppsWindowOrAWindowWithoutAProcessIsNot() {
        val proc = tmp.newFolder("proc")
        proc.resolve("9000").mkdir()
        assertFalse(SteamGameProcess.windowOpen("3405340", focus(Triple(4194305L, 769L, 9000L)), proc))
        assertFalse(SteamGameProcess.windowOpen("3405340", focus(Triple(6291457L, 3405340L, 0L)), proc))
        assertFalse(SteamGameProcess.windowOpen("3405340", null, proc))
        assertFalse(SteamGameProcess.windowOpen("3405340", JSONObject(), proc))
        assertFalse(SteamGameProcess.windowOpen("", focus(Triple(6291457L, 0L, 9000L)), proc))
    }

    @Test fun aShortcutGameIdMatchesItsSteamAppIdWindow() {
        val proc = tmp.newFolder("proc")
        proc.resolve("28857").mkdir()
        val cgameId = ((976310L shl 32) or 0x02000000L).toString()
        assertTrue(SteamGameProcess.windowOpen(cgameId, focus(Triple(6291457L, 976310L, 28857L)), proc))
    }
}
