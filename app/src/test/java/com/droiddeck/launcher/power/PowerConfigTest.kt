package com.droiddeck.launcher.power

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
@Config(sdk = [28], manifest = Config.NONE)
class PowerConfigTest {
    private val context = RuntimeEnvironment.getApplication()

    @Test fun aConfigRoundTrips() {
        val config = PowerConfig(
            enabled = true, mode = PowerMode.CUSTOM, bias = Bias.MAX, targetFps = 40, budget = 65,
            clusterMax = listOf(3, null, 7), clusterMin = listOf(null, 2), gpuMax = 5, governor = "powersave",
            fan = FanMode.CURVE, fanTargetC = 70, fanShiftC = -3, fanCurve = FanCurve(listOf(40 to 5, 80 to 90)),
        )
        assertEquals(config, PowerConfig.decode(config.encode()))
    }

    @Test fun aGovernorNameThatCouldEscapeTheShellIsDropped() {
        assertNull(PowerConfig.decode("""{"gov":"walt; reboot"}""")!!.governor)
        assertEquals("schedutil", PowerConfig.decode("""{"gov":"schedutil"}""")!!.governor)
    }

    @Test fun nothingIsOnUntilTheUserSaysSo() {
        val fresh = PowerConfig()
        assertFalse(fresh.enabled)
        assertEquals(FanMode.STOCK, fresh.fan)
        assertNull(PowerConfig.decode("garbage"))
        assertNull(PowerConfig.decode(null))
    }

    @Test fun outOfRangeValuesAreClamped() {
        val decoded = PowerConfig.decode("""{"fps":9999,"budget":-4,"fanT":5,"fanS":99,"mode":"nope"}""")!!
        assertEquals(240, decoded.targetFps)
        assertEquals(0, decoded.budget)
        assertEquals(50, decoded.fanTargetC)
        assertEquals(15, decoded.fanShiftC)
        assertEquals(PowerMode.AUTO, decoded.mode)
    }

    @Test fun aGameKeepsItsOwnSettingsAndTheRestShareOne() {
        PowerStore.save(context, "123", PowerConfig(enabled = true, targetFps = 30), perGame = false)
        assertFalse(PowerStore.hasGameConfig(context, "123"))
        assertEquals(30, PowerStore.load(context, "999").targetFps)
        PowerStore.save(context, "123", PowerConfig(enabled = true, targetFps = 45), perGame = true)
        assertTrue(PowerStore.hasGameConfig(context, "123"))
        assertEquals(45, PowerStore.load(context, "123").targetFps)
        assertEquals(30, PowerStore.load(context, "999").targetFps)
        PowerStore.forgetGame(context, "123")
        assertEquals(30, PowerStore.load(context, "123").targetFps)
    }

    @Test fun theForeignChoiceIsRememberedUntilCleared() {
        assertNull(PowerStore.foreignChoice(context))
        PowerStore.setForeignChoice(context, ForeignChoice.TAKE_OVER)
        assertEquals(ForeignChoice.TAKE_OVER, PowerStore.foreignChoice(context))
        PowerStore.setForeignChoice(context, null)
        assertNull(PowerStore.foreignChoice(context))
    }

    @Test fun learnedCeilingsAreKeyedByGameTargetAndBias() {
        PowerStore.saveLearned(context, "7", 60, Bias.COOL, intArrayOf(3, 4, 2))
        assertEquals(listOf(3, 4, 2), PowerStore.learned(context, "7", 60, Bias.COOL)!!.toList())
        assertNull(PowerStore.learned(context, "7", 30, Bias.COOL))
        assertNull(PowerStore.learned(context, "7", 60, Bias.MAX))
    }

    @Test fun aSnapshotSurvivesUntilItIsCleared() {
        PowerStore.setSnapshot(context, "{}")
        assertEquals("{}", PowerStore.snapshot(context))
        PowerStore.setSnapshot(context, null)
        assertNull(PowerStore.snapshot(context))
    }
}
