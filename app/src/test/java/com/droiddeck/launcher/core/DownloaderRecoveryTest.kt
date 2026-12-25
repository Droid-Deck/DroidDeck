package com.droiddeck.launcher.core

import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** A download keeps what arrived when the network goes away, whichever server it came from. */
class DownloaderRecoveryTest {
    private val data = Random(7).nextBytes(12 * MB)
    private val sha256 = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it.toInt() and 0xff) }
    private val servers = CopyOnWriteArrayList<Origin>()
    private val sent = AtomicLong()
    @Volatile private var cutAfter = Long.MAX_VALUE
    @Volatile private var offline = false
    private lateinit var dir: File
    private val workers = Downloader.parallelWorkers
    private val chunkBackoff = Downloader.chunkRetryBackoffMs

    @Before fun setUp() {
        dir = Files.createTempDirectory("downloader-recovery").toFile()
        Downloader.chunkRetryBackoffMs = 1L
    }

    @After fun tearDown() {
        servers.forEach { it.socket.close() }
        dir.deleteRecursively()
        Downloader.parallelWorkers = workers
        Downloader.chunkRetryBackoffMs = chunkBackoff
    }

    private inner class Origin(@Volatile var etag: String = "\"same\"", @Volatile var status: Int = 200, @Volatile var pauseMs: Long = 1L, val onRequest: () -> Unit = {}) {
        /** Bytes each answer sends before it breaks off, in turn; every answer then starts from the first byte. */
        @Volatile var breaksAfter: List<Int> = emptyList()
        val socket = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        val url = "http://127.0.0.1:${socket.localPort}/file.tar.zst"
        val requests = CopyOnWriteArrayList<String?>()

        init {
            servers += this
            Thread {
                runCatching { while (true) { val s = socket.accept(); Thread { runCatching { serve(s) } }.apply { isDaemon = true }.start() } }
            }.apply { isDaemon = true }.start()
        }

        private fun serve(s: Socket) = s.use {
            val input = it.getInputStream().bufferedReader(Charsets.ISO_8859_1)
            input.readLine() ?: return@use
            var range: String? = null
            var ifRange: String? = null
            while (true) {
                val line = input.readLine() ?: break
                if (line.isEmpty()) break
                if (line.startsWith("Range:", true)) range = line.substringAfter(':').trim()
                if (line.startsWith("If-Range:", true)) ifRange = line.substringAfter(':').trim()
            }
            // Linux can accept one more connection after close() while another thread waits in accept().
            if (offline || socket.isClosed) { it.setSoLinger(true, 0); return@use }
            requests += range
            onRequest()
            val out = it.getOutputStream()
            if (status != 200) { out.write("HTTP/1.1 $status No\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray()); return@use }
            val end = breaksAfter.takeIf { b -> b.isNotEmpty() }?.let { b -> b[(requests.size - 1) % b.size] }
            val spec = range?.takeIf { end == null }?.takeIf { ifRange == null || ifRange == etag }?.removePrefix("bytes=")
            val from = spec?.substringBefore('-')?.toInt() ?: 0
            val to = spec?.substringAfter('-')?.toIntOrNull() ?: (data.size - 1)
            val head = if (spec == null) "HTTP/1.1 200 OK\r\n" else "HTTP/1.1 206 Partial Content\r\nContent-Range: bytes $from-$to/${data.size}\r\n"
            out.write("${head}Accept-Ranges: bytes\r\nETag: $etag\r\nContent-Length: ${to - from + 1}\r\nConnection: close\r\n\r\n".toByteArray())
            var at = from
            while (at <= to) {
                if (end != null && at >= end) return@use
                if (offline || sent.get() >= cutAfter) { offline = true; it.setSoLinger(true, 0); return@use }
                val n = minOf(16 * 1024, to - at + 1)
                out.write(data, at, n)
                out.flush()
                sent.addAndGet(n.toLong())
                at += n
                Thread.sleep(pauseMs)
            }
        }
    }

    private fun fetch(target: File, vararg from: Origin, progress: MutableList<Float>? = null) = Downloader.downloadCandidates(
        from.first().url, from.map { it.url }, target, true, sha256, progress?.let { list -> java.util.function.Consumer<Float> { list += it } })

    private fun losesTheNetworkAndResumes(workerCount: Int) {
        Downloader.parallelWorkers = workerCount
        val direct = Origin(); val mirror = Origin()
        val target = File(dir, "file.tar.zst")
        cutAfter = 5L * MB
        assertFalse(fetch(target, direct, mirror))
        val arrived = sent.get()
        val kept = Downloader.completedBytes(target, sha256)
        assertTrue("kept $kept of $arrived bytes", kept >= arrived - workerCount * 512L * 1024)

        offline = false
        cutAfter = Long.MAX_VALUE
        val progress = CopyOnWriteArrayList<Float>()
        assertTrue(fetch(target, direct, mirror, progress = progress))
        assertArrayEquals(data, target.readBytes())
        assertTrue("sent ${sent.get()} for ${data.size}", sent.get() <= data.size + workerCount * 1024L * 1024)
        assertTrue("starts where it stopped: ${progress.first()}", progress.first() >= kept / data.size.toFloat() - 0.01f)
    }

    @Test fun singleStreamKeepsItsBytesWhenTheNetworkGoes() = losesTheNetworkAndResumes(1)

    @Test fun parallelDownloadKeepsUnfinishedChunksWhenTheNetworkGoes() = losesTheNetworkAndResumes(8)

    @Test fun anotherServerWithTheSameFileContinuesThePartial() {
        for (count in listOf(1, 8)) {
            Downloader.parallelWorkers = count
            val direct = Origin(); val mirror = Origin()
            val target = File(dir, "moved-$count.tar.zst")
            sent.set(0); cutAfter = 5L * MB; offline = false
            assertFalse(fetch(target, direct))
            offline = false; cutAfter = Long.MAX_VALUE
            direct.socket.close()
            assertTrue(fetch(target, direct, mirror))
            assertArrayEquals(data, target.readBytes())
            assertTrue("workers=$count sent ${sent.get()}", sent.get() <= data.size + count * 1024L * 1024)
        }
    }

    @Test fun anotherServerWithADifferentFileStartsOver() {
        Downloader.parallelWorkers = 1
        val direct = Origin(); val mirror = Origin(etag = "\"other\"")
        val target = File(dir, "file.tar.zst")
        cutAfter = 5L * MB
        assertFalse(fetch(target, direct))
        offline = false; cutAfter = Long.MAX_VALUE
        direct.socket.close()
        assertTrue(fetch(target, direct, mirror))
        assertArrayEquals(data, target.readBytes())
    }

    @Test fun aMirrorThatRefusesDoesNotCostThePartial() {
        for (count in listOf(1, 8)) {
            Downloader.parallelWorkers = count
            val direct = Origin(); val broken = Origin(status = 404)
            val target = File(dir, "refused-$count.tar.zst")
            sent.set(0); cutAfter = 5L * MB; offline = false
            assertFalse(fetch(target, direct))
            val kept = Downloader.completedBytes(target, sha256)
            offline = false; cutAfter = Long.MAX_VALUE
            direct.socket.close()
            assertFalse(fetch(target, direct, broken))
            val after = Downloader.completedBytes(target, sha256)
            assertTrue("workers=$count: $after of $kept bytes left", kept > 0 && after >= kept)
        }
    }

    @Test fun aFinishedFileIsNotFetchedAgain() {
        val direct = Origin()
        val target = File(dir, "file.tar.zst")
        assertTrue(fetch(target, direct))
        val asked = direct.requests.size
        assertTrue(fetch(target, direct))
        assertEquals("a finished, verified file needs no request", asked, direct.requests.size)
        target.writeBytes(ByteArray(data.size))
        assertTrue("a damaged file is fetched again", fetch(target, direct))
        assertArrayEquals(data, target.readBytes())
    }

    @Test fun aSlowMirrorHandsThePartialBackToTheServerThatReturned() {
        val saved = listOf(Downloader.crawlWarmupMs, Downloader.crawlWindowMs, Downloader.crawlMinBytesPerSec)
        Downloader.crawlWarmupMs = 100L
        Downloader.crawlWindowMs = 300L
        Downloader.crawlMinBytesPerSec = 2L * MB
        try {
            for (workerCount in listOf(1, 8)) {
                Downloader.parallelWorkers = workerCount
                sent.set(0)
                offline = false
                cutAfter = 5L * MB
                val direct = Origin()
                val target = File(dir, "slow-$workerCount.tar.zst")
                assertFalse(fetch(target, direct))
                cutAfter = Long.MAX_VALUE
                offline = false
                direct.status = 503
                val slow = Origin(pauseMs = 400L, onRequest = { direct.status = 200 })
                val started = System.nanoTime()
                assertTrue(fetch(target, direct, slow))
                assertArrayEquals(data, target.readBytes())
                assertTrue("sent ${sent.get()}", sent.get() <= data.size + workerCount * MB)
                assertTrue("took ${(System.nanoTime() - started) / 1_000_000} ms", System.nanoTime() - started < 15_000_000_000L)
            }
        } finally {
            Downloader.crawlWarmupMs = saved[0]
            Downloader.crawlWindowMs = saved[1]
            Downloader.crawlMinBytesPerSec = saved[2]
        }
    }

    @Test fun aSlowMirrorKeepsThePartialItBegan() {
        val saved = listOf(Downloader.crawlWarmupMs, Downloader.crawlWindowMs, Downloader.crawlMinBytesPerSec)
        Downloader.crawlWarmupMs = 100L
        Downloader.crawlWindowMs = 300L
        Downloader.crawlMinBytesPerSec = 2L * MB
        try {
            for (workerCount in listOf(1, 8)) {
                Downloader.parallelWorkers = workerCount
                sent.set(0)
                offline = false
                cutAfter = 5L * MB
                val direct = Origin(etag = "\"other\"", status = 503)
                val mirror = Origin()
                val target = File(dir, "began-$workerCount.tar.zst")
                assertFalse(fetch(target, direct, mirror))
                val kept = Downloader.completedBytes(target, sha256)
                assertTrue("kept $kept", kept > 2L * MB)
                cutAfter = Long.MAX_VALUE
                offline = false
                direct.status = 200
                mirror.pauseMs = 400L
                val stop = System.nanoTime() + 3_000_000_000L
                assertFalse(Downloader.downloadCandidates(direct.url, listOf(direct.url, mirror.url), target, true, sha256, { System.nanoTime() > stop }, null))
                assertTrue("kept ${Downloader.completedBytes(target, sha256)} of $kept", Downloader.completedBytes(target, sha256) >= kept)
            }
        } finally {
            Downloader.crawlWarmupMs = saved[0]
            Downloader.crawlWindowMs = saved[1]
            Downloader.crawlMinBytesPerSec = saved[2]
        }
    }

    @Test fun onlyLeftoversNobodyContinuesAreSwept() {
        val old = System.currentTimeMillis() - Downloader.ABANDONED_MS - 60_000L
        val stale = File(dir, "stale.part").apply { writeText("x"); setLastModified(old) }
        val recent = File(dir, "recent.part").apply { writeText("x") }
        val staleFolder = File(dir, "stale").apply { mkdirs(); File(this, "a").apply { writeText("x"); setLastModified(old) }; setLastModified(old) }
        val usedFolder = File(dir, "used").apply { mkdirs(); File(this, "a").writeText("x"); setLastModified(old) }
        Downloader.sweepAbandoned(dir)
        assertEquals(listOf(false, true, false, true), listOf(stale, recent, staleFolder, usedFolder).map { it.exists() })
    }

    @Test fun aFullDiskIsNotACutOffDownload() {
        val target = File(dir, "file.tar.zst")
        offline = true
        assertFalse(Downloader.downloadFile(Origin().url, target, true, sha256, null))
        assertTrue(Downloader.canContinue(target, 1L, sha256))
        assertFalse(Downloader.canContinue(target, Long.MAX_VALUE, sha256))
    }

    @Test fun aDownloadRecoversByItselfOnceTheNetworkIsBack() {
        val waits = Downloader.recoveryWaitsMs
        Downloader.recoveryWaitsMs = longArrayOf(50L, 300L, 300L, 300L)
        try {
            val direct = Origin()
            val target = File(dir, "file.tar.zst")
            cutAfter = 5L * MB
            Thread { while (!offline) Thread.sleep(5); Thread.sleep(200); cutAfter = Long.MAX_VALUE; offline = false }.apply { isDaemon = true }.start()
            assertTrue(Downloader.downloadFile(direct.url, target, true, sha256, null, null))
            assertArrayEquals(data, target.readBytes())
            assertTrue("sent ${sent.get()}", sent.get() <= data.size + 8L * MB)
        } finally {
            Downloader.recoveryWaitsMs = waits
        }
    }

    @Test fun nothingKeptFailsAtOnce() {
        val direct = Origin()
        offline = true
        val started = System.nanoTime()
        assertFalse(Downloader.downloadFile(direct.url, File(dir, "file.tar.zst"), true, sha256, null, null))
        assertTrue(System.nanoTime() - started < 2_000_000_000L)
    }

    @Test fun aServerThatKeepsStartingOverIsGivenUp() {
        val waits = Downloader.recoveryWaitsMs
        Downloader.recoveryWaitsMs = longArrayOf(1L, 1L, 1L)
        Downloader.parallelWorkers = 1
        try {
            val direct = Origin(pauseMs = 0L)
            direct.breaksAfter = listOf(MB + MB / 2, 2 * MB + MB / 2)
            val stop = System.nanoTime() + 20_000_000_000L
            assertFalse(Downloader.downloadFile(direct.url, File(dir, "file.tar.zst"), true, sha256, { System.nanoTime() > stop }, null))
            assertTrue("gave up by itself after ${direct.requests.size} requests", System.nanoTime() < stop)
        } finally {
            Downloader.recoveryWaitsMs = waits
        }
    }

    @Test fun startingOverDoesNotMoveProgressBack() {
        val waits = Downloader.recoveryWaitsMs
        Downloader.recoveryWaitsMs = longArrayOf(50L, 300L, 300L, 300L)
        Downloader.parallelWorkers = 1
        try {
            val direct = Origin()
            cutAfter = 5L * MB
            Thread { while (!offline) Thread.sleep(5); Thread.sleep(20); direct.etag = "\"other\""; cutAfter = Long.MAX_VALUE; offline = false }.apply { isDaemon = true }.start()
            val progress = CopyOnWriteArrayList<Float>()
            assertTrue(Downloader.downloadFile(direct.url, File(dir, "file.tar.zst"), true, sha256, null) { progress += it })
            assertTrue("the file was fetched again", sent.get() >= data.size + 4L * MB)
            assertEquals(progress.sorted(), progress.toList())
        } finally {
            Downloader.recoveryWaitsMs = waits
        }
    }

    @Test fun aCancelledDownloadIsNotReportedDoneBecauseTheFileIsThere() {
        val direct = Origin()
        val target = File(dir, "file.tar.zst")
        assertTrue(fetch(target, direct))
        assertFalse(Downloader.downloadFile(direct.url, target, true, sha256, { true }, null))
        assertArrayEquals(data, target.readBytes())
    }

    @Test fun onlyABadOrMissingFileCountsAsRejected() {
        val direct = Origin()
        assertFalse(Downloader.downloadFile(direct.url, File(dir, "bad.tar.zst"), true, "0".repeat(64), null, null))
        assertTrue(Downloader.lastRejected())
        direct.status = 503
        assertFalse(Downloader.downloadFile(direct.url, File(dir, "none.tar.zst"), true, sha256, null, null))
        assertFalse(Downloader.downloadCandidates(direct.url, listOf(direct.url, Origin().url), File(dir, "mirror.tar.zst"), true, "0".repeat(64), null))
        assertFalse("a bad mirror says nothing about the original", Downloader.lastRejected())
        direct.status = 200
        offline = true
        assertFalse(Downloader.downloadFile(direct.url, File(dir, "file.tar.zst"), true, sha256, null, null))
        assertFalse(Downloader.lastRejected())
        offline = false
        direct.status = 404
        val gone = File(dir, "gone.tar.zst")
        assertFalse(Downloader.downloadFile(direct.url, gone, true, sha256, null, null))
        assertFalse("a missing file does not come back by asking again", Downloader.canContinue(gone, 1L, sha256))
    }

    private companion object { const val MB = 1 shl 20 }
}
