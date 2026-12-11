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
        PowerManager.onSessionStop(RuntimeEnvironment.getApplication())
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
}
