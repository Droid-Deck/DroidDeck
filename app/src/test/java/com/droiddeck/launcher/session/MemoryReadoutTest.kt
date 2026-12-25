package com.droiddeck.launcher.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class MemoryReadoutTest {
    @get:Rule val folder = TemporaryFolder()

    private fun process(proc: File, pid: Int, uid: Int, anonKb: Long, vararg env: String, maps: String = "") {
        File(proc, "$pid").apply {
            mkdirs()
            File(this, "status").writeText("Name:\tp$pid\nUid:\t$uid\t$uid\t$uid\t$uid\nRssAnon:\t $anonKb kB\nRssShmem:\t 0 kB\n")
            File(this, "environ").writeBytes(env.joinToString("\u0000", postfix = "\u0000").toByteArray())
            File(this, "maps").writeText(maps)
        }
    }

    @Test fun guestWorkersOutsideTheAppProcessTreeAreCounted() {
        val proc = folder.newFolder("proc")
        val kgsl = "7b00000000-7b40000000 rw-s 00000000 00:0d 300                           /dev/kgsl-3d0\n"
        process(proc, 100, 10181, 150_000)
        process(proc, 200, 10181, 6_000_000, "WINEPREFIX=/root/pfx", maps = kgsl)
        process(proc, 300, 10181, 400_000, "DISPLAY=:0")
        process(proc, 400, 1000, 9_000_000, "WINEPREFIX=/other", maps = kgsl)
        File(proc, "meminfo").writeText("MemTotal: 1 kB\n")
        val split = MemoryReadout.split(proc, self = 100, uid = 10181, kgslGpuKb = null)
        assertEquals(6_000_000L, split.gameKb)
        assertEquals(550_000L, split.droiddeckKb)
        assertEquals(1_048_576L, split.gpuKb)
        assertNull(split.kgslGpuKb)
    }

    @Test fun theKgslCounterWinsOverMappedGpuMemory() {
        val proc = folder.newFolder("proc")
        process(proc, 100, 10181, 150_000, "WINEPREFIX=/root/pfx", maps = "7b00000000-7b00100000 rw-s 00000000 00:0d 300 /dev/kgsl-3d0\n")
        val split = MemoryReadout.split(proc, self = 100, uid = 10181, kgslGpuKb = 2_048)
        assertEquals(0L, split.gameKb)
        assertEquals(150_000L, split.droiddeckKb)
        assertEquals(2_048L, split.gpuKb)
        assertEquals(2_048L, split.kgslGpuKb)
    }

    private val meminfo = """
        MemTotal:       11379920 kB
        MemFree:          527864 kB
        MemAvailable:    3235768 kB
        Buffers:            1024 kB
        SwapTotal:      16777212 kB
        SwapFree:       10358080 kB
    """.trimIndent()

    @Test fun mappedGpuMemoryIsReadAgainOnceItIsOld() {
        var now = 5_000L
        val mapped = MemoryReadout.MappedGpu(keepMs = 55_000) { now }
        var value = 0L
        val seen = listOf(0L, 10_000L, 40_000L, 10_000L, 600_000L).map { now += it; mapped.kb { ++value } }
        assertEquals(listOf(1L, 1L, 1L, 2L, 3L), seen)
    }

    @Test fun memoryAndSwapInUseComeFromMeminfo() {
        val device = MemoryReadout.parseMeminfo(meminfo)!!
        assertEquals(11379920L - 3235768L, device.usedKb)
        assertEquals(16777212L - 10358080L, device.swapUsedKb)
        assertEquals(0L, MemoryReadout.parseMeminfo("MemTotal: 100 kB\nMemAvailable: 40 kB\n")!!.swapUsedKb)
        assertNull(MemoryReadout.parseMeminfo("MemTotal: 100 kB\n"))
    }

    @Test fun aProcessCountsItsResidentAnonymousAndSharedMemory() {
        val status = """
            Name:	Diablo IV.exe
            VmRSS:	 2000000 kB
            RssAnon:	 1500000 kB
            RssFile:	  400000 kB
            RssShmem:	  100000 kB
            VmSwap:	  300000 kB
        """.trimIndent()
        assertEquals(1600000L, MemoryReadout.residentKb(status))
        assertEquals(0L, MemoryReadout.residentKb("Name:\tkthreadd\n"))
    }

    @Test fun theGameIsWhatRunsInAWinePrefix() {
        fun env(vararg vars: String) = vars.joinToString("\u0000", postfix = "\u0000").toByteArray()
        assertTrue(MemoryReadout.inWinePrefix(env("HOME=/root", "WINEPREFIX=/root/pfx", "DISPLAY=:0")))
        assertTrue(MemoryReadout.inWinePrefix("WINEPREFIX=/x".toByteArray()))
        assertFalse(MemoryReadout.inWinePrefix(env("HOME=/root", "STEAM_COMPAT_DATA_PATH=/x", "MY_WINEPREFIX=/y")))
        assertFalse(MemoryReadout.inWinePrefix(ByteArray(0)))
    }

    @Test fun androidIsWhatIsLeftOfTheMemoryInUse() {
        val device = MemoryReadout.Device(totalKb = 10_000, availableKb = 3_000, swapTotalKb = 0, swapFreeKb = 0)
        assertEquals(3_000L, MemoryReadout.androidKb(device, MemoryReadout.Split(gameKb = 2_000, droiddeckKb = 1_000, gpuKb = 1_000, kgslGpuKb = 1_000)))
        assertEquals(4_000L, MemoryReadout.androidKb(device, MemoryReadout.Split(gameKb = 2_000, droiddeckKb = 1_000, gpuKb = null)))
        assertEquals(4_000L, MemoryReadout.androidKb(device, MemoryReadout.Split(gameKb = 2_000, droiddeckKb = 1_000, gpuKb = 1_000)))
        assertEquals(0L, MemoryReadout.androidKb(device, MemoryReadout.Split(gameKb = 6_000, droiddeckKb = 2_000, gpuKb = 1_000, kgslGpuKb = 1_000)))
    }

    @Test fun gpuMemoryIsWhatTheGpuNodesMapIntoAProcess() {
        val maps = """
            7a00000000-7a00200000 rw-s 100000000 00:0c 512                          /dev/dri/renderD128
            7a00200000-7a00600000 rw-s 100200000 00:0c 512                          /dev/dri/renderD128
            7b00000000-7b00100000 rw-s 00000000 00:0d 300                           /dev/kgsl-3d0
            7c00000000-7c40000000 rw-p 00000000 00:00 0                             [anon:dalvik-main space]
            7d00000000-7d00400000 rw-s 00000000 00:0e 77                            /dmabuf:
            7e00000000-7e00100000 r--p 00000000 fd:00 1234                          /data/app/lib/arm64/libdroiddeck.so
        """.trimIndent()
        assertEquals(2048L + 4096L + 1024L, MemoryReadout.gpuMappedKb(maps.lineSequence()))
        assertEquals(0L, MemoryReadout.gpuMappedKb(maps.lineSequence().drop(3)))
        assertEquals(0L, MemoryReadout.gpuMappedKb(emptySequence()))
    }

    @Test fun theLogLineSaysEveryPartInMegabytes() {
        val device = MemoryReadout.Device(totalKb = 11_379_920, availableKb = 1_048_576, swapTotalKb = 16_777_212, swapFreeKb = 8_388_606)
        val split = MemoryReadout.Split(gameKb = 2_097_152, droiddeckKb = 524_288, gpuKb = 3_145_728, kgslGpuKb = 3_145_728)
        assertEquals(
            "used 10089/11113 MB, available 1024 MB, swap 8191/16383 MB | game 2048, droiddeck 512, android 4457, gpu 3072 MB",
            MemoryLog.line(device, split),
        )
        assertTrue(MemoryLog.line(device, split.copy(gpuKb = null)).endsWith("gpu ? MB"))
    }

    @Test fun aLogThatStopsWithoutMemoryAndSwapEndedExhausted() {
        fun logged(availableMb: Long, swapFreeMb: Long) = "12-24 12:35:39.926  9894 10270 I Memory  : " + MemoryLog.line(
            MemoryReadout.Device(3538 * 1024L, availableMb * 1024, 2194 * 1024L, swapFreeMb * 1024),
            MemoryReadout.Split(gameKb = 1024, droiddeckKb = 1024, gpuKb = null),
        )
        val other = "12-24 12:35:40.100  9894  9894 I SessionService: x"
        assertTrue(MemoryLog.endsExhausted(sequenceOf(logged(900, 1000), logged(119, 0), other)))
        assertFalse(MemoryLog.endsExhausted(sequenceOf(logged(119, 0), logged(900, 1000), other)))
        assertFalse(MemoryLog.endsExhausted(sequenceOf(logged(119, 500))))
        assertFalse(MemoryLog.endsExhausted(sequenceOf(logged(300, 0))))
        assertFalse(MemoryLog.endsExhausted(sequenceOf(other)))
    }

    @Test fun singlePassParsersIgnoreMalformedLinesAndSubstrings() {
        assertNull(MemoryReadout.parseMeminfo("OtherMemTotal: 100 kB\nMemAvailable: 50 kB\n"))
        assertNull(MemoryReadout.parseMeminfo("MemTotal: 100 MB\nMemAvailable: 50 kB\n"))
        val device = MemoryReadout.parseMeminfo("MemTotal:\t 1024 kB\r\nMemAvailable:\t512 kB\r\nSwapTotal: 256 kB\r\nSwapFree: 128 kB\r\n")!!
        assertEquals(512L, device.usedKb)
        assertEquals(128L, device.swapUsedKb)

        val maps = sequenceOf(
            "zzzz-7a00200000 rw-s 0 00:0c 1 /dev/dri/renderD128",
            "7b00000000-7b00100000 rw-s 0 00:0d 300 /dev/kgsl-3d0",
        )
        assertEquals(1024L, MemoryReadout.gpuMappedKb(maps))
    }
}
