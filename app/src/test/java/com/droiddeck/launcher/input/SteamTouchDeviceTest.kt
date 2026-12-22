package com.droiddeck.launcher.input

import java.io.RandomAccessFile
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SteamTouchDeviceTest {
    @get:Rule val tmp = TemporaryFolder()

    @After fun tearDown() {
        SteamTouchDevice.release()
    }

    @Test fun controlsMotionDisableAndUnplugPublishExpectedReports() {
        val ring = SteamTouchDevice.prepare(tmp.root)
        assertNotNull(ring)
        val dev = SteamTouchDevice.current!!
        val map = RandomAccessFile(ring!!, "rw").use { raf ->
            raf.channel.map(FileChannel.MapMode.READ_WRITE, 0, 256L).order(ByteOrder.LITTLE_ENDIAN)
        }

        dev.plugged = true
        // Enable gyro requested flag (OFF_SETTING30 = 132).
        map.putInt(132, 1)

        val sticks = shortArrayOf(100, -200, 300, -400)
        val pads = shortArrayOf(11, 22, 33, 44, 55, 66)
        dev.setControls(0x0102030405060708L, sticks, pads)

        assertEquals(2L, map.getLong(8))
        assertEquals(0x0102030405060708L, map.getLong(16))
        assertEquals(100.toShort(), map.getShort(16 + 8))
        assertEquals((-400).toShort(), map.getShort(16 + 14))
        assertEquals(66.toShort(), map.getShort(16 + 26))

        // Duplicate controls report is a no-op (seq unchanged).
        dev.setControls(0x0102030405060708L, sticks, pads)
        assertEquals(2L, map.getLong(8))

        // Motion preserves existing controls and clamps 2x gyro.
        dev.setMotion(shortArrayOf(10, -20, 30), shortArrayOf(500, 20_000, -20_000))
        assertEquals(4L, map.getLong(8))
        assertEquals(0x0102030405060708L, map.getLong(16))
        assertEquals(10.toShort(), map.getShort(16 + 28))
        assertEquals((-20).toShort(), map.getShort(16 + 30))
        assertEquals(30.toShort(), map.getShort(16 + 32))
        assertEquals(1000.toShort(), map.getShort(16 + 34))
        assertEquals(32767.toShort(), map.getShort(16 + 36))
        assertEquals((-32767).toShort(), map.getShort(16 + 38))

        dev.setControls(0x1112131415161718L, sticks, pads)
        assertEquals(6L, map.getLong(8))
        assertEquals(0x1112131415161718L, map.getLong(16))
        assertEquals(10.toShort(), map.getShort(16 + 28))
        assertEquals(32767.toShort(), map.getShort(16 + 36))

        dev.motionEnabled = false
        assertEquals(8L, map.getLong(8))
        assertEquals(0x1112131415161718L, map.getLong(16))
        for (offset in 28 until 40) {
            assertEquals("byte $offset should be zero", 0.toByte(), map.get(16 + offset))
        }

        dev.plugged = false
        assertEquals(10L, map.getLong(8))
        for (offset in 0 until SteamTouchDevice.REPORT_BYTES) {
            assertEquals("byte $offset should be zero after unplug", 0.toByte(), map.get(16 + offset))
        }
    }
}
