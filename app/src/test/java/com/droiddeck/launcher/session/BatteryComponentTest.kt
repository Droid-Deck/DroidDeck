package com.droiddeck.launcher.session

import android.content.Intent
import android.os.BatteryManager
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class BatteryComponentTest {
    @get:Rule val tmp = TemporaryFolder()
    private var battery: BatteryComponent? = null

    @After fun stop() { battery?.stop() }

    @Test fun oneAggregateBatteryKeepsOverlayPowerAndLifetimeConsistentWithQam() {
        val supplies = tmp.newFolder("power_supply")
        val vpower = tmp.newFolder("vpower")
        start(supplies, vpower, -2_000_000L)
        assertTelemetry(supplies, vpower)
    }

    @Test fun upgradingRemovesTheDuplicateRatherThanLeavingItForOverlayDiscovery() {
        val supplies = tmp.newFolder("power_supply")
        val vpower = tmp.newFolder("vpower")
        val legacy = File(supplies, "BAT0").apply { mkdirs() }
        File(legacy, "power_now").writeText("8000000\n")
        File(legacy, "charge_now").writeText("4000000\n")
        start(supplies, vpower, 2_000_000L)
        assertFalse(legacy.exists())
        assertTelemetry(supplies, vpower)
    }

    @Test fun vendorsReportingMilliampsGetTheSameEstimatesAsMicroamps() {
        val supplies = tmp.newFolder("power_supply")
        val vpower = tmp.newFolder("vpower")
        start(supplies, vpower, -2_000L)
        assertTelemetry(supplies, vpower)
        assertEquals("-2000000", File(supplies, "BAT1/current_now").readText().trim())
    }

    @Test fun chargingAtFullLevelIsReportedFullSoSteamStopsSaying99() {
        val supplies = tmp.newFolder("power_supply")
        val vpower = tmp.newFolder("vpower")
        start(supplies, vpower, 2_000_000L, BatteryManager.BATTERY_STATUS_CHARGING, 100)
        assertEquals("Full", File(supplies, "BAT1/status").readText().trim())
        assertEquals("Full", File(vpower, "battery_status").readText().trim())
        battery?.stop()
        start(supplies, vpower, 2_000_000L, BatteryManager.BATTERY_STATUS_CHARGING, 99)
        assertEquals("Charging", File(supplies, "BAT1/status").readText().trim())
    }

    private fun start(
        supplies: File, vpower: File, currentUa: Long,
        status: Int = BatteryManager.BATTERY_STATUS_DISCHARGING, level: Int = 50,
    ) {
        val context = RuntimeEnvironment.getApplication()
        context.sendStickyBroadcast(Intent(Intent.ACTION_BATTERY_CHANGED).apply {
            putExtra(BatteryManager.EXTRA_STATUS, status)
            putExtra(BatteryManager.EXTRA_LEVEL, level)
            putExtra(BatteryManager.EXTRA_SCALE, 100)
            putExtra(BatteryManager.EXTRA_VOLTAGE, 4000)
        })
        shadowOf(context.getSystemService(BatteryManager::class.java)).apply {
            setLongProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER, 4_000_000L)
            setLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW, currentUa)
            setLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE, currentUa)
        }
        battery = BatteryComponent(supplies, vpower).also { it.attach(context); it.start() }
    }

    private fun assertTelemetry(supplies: File, vpower: File) {
        val discovered = supplies.listFiles()!!.filter { it.name.contains("BAT") }
        assertEquals(listOf("BAT1"), discovered.map { it.name })
        fun read(name: String) = File(discovered.single(), name).readText().trim().toLong()
        assertEquals(8_000_000L, read("power_now"))
        assertEquals(16_000_000L, read("energy_now"))
        assertEquals(7200L, read("time_to_empty_now"))
        assertEquals("7200", File(vpower, "secs_until_shutdown_request").readText().trim())
        assertEquals("50.00", File(vpower, "battery_percent").readText().trim())
    }

    private fun snapshot(file: File): Pair<java.nio.file.attribute.FileTime, Any?> {
        val attrs = java.nio.file.Files.readAttributes(
            file.toPath(),
            java.nio.file.attribute.BasicFileAttributes::class.java,
            java.nio.file.LinkOption.NOFOLLOW_LINKS,
        )
        return attrs.lastModifiedTime() to attrs.fileKey()
    }

    @Test fun unchangedTicksSkipRewritingIdenticalFiles() {
        val supplies = tmp.newFolder("power_supply")
        val vpower = tmp.newFolder("vpower")
        start(supplies, vpower, -2_000_000L)
        val bat1 = File(supplies, "BAT1")
        val files = bat1.listFiles()!!.toList() + vpower.listFiles()!!.toList()
        val before = files.associateWith(::snapshot)
        val writesBefore = battery!!.diskWrites

        battery!!.write()

        assertEquals(writesBefore, battery!!.diskWrites)
        files.forEach { f ->
            assertEquals("unchanged file ${f.name} should not be rewritten", before[f], snapshot(f))
        }
    }

    @Test fun changedFieldsRewriteOnlyAffectedFilesAndRecreateMissingFiles() {
        val supplies = tmp.newFolder("power_supply")
        val vpower = tmp.newFolder("vpower")
        start(supplies, vpower, -2_000_000L, level = 50)
        val bat1 = File(supplies, "BAT1")
        val before = (bat1.listFiles()!!.toList() + vpower.listFiles()!!.toList()).associateWith(::snapshot)
        val writesBefore = battery!!.diskWrites

        val present = File(bat1, "present")
        assertTrue(present.delete())
        RuntimeEnvironment.getApplication().sendStickyBroadcast(Intent(Intent.ACTION_BATTERY_CHANGED).apply {
            putExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_DISCHARGING)
            putExtra(BatteryManager.EXTRA_LEVEL, 49)
            putExtra(BatteryManager.EXTRA_SCALE, 100)
            putExtra(BatteryManager.EXTRA_VOLTAGE, 4000)
        })

        battery!!.write()

        assertTrue(battery!!.diskWrites > writesBefore)
        assertEquals("49", File(bat1, "capacity").readText().trim())
        assertEquals("49.00", File(vpower, "battery_percent").readText().trim())
        assertEquals("1", present.readText().trim())
        assertNotEquals(before[File(bat1, "capacity")], snapshot(File(bat1, "capacity")))
        assertNotEquals(before[File(bat1, "uevent")], snapshot(File(bat1, "uevent")))
        assertNotEquals(before[File(vpower, "battery_percent")], snapshot(File(vpower, "battery_percent")))
        assertEquals(before[File(bat1, "type")], snapshot(File(bat1, "type")))
        assertEquals(before[File(bat1, "model_name")], snapshot(File(bat1, "model_name")))
        assertEquals(before[File(bat1, "manufacturer")], snapshot(File(bat1, "manufacturer")))
        assertEquals(before[File(vpower, "ac_status")], snapshot(File(vpower, "ac_status")))
    }

    @Test fun failedUeventWriteRetriesOnNextUnchangedTick() {
        val supplies = tmp.newFolder("power_supply")
        val vpower = tmp.newFolder("vpower")
        start(supplies, vpower, -2_000_000L, level = 50)
        val bat1 = File(supplies, "BAT1")
        val uevent = File(bat1, "uevent")
        val initialUevent = uevent.readText()
        assertTrue(initialUevent.contains("POWER_SUPPLY_CAPACITY=50\n"))

        // Block uevent write by replacing it with a non-empty directory while capacity changes to 49.
        assertTrue(uevent.delete())
        assertTrue(uevent.mkdirs())
        File(uevent, "blocker").writeText("x")
        RuntimeEnvironment.getApplication().sendStickyBroadcast(Intent(Intent.ACTION_BATTERY_CHANGED).apply {
            putExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_DISCHARGING)
            putExtra(BatteryManager.EXTRA_LEVEL, 49)
            putExtra(BatteryManager.EXTRA_SCALE, 100)
            putExtra(BatteryManager.EXTRA_VOLTAGE, 4000)
        })
        battery!!.write()
        assertEquals("49", File(bat1, "capacity").readText().trim())

        // Restore stale uevent file at old contents; next unchanged tick must still rewrite it.
        assertTrue(uevent.deleteRecursively())
        uevent.writeText(initialUevent)
        battery!!.write()
        assertTrue(uevent.readText().contains("POWER_SUPPLY_CAPACITY=49\n"))

        // Once recovered, a further unchanged tick skips rewriting uevent.
        val before = snapshot(uevent)
        val writesBefore = battery!!.diskWrites
        battery!!.write()
        assertEquals(writesBefore, battery!!.diskWrites)
        assertEquals(before, snapshot(uevent))
    }

    @Test fun outOfBandEditsAreDetectedAndRepairedOnNextUnchangedTick() {
        val supplies = tmp.newFolder("power_supply")
        val vpower = tmp.newFolder("vpower")
        start(supplies, vpower, -2_000_000L, level = 50)
        val bat1 = File(supplies, "BAT1")
        val acStatus = File(vpower, "ac_status")
        val capacity = File(bat1, "capacity")
        val uevent = File(bat1, "uevent")
        assertEquals("Disconnected", acStatus.readText().trim())

        // Simulate a same-length in-place edit that preserves original mtime, plus an edit to ac_status.
        val originalMtime = java.nio.file.Files.getLastModifiedTime(capacity.toPath())
        capacity.writeText("12\n")
        java.nio.file.Files.setLastModifiedTime(capacity.toPath(), originalMtime)
        assertEquals(originalMtime, java.nio.file.Files.getLastModifiedTime(capacity.toPath()))
        acStatus.writeText("Connected\n")

        battery!!.write()

        assertEquals("Disconnected", acStatus.readText().trim())
        assertEquals("50", capacity.readText().trim())
        assertTrue(uevent.readText().contains("POWER_SUPPLY_CAPACITY=50\n"))

        // Simulate an external edit to uevent alone; next unchanged tick repairs uevent too.
        uevent.writeText("POWER_SUPPLY_NAME=BAT1\nPOWER_SUPPLY_CAPACITY=12\n")
        battery!!.write()
        assertTrue(uevent.readText().contains("POWER_SUPPLY_CAPACITY=50\n"))
    }

    @Test fun stoppedComponentSkipsLateWrites() {
        val supplies = tmp.newFolder("power_supply")
        val vpower = tmp.newFolder("vpower")
        start(supplies, vpower, -2_000_000L, level = 50)
        battery!!.stop()
        val writesAfterStop = battery!!.diskWrites
        assertFalse(File(vpower, "ac_status").exists())

        battery!!.write()

        assertEquals(writesAfterStop, battery!!.diskWrites)
        assertFalse(File(vpower, "ac_status").exists())
    }
}
