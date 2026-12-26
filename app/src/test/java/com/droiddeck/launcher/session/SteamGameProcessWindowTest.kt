package com.droiddeck.launcher.session

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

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
        assertSame(first, tracker.begin("3405340", 15_000, resume = resume))
        assertNull(SessionHealthRecorder.last(app, "3405340"))
        assertFalse(SteamGameProcess.alreadyRunning("3405340", "769", proc) { window })
        pid.delete()
        assertFalse(SteamGameProcess.alreadyRunning("3405340", "3405340", proc) { window })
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
