package com.droiddeck.launcher.session

import com.droiddeck.launcher.stores.battlenet.BattleNetClient
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BattleNetHandoverTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun abandonedRequestCannotTakeTheActiveGamesSamplesOrExit() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val tracker = SessionHealthRecorder.Tracker(app)
        val first = tracker.begin("41", 0)
        val proc = tmp.newFolder("proc")
        File(tmp.newFolder("proc", "100"), "cmdline").writeText("C:\\Games\\D2R.exe\u0000-uid\u0000osi\u0000")
        File(tmp.newFolder("proc", "101"), "cmdline").writeText("Battle.net.exe\u0000--exec=launch Fen\u0000")
        val requests = tmp.newFolder("requests")
        assertTrue(BattleNetClient.request(requests, listOf("launch", "Fen")))
        requests.listFiles()!!.single().delete()
        for (i in 1..4) first.sample(i * 5_000L, i * 100L, false, true, 0)
        BattleNetHandover.whenRunning("fenris", proc, attempts = 1) {
            tracker.begin("42", 21_000, previousRunning = true)
        }
        assertSame(first, tracker.current)
        assertEquals("41", SessionHealthRecorder.prefs(app).getString("active", null))
        for (i in 5..7) tracker.current!!.sample(i * 5_000L, i * 100L, false, true, 0)
        tracker.end(tracker.current, 0, false, 45_000)
        assertEquals(SessionHealthRecorder.Outcome.SLOW, SessionHealthRecorder.last(app, "41"))
        assertNull(SessionHealthRecorder.last(app, "42"))
    }

    @Test fun onlyTheMatchingGameProcessConfirmsAHandover() = runBlocking {
        val proc = tmp.newFolder("proc")
        val cmd = File(tmp.newFolder("proc", "222"), "cmdline")
        cmd.writeText("C:\\Games\\Diablo IV.exe\u0000-launch\u0000-UID\u0000fenris\u0000")
        val launched = mutableListOf<String>()
        BattleNetHandover.whenRunning("fenris", proc, attempts = 1) { launched += "fenris" }
        BattleNetHandover.whenRunning("fen", proc, attempts = 1) { launched += "fen" }
        cmd.writeText("C:\\Games\\Wow.exe\u0000-uid\u0000wowf\u0000")
        BattleNetHandover.whenRunning("wow_forever", proc, attempts = 1) { launched += "wow_forever" }
        assertEquals(listOf("fenris", "wow_forever"), launched)
    }
}
