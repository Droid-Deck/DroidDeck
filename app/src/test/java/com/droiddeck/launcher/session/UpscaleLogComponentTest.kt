package com.droiddeck.launcher.session

import com.droiddeck.launcher.files.FileStamp
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UpscaleLogComponentTest {
    @get:Rule val tmp = TemporaryFolder()
    private val status = """
        layer=1
        npu_state=ready
        backend_tag=FSR4.1-Lite-NPU
        render=852x479
        output=1280x720
        gpu_us=3194
        htp_us=5300
        dispatches=6817
        reason=ok_fsr412_lite_npu_async
        ts_ms=1797204804999
    """.trimIndent()

    @Test fun frameTimesDoNotMakeANewStatusLine() {
        val later = status.replace("gpu_us=3194", "gpu_us=2900").replace("ts_ms=1797204804999", "ts_ms=1797204805999")
        assertEquals(UpscaleLogComponent.statusKey(status), UpscaleLogComponent.statusKey(later))
        assertEquals("layer=1 npu_state=ready backend_tag=FSR4.1-Lite-NPU render=852x479 output=1280x720 reason=ok_fsr412_lite_npu_async",
            UpscaleLogComponent.statusKey(status))
    }

    @Test fun aChangedReasonMakesANewStatusLine() {
        val failed = status.replace("reason=ok_fsr412_lite_npu_async", "reason=npu_failed")
        assertTrue(UpscaleLogComponent.statusKey(status) != UpscaleLogComponent.statusKey(failed))
    }

    @Test fun theLaunchScanIsOneLine() {
        assertEquals("app=3094516493 files=nvngx_dlss.dll upscaler=1", UpscaleLogComponent.oneLine("app=3094516493\nfiles=nvngx_dlss.dll\nupscaler=1\n"))
        assertEquals("(empty)", UpscaleLogComponent.oneLine(null))
    }

    @Test fun theNpuCheckSaysWhatWasFound() {
        assertEquals("NPU check: chip CQ8725S, FastRPC yes, NPU ready (v79, DroidDeck's QNN)",
            UpscaleLogComponent.npuLine("CQ8725S", true, UpscaleComponent.Npu("v79", systemLibs = false), null))
        assertEquals("NPU check: chip CQ8725S, FastRPC no, NPU switched off (v79, no FastRPC)",
            UpscaleLogComponent.npuLine("CQ8725S", false, null, "v79"))
        assertEquals("NPU check: chip ?, FastRPC no, NPU none for this chip", UpscaleLogComponent.npuLine("", false, null, null))
    }

    @Test fun theLayerLogTakesThisAppsNpuLinesSinceTheSessionStarted() {
        val command = UpscaleLogComponent.command(1797204804999, 10138)
        assertTrue(command.startsWith("/system/bin/logcat -v threadtime -T 1797204804.999 --uid=10138 --regex="))
        assertTrue(command.contains("fastrpc") && command.contains("QNN"))
        assertEquals("the regex stays one argument", 7, command.split(' ').size)
    }

    @Test fun statusKeyHandlesCrLfWhitespaceAndEmptyLines() {
        val crlf = "  layer=1 \r\n\r\n  gpu_us = 123 \r\n  ts_ms=999\r\nnoequals\r\n  reason=ok  \r\n"
        assertEquals("layer=1 reason=ok", UpscaleLogComponent.statusKey(crlf))
        assertEquals("", UpscaleLogComponent.statusKey("gpu_us=1\nhtp_us=2\ndispatches=3\nts_ms=4\n"))
    }

    @Test fun pollerSkipsUnchangedSettledStatusReadsAndRetriesFailures() {
        val dir = tmp.newFolder("upscale-run")
        val scanFile = File(dir, "game")
        val statusFile = File(dir, "status")
        val since = 10_000L
        var now = 20_000L
        var scanReads = 0
        var statusReads = 0
        var failStatusRead = false
        var currentScanStamp: FileStamp? = null
        var currentStatusStamp: FileStamp? = null
        val scans = ArrayList<String?>()
        val statuses = ArrayList<Pair<String, String?>>()

        val state = UpscaleLogComponent.State(
            since = since,
            stampOf = { file -> if (file == scanFile) currentScanStamp else currentStatusStamp },
            readFile = { file ->
                if (file == scanFile) {
                    scanReads++
                    runCatching { file.readText() }.getOrNull()
                } else {
                    statusReads++
                    if (failStatusRead) null else runCatching { file.readText() }.getOrNull()
                }
            },
        )

        scanFile.writeText("app=123\nupscaler=1\n")
        currentScanStamp = FileStamp("scan-1", scanFile.length(), 15_000_000_000L, isFile = true, isDirectory = false)
        statusFile.writeText(status)
        currentStatusStamp = FileStamp("status-1", statusFile.length(), 16_000_000_000L, isFile = true, isDirectory = false)

        state.poll(scanFile, statusFile, now, onScan = scans::add) { s, k -> statuses.add(s to k); true }
        assertEquals(1, scanReads)
        assertEquals(1, statusReads)
        assertEquals(1, scans.size)
        assertEquals(1, statuses.size)
        assertEquals(UpscaleLogComponent.statusKey(status), statuses.single().second)

        state.poll(scanFile, statusFile, now + 1_000L, onScan = scans::add) { s, k -> statuses.add(s to k); true }
        assertEquals(1, scanReads)
        assertEquals(1, statusReads)

        val updated = status.replace("ts_ms=1797204804999", "ts_ms=1797204805999")
        statusFile.writeText(updated)
        currentStatusStamp = FileStamp("status-1", statusFile.length(), 17_000_000_000L, isFile = true, isDirectory = false)
        failStatusRead = true
        state.poll(scanFile, statusFile, now + 2_000L, onScan = scans::add) { s, k -> statuses.add(s to k); true }
        assertEquals(2, statusReads)
        assertEquals(1, statuses.size)

        failStatusRead = false
        state.poll(scanFile, statusFile, now + 3_000L, onScan = scans::add) { s, k -> statuses.add(s to k); true }
        assertEquals(3, statusReads)
        assertEquals(2, statuses.size)
        assertEquals(null, statuses[1].second)

        now = 17_000L + 20L
        val racy = status.replace("reason=ok_fsr412_lite_npu_async", "reason=fallback")
        statusFile.writeText(racy)
        currentStatusStamp = FileStamp("status-1", statusFile.length(), 17_000_000_001L, isFile = true, isDirectory = false)
        state.poll(scanFile, statusFile, now, onScan = scans::add) { s, k -> statuses.add(s to k); true }
        state.poll(scanFile, statusFile, now + 5L, onScan = scans::add) { s, k -> statuses.add(s to k); true }
        assertEquals(5, statusReads)
        assertEquals("layer=1 npu_state=ready backend_tag=FSR4.1-Lite-NPU render=852x479 output=1280x720 reason=fallback", statuses[2].second)
    }

    @Test fun pollerInvalidatesOldStatusOnFailedScanRetriesReplacedScanAndRetriesClosedLog() {
        val dir = tmp.newFolder("upscale-edge")
        val scanFile = File(dir, "game")
        val statusFile = File(dir, "status")
        var currentScanStamp: FileStamp? = null
        var currentStatusStamp: FileStamp? = null
        var failScanRead = false
        var replaceScanMidRead = false
        var logOpen = false
        var writeSucceeds = true
        var clearedCount = 0
        var statusReads = 0
        val scans = ArrayList<String?>()
        val statuses = ArrayList<Pair<String, String?>>()

        val state = UpscaleLogComponent.State(
            since = 10_000L,
            stampOf = { file -> if (file == scanFile) currentScanStamp else currentStatusStamp },
            readFile = { file ->
                if (file == scanFile) {
                    if (failScanRead) {
                        null
                    } else {
                        val text = file.readText()
                        if (replaceScanMidRead) {
                            replaceScanMidRead = false
                            file.writeText("app=999\nupscaler=1\n")
                            currentScanStamp = FileStamp("scan-3", file.length(), 19_000_000_000L, isFile = true, isDirectory = false)
                        }
                        text
                    }
                } else {
                    statusReads++
                    file.readText()
                }
            },
            isOpen = { logOpen },
        )

        statusFile.writeText(status)
        currentStatusStamp = FileStamp("status-1", statusFile.length(), 15_000_000_000L, isFile = true, isDirectory = false)
        state.poll(scanFile, statusFile, 25_000L, { clearedCount++ }, scans::add) { s, k -> statuses.add(s to k); logOpen && writeSucceeds }
        assertEquals(1, statusReads)
        assertEquals(1, statuses.size)
        assertEquals(UpscaleLogComponent.statusKey(status), statuses[0].second)

        logOpen = true
        writeSucceeds = false
        state.poll(scanFile, statusFile, 26_000L, { clearedCount++ }, scans::add) { s, k -> statuses.add(s to k); logOpen && writeSucceeds }
        assertEquals(1, statusReads)
        assertEquals(2, statuses.size)
        assertEquals(UpscaleLogComponent.statusKey(status), statuses[1].second)

        writeSucceeds = true
        state.poll(scanFile, statusFile, 26_500L, { clearedCount++ }, scans::add) { s, k -> statuses.add(s to k); logOpen && writeSucceeds }
        assertEquals(1, statusReads)
        assertEquals(3, statuses.size)
        assertEquals(UpscaleLogComponent.statusKey(status), statuses[2].second)

        state.poll(scanFile, statusFile, 27_000L, { clearedCount++ }, scans::add) { s, k -> statuses.add(s to k); logOpen && writeSucceeds }
        assertEquals(1, statusReads)
        assertEquals(3, statuses.size)

        val savedStatusStamp = currentStatusStamp
        currentStatusStamp = null
        state.poll(scanFile, statusFile, 27_500L, { clearedCount++ }, scans::add) { s, k -> statuses.add(s to k); logOpen && writeSucceeds }
        currentStatusStamp = savedStatusStamp
        state.poll(scanFile, statusFile, 28_000L, { clearedCount++ }, scans::add) { s, k -> statuses.add(s to k); logOpen && writeSucceeds }
        assertEquals(2, statusReads)
        assertEquals(4, statuses.size)
        assertEquals(null, statuses[3].second)

        scanFile.writeText("app=111\nupscaler=1\n")
        currentScanStamp = FileStamp("scan-2", scanFile.length(), 30_000_000_000L, isFile = true, isDirectory = false)
        failScanRead = true
        state.poll(scanFile, statusFile, 35_000L, { clearedCount++ }, scans::add) { s, k -> statuses.add(s to k); logOpen && writeSucceeds }
        assertEquals(1, clearedCount)
        assertEquals(0, scans.size)

        failScanRead = false
        replaceScanMidRead = true
        state.poll(scanFile, statusFile, 36_000L, { clearedCount++ }, scans::add) { s, k -> statuses.add(s to k); logOpen && writeSucceeds }
        assertEquals(0, scans.size)

        state.poll(scanFile, statusFile, 37_000L, { clearedCount++ }, scans::add) { s, k -> statuses.add(s to k); logOpen && writeSucceeds }
        assertEquals(listOf("app=999\nupscaler=1\n"), scans)

        currentStatusStamp = FileStamp("status-2", statusFile.length(), 20_000_000_000L, isFile = true, isDirectory = false)
        state.poll(scanFile, statusFile, 38_000L, { clearedCount++ }, scans::add) { s, k -> statuses.add(s to k); logOpen && writeSucceeds }
        assertEquals(3, statusReads)
        assertEquals(5, statuses.size)
        assertEquals(UpscaleLogComponent.statusKey(status), statuses[4].second)
    }
}
