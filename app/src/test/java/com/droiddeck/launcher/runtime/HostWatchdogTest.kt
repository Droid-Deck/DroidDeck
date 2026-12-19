package com.droiddeck.launcher.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteOrder
import java.nio.channels.FileChannel

class HostWatchdogTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun parsesStartTicksAcrossParenthesesAndSpacesInComm() {
        val fields = listOf("S", "123") + List(17) { "0" } + listOf("987654321", "42")
        val stat = "4567 (wine (64 bit) helper) " + fields.joinToString(" ") + "\n"
        assertEquals(987654321L, HostWatchdog.parseStartTicks(stat))
        assertEquals(0L, HostWatchdog.parseStartTicks("broken"))
        assertEquals(0L, HostWatchdog.parseStartTicks("1 (short) S 1 0"))
    }

    @Test fun tableHeaderAndSlotBinaryLayoutMatchNativeStruct() {
        val file = temporary.newFile("watchdog.bin")
        RandomAccessFile(file, "rw").use { raf ->
            raf.setLength(HostWatchdog.TABLE_BYTES.toLong())
            val buf = raf.channel.map(FileChannel.MapMode.READ_WRITE, 0, HostWatchdog.TABLE_BYTES.toLong())
            HostWatchdog.initTableBuffer(buf, hostPid = 4242, hostUid = 10148, hostStart = 555666L)
            HostWatchdog.writeSlot(buf, 0, pid = 7001, startTicks = 888999L)
            HostWatchdog.writeSlot(buf, HostWatchdog.MAX_WORKERS + 3, pid = 7002, startTicks = 111222L)

            buf.order(ByteOrder.nativeOrder())
            assertEquals(HostWatchdog.MAGIC, buf.getInt(0))
            assertEquals(HostWatchdog.VERSION, buf.getInt(4))
            assertEquals(4242, buf.getInt(8))
            assertEquals(10148, buf.getInt(12))
            assertEquals(555666L, buf.getLong(16))
            assertEquals(HostWatchdog.TOTAL_SLOTS, buf.getInt(24))

            assertEquals(888999L, buf.getLong(HostWatchdog.HEADER_BYTES))
            assertEquals(7001, buf.getInt(HostWatchdog.HEADER_BYTES + 8))

            val extraOff = HostWatchdog.HEADER_BYTES + (HostWatchdog.MAX_WORKERS + 3) * HostWatchdog.SLOT_BYTES
            assertEquals(111222L, buf.getLong(extraOff))
            assertEquals(7002, buf.getInt(extraOff + 8))
        }
    }

    @Test fun cleansOnlyStaleTableFilesFromDeadPids() {
        val dir = temporary.newFolder("watchdog")
        val dead = File(dir, "watchdog-1111-1.bin").apply { writeText("dead") }
        val alive = File(dir, "watchdog-2222-1.bin").apply { writeText("alive") }
        val own = File(dir, "watchdog-3333-1.bin").apply { writeText("own") }
        val other = File(dir, "unrelated.bin").apply { writeText("other") }

        HostWatchdog.cleanStaleTableFiles(dir, ownPid = 3333) { pid -> pid == 2222 }

        assertFalse(dead.exists())
        assertTrue(alive.exists())
        assertTrue(own.exists())
        assertTrue(other.exists())
    }

    @Test fun probeStartTicksDistinguishesSameGoneAndUnreadable() {
        val proc = temporary.newFolder("proc")
        val fields = listOf("S", "123") + List(17) { "0" } + listOf("77777", "42")
        val pidDir = File(proc, "4242").apply { mkdirs() }
        val statFile = File(pidDir, "stat").apply { writeText("4242 (ddwatchdog) " + fields.joinToString(" ") + "\n") }

        assertEquals(HostWatchdog.WatchdogProbe.SAME, HostWatchdog.probeStartTicks(4242, 77777L, proc))
        assertEquals(HostWatchdog.WatchdogProbe.GONE, HostWatchdog.probeStartTicks(4242, 88888L, proc))
        assertEquals(HostWatchdog.WatchdogProbe.GONE, HostWatchdog.probeStartTicks(9999, 77777L, proc))

        statFile.writeText("broken")
        assertEquals(HostWatchdog.WatchdogProbe.UNKNOWN, HostWatchdog.probeStartTicks(4242, 77777L, proc))

        // Open failure (FileNotFoundException on unreadable stat) while /proc/<pid> exists must return UNKNOWN, not GONE.
        statFile.writeText("4242 (ddwatchdog) " + fields.joinToString(" ") + "\n")
        val unreadable = emptySet<java.nio.file.attribute.PosixFilePermission>()
        val readable = setOf(
            java.nio.file.attribute.PosixFilePermission.OWNER_READ,
            java.nio.file.attribute.PosixFilePermission.OWNER_WRITE,
        )
        java.nio.file.Files.setPosixFilePermissions(statFile.toPath(), unreadable)
        try {
            if (!statFile.canRead()) {
                assertEquals(HostWatchdog.WatchdogProbe.UNKNOWN, HostWatchdog.probeStartTicks(4242, 77777L, proc))
            }
        } finally {
            java.nio.file.Files.setPosixFilePermissions(statFile.toPath(), readable)
        }
    }

    @Test fun waitAndTerminateWatchdogRetriesUnknownWithinDeadlineWithoutBlindKill() {
        var now = 0L
        val killed = ArrayList<Int>()
        val recovered = ArrayDeque(listOf(
            HostWatchdog.WatchdogProbe.UNKNOWN,
            HostWatchdog.WatchdogProbe.UNKNOWN,
            HostWatchdog.WatchdogProbe.SAME,
        ))
        val finalRecovered = HostWatchdog.waitAndTerminateWatchdog(
            pid = 4242,
            timeoutMs = 30L,
            probe = { if (recovered.size > 1) recovered.removeFirst() else recovered.first() },
            kill = { killed.add(it) },
            sleep = { now += it * 1_000_000L },
            nowNanos = { now },
        )
        assertEquals(HostWatchdog.WatchdogProbe.SAME, finalRecovered)
        assertEquals(listOf(4242), killed)

        now = 0L
        killed.clear()
        val persistentUnknown = HostWatchdog.waitAndTerminateWatchdog(
            pid = 4242,
            timeoutMs = 30L,
            probe = { HostWatchdog.WatchdogProbe.UNKNOWN },
            kill = { killed.add(it) },
            sleep = { now += it * 1_000_000L },
            nowNanos = { now },
        )
        assertEquals(HostWatchdog.WatchdogProbe.UNKNOWN, persistentUnknown)
        assertEquals(30_000_000L, now)
        assertTrue("Must not kill when identity stayed unreadable", killed.isEmpty())
    }
}
