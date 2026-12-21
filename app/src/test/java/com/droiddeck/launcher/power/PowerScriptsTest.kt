package com.droiddeck.launcher.power

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class PowerScriptsTest {
    private val hw = Hardware(
        listOf(Cluster(0, "0–2", listOf(300000, 600000, 900000)), Cluster(3, "3–6", listOf(500000, 1000000, 1500000))),
        Gpu(listOf(100_000_000L, 200_000_000L, 300_000_000L)),
    )
    private val max0 = "/sys/devices/system/cpu/cpufreq/policy0/scaling_max_freq"
    private val min0 = "/sys/devices/system/cpu/cpufreq/policy0/scaling_min_freq"

    @Test fun aCeilingIsUnlockedWrittenAndLocked() {
        val baseline = Limits(mapOf(0 to ClusterLimit(300000, 900000)), GpuLimit(2, 0))
        val lines = PowerScripts.limits(hw, Limits(mapOf(0 to ClusterLimit(300000, 600000)), null), baseline, emptyMap())
        assertEquals(listOf("chmod 666 $max0; echo 600000 > $max0; chmod 444 $max0"), lines)
    }

    @Test fun aFloorIsOnlyWrittenWhenTheCeilingHasToGoBelowIt() {
        val baseline = Limits(mapOf(0 to ClusterLimit(900000, 900000)), null)
        val lines = PowerScripts.limits(hw, Limits(mapOf(0 to ClusterLimit(600000, 600000)), null), baseline, emptyMap())
        assertEquals(3, lines.size)
        assertTrue(lines.first().contains(min0) && lines.last().contains(min0))
    }

    @Test fun theGpuFloorWidensBeforeTheCapWhenNeeded() {
        val baseline = Limits(emptyMap(), GpuLimit(minLevel = 1, maxLevel = 0))
        val lines = PowerScripts.limits(hw, Limits(emptyMap(), GpuLimit(minLevel = 2, maxLevel = 2)), baseline, emptyMap())
        assertTrue(lines[0].contains("min_pwrlevel") && lines[0].contains("echo 2"))
        assertTrue(lines[1].contains("max_pwrlevel") && lines[1].contains("echo 2"))
    }

    @Test fun restoreWritesEverythingBackWithTheOriginalModes() {
        val saved = Saved(
            Limits(mapOf(0 to ClusterLimit(300000, 900000)), GpuLimit(2, 0)),
            mapOf(max0 to "440", min0 to "644", PowerNodes.GPU_MAX_LEVEL to "644"),
            null,
        )
        val lines = PowerScripts.restore(hw, saved)
        assertTrue(lines.any { it == "chmod 666 $max0; echo 900000 > $max0; chmod 440 $max0" })
        assertTrue(lines.any { it.contains(min0) && it.endsWith("chmod 644 $min0") })
        assertTrue(lines.any { it.contains("max_pwrlevel") && it.endsWith("644 ${PowerNodes.GPU_MAX_LEVEL}") })
    }

    @Test fun everyLineFitsTheServiceCommandLimit() {
        val lines = PowerScripts.restore(hw, Saved(hw.stock(), emptyMap(), null))
        assertTrue(lines.all { it.length <= PowerWriter.MAX_COMMAND })
        val watch = PowerScripts.watchdog(lines, 12345, "/data/local/tmp/m", "/data/local/tmp/f.sh", "/data/local/tmp/w")
        assertTrue(watch.all { it.length <= PowerWriter.MAX_COMMAND })
        assertTrue(watch.any { it.contains("/proc/12345") && it.endsWith(">> /data/local/tmp/w") })
        assertEquals("setsid sh /data/local/tmp/w </dev/null >/dev/null 2>&1 &", watch.last())
    }

    @Test fun snapshotsRoundTrip() {
        val saved = Saved(
            Limits(mapOf(0 to ClusterLimit(902400, 1555200), 7 to ClusterLimit(1843200, 2092800)), GpuLimit(4, 0)),
            mapOf(max0 to "444"),
            FanSaved("4", null),
        )
        assertEquals(saved, PowerSnapshot.decode(PowerSnapshot.encode(saved)))
        assertEquals(FanSaved("6", "25000"), PowerSnapshot.decode(PowerSnapshot.encode(saved.copy(fan = FanSaved("6", "25000"))))!!.fan)
        assertNull(PowerSnapshot.decode("not json"))
        assertNull(PowerSnapshot.decode(null))
    }

    @Test fun clampKeepsCeilingsUnderTheBounds() {
        val bounds = Limits(mapOf(0 to ClusterLimit(600000, 900000), 3 to ClusterLimit(500000, 1000000)), GpuLimit(minLevel = 2, maxLevel = 1))
        val wild = Limits(mapOf(0 to ClusterLimit(100000, 5_000_000), 3 to ClusterLimit(2_000_000, 400000)), GpuLimit(minLevel = 0, maxLevel = 0))
        val out = PowerClamp.limits(hw, bounds, wild)
        assertEquals(900000, out.cpu[0]!!.maxKhz)
        assertEquals(ClusterLimit(500000, 500000), out.cpu[3])
        assertEquals(1, out.gpu!!.maxLevel)
        assertTrue(out.gpu!!.minLevel >= out.gpu!!.maxLevel)
    }

    @Test fun governorsAreWrittenPerClusterAndRestoredWithTheirMode() {
        val gov0 = PowerNodes.governor(0)
        val lines = PowerScripts.governors(hw, mapOf(0 to "powersave", 3 to "powersave"), mapOf(gov0 to "644"))
        assertEquals(2, lines.size)
        assertEquals("chmod 666 $gov0; echo powersave > $gov0; chmod 644 $gov0", lines[0])
        val saved = Saved(hw.stock(), emptyMap(), null, mapOf(0 to "walt"))
        assertTrue(PowerScripts.restore(hw, saved).any { it.contains("echo walt > $gov0") })
        assertEquals(saved, PowerSnapshot.decode(PowerSnapshot.encode(saved)))
    }

    @Test fun aLongRestoreLineIsAppendedInPiecesThatRebuildIt() {
        val saved = Saved(Limits(mapOf(0 to ClusterLimit(902400, 1555200)), null), mapOf(max0 to "440", min0 to "660"), null)
        val lines = PowerScripts.restore(hw, saved)
        val watch = PowerScripts.watchdog(lines, 99, "/data/local/tmp/ddpw.m", "/data/local/tmp/ddpw.sh", "/data/local/tmp/ddpw.w")
        assertTrue(watch.all { it.length <= PowerWriter.MAX_COMMAND })
        val rebuilt = StringBuilder()
        assertTrue(watch.contains("mv -f /data/local/tmp/ddpw.sh.new /data/local/tmp/ddpw.sh"))
        for (command in watch.filter { it.endsWith(">> /data/local/tmp/ddpw.sh.new") }) {
            val body = Regex("""^(printf '%s'|echo) '(.*)' >> \S+$""").find(command)!!
            rebuilt.append(body.groupValues[2])
            if (body.groupValues[1] == "echo") rebuilt.append("\n")
        }
        assertEquals(lines.joinToString("\n") + "\n", rebuilt.toString())
    }

    @Test fun theLoopWaitsOnAFifoAndSleepsOnlyWhenTheReadReturnsAtOnce() {
        val watch = PowerScripts.watchdog(listOf("echo 1 > /x"), 99, "/m", "/f.sh", "/w")
        val loop = StringBuilder()
        for (command in watch.filter { it.endsWith(">> /w") }) {
            val body = Regex("""^(printf '%s'|echo) '(.*)' >> /w$""").find(command)!!
            loop.append(body.groupValues[2])
        }
        val text = loop.toString()
        assertTrue(text.startsWith("mkfifo /w.p 2>/dev/null; while [ -e /proc/99 ] && [ -e /m ]; do "))
        assertTrue(text.contains("s=\$SECONDS; read -t 2 x <> /w.p 2>/dev/null; [ \$SECONDS -gt \$s ] || sleep 2; done"))
        assertEquals(1, Regex("sleep").findAll(text).count())
        assertTrue(text.endsWith("[ -e /m ] && sh /f.sh; rm -f /m /f.sh /w /w.p"))
    }

    @Test fun aRebuildWithoutLaunchingWritesBesideTheLiveScriptAndMovesItIn() {
        val watch = PowerScripts.watchdog(listOf("echo 1 > /x"), 7, "/m", "/f.sh", "/w", launch = false)
        assertEquals(": > /f.sh.new", watch.first())
        assertEquals("mv -f /f.sh.new /f.sh", watch.last())
        assertTrue(watch.none { it.contains("setsid") || it.contains(">> /w") || it.contains(">> /f.sh ") })
    }

    @Test fun anEmptyRebuildStillReplacesTheLiveScript() {
        val watch = PowerScripts.watchdog(emptyList(), 7, "/m", "/f.sh", "/w", launch = false)
        assertEquals(listOf(": > /f.sh.new", "mv -f /f.sh.new /f.sh"), watch)
    }

    @Test fun aRestoreIsConfirmedOnlyWhenCeilingsGovernorsAndModesReadBack() {
        val max0 = PowerNodes.scalingMax(0)
        val gov0 = PowerNodes.governor(0)
        val saved = Saved(
            Limits(mapOf(0 to ClusterLimit(300000, 900000)), GpuLimit(2, 0)),
            mapOf(max0 to "644", gov0 to "644", PowerNodes.GPU_MAX_LEVEL to "440"),
            null,
            governors = mapOf(0 to "walt"),
        )
        val expected = PowerScripts.expected(hw, saved)
        val values = mapOf(max0 to "900000", PowerNodes.GPU_MAX_LEVEL to "0", gov0 to "walt\n")
        val modes = mapOf(max0 to "644", gov0 to "644", PowerNodes.GPU_MAX_LEVEL to "440")
        assertEquals(emptyList<String>(), PowerScripts.mismatches(expected, values, modes))
        // The echo failed but the chmod after it worked: the value gives it away.
        assertEquals(listOf(max0), PowerScripts.mismatches(expected, values + (max0 to "600000"), modes))
        // A node left locked, or one that could not be read at all.
        assertEquals(listOf("$max0 (mode)"), PowerScripts.mismatches(expected, values, modes + (max0 to "444")))
        assertEquals(listOf(gov0), PowerScripts.mismatches(expected, values + (gov0 to null), modes))
        // After another tool took the limits, only the governor is ours to check.
        val governorsOnly = PowerScripts.expected(hw, saved, limits = false)
        assertEquals(mapOf(gov0 to "walt"), governorsOnly.first)
        assertEquals(mapOf(gov0 to "644"), governorsOnly.second)
    }

    @Test fun aSnapshotThatGaveItsLimitsAwayOnlyChecksWhatItStillRestores() {
        val max0 = PowerNodes.scalingMax(0)
        val gov0 = PowerNodes.governor(0)
        // What the watchdog and the next start keep after another tool took the limits: no limits, every original mode.
        val owned = Saved(
            Limits(emptyMap(), null),
            mapOf(max0 to "644", PowerNodes.scalingMin(0) to "644", gov0 to "644", PowerNodes.GPU_MAX_LEVEL to "440"),
            null,
            governors = mapOf(0 to "walt"),
        )
        val expected = PowerScripts.expected(hw, owned, limits = true)
        assertEquals(mapOf(gov0 to "walt"), expected.first)
        assertEquals(mapOf(gov0 to "644"), expected.second)
        // The ceiling still carries DroidDeck's lock, but it is the other tool's now: that alone must not block recovery.
        assertEquals(emptyList<String>(), PowerScripts.mismatches(expected, mapOf(gov0 to "walt"), mapOf(gov0 to "644", max0 to "444")))
    }

    @Test fun aManualFanIsHandedBackAsTheDevicesSmartProfile() {
        assertEquals("4", PowerFan.handBackMode(FanSaved("6", "25000")))
        assertEquals("1", PowerFan.handBackMode(FanSaved("1", null)))
        assertEquals("5", PowerFan.handBackMode(FanSaved("5", null)))
    }
}
