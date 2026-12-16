package com.droiddeck.launcher.gpu

import android.content.Context
import com.droiddeck.launcher.session.SessionPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class AutoDriverTrialTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val proven = AutoDriverTrial.GAME_PROVEN_MS

    @Before fun reset() {
        context.getSharedPreferences("session", Context.MODE_PRIVATE).edit().clear().commit()
        AutoDriverTrial.reset(context)
        SessionPrefs.setAndroidDriver(context, "new-display")
        SessionPrefs.setLinuxDriver(context, "new-linux")
        SessionPrefs.setGpuAutoInstalled(context, setOf("old-display", "old-linux", "new-display", "new-linux"))
        AutoDriverTrial.begin(context, "banner@r5", "Banners r5", "new-display", "new-linux", "old-display", "old-linux")
    }

    private fun session() = AutoDriverTrial.sessionStarting(context, "new-display", "new-linux")

    private val gone = AutoDriverTrial.GAME_GONE_MS

    private fun ended(shown: Boolean = false) = AutoDriverTrial.sessionEnded(context, shown)

    private fun gameCrashes() {
        assertTrue(AutoDriverTrial.observe(0, running = true, shown = true))
        assertTrue(AutoDriverTrial.observe(2_000, running = false, shown = false))
        assertTrue(AutoDriverTrial.observe(2_000 + gone, running = false, shown = false))
    }

    @Test fun aGameThatKeepsRunningKeepsTheNewDriversAndDropsTheOldOnes() {
        session()
        AutoDriverTrial.observe(0, running = true, shown = true)
        assertFalse(AutoDriverTrial.observe(proven, running = true, shown = true))
        assertNull(AutoDriverTrial.current(context))
        assertEquals(setOf("new-display", "new-linux"), SessionPrefs.gpuAutoInstalled(context))
        assertEquals("new-linux", SessionPrefs.linuxDriver(context))
    }

    @Test fun aKeptDriverNeverRollsBackLater() {
        session()
        AutoDriverTrial.observe(0, running = true, shown = true)
        AutoDriverTrial.observe(proven, running = true, shown = true)
        repeat(2) {
            session()
            assertFalse(AutoDriverTrial.observe(0, running = true, shown = true))
            ended()
        }
        assertNull(AutoDriverTrial.rollbackDue(context))
        assertEquals("new-linux", SessionPrefs.linuxDriver(context))
    }

    @Test fun sessionsThatNeverLaunchAGameDoNotCount() {
        repeat(3) {
            AutoDriverTrial.displayStarting(context, "new-display")
            session()
            AutoDriverTrial.observe(0, running = false, shown = false)
            ended()
        }
        assertNull(AutoDriverTrial.rollbackDue(context))
        assertEquals("banner@r5", AutoDriverTrial.current(context)?.release)
    }

    @Test fun twoGamesThatDieAtStartRollBackAndMarkTheReleaseBad() {
        session()
        gameCrashes()
        assertNull(AutoDriverTrial.rollbackDue(context))
        gameCrashes()
        val trial = AutoDriverTrial.rollbackDue(context)!!
        AutoDriverTrial.rollBack(context, trial)
        assertEquals("old-display", SessionPrefs.androidDriver(context))
        assertEquals("old-linux", SessionPrefs.linuxDriver(context))
        assertEquals(setOf("old-display", "old-linux"), SessionPrefs.gpuAutoInstalled(context))
        assertTrue("banner@r5" in AutoDriverTrial.bad(context))
        assertNull(AutoDriverTrial.current(context))
    }

    @Test fun aGameWhoseWindowNeverStaysUpCountsWhenTheSessionEnds() {
        session()
        AutoDriverTrial.observe(0, running = true, shown = false)
        AutoDriverTrial.observe(proven * 2, running = true, shown = false)
        ended()
        assertEquals(1, AutoDriverTrial.current(context)?.failed)
    }

    @Test fun aGameShownTooBrieflyIsNotProven() {
        session()
        AutoDriverTrial.observe(0, running = true, shown = true)
        assertTrue(AutoDriverTrial.observe(proven - 1, running = true, shown = true))
        assertEquals("banner@r5", AutoDriverTrial.current(context)?.release)
    }

    @Test fun rollingBackKeepsADriverTheUserSelectedSince() {
        SessionPrefs.setGpuAutoInstalled(context, setOf("old-display", "old-linux", "new-display", "new-linux", "chosen-linux"))
        SessionPrefs.setLinuxDriver(context, "chosen-linux")
        AutoDriverTrial.rollBack(context, AutoDriverTrial.current(context)!!)
        assertEquals("chosen-linux", SessionPrefs.linuxDriver(context))
        assertTrue("chosen-linux" in SessionPrefs.gpuAutoInstalled(context))
    }

    @Test fun gamesOnOtherDriversDoNotCountTowardsTheTrial() {
        AutoDriverTrial.sessionStarting(context, "old-display", "new-linux")
        AutoDriverTrial.observe(0, running = true, shown = true)
        AutoDriverTrial.observe(2_000 + gone, running = false, shown = false)
        ended()
        assertEquals(0, AutoDriverTrial.current(context)?.failed)
    }

    @Test fun displayDriverCrashesThatKillTheAppStillCount() {
        AutoDriverTrial.displayStarting(context, "new-display")
        assertNull(AutoDriverTrial.rollbackDue(context))
        AutoDriverTrial.displayStarting(context, "new-display")
        assertEquals(2, AutoDriverTrial.rollbackDue(context)?.failed)
    }

    @Test fun aDisplayThatShowsAFrameOrEndsCleanlyIsNotCounted() {
        AutoDriverTrial.displayStarting(context, "new-display")
        session()
        AutoDriverTrial.sessionReady()
        assertEquals(0, AutoDriverTrial.current(context)?.failed)
        AutoDriverTrial.displayStarting(context, "new-display")
        session()
        ended()
        assertEquals(0, AutoDriverTrial.current(context)?.failed)
    }

    @Test fun anEarlierAppCrashStaysCountedAfterACleanSession() {
        AutoDriverTrial.displayStarting(context, "new-display")
        AutoDriverTrial.displayStarting(context, "new-display")
        session()
        AutoDriverTrial.sessionReady()
        assertEquals(1, AutoDriverTrial.current(context)?.failed)
    }

    @Test fun displayStartsOnAnotherDriverDoNotCount() {
        AutoDriverTrial.displayStarting(context, "other-display")
        assertEquals(0, AutoDriverTrial.current(context)?.failed)
    }

    @Test fun returningToAutoForgetsBadReleasesAndTheTrial() {
        session()
        gameCrashes()
        gameCrashes()
        AutoDriverTrial.rollBack(context, AutoDriverTrial.rollbackDue(context)!!)
        assertTrue("banner@r5" in AutoDriverTrial.bad(context))
        AutoDriverTrial.reset(context)
        assertTrue(AutoDriverTrial.bad(context).isEmpty())
        assertNull(AutoDriverTrial.current(context))
    }

    @Test fun ddTurnipTrialsAndBadMarksFromAnEarlierBuildAreDropped() {
        context.getSharedPreferences("gpu_auto_trial", Context.MODE_PRIVATE).edit()
            .putStringSet("bad", setOf("dd-turnip:DD-Turnip-v1.4.2@v1.4.2", "banner@r4")).commit()
        AutoDriverTrial.begin(context, "dd-turnip:DD-Turnip-v1.5.0@v1.5.0", "DD-Turnip v1.5.0", "new-display", "new-linux", "old-display", "old-linux")
        session()
        gameCrashes()
        gameCrashes()
        AutoDriverTrial.forgetDdTurnip(context)
        assertNull(AutoDriverTrial.rollbackDue(context))
        assertNull(AutoDriverTrial.current(context))
        assertEquals(setOf("banner@r4"), AutoDriverTrial.bad(context))
    }

    @Test fun anotherPairsTrialSurvivesDroppingDdTurnipMarks() {
        context.getSharedPreferences("gpu_auto_trial", Context.MODE_PRIVATE).edit()
            .putStringSet("bad", setOf("dd-turnip:DD-Turnip-v1.4.2@v1.4.2")).commit()
        AutoDriverTrial.forgetDdTurnip(context)
        assertEquals("banner@r5", AutoDriverTrial.current(context)?.release)
        assertTrue(AutoDriverTrial.bad(context).isEmpty())
    }

    @Test fun onlyNonDdTurnipPairsGoOnTrial() {
        fun pair(key: String) = DriverPairs.DriverPair(key, key, emptySet(), null, null,
            TurnipReleases.Asset("src", "v1", "$key.zip", "https://example/$key", 1, false, "label", "0".repeat(64), key, bundle = true))
        assertFalse(AutoDriverTrial.onTrial(pair(DriverPairs.ddTurnip("DD-Turnip-v1.5.0"))))
        assertTrue(AutoDriverTrial.onTrial(pair(DriverPairs.BANNER)))
        assertTrue(AutoDriverTrial.onTrial(pair(DriverPairs.NAD_MALI_G720)))
    }

    @Test fun aGameThatHandsOverToItsNextProcessIsOneLaunch() {
        session()
        AutoDriverTrial.observe(0, running = true, shown = true)
        AutoDriverTrial.observe(2_000, running = false, shown = false)
        AutoDriverTrial.observe(4_000, running = true, shown = true)
        assertEquals(0, AutoDriverTrial.current(context)?.failed)
        assertFalse(AutoDriverTrial.observe(4_000 + proven, running = true, shown = true))
        assertNull(AutoDriverTrial.current(context))
    }

    @Test fun aGameThatStaysGoneCountsOnce() {
        session()
        AutoDriverTrial.observe(0, running = true, shown = true)
        AutoDriverTrial.observe(2_000, running = false, shown = false)
        AutoDriverTrial.observe(2_000 + gone, running = false, shown = false)
        AutoDriverTrial.observe(4_000 + gone, running = false, shown = false)
        ended()
        assertEquals(1, AutoDriverTrial.current(context)?.failed)
    }

    @Test fun aSessionEndAfterTheProofCannotTurnItIntoAFailure() {
        session()
        AutoDriverTrial.observe(0, running = true, shown = true)
        assertFalse(AutoDriverTrial.observe(proven, running = true, shown = true))
        ended()
        assertNull(AutoDriverTrial.current(context))
        assertEquals(setOf("new-display", "new-linux"), SessionPrefs.gpuAutoInstalled(context))
    }

    @Test fun aWatcherFromAnEarlierSessionCannotJudgeTheNextOne() {
        session()
        val stale = AutoDriverTrial.generation
        ended()
        session()
        assertFalse(AutoDriverTrial.observe(0, running = true, shown = true, gen = stale))
        AutoDriverTrial.observe(proven, running = true, shown = true)
        assertEquals("banner@r5", AutoDriverTrial.current(context)?.release)
    }

    @Test fun aGameThatShowsItsFirstFrameLateIsProvenByItsRuntime() {
        session()
        AutoDriverTrial.observe(0, running = true, shown = false)
        AutoDriverTrial.observe(proven - 10_000, running = true, shown = true)
        assertFalse(AutoDriverTrial.observe(proven, running = true, shown = true))
        assertNull(AutoDriverTrial.current(context))
    }

    @Test fun aFailureFromAnEarlierTrialDoesNotCountAgainstTheNextOne() {
        session()
        AutoDriverTrial.observe(0, running = true, shown = true)
        AutoDriverTrial.begin(context, "banner@r6", "Banners r6", "new-display", "new-linux", "old-display", "old-linux")
        ended()
        assertEquals(0, AutoDriverTrial.current(context)?.failed)
    }

    @Test fun aProgramThatReachesItsRuntimeAndFrameJustBeforeTheSessionEndsIsProven() {
        session()
        AutoDriverTrial.observe(0, running = true, shown = false)
        AutoDriverTrial.observe(proven, running = true, shown = false)
        ended(shown = true)
        assertNull(AutoDriverTrial.current(context))
        assertEquals(setOf("new-display", "new-linux"), SessionPrefs.gpuAutoInstalled(context))
    }

    @Test fun aGameThatLeftBeforeItsRuntimeIsNotProvenAtTheSessionEnd() {
        session()
        AutoDriverTrial.observe(0, running = true, shown = true)
        AutoDriverTrial.observe(proven - 2_000, running = false, shown = true)
        ended(shown = true)
        assertEquals(1, AutoDriverTrial.current(context)?.failed)
    }

    @Test fun anEarlyExitIsNotProvenByTheTimeTheSessionTakesToStop() {
        session()
        AutoDriverTrial.observe(0, running = true, shown = true)
        AutoDriverTrial.observe(proven - 2_000, running = true, shown = true)
        ended(shown = true)
        assertEquals(1, AutoDriverTrial.current(context)?.failed)
    }
}
