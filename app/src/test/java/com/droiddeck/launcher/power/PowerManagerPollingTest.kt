package com.droiddeck.launcher.power

import android.content.BroadcastReceiver
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import com.droiddeck.launcher.session.SessionState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class PowerManagerPollingTest {
    @After
    fun tearDown() {
        SessionState.suspended = false
        PowerManager.ui.sleep = false
        PowerManager.ui.menus = false
        PowerManager.screenOnOverride = null
        PowerManager.onSessionStop(RuntimeEnvironment.getApplication())
        PowerManager.writer = null
        PowerManager.fs = RealSysFs
        PowerManager.ui.hardware = null
        PowerManager.ui.paused = null
        PowerManager.ui.foreignPending = false
        PowerStore.setSnapshot(RuntimeEnvironment.getApplication(), null)
    }

    @Test
    fun shouldSampleFramesRequiresUnsuspendedActiveSessionAndConsumer() {
        assertFalse(PowerManager.shouldSampleFrames(sessionActive = false, suspended = false, pageVisible = true, needAutoFrames = true))
        assertFalse(PowerManager.shouldSampleFrames(sessionActive = true, suspended = true, pageVisible = true, needAutoFrames = true))
        assertFalse(PowerManager.shouldSampleFrames(sessionActive = true, suspended = false, pageVisible = false, needAutoFrames = false))
        assertTrue(PowerManager.shouldSampleFrames(sessionActive = true, suspended = false, pageVisible = true, needAutoFrames = false))
        assertTrue(PowerManager.shouldSampleFrames(sessionActive = true, suspended = false, pageVisible = false, needAutoFrames = true))
    }

    @Test
    fun liveReadModeSkipsPollingWhenDisabledSuspendedOrCustomWithoutThermalFan() {
        val auto = PowerConfig(enabled = true, mode = PowerMode.AUTO, fan = FanMode.STOCK)
        val customStock = PowerConfig(enabled = true, mode = PowerMode.CUSTOM, fan = FanMode.STOCK)
        val customVendor = PowerConfig(enabled = true, mode = PowerMode.CUSTOM, fan = FanMode.SMART)
        val customCurve = PowerConfig(enabled = true, mode = PowerMode.CUSTOM, fan = FanMode.CURVE)
        val customSteady = PowerConfig(enabled = true, mode = PowerMode.CUSTOM, fan = FanMode.STEADY)

        assertEquals(PowerManager.LiveReadMode.NONE, PowerManager.liveReadMode(suspended = true, pageVisible = true, managing = true, config = auto, hasFan = true))
        assertEquals(PowerManager.LiveReadMode.NONE, PowerManager.liveReadMode(suspended = false, pageVisible = false, managing = false, config = auto, hasFan = true))
        assertEquals(PowerManager.LiveReadMode.NONE, PowerManager.liveReadMode(suspended = false, pageVisible = false, managing = true, config = customStock, hasFan = true))
        assertEquals(PowerManager.LiveReadMode.NONE, PowerManager.liveReadMode(suspended = false, pageVisible = false, managing = true, config = customVendor, hasFan = true))
        assertEquals(PowerManager.LiveReadMode.NONE, PowerManager.liveReadMode(suspended = false, pageVisible = false, managing = true, config = customCurve, hasFan = false))
        assertEquals(PowerManager.LiveReadMode.THERMAL_ONLY, PowerManager.liveReadMode(suspended = false, pageVisible = false, managing = true, config = auto, hasFan = false))
        assertEquals(PowerManager.LiveReadMode.THERMAL_ONLY, PowerManager.liveReadMode(suspended = false, pageVisible = false, managing = true, config = customCurve, hasFan = true))
        assertEquals(PowerManager.LiveReadMode.THERMAL_ONLY, PowerManager.liveReadMode(suspended = false, pageVisible = false, managing = true, config = customSteady, hasFan = true))
        assertEquals(PowerManager.LiveReadMode.FULL, PowerManager.liveReadMode(suspended = false, pageVisible = true, managing = false, config = customStock, hasFan = false))
    }

    @Test
    fun readLiveReusesSingleBatteryStickyIntent() {
        var batteryLookups = 0
        val sticky = Intent(Intent.ACTION_BATTERY_CHANGED)
            .putExtra(BatteryManager.EXTRA_TEMPERATURE, 345)
            .putExtra(BatteryManager.EXTRA_PLUGGED, 0)
            .putExtra(BatteryManager.EXTRA_VOLTAGE, 4000)
        val counting = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter?): Intent? {
                if (receiver == null && filter?.hasAction(Intent.ACTION_BATTERY_CHANGED) == true) {
                    batteryLookups++
                    return sticky
                }
                return super.registerReceiver(receiver, filter)
            }
        }

        PowerManager.readLive(counting, PowerManager.LiveReadMode.NONE, needBatteryC = true)
        assertEquals(0, batteryLookups)

        val fanOnly = PowerManager.readLive(counting, PowerManager.LiveReadMode.THERMAL_ONLY, needBatteryC = false)
        assertEquals(0, batteryLookups)
        assertNull(fanOnly.batteryC)

        val autoThermal = PowerManager.readLive(counting, PowerManager.LiveReadMode.THERMAL_ONLY, needBatteryC = true)
        assertEquals(1, batteryLookups)
        assertEquals(34.5, autoThermal.batteryC!!, 0.01)

        batteryLookups = 0
        val full = PowerManager.readLive(counting, PowerManager.LiveReadMode.FULL, needBatteryC = true)
        assertEquals(1, batteryLookups)
        assertEquals(34.5, full.batteryC!!, 0.01)
    }

    @Test
    fun schedulesStopDuringSuspendAndOnlyRunFrameClockWhenObserved() {
        val context = RuntimeEnvironment.getApplication()
        SessionState.suspended = false
        PowerManager.ui.sleep = false

        PowerManager.onSessionStart(context)
        assertTrue(PowerManager.hasStepTask())
        assertFalse(PowerManager.hasFrameTask())

        PowerManager.setPageVisible(context, true)
        assertTrue(PowerManager.hasFrameTask())

        SessionState.suspended = true
        PowerManager.onSuspendChanged(context, true)
        assertFalse(PowerManager.hasFrameTask())
        assertFalse(PowerManager.hasStepTask())

        SessionState.suspended = false
        PowerManager.onSuspendChanged(context, false)
        assertTrue(PowerManager.hasStepTask())
        assertTrue(PowerManager.hasFrameTask())

        PowerManager.setPageVisible(context, false)
        assertFalse(PowerManager.hasFrameTask())

        PowerManager.onSessionStop(context)
        assertFalse(PowerManager.hasStepTask())
        assertFalse(PowerManager.hasFrameTask())
    }

    @Test
    fun failedSleepWriteRetriesUntilRefusedAndSuccessfulSleepSkipsRedundantChecks() {
        val context = RuntimeEnvironment.getApplication()
        val hw = Hardware(listOf(Cluster(0, "0-3", listOf(500_000, 1_200_000, 2_000_000))), null, emptyList())
        var curMax = 2_000_000
        var acceptWrites = false
        var ceilingReads = 0
        val fakeFs = object : SysFs {
            override fun read(path: String): String? = when (path) {
                PowerNodes.scalingMax(0) -> { ceilingReads++; curMax.toString() }
                PowerNodes.scalingMin(0) -> "500000"
                else -> null
            }
            override fun list(path: String): List<String> = emptyList()
        }
        val fakeWriter = object : PowerWriter {
            override val access = PowerAccess.ROOT
            override fun exec(command: String): String? = ""
            override fun run(script: String): Boolean {
                if (acceptWrites) {
                    Regex("echo (\\d+) > ${Regex.escape(PowerNodes.scalingMax(0))}").find(script)
                        ?.groupValues?.get(1)?.toIntOrNull()?.let { curMax = it }
                }
                return acceptWrites
            }
            // Modes read as 644; values read back what was written, so a restore is confirmed by reading it back.
            override fun readMany(paths: List<String>, op: String): Map<String, String?> =
                paths.associateWith { if (op.startsWith("stat")) "644" else fakeFs.read(it) }
        }

        PowerManager.appContext = context
        PowerManager.fs = fakeFs
        PowerManager.writer = fakeWriter
        PowerManager.ui.hardware = hw
        PowerManager.ui.sleep = true
        PowerManager.ui.paused = null
        PowerManager.ui.foreignPending = false
        PowerManager.screenOnOverride = { false }
        SessionState.suspended = true

        // Three failed sleep limit writes must keep retrying until PowerPause.REFUSED.
        PowerManager.step()
        assertNull(PowerManager.ui.paused)
        PowerManager.step()
        assertNull(PowerManager.ui.paused)
        PowerManager.step()
        assertEquals(PowerPause.REFUSED, PowerManager.ui.paused)

        // Reset and verify a successful sleep write suppresses redundant polling while display stays off.
        acceptWrites = true
        PowerManager.onSessionStop(context)
        PowerManager.appContext = context
        PowerManager.fs = fakeFs
        PowerManager.writer = fakeWriter
        PowerManager.ui.hardware = hw
        PowerManager.ui.sleep = true
        PowerManager.ui.paused = null
        PowerManager.step()
        assertEquals(500_000, curMax)
        val readsAfterApply = ceilingReads
        PowerManager.step()
        assertEquals(readsAfterApply, ceilingReads)
    }

    @Test
    fun aRestoreThatFailedIsTriedAgainLaterInsteadOfForgotten() {
        val context = RuntimeEnvironment.getApplication()
        val hw = Hardware(listOf(Cluster(0, "0-3", listOf(500_000, 1_200_000, 2_000_000))), null, emptyList())
        val max0 = PowerNodes.scalingMax(0)
        var maxMode = "600" // something keeps the ceiling's mode wrong, so the read-back fails
        val fakeFs = object : SysFs {
            override fun read(path: String): String? = when (path) {
                max0 -> "2000000"
                PowerNodes.scalingMin(0) -> "500000"
                else -> null
            }
            override fun list(path: String): List<String> = emptyList()
        }
        val fakeWriter = object : PowerWriter {
            override val access = PowerAccess.ROOT
            override fun exec(command: String): String? = ""
            override fun run(script: String): Boolean = true
            override fun readMany(paths: List<String>, op: String): Map<String, String?> =
                paths.associateWith { if (!op.startsWith("stat")) fakeFs.read(it) else if (it == max0) maxMode else "664" }
        }
        PowerManager.appContext = context
        PowerManager.fs = fakeFs
        PowerManager.writer = fakeWriter
        PowerManager.ui.hardware = hw
        // What a restore that could not be confirmed leaves: the snapshot on disk, nothing held in memory.
        val left = Saved(Limits(mapOf(0 to ClusterLimit(500_000, 2_000_000)), null), mapOf(max0 to "664", PowerNodes.scalingMin(0) to "664"), null)
        PowerStore.setSnapshot(context, PowerSnapshot.encode(left))

        // Ending the session (or Resume, or Back to stock) must not forget it while the restore still fails...
        PowerManager.onSessionStop(context)
        assertTrue(PowerStore.snapshot(context) != null)

        // Without access nothing can be restored, so it stays for later.
        PowerManager.writer = null
        PowerManager.onSessionStop(context)
        assertTrue(PowerStore.snapshot(context) != null)
        PowerManager.writer = fakeWriter

        // ...and restores it once it works.
        maxMode = "664"
        PowerManager.onSessionStop(context)
        assertNull(PowerStore.snapshot(context))
    }

    @Test
    fun wakeFromSuspendedSleepDetectsForeignCeilingChangeAndSkipsRestore() {
        val context = RuntimeEnvironment.getApplication()
        val hw = Hardware(listOf(Cluster(0, "0-3", listOf(500_000, 1_200_000, 2_000_000))), null, emptyList())
        var curMax = 2_000_000
        var screenOn = false
        val scripts = mutableListOf<String>()
        val fakeFs = object : SysFs {
            override fun read(path: String): String? = when (path) {
                PowerNodes.scalingMax(0) -> curMax.toString()
                PowerNodes.scalingMin(0) -> "500000"
                else -> null
            }
            override fun list(path: String): List<String> = emptyList()
        }
        val fakeWriter = object : PowerWriter {
            override val access = PowerAccess.ROOT
            override fun exec(command: String): String? = ""
            override fun run(script: String): Boolean {
                scripts += script
                if (PowerNodes.scalingMax(0) in script) {
                    Regex("echo (\\d+) > ${Regex.escape(PowerNodes.scalingMax(0))}").find(script)
                        ?.groupValues?.get(1)?.toIntOrNull()?.let { curMax = it }
                }
                return true
            }
            override fun readMany(paths: List<String>, op: String): Map<String, String?> =
                paths.associateWith { if (op.startsWith("stat")) "644" else fakeFs.read(it) }
        }

        PowerManager.appContext = context
        PowerManager.fs = fakeFs
        PowerManager.writer = fakeWriter
        PowerManager.ui.hardware = hw
        PowerManager.ui.sleep = true
        PowerManager.ui.paused = null
        PowerManager.ui.foreignPending = false
        PowerManager.screenOnOverride = { screenOn }
        SessionState.suspended = true

        PowerManager.step()
        assertEquals(500_000, curMax)

        // Another tuner changes the ceiling while the display is off.
        curMax = 1_200_000
        scripts.clear()
        screenOn = true
        PowerManager.step()

        assertEquals(PowerPause.SOMETHING_ELSE, PowerManager.ui.paused)
        assertEquals(1_200_000, curMax)
        assertFalse(scripts.any { "echo 2000000 >" in it })
        assertNull(PowerStore.snapshot(context))
    }

    @Test
    fun wakeFromSuspendedSleepRestoresEvenWhenPausedAfterRefusedWrites() {
        val context = RuntimeEnvironment.getApplication()
        val hw = Hardware(
            listOf(
                Cluster(0, "0-3", listOf(500_000, 1_200_000, 2_000_000)),
                Cluster(4, "4-7", listOf(500_000, 1_200_000, 2_000_000)),
            ),
            null,
            emptyList(),
        )
        val curMax = mutableMapOf(0 to 2_000_000, 4 to 2_000_000)
        var screenOn = false
        var failCluster4Write = true
        val scripts = mutableListOf<String>()
        val fakeFs = object : SysFs {
            override fun read(path: String): String? = when (path) {
                PowerNodes.scalingMax(0) -> curMax.getValue(0).toString()
                PowerNodes.scalingMax(4) -> curMax.getValue(4).toString()
                PowerNodes.scalingMin(0), PowerNodes.scalingMin(4) -> "500000"
                else -> null
            }
            override fun list(path: String): List<String> = emptyList()
        }
        val fakeWriter = object : PowerWriter {
            override val access = PowerAccess.ROOT
            override fun exec(command: String): String? = ""
            override fun run(script: String): Boolean {
                scripts += script
                for (policy in listOf(0, 4)) {
                    val node = PowerNodes.scalingMax(policy)
                    if (node in script) {
                        val value = Regex("echo (\\d+) > ${Regex.escape(node)}").find(script)
                            ?.groupValues?.get(1)?.toIntOrNull()
                        if (value != null && !(failCluster4Write && policy == 4 && value == 500_000)) {
                            curMax[policy] = value
                        }
                    }
                }
                return true
            }
            override fun readMany(paths: List<String>, op: String): Map<String, String?> =
                paths.associateWith { if (op.startsWith("stat")) "644" else fakeFs.read(it) }
        }

        PowerManager.appContext = context
        PowerManager.fs = fakeFs
        PowerManager.writer = fakeWriter
        PowerManager.ui.hardware = hw
        PowerManager.ui.sleep = true
        PowerManager.ui.paused = null
        PowerManager.ui.foreignPending = false
        PowerManager.screenOnOverride = { screenOn }
        SessionState.suspended = true

        PowerManager.step()
        PowerManager.step()
        PowerManager.step()
        assertEquals(PowerPause.REFUSED, PowerManager.ui.paused)
        assertEquals(500_000, curMax[0])
        assertEquals(2_000_000, curMax[4])

        // While paused and display still off, no further limit writes occur.
        scripts.clear()
        PowerManager.step()
        assertTrue(scripts.isEmpty())

        // On wake, cleanup still restores the saved ceiling and clears sleep state while preserving pause.
        failCluster4Write = false
        screenOn = true
        PowerManager.step()
        assertEquals(2_000_000, curMax[0])
        assertEquals(2_000_000, curMax[4])
        assertEquals(PowerPause.REFUSED, PowerManager.ui.paused)
        assertFalse(PowerManager.ui.asleep)
        assertFalse(PowerManager.ui.active)
        assertNull(PowerStore.snapshot(context))
    }

    @Test
    fun sessionStopDuringSuspendedSleepPreservesForeignCeilingAndRestoresOwnedCeiling() {
        val context = RuntimeEnvironment.getApplication()
        val hw = Hardware(listOf(Cluster(0, "0-3", listOf(500_000, 1_200_000, 2_000_000))), null, emptyList())
        var curMax = 2_000_000
        val scripts = mutableListOf<String>()
        val fakeFs = object : SysFs {
            override fun read(path: String): String? = when (path) {
                PowerNodes.scalingMax(0) -> curMax.toString()
                PowerNodes.scalingMin(0) -> "500000"
                else -> null
            }
            override fun list(path: String): List<String> = emptyList()
        }
        val fakeWriter = object : PowerWriter {
            override val access = PowerAccess.ROOT
            override fun exec(command: String): String? = ""
            override fun run(script: String): Boolean {
                scripts += script
                if (PowerNodes.scalingMax(0) in script) {
                    Regex("echo (\\d+) > ${Regex.escape(PowerNodes.scalingMax(0))}").find(script)
                        ?.groupValues?.get(1)?.toIntOrNull()?.let { curMax = it }
                }
                return true
            }
            override fun readMany(paths: List<String>, op: String): Map<String, String?> =
                paths.associateWith { if (op.startsWith("stat")) "644" else fakeFs.read(it) }
        }

        // Case 1: another tuner changes the ceiling while asleep, then session stops without waking.
        PowerManager.appContext = context
        PowerManager.fs = fakeFs
        PowerManager.writer = fakeWriter
        PowerManager.ui.hardware = hw
        PowerManager.ui.sleep = true
        PowerManager.ui.paused = null
        PowerManager.ui.foreignPending = false
        PowerManager.screenOnOverride = { false }
        SessionState.suspended = true

        PowerManager.step()
        assertEquals(500_000, curMax)
        curMax = 1_200_000
        scripts.clear()
        PowerManager.onSessionStop(context)
        assertEquals(1_200_000, curMax)
        assertFalse(scripts.any { "echo 2000000 >" in it })
        assertNull(PowerStore.snapshot(context))

        // Case 2: ceiling still matches what DroidDeck applied, so session stop restores stock.
        curMax = 2_000_000
        scripts.clear()
        PowerManager.appContext = context
        PowerManager.fs = fakeFs
        PowerManager.writer = fakeWriter
        PowerManager.ui.hardware = hw
        PowerManager.ui.sleep = true
        PowerManager.ui.paused = null
        PowerManager.step()
        assertEquals(500_000, curMax)
        PowerManager.onSessionStop(context)
        assertEquals(2_000_000, curMax)
        assertNull(PowerStore.snapshot(context))
    }

    @Test
    fun partialTwoClusterWriteIsOwnedOnSessionStopWhileForeignWriteIsStillDetected() {
        val context = RuntimeEnvironment.getApplication()
        val hw = Hardware(
            listOf(
                Cluster(0, "0-3", listOf(500_000, 1_200_000, 2_000_000)),
                Cluster(4, "4-7", listOf(500_000, 1_200_000, 2_000_000)),
            ),
            null,
            emptyList(),
        )
        val curMax = mutableMapOf(0 to 2_000_000, 4 to 2_000_000)
        var screenOn = true
        var rejectCluster4Sleep = false
        val scripts = mutableListOf<String>()
        val fakeFs = object : SysFs {
            override fun read(path: String): String? = when (path) {
                PowerNodes.scalingMax(0) -> curMax.getValue(0).toString()
                PowerNodes.scalingMax(4) -> curMax.getValue(4).toString()
                PowerNodes.scalingMin(0), PowerNodes.scalingMin(4) -> "500000"
                else -> null
            }
            override fun list(path: String): List<String> = emptyList()
        }
        val fakeWriter = object : PowerWriter {
            override val access = PowerAccess.ROOT
            override fun exec(command: String): String? = ""
            override fun run(script: String): Boolean {
                scripts += script
                for (policy in listOf(0, 4)) {
                    val node = PowerNodes.scalingMax(policy)
                    if (node in script) {
                        val value = Regex("echo (\\d+) > ${Regex.escape(node)}").find(script)
                            ?.groupValues?.get(1)?.toIntOrNull()
                        if (value != null && !(rejectCluster4Sleep && policy == 4 && value == 500_000)) {
                            curMax[policy] = value
                        }
                    }
                }
                return true
            }
            override fun readMany(paths: List<String>, op: String): Map<String, String?> =
                paths.associateWith { if (op.startsWith("stat")) "644" else fakeFs.read(it) }
        }

        // Case 1: successful game apply at [1_200_000, 1_200_000], then partial sleep write [500_000, 1_200_000], then stop.
        PowerManager.appContext = context
        PowerManager.fs = fakeFs
        PowerManager.writer = fakeWriter
        PowerManager.ui.hardware = hw
        PowerManager.ui.sleep = true
        PowerManager.ui.menus = true
        PowerManager.ui.paused = null
        PowerManager.ui.foreignPending = false
        PowerManager.screenOnOverride = { screenOn }
        SessionState.mode = com.droiddeck.launcher.session.SessionService.MODE_STEAM
        SessionState.suspended = false

        PowerManager.step()
        assertEquals(1_200_000, curMax[0])
        assertEquals(1_200_000, curMax[4])

        rejectCluster4Sleep = true
        screenOn = false
        SessionState.suspended = true
        PowerManager.step()
        assertEquals(500_000, curMax[0])
        assertEquals(1_200_000, curMax[4])

        // Session stops immediately after partial write: both clusters must restore to saved [2_000_000, 2_000_000].
        rejectCluster4Sleep = false
        PowerManager.onSessionStop(context)
        assertEquals(2_000_000, curMax[0])
        assertEquals(2_000_000, curMax[4])
        assertNull(PowerStore.snapshot(context))

        // Case 2: after the same partial write, an unrelated foreign ceiling is still treated as foreign.
        curMax[0] = 2_000_000
        curMax[4] = 2_000_000
        screenOn = true
        SessionState.suspended = false
        PowerManager.appContext = context
        PowerManager.fs = fakeFs
        PowerManager.writer = fakeWriter
        PowerManager.ui.hardware = hw
        PowerManager.ui.sleep = true
        PowerManager.ui.menus = true
        PowerManager.ui.paused = null
        PowerManager.step()
        assertEquals(1_200_000, curMax[0])
        assertEquals(1_200_000, curMax[4])

        rejectCluster4Sleep = true
        screenOn = false
        SessionState.suspended = true
        PowerManager.step()
        assertEquals(500_000, curMax[0])
        assertEquals(1_200_000, curMax[4])

        curMax[0] = 900_000
        scripts.clear()
        rejectCluster4Sleep = false
        PowerManager.onSessionStop(context)
        assertEquals(900_000, curMax[0])
        assertFalse(scripts.any { "echo 2000000 >" in it })
        assertNull(PowerStore.snapshot(context))
    }

    @Test
    fun refusedWriteWithCompleteReadbackDoesNotClaimOwnershipAndRetryPreservesUnchangedFloors() {
        val context = RuntimeEnvironment.getApplication()
        val hw = Hardware(
            listOf(
                Cluster(0, "0-3", listOf(500_000, 1_200_000, 2_000_000)),
                Cluster(4, "4-7", listOf(500_000, 1_200_000, 2_000_000)),
            ),
            null,
            emptyList(),
        )
        val curMax = mutableMapOf(0 to 2_000_000, 4 to 2_000_000)
        var screenOn = true
        var rejectSleepWrites = false
        val scripts = mutableListOf<String>()
        val fakeFs = object : SysFs {
            override fun read(path: String): String? = when (path) {
                PowerNodes.scalingMax(0) -> curMax.getValue(0).toString()
                PowerNodes.scalingMax(4) -> curMax.getValue(4).toString()
                PowerNodes.scalingMin(0), PowerNodes.scalingMin(4) -> "500000"
                else -> null
            }
            override fun list(path: String): List<String> = emptyList()
        }
        val fakeWriter = object : PowerWriter {
            override val access = PowerAccess.ROOT
            override fun exec(command: String): String? = ""
            override fun run(script: String): Boolean {
                scripts += script
                for (policy in listOf(0, 4)) {
                    val node = PowerNodes.scalingMax(policy)
                    if (node in script) {
                        val value = Regex("echo (\\d+) > ${Regex.escape(node)}").find(script)
                            ?.groupValues?.get(1)?.toIntOrNull()
                        if (value != null && !(rejectSleepWrites && value == 500_000)) {
                            curMax[policy] = value
                        }
                    }
                }
                return true
            }
            override fun readMany(paths: List<String>, op: String): Map<String, String?> =
                paths.associateWith { if (op.startsWith("stat")) "644" else fakeFs.read(it) }
        }

        PowerManager.appContext = context
        PowerManager.fs = fakeFs
        PowerManager.writer = fakeWriter
        PowerManager.ui.hardware = hw
        PowerManager.ui.sleep = true
        PowerManager.ui.menus = true
        PowerManager.ui.paused = null
        PowerManager.ui.foreignPending = false
        PowerManager.screenOnOverride = { screenOn }
        SessionState.mode = com.droiddeck.launcher.session.SessionService.MODE_STEAM
        SessionState.suspended = false

        // Confirmed apply at [1_200_000, 1_200_000].
        PowerManager.step()
        assertEquals(1_200_000, curMax[0])
        assertEquals(1_200_000, curMax[4])

        // Sleep write [500_000, 500_000] is completely refused (readback still shows [1_200_000, 1_200_000]).
        rejectSleepWrites = true
        screenOn = false
        SessionState.suspended = true
        PowerManager.step()
        assertEquals(1_200_000, curMax[0])
        assertEquals(1_200_000, curMax[4])

        // Retry of ceiling write must not touch or lock unchanged scaling_min_freq floors.
        scripts.clear()
        PowerManager.step()
        assertFalse(scripts.any { PowerNodes.scalingMin(0) in it || PowerNodes.scalingMin(4) in it })

        // Another tuner later writes 500_000 on CPU0: must be detected as foreign, not claimed by the refused write.
        curMax[0] = 500_000
        scripts.clear()
        rejectSleepWrites = false
        screenOn = true
        PowerManager.step()
        assertEquals(PowerPause.SOMETHING_ELSE, PowerManager.ui.paused)
        assertEquals(500_000, curMax[0])
        assertFalse(scripts.any { "echo 2000000 >" in it })
        assertNull(PowerStore.snapshot(context))
    }

    @Test
    fun partialWriteWithFailedReadbackStillTreatsAttemptedCeilingAsOwnedOnStop() {
        val context = RuntimeEnvironment.getApplication()
        val hw = Hardware(
            listOf(
                Cluster(0, "0-3", listOf(500_000, 1_200_000, 2_000_000)),
                Cluster(4, "4-7", listOf(500_000, 1_200_000, 2_000_000)),
            ),
            null,
            emptyList(),
        )
        val curMax = mutableMapOf(0 to 2_000_000, 4 to 2_000_000)
        var screenOn = true
        var failReadback = false
        var rejectCluster4Sleep = false
        val fakeFs = object : SysFs {
            override fun read(path: String): String? = when (path) {
                PowerNodes.scalingMax(0) -> if (failReadback) null else curMax.getValue(0).toString()
                PowerNodes.scalingMax(4) -> if (failReadback) null else curMax.getValue(4).toString()
                PowerNodes.scalingMin(0), PowerNodes.scalingMin(4) -> "500000"
                else -> null
            }
            override fun list(path: String): List<String> = emptyList()
        }
        val fakeWriter = object : PowerWriter {
            override val access = PowerAccess.ROOT
            override fun exec(command: String): String? = ""
            override fun run(script: String): Boolean {
                for (policy in listOf(0, 4)) {
                    val node = PowerNodes.scalingMax(policy)
                    if (node in script) {
                        val value = Regex("echo (\\d+) > ${Regex.escape(node)}").find(script)
                            ?.groupValues?.get(1)?.toIntOrNull()
                        if (value != null && !(rejectCluster4Sleep && policy == 4 && value == 500_000)) {
                            curMax[policy] = value
                        }
                    }
                }
                return true
            }
            override fun readMany(paths: List<String>, op: String): Map<String, String?> =
                paths.associateWith { if (op.startsWith("stat")) "644" else fakeFs.read(it) }
        }

        PowerManager.appContext = context
        PowerManager.fs = fakeFs
        PowerManager.writer = fakeWriter
        PowerManager.ui.hardware = hw
        PowerManager.ui.sleep = true
        PowerManager.ui.menus = true
        PowerManager.ui.paused = null
        PowerManager.ui.foreignPending = false
        PowerManager.screenOnOverride = { screenOn }
        SessionState.mode = com.droiddeck.launcher.session.SessionService.MODE_STEAM
        SessionState.suspended = false

        PowerManager.step()
        assertEquals(1_200_000, curMax[0])
        assertEquals(1_200_000, curMax[4])

        // Partial write occurs while readback returns null (uncertain outcome).
        rejectCluster4Sleep = true
        failReadback = true
        screenOn = false
        SessionState.suspended = true
        PowerManager.step()
        assertEquals(500_000, curMax[0])
        assertEquals(1_200_000, curMax[4])

        // Readback recovers on session stop: partial attempted ceiling is owned and both clusters restore.
        failReadback = false
        rejectCluster4Sleep = false
        PowerManager.onSessionStop(context)
        assertEquals(2_000_000, curMax[0])
        assertEquals(2_000_000, curMax[4])
        assertNull(PowerStore.snapshot(context))
    }

    @Test
    fun refusedSleepWithoutConfirmedApplyStillDetectsForeignChangeOnPausedWake() {
        val context = RuntimeEnvironment.getApplication()
        val hw = Hardware(listOf(Cluster(0, "0-3", listOf(500_000, 1_200_000, 2_000_000))), null, emptyList())
        var curMax = 2_000_000
        var screenOn = false
        val scripts = mutableListOf<String>()
        val fakeFs = object : SysFs {
            override fun read(path: String): String? = when (path) {
                PowerNodes.scalingMax(0) -> curMax.toString()
                PowerNodes.scalingMin(0) -> "500000"
                else -> null
            }
            override fun list(path: String): List<String> = emptyList()
        }
        val fakeWriter = object : PowerWriter {
            override val access = PowerAccess.ROOT
            override fun exec(command: String): String? = ""
            override fun run(script: String): Boolean {
                scripts += script
                return true
            }
            override fun readMany(paths: List<String>, op: String): Map<String, String?> =
                paths.associateWith { if (op.startsWith("stat")) "644" else fakeFs.read(it) }
        }

        PowerManager.appContext = context
        PowerManager.fs = fakeFs
        PowerManager.writer = fakeWriter
        PowerManager.ui.hardware = hw
        PowerManager.ui.sleep = true
        PowerManager.ui.paused = null
        PowerManager.ui.foreignPending = false
        PowerManager.screenOnOverride = { screenOn }
        SessionState.suspended = true

        // Three refused sleep writes leave hardware at saved 2_000_000 and applied == null.
        PowerManager.step()
        PowerManager.step()
        PowerManager.step()
        assertEquals(PowerPause.REFUSED, PowerManager.ui.paused)

        // Another tuner changes the ceiling to 1_200_000 while paused.
        curMax = 1_200_000
        scripts.clear()
        screenOn = true
        PowerManager.step()

        assertEquals(PowerPause.SOMETHING_ELSE, PowerManager.ui.paused)
        assertEquals(1_200_000, curMax)
        assertFalse(scripts.any { "echo 2000000 >" in it })
        assertNull(PowerStore.snapshot(context))
    }

    @Test
    fun aCeilingTheKernelClampedIsRefusedAndRestoredOnStop() {
        val context = RuntimeEnvironment.getApplication()
        val hw = Hardware(listOf(Cluster(0, "0-3", listOf(500_000, 1_200_000, 2_000_000))), null, emptyList())
        var curMax = 2_000_000
        val fakeFs = object : SysFs {
            override fun read(path: String): String? = when (path) {
                PowerNodes.scalingMax(0) -> curMax.toString()
                PowerNodes.scalingMin(0) -> "500000"
                else -> null
            }
            override fun list(path: String): List<String> = emptyList()
        }
        val fakeWriter = object : PowerWriter {
            override val access = PowerAccess.ROOT
            override fun exec(command: String): String? = ""
            override fun run(script: String): Boolean {
                Regex("echo (\\d+) > ${Regex.escape(PowerNodes.scalingMax(0))}").find(script)
                    ?.let { curMax = maxOf(it.groupValues[1].toInt(), 700_000) }
                return true
            }
            override fun readMany(paths: List<String>, op: String): Map<String, String?> =
                paths.associateWith { if (op.startsWith("stat")) "644" else fakeFs.read(it) }
        }

        PowerManager.appContext = context
        PowerManager.fs = fakeFs
        PowerManager.writer = fakeWriter
        PowerManager.ui.hardware = hw
        PowerManager.ui.sleep = true
        PowerManager.ui.paused = null
        PowerManager.ui.foreignPending = false
        PowerManager.screenOnOverride = { false }
        SessionState.suspended = true

        PowerManager.step()
        PowerManager.step()
        PowerManager.step()
        assertEquals(PowerPause.REFUSED, PowerManager.ui.paused)
        assertEquals(700_000, curMax)

        PowerManager.onSessionStop(context)
        assertEquals(2_000_000, curMax)
        assertNull(PowerStore.snapshot(context))
    }

    @Test
    fun unreadableGpuCeilingOnSessionStopStillRestoresLimitsAndFailedGpuFloorChangeIsRetried() {
        val context = RuntimeEnvironment.getApplication()
        val hw = Hardware(
            listOf(Cluster(0, "0-3", listOf(500_000, 1_200_000, 2_000_000))),
            Gpu(listOf(300_000_000L, 500_000_000L, 700_000_000L)),
            emptyList(),
        )
        var curCpuMax = 2_000_000
        var curGpuMax = 0
        var curGpuMin = 2
        var failGpuRead = false
        var failWrite = false
        val scripts = mutableListOf<String>()
        val fakeFs = object : SysFs {
            override fun read(path: String): String? = when (path) {
                PowerNodes.scalingMax(0) -> curCpuMax.toString()
                PowerNodes.scalingMin(0) -> "500000"
                PowerNodes.GPU_MAX_LEVEL -> if (failGpuRead) null else curGpuMax.toString()
                PowerNodes.GPU_MIN_LEVEL -> curGpuMin.toString()
                else -> null
            }
            override fun list(path: String): List<String> = emptyList()
        }
        val fakeWriter = object : PowerWriter {
            override val access = PowerAccess.ROOT
            override fun exec(command: String): String? = ""
            override fun run(script: String): Boolean {
                scripts += script
                if (failWrite) return false
                Regex("echo (\\d+) > ${Regex.escape(PowerNodes.scalingMax(0))}").find(script)
                    ?.groupValues?.get(1)?.toIntOrNull()?.let { curCpuMax = it }
                Regex("echo (\\d+) > ${Regex.escape(PowerNodes.GPU_MAX_LEVEL)}").find(script)
                    ?.groupValues?.get(1)?.toIntOrNull()?.let { curGpuMax = it }
                Regex("echo (\\d+) > ${Regex.escape(PowerNodes.GPU_MIN_LEVEL)}").find(script)
                    ?.groupValues?.get(1)?.toIntOrNull()?.let { curGpuMin = it }
                return true
            }
            override fun readMany(paths: List<String>, op: String): Map<String, String?> =
                paths.associateWith { if (op.startsWith("stat")) "644" else fakeFs.read(it) }
        }

        // Case 1: unreadable GPU ceiling on session stop must not discard saved CPU/GPU limits.
        PowerManager.appContext = context
        PowerManager.fs = fakeFs
        PowerManager.writer = fakeWriter
        PowerManager.ui.hardware = hw
        PowerManager.ui.sleep = true
        PowerManager.ui.paused = null
        PowerManager.ui.foreignPending = false
        PowerManager.screenOnOverride = { false }
        SessionState.suspended = true

        PowerManager.step()
        assertEquals(500_000, curCpuMax)
        assertEquals(2, curGpuMax)

        failGpuRead = true
        PowerManager.onSessionStop(context)
        assertEquals(2_000_000, curCpuMax)
        assertEquals(0, curGpuMax)
        // Nothing confirms the GPU ceiling yet, so the saved limits stay for another try.
        assertNotNull(PowerStore.snapshot(context))
        failGpuRead = false
        PowerManager.onSessionStop(context)
        assertNull(PowerStore.snapshot(context))

        // Case 2: failed command changing GPU minLevel (2 -> 1) while maxLevel stays 0 must retry minLevel.
        curCpuMax = 2_000_000
        curGpuMax = 0
        curGpuMin = 2
        PowerManager.appContext = context
        PowerManager.fs = fakeFs
        PowerManager.writer = fakeWriter
        PowerManager.ui.hardware = hw
        PowerManager.ui.sleep = false
        PowerManager.ui.menus = false
        PowerManager.ui.paused = null
        PowerManager.screenOnOverride = { true }
        SessionState.suspended = false
        SessionState.mode = com.droiddeck.launcher.session.SessionService.MODE_STEAM
        // Use a custom game profile with gpuMin = 1 (level 1), gpuMax = 2 (level 0).
        PowerManager.setSteamGame("12345")
        val cfg = PowerConfig(enabled = true, mode = PowerMode.CUSTOM, budget = 100, gpuMin = 1)
        PowerStore.save(context, "12345", cfg, perGame = true)
        PowerManager.ui.config = cfg

        failWrite = true
        PowerManager.step()
        assertEquals(2, curGpuMin)

        failWrite = false
        scripts.clear()
        PowerManager.step()
        assertTrue(scripts.any { "${PowerNodes.GPU_MIN_LEVEL}" in it })
        assertEquals(1, curGpuMin)
        PowerManager.setSteamGame(null)
        PowerStore.forgetGame(context, "12345")
    }
}
