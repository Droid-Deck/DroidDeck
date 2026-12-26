package com.droiddeck.launcher.core

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Properties
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class DownloaderParallelTest {
    private lateinit var dir: File
    private var savedMinBytes = 0L
    private var savedWorkers = 0
    private var savedMaxChunks = 0
    private var savedWarmup = 0L
    private var savedWindow = 0L
    private var savedMinBps = 0L
    private var savedBackoffMs = 0L

    @Before fun setUp() {
        dir = Files.createTempDirectory("downloader-parallel").toFile()
        savedMinBytes = Downloader.parallelMinBytes
        savedWorkers = Downloader.parallelWorkers
        savedMaxChunks = Downloader.maxParallelChunks
        savedWarmup = Downloader.crawlWarmupMs
        savedWindow = Downloader.crawlWindowMs
        savedMinBps = Downloader.crawlMinBytesPerSec
        savedBackoffMs = Downloader.chunkRetryBackoffMs
    }

    @After fun tearDown() {
        Downloader.parallelMinBytes = savedMinBytes
        Downloader.parallelWorkers = savedWorkers
        Downloader.maxParallelChunks = savedMaxChunks
        Downloader.crawlWarmupMs = savedWarmup
        Downloader.crawlWindowMs = savedWindow
        Downloader.crawlMinBytesPerSec = savedMinBps
        Downloader.chunkRetryBackoffMs = savedBackoffMs
        Thread.interrupted()
        dir.deleteRecursively()
    }

    private fun sha256(data: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun rangeExecutor(): ThreadPoolExecutor =
        Downloader::class.java.getDeclaredField("RANGE_EXECUTOR")
            .apply { isAccessible = true }
            .get(null) as ThreadPoolExecutor

    private data class RequestInfo(
        val connIdx: Int,
        val range: String?,
        val ifRange: String?,
    )

    private fun startServer(
        payload: ByteArray,
        bytesPerSec: Int = 0,
        ignoreRange: Boolean = false,
        dropAfterBytesOnFirstConn: Int = -1,
        acceptRanges: Boolean = true,
        etag: String = "\"v1\"",
        rangesLog: CopyOnWriteArrayList<String?> = CopyOnWriteArrayList(),
        customHandler: ((Socket, RequestInfo) -> Boolean)? = null,
    ): Pair<ServerSocket, () -> Unit> {
        val server = ServerSocket(0)
        val pool = Executors.newCachedThreadPool()
        val conns = AtomicInteger(0)
        val accept = Thread {
            while (!server.isClosed) {
                val s = try { server.accept() } catch (_: Exception) { break }
                pool.execute {
                    handle(
                        s, payload, bytesPerSec, ignoreRange, dropAfterBytesOnFirstConn,
                        acceptRanges, etag, rangesLog, conns.incrementAndGet(), customHandler,
                    )
                }
            }
        }.apply { isDaemon = true; start() }
        return server to {
            runCatching { server.close() }
            pool.shutdownNow()
            accept.interrupt()
        }
    }

    private fun handle(
        socket: Socket,
        payload: ByteArray,
        bytesPerSec: Int,
        ignoreRange: Boolean,
        dropFirstAt: Int,
        acceptRanges: Boolean,
        etag: String,
        rangesLog: CopyOnWriteArrayList<String?>,
        connIdx: Int,
        customHandler: ((Socket, RequestInfo) -> Boolean)?,
    ) = socket.use { s ->
        val input = s.getInputStream().bufferedReader(Charsets.ISO_8859_1)
        input.readLine() ?: return@use
        var range: String? = null
        var ifRange: String? = null
        while (true) {
            val line = input.readLine() ?: break
            if (line.isEmpty()) break
            if (line.startsWith("Range:", ignoreCase = true)) range = line.substringAfter(':').trim()
            if (line.startsWith("If-Range:", ignoreCase = true)) ifRange = line.substringAfter(':').trim()
        }
        rangesLog.add(range)
        if (customHandler != null && customHandler(s, RequestInfo(connIdx, range, ifRange))) {
            return@use
        }
        val out = s.getOutputStream()
        var start = 0
        var end = payload.size - 1
        var partial = false
        if (!ignoreRange && range != null && range.startsWith("bytes=")) {
            val spec = range.removePrefix("bytes=")
            start = spec.substringBefore('-').toIntOrNull() ?: 0
            val eStr = spec.substringAfter('-', "")
            end = if (eStr.isEmpty()) payload.size - 1 else minOf(eStr.toIntOrNull() ?: (payload.size - 1), payload.size - 1)
            partial = true
        }
        val len = end - start + 1
        val headers = buildString {
            append(if (partial) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
            if (partial) append("Content-Range: bytes $start-$end/${payload.size}\r\n")
            if (acceptRanges) append("Accept-Ranges: bytes\r\n")
            append("ETag: $etag\r\n")
            append("Content-Length: $len\r\nConnection: close\r\n\r\n")
        }
        out.write(headers.toByteArray())
        out.flush()
        var sent = 0
        val started = System.nanoTime()
        val chunk = 16 * 1024
        while (sent < len) {
            if (dropFirstAt > 0 && connIdx == 1 && sent >= dropFirstAt) break
            val n = minOf(chunk, len - sent)
            out.write(payload, start + sent, n)
            sent += n
            if (bytesPerSec > 0) {
                val expectedMs = (sent.toLong() * 1000L) / bytesPerSec
                val elapsedMs = (System.nanoTime() - started) / 1_000_000L
                if (expectedMs > elapsedMs) Thread.sleep(expectedMs - elapsedMs)
            }
        }
        out.flush()
    }

    private fun writeChunkedPartial(
        dest: File,
        data: ByteArray,
        url: String,
        etag: String,
        sha: String,
        chunkSize: Int,
        doneChunks: Set<Int>,
    ) {
        RandomAccessFile(dest, "rw").use { raf ->
            raf.setLength(data.size.toLong())
            for (c in doneChunks) {
                val start = c * chunkSize
                val len = minOf(chunkSize, data.size - start)
                raf.seek(start.toLong())
                raf.write(data, start, len)
            }
        }
        val totalChunks = (data.size + chunkSize - 1) / chunkSize
        val raw = ByteArray((totalChunks + 7) / 8)
        for (c in doneChunks) raw[c / 8] = (raw[c / 8].toInt() or (1 shl (c % 8))).toByte()
        val hex = raw.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val props = Properties().apply {
            setProperty("source", url)
            setProperty("etag", etag)
            setProperty("sha256", sha)
            setProperty("total", data.size.toString())
            setProperty("chunkSize", chunkSize.toString())
            setProperty("done", hex)
        }
        File(dest.path + ".resume.properties").outputStream().use { props.store(it, "test") }
    }

    @Test fun parallelRangedDownloadUsesMultipleConnectionsAndVerifiesSha256() {
        Downloader.parallelMinBytes = 2L shl 20
        Downloader.parallelWorkers = 4
        val data = ByteArray(6 * 1024 * 1024) { (it * 31 + 13).toByte() }
        val ranges = CopyOnWriteArrayList<String?>()
        val (srv, stop) = startServer(data, bytesPerSec = 4 * 1024 * 1024, rangesLog = ranges)
        try {
            val url = "http://127.0.0.1:${srv.localPort}/big.bin"
            val dest = File(dir, "big.bin")
            val ok = Downloader.downloadCandidates(url, listOf(url), dest, true, sha256(data), null)
            assertTrue(ok)
            assertArrayEquals(data, dest.readBytes())
            assertTrue("expected ranged worker requests, got $ranges", ranges.any { it != null && it.startsWith("bytes=") })
            assertFalse(File(dest.path + ".resume.properties").exists())
        } finally {
            stop()
        }
    }

    @Test fun serverIgnoringRangeFallsBackCleanlyToSingleStream() {
        Downloader.parallelMinBytes = 2L shl 20
        Downloader.parallelWorkers = 4
        val data = ByteArray(4 * 1024 * 1024) { (it * 7 + 1).toByte() }
        val (srv, stop) = startServer(data, ignoreRange = true)
        try {
            val url = "http://127.0.0.1:${srv.localPort}/norange.bin"
            val dest = File(dir, "norange.bin")
            assertTrue(Downloader.downloadCandidates(url, listOf(url), dest, true, sha256(data), null))
            assertArrayEquals(data, dest.readBytes())
        } finally {
            stop()
        }
    }

    private fun refuseRanges(socket: Socket, request: RequestInfo): Boolean {
        if (request.range == null) return false
        socket.getOutputStream().write("HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
        socket.getOutputStream().flush()
        return true
    }

    @Test fun serverRefusingRangesFallsBackToSingleStream() {
        Downloader.parallelMinBytes = 2L shl 20
        Downloader.parallelWorkers = 4
        Downloader.chunkRetryBackoffMs = 10L
        val data = ByteArray(6 * 1024 * 1024) { (it * 11 + 3).toByte() }
        val ranges = CopyOnWriteArrayList<String?>()
        val (srv, stop) = startServer(data, bytesPerSec = 4 * 1024 * 1024, rangesLog = ranges, customHandler = ::refuseRanges)
        try {
            val url = "http://127.0.0.1:${srv.localPort}/throttled.bin"
            val dest = File(dir, "throttled.bin")
            assertTrue(Downloader.downloadCandidates(url, listOf(url), dest, true, sha256(data), null))
            assertArrayEquals(data, dest.readBytes())
            assertEquals("expected the first request and one plain retry, got $ranges", 2, ranges.count { it == null })
        } finally {
            stop()
        }
    }

    @Test fun refusedResumeKeepsTheChunkedPartialAndItsDownloadedBytes() {
        Downloader.parallelWorkers = 2
        Downloader.chunkRetryBackoffMs = 10L
        val chunk = 1 shl 20
        val data = ByteArray(4 * chunk) { (it * 5 + 9).toByte() }
        val sha = sha256(data)
        val (srv, stop) = startServer(data) { socket, _ ->
            socket.getOutputStream().write("HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            socket.getOutputStream().flush()
            true
        }
        try {
            val url = "http://127.0.0.1:${srv.localPort}/kept.bin"
            val dest = File(dir, "kept.bin")
            writeChunkedPartial(dest, data, url, "\"v1\"", sha, chunk, setOf(0, 2))
            assertFalse(Downloader.downloadCandidates(url, listOf(url), dest, true, sha, null))
            assertEquals(data.size.toLong(), dest.length())
            assertEquals(2L * chunk, Downloader.completedBytes(dest, sha))
        } finally {
            stop()
        }
    }

    @Test fun resumingChunkedPartialRequestsOnlyMissingChunks() {
        Downloader.parallelMinBytes = 2L shl 20
        Downloader.parallelWorkers = 2
        val chunkSize = 1 shl 20
        val data = ByteArray(4 * chunkSize) { (it * 17 + 9).toByte() }
        val sha = sha256(data)
        val ranges = CopyOnWriteArrayList<String?>()
        val (srv, stop) = startServer(data, rangesLog = ranges)
        try {
            val url = "http://127.0.0.1:${srv.localPort}/resume.bin"
            val dest = File(dir, "resume.bin")
            writeChunkedPartial(dest, data, url, "\"v1\"", sha, chunkSize, setOf(0, 2))
            assertTrue(Downloader.downloadCandidates(url, listOf(url), dest, true, sha, null))
            assertArrayEquals(data, dest.readBytes())
            assertEquals(
                setOf("bytes=${chunkSize}-${2 * chunkSize - 1}", "bytes=${3 * chunkSize}-${4 * chunkSize - 1}"),
                ranges.toSet(),
            )
            assertFalse(File(dest.path + ".resume.properties").exists())
        } finally {
            stop()
        }
    }

    @Test fun resumingChunkedPartialWhenServerReturns200OnChangedEtagRecoversWithoutNpe() {
        Downloader.parallelMinBytes = 2L shl 20
        Downloader.parallelWorkers = 2
        val chunkSize = 1 shl 20
        val data = ByteArray(4 * chunkSize) { (it * 29 + 3).toByte() }
        val sha = sha256(data)
        val (srv, stop) = startServer(data, etag = "\"v2\"") { socket, req ->
            if (req.range != null && req.ifRange == "\"v1\"") {
                val out = socket.getOutputStream()
                val headers = "HTTP/1.1 200 OK\r\nAccept-Ranges: bytes\r\nETag: \"v2\"\r\nContent-Length: ${data.size}\r\nConnection: close\r\n\r\n"
                out.write(headers.toByteArray())
                out.write(data)
                out.flush()
                true
            } else {
                false
            }
        }
        try {
            val url = "http://127.0.0.1:${srv.localPort}/etag-200.bin"
            val dest = File(dir, "etag-200.bin")
            writeChunkedPartial(dest, data, url, "\"v1\"", sha, chunkSize, setOf(0))
            assertTrue(Downloader.downloadCandidates(url, listOf(url), dest, true, sha, null))
            assertArrayEquals(data, dest.readBytes())
            assertFalse(File(dest.path + ".resume.properties").exists())
        } finally {
            stop()
        }
    }

    @Test fun resumingChunkedPartialWhenServerReturnsDifferentEtagOn206RecoversWithoutNpe() {
        Downloader.parallelMinBytes = 2L shl 20
        Downloader.parallelWorkers = 2
        val chunkSize = 1 shl 20
        val data = ByteArray(4 * chunkSize) { (it * 37 + 11).toByte() }
        val sha = sha256(data)
        val (srv, stop) = startServer(data, etag = "\"v2\"")
        try {
            val url = "http://127.0.0.1:${srv.localPort}/etag-206.bin"
            val dest = File(dir, "etag-206.bin")
            writeChunkedPartial(dest, data, url, "\"v1\"", sha, chunkSize, setOf(0))
            assertTrue(Downloader.downloadCandidates(url, listOf(url), dest, true, sha, null))
            assertArrayEquals(data, dest.readBytes())
            assertFalse(File(dest.path + ".resume.properties").exists())
        } finally {
            stop()
        }
    }

    @Test fun resumingChunkedPartialWithWrongContentRangeTotalRecoversWithoutNpe() {
        Downloader.parallelMinBytes = 2L shl 20
        Downloader.parallelWorkers = 2
        val chunkSize = 1 shl 20
        val data = ByteArray(4 * chunkSize) { (it * 41 + 7).toByte() }
        val sha = sha256(data)
        val (srv, stop) = startServer(data) { socket, req ->
            if (req.range != null) {
                val out = socket.getOutputStream()
                val body = data.copyOfRange(0, chunkSize)
                val headers = "HTTP/1.1 206 Partial Content\r\nContent-Range: bytes ${3 * chunkSize}-${4 * chunkSize - 1}/${data.size + 1024}\r\nETag: \"v1\"\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                out.write(headers.toByteArray())
                out.write(body)
                out.flush()
                true
            } else {
                false
            }
        }
        try {
            val url = "http://127.0.0.1:${srv.localPort}/wrong-total.bin"
            val dest = File(dir, "wrong-total.bin")
            writeChunkedPartial(dest, data, url, "\"v1\"", sha, chunkSize, setOf(0))
            assertTrue(Downloader.downloadCandidates(url, listOf(url), dest, true, sha, null))
            assertArrayEquals(data, dest.readBytes())
        } finally {
            stop()
        }
    }

    private fun awaitRangeExecutorIdle(timeoutMs: Long = 500L): Boolean {
        val pool = rangeExecutor()
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            if (pool.activeCount == 0) return true
            Thread.sleep(5)
        }
        return pool.activeCount == 0
    }

    @Test fun interruptingParallelDownloadWaitsForAllWorkersAndDoesNotRewriteMarker() {
        Downloader.parallelMinBytes = 2L shl 20
        Downloader.parallelWorkers = 4
        val chunkSize = 1 shl 20
        val data = ByteArray(4 * chunkSize) { (it * 13 + 5).toByte() }
        val sha = sha256(data)
        val initialEntered = CountDownLatch(1)
        val rangesEntered = CountDownLatch(Downloader.parallelWorkers - 1)
        val releaseServer = CountDownLatch(1)
        val ranges = CopyOnWriteArrayList<String?>()
        val (srv, stop) = startServer(data, rangesLog = ranges) { socket, req ->
            val out = socket.getOutputStream()
            if (req.range != null) {
                val spec = req.range.removePrefix("bytes=")
                val start = spec.substringBefore('-').toInt()
                val end = spec.substringAfter('-').toInt()
                val len = end - start + 1
                val headers = "HTTP/1.1 206 Partial Content\r\nContent-Range: bytes $start-$end/${data.size}\r\nETag: \"v1\"\r\nContent-Length: $len\r\nConnection: close\r\n\r\n"
                out.write(headers.toByteArray())
                out.write(data, start, minOf(4096, len))
                out.flush()
                rangesEntered.countDown()
                var off = start + minOf(4096, len)
                val deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
                while (off <= end && System.nanoTime() < deadlineNs && !releaseServer.await(25, TimeUnit.MILLISECONDS)) {
                    try {
                        out.write(data[off++].toInt())
                        out.flush()
                    } catch (_: Exception) {
                        break
                    }
                }
                true
            } else {
                val headers = "HTTP/1.1 200 OK\r\nAccept-Ranges: bytes\r\nETag: \"v1\"\r\nContent-Length: ${data.size}\r\nConnection: close\r\n\r\n"
                out.write(headers.toByteArray())
                out.write(data, 0, 4096)
                out.flush()
                initialEntered.countDown()
                var off = 4096
                val deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
                while (off < data.size && System.nanoTime() < deadlineNs && !releaseServer.await(25, TimeUnit.MILLISECONDS)) {
                    try {
                        out.write(data[off++].toInt())
                        out.flush()
                    } catch (_: Exception) {
                        break
                    }
                }
                true
            }
        }
        val dest = File(dir, "interrupt.bin")
        val marker = File(dest.path + ".resume.properties")
        val ok = AtomicBoolean(true)
        val wasInterrupted = AtomicBoolean(false)
        val downloaderThread = Thread {
            val url = "http://127.0.0.1:${srv.localPort}/interrupt.bin"
            ok.set(Downloader.downloadCandidates(url, listOf(url), dest, true, sha, null))
            wasInterrupted.set(Thread.currentThread().isInterrupted)
        }
        try {
            downloaderThread.start()
            assertTrue("initial worker did not start in time", initialEntered.await(5, TimeUnit.SECONDS))
            // The server records requests on its own threads. Have every worker reach
            // the server before interruption so a queued handler cannot look like a late request.
            assertTrue("range workers did not all start in time", rangesEntered.await(5, TimeUnit.SECONDS))
            val markerBefore = if (marker.isFile) marker.readText() else null
            downloaderThread.interrupt()
            downloaderThread.join(10_000)
            assertFalse("downloader thread should have exited", downloaderThread.isAlive)
            assertFalse("interrupted download must return false", ok.get())
            assertTrue("interrupt flag must be restored", wasInterrupted.get())
            assertEquals("must not have fallen back to single-stream before interrupt", 1, ranges.count { it == null })
            assertTrue("all range workers must terminate cleanly", awaitRangeExecutorIdle())
            val requestsAtReturn = ranges.size
            if (marker.isFile) assertTrue(marker.delete())
            Thread.sleep(100)
            assertFalse("no orphaned worker may recreate resume marker after return", marker.exists())
            assertEquals("no orphaned worker may issue requests after return", requestsAtReturn, ranges.size)
            assertTrue(markerBefore != null)
        } finally {
            releaseServer.countDown()
            stop()
        }
    }

    @Test fun cancellationStopsParallelDownloadPromptly() {
        Downloader.parallelMinBytes = 2L shl 20
        Downloader.parallelWorkers = 4
        val chunkSize = 1 shl 20
        val data = ByteArray(4 * chunkSize) { (it * 5 + 2).toByte() }
        val sha = sha256(data)
        val initialEntered = CountDownLatch(1)
        val rangeEntered = CountDownLatch(1)
        val releaseServer = CountDownLatch(1)
        val ranges = CopyOnWriteArrayList<String?>()
        val (srv, stop) = startServer(data, rangesLog = ranges) { socket, req ->
            val out = socket.getOutputStream()
            if (req.range != null) {
                val spec = req.range.removePrefix("bytes=")
                val start = spec.substringBefore('-').toInt()
                val end = spec.substringAfter('-').toInt()
                val len = end - start + 1
                val headers = "HTTP/1.1 206 Partial Content\r\nContent-Range: bytes $start-$end/${data.size}\r\nETag: \"v1\"\r\nContent-Length: $len\r\nConnection: close\r\n\r\n"
                out.write(headers.toByteArray())
                out.write(data, start, minOf(4096, len))
                out.flush()
                rangeEntered.countDown()
                var off = start + minOf(4096, len)
                val deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
                while (off <= end && System.nanoTime() < deadlineNs && !releaseServer.await(25, TimeUnit.MILLISECONDS)) {
                    try {
                        out.write(data[off++].toInt())
                        out.flush()
                    } catch (_: Exception) {
                        break
                    }
                }
            } else {
                val headers = "HTTP/1.1 200 OK\r\nAccept-Ranges: bytes\r\nETag: \"v1\"\r\nContent-Length: ${data.size}\r\nConnection: close\r\n\r\n"
                out.write(headers.toByteArray())
                out.write(data, 0, 4096)
                out.flush()
                initialEntered.countDown()
                var off = 4096
                val deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
                while (off < data.size && System.nanoTime() < deadlineNs && !releaseServer.await(25, TimeUnit.MILLISECONDS)) {
                    try {
                        out.write(data[off++].toInt())
                        out.flush()
                    } catch (_: Exception) {
                        break
                    }
                }
            }
            true
        }
        val cancellation = Downloader.Cancellation()
        val dest = File(dir, "cancel-parallel.bin")
        val executor = Executors.newSingleThreadExecutor()
        try {
            val url = "http://127.0.0.1:${srv.localPort}/cancel-parallel.bin"
            val future = executor.submit<Boolean> {
                Downloader.downloadCandidates(url, listOf(url), dest, true, sha, cancellation, null)
            }
            assertTrue(initialEntered.await(5, TimeUnit.SECONDS))
            assertTrue(rangeEntered.await(5, TimeUnit.SECONDS))
            cancellation.cancel()
            assertFalse(future.get(10, TimeUnit.SECONDS))
            assertEquals("must not have fallen back to single-stream before cancel", 1, ranges.count { it == null })
            assertTrue("all range workers must terminate cleanly", awaitRangeExecutorIdle())
        } finally {
            releaseServer.countDown()
            executor.shutdownNow()
            stop()
        }
    }

    @Test fun rangeWorkerMidChunkDropAndInitialStreamDropRecoverCleanly() {
        Downloader.parallelMinBytes = 2L shl 20
        Downloader.parallelWorkers = 4
        Downloader.chunkRetryBackoffMs = 20L
        val chunkSize = 1 shl 20
        val data = ByteArray(4 * chunkSize) { (it * 23 + 17).toByte() }
        val sha = sha256(data)
        val droppedRange = AtomicBoolean(false)
        val (srv, stop) = startServer(data, dropAfterBytesOnFirstConn = 256 * 1024) { socket, req ->
            if (req.range != null && droppedRange.compareAndSet(false, true)) {
                val spec = req.range.removePrefix("bytes=")
                val start = spec.substringBefore('-').toInt()
                val end = spec.substringAfter('-').toInt()
                val len = end - start + 1
                val out = socket.getOutputStream()
                val headers = "HTTP/1.1 206 Partial Content\r\nContent-Range: bytes $start-$end/${data.size}\r\nETag: \"v1\"\r\nContent-Length: $len\r\nConnection: close\r\n\r\n"
                out.write(headers.toByteArray())
                out.write(data, start, minOf(256 * 1024, len))
                out.flush()
                true
            } else {
                false
            }
        }
        try {
            val url = "http://127.0.0.1:${srv.localPort}/drops.bin"
            val dest = File(dir, "drops.bin")
            assertTrue(Downloader.downloadCandidates(url, listOf(url), dest, true, sha, null))
            assertArrayEquals(data, dest.readBytes())
            assertTrue("expected range worker drop to have occurred", droppedRange.get())
        } finally {
            stop()
        }
    }

    @Test fun rangeWorkerHttp416DiscardsStalePartialAndRestarts() {
        verifyRangeWorkerInvalidationStatus(416, "Range Not Satisfiable")
    }

    @Test fun rangeWorkerHttp412DiscardsStalePartialAndRestarts() {
        verifyRangeWorkerInvalidationStatus(412, "Precondition Failed")
    }

    private fun verifyRangeWorkerInvalidationStatus(statusCode: Int, statusText: String) {
        Downloader.parallelMinBytes = 2L shl 20
        Downloader.parallelWorkers = 2
        Downloader.chunkRetryBackoffMs = 20L
        val chunkSize = 1 shl 20
        val data = ByteArray(4 * chunkSize) { (it * 43 + 3).toByte() }
        val sha = sha256(data)
        val rangeRequests = AtomicInteger(0)
        val (srv, stop) = startServer(data) { socket, req ->
            if (req.range != null) {
                rangeRequests.incrementAndGet()
                val out = socket.getOutputStream()
                out.write("HTTP/1.1 $statusCode $statusText\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                out.flush()
                true
            } else {
                false
            }
        }
        try {
            val url = "http://127.0.0.1:${srv.localPort}/status-$statusCode.bin"
            val dest = File(dir, "status-$statusCode.bin")
            writeChunkedPartial(dest, data, url, "\"v1\"", sha, chunkSize, setOf(0))
            assertTrue(Downloader.downloadCandidates(url, listOf(url), dest, true, sha, null))
            assertArrayEquals(data, dest.readBytes())
            assertTrue("should invalidate without 4x retry storm, got ${rangeRequests.get()}", rangeRequests.get() <= 2)
            assertFalse(File(dest.path + ".resume.properties").exists())
        } finally {
            stop()
        }
    }

    @Test fun rangeWorkerTransient503RetriesWithBackoffAndSucceeds() {
        Downloader.parallelMinBytes = 2L shl 20
        Downloader.parallelWorkers = 2
        Downloader.chunkRetryBackoffMs = 25L
        val chunkSize = 1 shl 20
        val data = ByteArray(4 * chunkSize) { (it * 53 + 1).toByte() }
        val sha = sha256(data)
        val failuresRemaining = AtomicInteger(2)
        val (srv, stop) = startServer(data, bytesPerSec = 2 * 1024 * 1024) { socket, req ->
            if (req.range != null && failuresRemaining.getAndDecrement() > 0) {
                val out = socket.getOutputStream()
                out.write("HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                out.flush()
                true
            } else {
                false
            }
        }
        try {
            val url = "http://127.0.0.1:${srv.localPort}/retry503.bin"
            val dest = File(dir, "retry503.bin")
            assertTrue(Downloader.downloadCandidates(url, listOf(url), dest, true, sha, null))
            assertArrayEquals(data, dest.readBytes())
            assertTrue("expected both 503 retries to occur, remaining=${failuresRemaining.get()}", failuresRemaining.get() <= 0)
        } finally {
            stop()
        }
    }

    @Test fun corruptChunkPayloadIsCaughtBySha256Verification() {
        Downloader.parallelMinBytes = 2L shl 20
        Downloader.parallelWorkers = 4
        val chunkSize = 1 shl 20
        val clean = ByteArray(4 * chunkSize) { (it * 19 + 7).toByte() }
        val corrupt = clean.copyOf().apply { this[2 * chunkSize + 123] = (this[2 * chunkSize + 123].toInt() xor 0xff).toByte() }
        val sha = sha256(clean)
        val (badSrv, stopBad) = startServer(corrupt)
        val (goodSrv, stopGood) = startServer(clean)
        try {
            val badUrl = "http://127.0.0.1:${badSrv.localPort}/bad.bin"
            val goodUrl = "http://127.0.0.1:${goodSrv.localPort}/good.bin"
            val dest = File(dir, "verified.bin")
            assertTrue(Downloader.downloadCandidates(badUrl, listOf(badUrl, goodUrl), dest, true, sha, null))
            assertArrayEquals(clean, dest.readBytes())
        } finally {
            stopBad()
            stopGood()
        }
    }

    @Test fun downloadWithoutExpectedSha256StaysSingleStream() {
        Downloader.parallelMinBytes = 2L shl 20
        Downloader.parallelWorkers = 4
        val data = ByteArray(4 * 1024 * 1024) { (it * 11 + 5).toByte() }
        val ranges = CopyOnWriteArrayList<String?>()
        val (srv, stop) = startServer(data, rangesLog = ranges)
        try {
            val url = "http://127.0.0.1:${srv.localPort}/nosha.bin"
            val dest = File(dir, "nosha.bin")
            assertTrue(Downloader.downloadCandidates(url, listOf(url), dest, true, null, null))
            assertArrayEquals(data, dest.readBytes())
            assertEquals(listOf<String?>(null), ranges.toList())
        } finally {
            stop()
        }
    }

    @Test fun parallelProgressIsStrictlyMonotonicAndSerialized() {
        Downloader.parallelMinBytes = 2L shl 20
        Downloader.parallelWorkers = 4
        Downloader.chunkRetryBackoffMs = 20L
        val chunkSize = 1 shl 20
        val data = ByteArray(6 * chunkSize) { (it * 7 + 19).toByte() }
        val sha = sha256(data)
        val droppedOnce = AtomicBoolean(false)
        val (srv, stop) = startServer(data) { socket, req ->
            if (req.range != null && droppedOnce.compareAndSet(false, true)) {
                val spec = req.range.removePrefix("bytes=")
                val start = spec.substringBefore('-').toInt()
                val end = spec.substringAfter('-').toInt()
                val len = end - start + 1
                val out = socket.getOutputStream()
                val headers = "HTTP/1.1 206 Partial Content\r\nContent-Range: bytes $start-$end/${data.size}\r\nETag: \"v1\"\r\nContent-Length: $len\r\nConnection: close\r\n\r\n"
                out.write(headers.toByteArray())
                out.write(data, start, minOf(600 * 1024, len))
                out.flush()
                true
            } else {
                false
            }
        }
        val inCallback = AtomicBoolean(false)
        val concurrentDetected = AtomicBoolean(false)
        val reported = CopyOnWriteArrayList<Float>()
        try {
            val url = "http://127.0.0.1:${srv.localPort}/progress.bin"
            val dest = File(dir, "progress.bin")
            assertTrue(Downloader.downloadCandidates(url, listOf(url), dest, true, sha) { f ->
                if (!inCallback.compareAndSet(false, true)) {
                    concurrentDetected.set(true)
                }
                try {
                    reported.add(f)
                    Thread.yield()
                } finally {
                    inCallback.set(false)
                }
            })
            assertFalse("progress callback must never run concurrently", concurrentDetected.get())
            assertTrue("expected multiple progress updates, got $reported", reported.size >= 2)
            for (i in reported.indices) {
                assertTrue("progress out of [0,1]: ${reported[i]}", reported[i] in 0f..1f)
                if (i > 0) {
                    assertTrue("progress must be strictly monotonic: $reported", reported[i] > reported[i - 1])
                }
            }
            assertEquals(1f, reported.last(), 0f)
        } finally {
            stop()
        }
    }

    @Test fun transientDropOnPrimaryResumesSameSourceWithoutTouchingCrawlingFallback() {
        Downloader.parallelMinBytes = 100L shl 20
        val data = ByteArray(512 * 1024) { (it * 19 + 5).toByte() }
        val primaryRanges = CopyOnWriteArrayList<String?>()
        val fallbackRanges = CopyOnWriteArrayList<String?>()
        val (primary, stopP) = startServer(data, dropAfterBytesOnFirstConn = 200 * 1024, rangesLog = primaryRanges)
        val (fallback, stopF) = startServer(data, bytesPerSec = 32 * 1024, rangesLog = fallbackRanges)
        try {
            val u1 = "http://127.0.0.1:${primary.localPort}/primary"
            val u2 = "http://127.0.0.1:${fallback.localPort}/fallback"
            val dest = File(dir, "resumed.bin")
            assertTrue(Downloader.downloadCandidates(u1, listOf(u1, u2), dest, true, sha256(data), null))
            assertArrayEquals(data, dest.readBytes())
            assertEquals("fallback mirror should not have been touched", emptyList<String?>(), fallbackRanges.toList())
            assertEquals(2, primaryRanges.size)
            assertTrue(primaryRanges[1]!!.startsWith("bytes="))
        } finally {
            stopP()
            stopF()
        }
    }

    @Test fun crawlingPrimaryIsDroppedForFastFallbackMirror() {
        Downloader.parallelMinBytes = 100L shl 20
        Downloader.crawlWarmupMs = 150L
        Downloader.crawlWindowMs = 300L
        Downloader.crawlMinBytesPerSec = 256L * 1024L
        val data = ByteArray(512 * 1024) { (it * 11 + 3).toByte() }
        val (slow, stopSlow) = startServer(data, bytesPerSec = 48 * 1024)
        val (fast, stopFast) = startServer(data)
        try {
            val u1 = "http://127.0.0.1:${slow.localPort}/slow"
            val u2 = "http://127.0.0.1:${fast.localPort}/fast"
            val dest = File(dir, "crawl.bin")
            val started = System.nanoTime()
            assertTrue(Downloader.downloadCandidates(u1, listOf(u1, u2), dest, true, sha256(data), null))
            val elapsedMs = (System.nanoTime() - started) / 1_000_000L
            assertArrayEquals(data, dest.readBytes())
            assertTrue("expected quick failover from crawling source, took ${elapsedMs}ms", elapsedMs < 4_000L)
        } finally {
            stopSlow()
            stopFast()
        }
    }

    @Test fun crawlDetectionDisabledDuringConcurrentDownloads() {
        Downloader.parallelMinBytes = 100L shl 20
        Downloader.crawlWarmupMs = 50L
        Downloader.crawlWindowMs = 100L
        Downloader.crawlMinBytesPerSec = 10L * 1024 * 1024
        val data = ByteArray(128 * 1024) { (it * 3 + 7).toByte() }
        val sha = sha256(data)
        val bothActive = CountDownLatch(2)
        val fallback1Ranges = CopyOnWriteArrayList<String?>()
        val fallback2Ranges = CopyOnWriteArrayList<String?>()
        val (slow1, stopS1) = startServer(data) { socket, _ ->
            bothActive.countDown()
            bothActive.await(5, TimeUnit.SECONDS)
            val out = socket.getOutputStream()
            out.write("HTTP/1.1 200 OK\r\nETag: \"v1\"\r\nContent-Length: ${data.size}\r\nConnection: close\r\n\r\n".toByteArray())
            val step = 16 * 1024
            var pos = 0
            while (pos < data.size) {
                val n = minOf(step, data.size - pos)
                out.write(data, pos, n)
                out.flush()
                pos += n
                Thread.sleep(40)
            }
            true
        }
        val (slow2, stopS2) = startServer(data) { socket, _ ->
            bothActive.countDown()
            bothActive.await(5, TimeUnit.SECONDS)
            val out = socket.getOutputStream()
            out.write("HTTP/1.1 200 OK\r\nETag: \"v1\"\r\nContent-Length: ${data.size}\r\nConnection: close\r\n\r\n".toByteArray())
            val step = 16 * 1024
            var pos = 0
            while (pos < data.size) {
                val n = minOf(step, data.size - pos)
                out.write(data, pos, n)
                out.flush()
                pos += n
                Thread.sleep(40)
            }
            true
        }
        val (fb1, stopF1) = startServer(data, rangesLog = fallback1Ranges)
        val (fb2, stopF2) = startServer(data, rangesLog = fallback2Ranges)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val f1 = pool.submit<Boolean> {
                val u1 = "http://127.0.0.1:${slow1.localPort}/s1"
                val u2 = "http://127.0.0.1:${fb1.localPort}/f1"
                Downloader.downloadCandidates(u1, listOf(u1, u2), File(dir, "conc1.bin"), true, sha, null)
            }
            val f2 = pool.submit<Boolean> {
                val u1 = "http://127.0.0.1:${slow2.localPort}/s2"
                val u2 = "http://127.0.0.1:${fb2.localPort}/f2"
                Downloader.downloadCandidates(u1, listOf(u1, u2), File(dir, "conc2.bin"), true, sha, null)
            }
            assertTrue(f1.get(15, TimeUnit.SECONDS))
            assertTrue(f2.get(15, TimeUnit.SECONDS))
            assertEquals("fallback 1 should not be touched during concurrent downloads", emptyList<String?>(), fallback1Ranges.toList())
            assertEquals("fallback 2 should not be touched during concurrent downloads", emptyList<String?>(), fallback2Ranges.toList())
        } finally {
            pool.shutdownNow()
            stopS1()
            stopS2()
            stopF1()
            stopF2()
        }
    }

    @Test fun crawlDetectionResumesAfterConcurrentDownloadFinishes() {
        Downloader.parallelMinBytes = 100L shl 20
        Downloader.crawlWarmupMs = 80L
        Downloader.crawlWindowMs = 200L
        Downloader.crawlMinBytesPerSec = 512L * 1024L
        val data = ByteArray(256 * 1024) { (it * 5 + 3).toByte() }
        val sha = sha256(data)
        val bothActive = CountDownLatch(2)
        val fallbackRanges = CopyOnWriteArrayList<String?>()
        val (slowPrimary, stopSlow) = startServer(data) { socket, _ ->
            bothActive.countDown()
            bothActive.await(5, TimeUnit.SECONDS)
            val out = socket.getOutputStream()
            out.write("HTTP/1.1 200 OK\r\nETag: \"v1\"\r\nContent-Length: ${data.size}\r\nConnection: close\r\n\r\n".toByteArray())
            val step = 1024
            var pos = 0
            while (pos < data.size) {
                val n = minOf(step, data.size - pos)
                out.write(data, pos, n)
                out.flush()
                pos += n
                Thread.sleep(50)
            }
            true
        }
        val (fastOther, stopOther) = startServer(data) { socket, _ ->
            bothActive.countDown()
            bothActive.await(5, TimeUnit.SECONDS)
            val out = socket.getOutputStream()
            out.write("HTTP/1.1 200 OK\r\nETag: \"v1\"\r\nContent-Length: ${data.size}\r\nConnection: close\r\n\r\n".toByteArray())
            out.write(data)
            out.flush()
            true
        }
        val (fastFallback, stopFast) = startServer(data, rangesLog = fallbackRanges)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val fOther = pool.submit<Boolean> {
                val u = "http://127.0.0.1:${fastOther.localPort}/pack"
                Downloader.downloadCandidates(u, listOf(u), File(dir, "pack.bin"), true, sha, null)
            }
            val started = System.nanoTime()
            val fMain = pool.submit<Boolean> {
                val u1 = "http://127.0.0.1:${slowPrimary.localPort}/main"
                val u2 = "http://127.0.0.1:${fastFallback.localPort}/main"
                Downloader.downloadCandidates(u1, listOf(u1, u2), File(dir, "main.bin"), true, sha, null)
            }
            assertTrue(fOther.get(5, TimeUnit.SECONDS))
            assertTrue(fMain.get(10, TimeUnit.SECONDS))
            val elapsedMs = (System.nanoTime() - started) / 1_000_000L
            assertTrue("expected failover after concurrent pack finished, took ${elapsedMs}ms", elapsedMs < 4_000L)
            assertTrue("expected fast fallback to serve main download", fallbackRanges.isNotEmpty())
            assertArrayEquals(data, File(dir, "main.bin").readBytes())
        } finally {
            pool.shutdownNow()
            stopSlow()
            stopOther()
            stopFast()
        }
    }

    @Test fun crawlWindowResetsOnFirstExclusiveReadAfterConcurrentDownloadFinishes() {
        Downloader.parallelMinBytes = 100L shl 20
        Downloader.crawlWarmupMs = 50L
        Downloader.crawlWindowMs = 150L
        Downloader.crawlMinBytesPerSec = 512L * 1024L
        val data = ByteArray(128 * 1024) { (it * 7 + 1).toByte() }
        val sha = sha256(data)
        val bothActive = CountDownLatch(2)
        val mainSentFirstChunk = CountDownLatch(1)
        val otherFinished = CountDownLatch(1)
        val fallbackRanges = CopyOnWriteArrayList<String?>()
        val (primary, stopPrimary) = startServer(data) { socket, _ ->
            bothActive.countDown()
            bothActive.await(5, TimeUnit.SECONDS)
            val out = socket.getOutputStream()
            out.write("HTTP/1.1 200 OK\r\nETag: \"v1\"\r\nContent-Length: ${data.size}\r\nConnection: close\r\n\r\n".toByteArray())
            out.write(data, 0, 16 * 1024)
            out.flush()
            mainSentFirstChunk.countDown()
            otherFinished.await(5, TimeUnit.SECONDS)
            Thread.sleep(220)
            out.write(data, 16 * 1024, 16 * 1024)
            out.flush()
            out.write(data, 32 * 1024, data.size - 32 * 1024)
            out.flush()
            true
        }
        val (other, stopOther) = startServer(data) { socket, _ ->
            bothActive.countDown()
            bothActive.await(5, TimeUnit.SECONDS)
            mainSentFirstChunk.await(5, TimeUnit.SECONDS)
            Thread.sleep(220)
            val out = socket.getOutputStream()
            out.write("HTTP/1.1 200 OK\r\nETag: \"v1\"\r\nContent-Length: ${data.size}\r\nConnection: close\r\n\r\n".toByteArray())
            out.write(data)
            out.flush()
            true
        }
        val (fallback, stopFallback) = startServer(data, rangesLog = fallbackRanges)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val fOther = pool.submit<Boolean> {
                val u = "http://127.0.0.1:${other.localPort}/pack"
                Downloader.downloadCandidates(u, listOf(u), File(dir, "pack-reset.bin"), true, sha, null).also {
                    otherFinished.countDown()
                }
            }
            val fMain = pool.submit<Boolean> {
                val u1 = "http://127.0.0.1:${primary.localPort}/main"
                val u2 = "http://127.0.0.1:${fallback.localPort}/main"
                Downloader.downloadCandidates(u1, listOf(u1, u2), File(dir, "main-reset.bin"), true, sha, null)
            }
            assertTrue(fOther.get(5, TimeUnit.SECONDS))
            assertTrue(fMain.get(10, TimeUnit.SECONDS))
            assertEquals("shared stall before exclusive window must not drop healthy primary", emptyList<String?>(), fallbackRanges.toList())
            assertArrayEquals(data, File(dir, "main-reset.bin").readBytes())
        } finally {
            pool.shutdownNow()
            stopPrimary()
            stopOther()
            stopFallback()
        }
    }

    @Test fun crawlDetectionDisabledOnLastSourceInPassZero() {
        Downloader.parallelMinBytes = 100L shl 20
        Downloader.crawlWarmupMs = 80L
        Downloader.crawlWindowMs = 150L
        Downloader.crawlMinBytesPerSec = 10L * 1024 * 1024
        val data = ByteArray(128 * 1024) { (it * 23 + 2).toByte() }
        val s2Ranges = CopyOnWriteArrayList<String?>()
        val (s1, stop1) = startServer(data, bytesPerSec = 128 * 1024)
        val (s2, stop2) = startServer(data, bytesPerSec = 160 * 1024, rangesLog = s2Ranges)
        try {
            val u1 = "http://127.0.0.1:${s1.localPort}/s1"
            val u2 = "http://127.0.0.1:${s2.localPort}/s2"
            val dest = File(dir, "slow-all.bin")
            assertTrue(Downloader.downloadCandidates(u1, listOf(u1, u2), dest, true, sha256(data), null))
            assertArrayEquals(data, dest.readBytes())
            assertEquals("last source must complete without crawl drop", 1, s2Ranges.size)
        } finally {
            stop1()
            stop2()
        }
    }

    @Test fun crawlDetectionDoesNotFalseTriggerAfterParallelChunkRetry() {
        Downloader.parallelMinBytes = 2L shl 20
        Downloader.parallelWorkers = 2
        Downloader.crawlWarmupMs = 50L
        Downloader.crawlWindowMs = 200L
        Downloader.crawlMinBytesPerSec = 256L * 1024L
        Downloader.chunkRetryBackoffMs = 10L
        val chunkSize = 1 shl 20
        val data = ByteArray(4 * chunkSize) { (it * 31 + 3).toByte() }
        val sha = sha256(data)
        val droppedOnce = AtomicBoolean(false)
        val fallbackRanges = CopyOnWriteArrayList<String?>()
        val (primary, stopP) = startServer(data, bytesPerSec = 4 * 1024 * 1024) { socket, req ->
            if (req.range != null && droppedOnce.compareAndSet(false, true)) {
                val spec = req.range.removePrefix("bytes=")
                val start = spec.substringBefore('-').toInt()
                val end = spec.substringAfter('-').toInt()
                val len = end - start + 1
                val out = socket.getOutputStream()
                val headers = "HTTP/1.1 206 Partial Content\r\nContent-Range: bytes $start-$end/${data.size}\r\nETag: \"v1\"\r\nContent-Length: $len\r\nConnection: close\r\n\r\n"
                out.write(headers.toByteArray())
                val sendBytes = minOf(900 * 1024, len)
                var sent = 0
                while (sent < sendBytes) {
                    val n = minOf(32 * 1024, sendBytes - sent)
                    out.write(data, start + sent, n)
                    sent += n
                    Thread.sleep(6)
                }
                out.flush()
                true
            } else {
                false
            }
        }
        val (fallback, stopF) = startServer(data, rangesLog = fallbackRanges)
        try {
            val u1 = "http://127.0.0.1:${primary.localPort}/primary.bin"
            val u2 = "http://127.0.0.1:${fallback.localPort}/fallback.bin"
            val dest = File(dir, "gross-crawl.bin")
            assertTrue(Downloader.downloadCandidates(u1, listOf(u1, u2), dest, true, sha, null))
            assertArrayEquals(data, dest.readBytes())
            assertTrue("expected range chunk drop to have occurred", droppedOnce.get())
            assertEquals("chunk retry rollback must not trigger crawl failover", emptyList<String?>(), fallbackRanges.toList())
        } finally {
            stopP()
            stopF()
        }
    }

    @Test fun passOnePrefersSourceHoldingPartialProgress() {
        Downloader.parallelMinBytes = 100L shl 20
        Downloader.crawlWarmupMs = 80L
        Downloader.crawlWindowMs = 150L
        Downloader.crawlMinBytesPerSec = 5L * 1024 * 1024
        val data = ByteArray(192 * 1024) { (it * 13 + 7).toByte() }
        val sha = sha256(data)
        val order = CopyOnWriteArrayList<String>()
        val s2Ranges = CopyOnWriteArrayList<String?>()
        val (s1, stop1) = startServer(data) { socket, _ ->
            order.add("s1")
            socket.getOutputStream().write("HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            socket.getOutputStream().flush()
            true
        }
        val (s2, stop2) = startServer(data, bytesPerSec = 160 * 1024, rangesLog = s2Ranges) { _, _ ->
            order.add("s2")
            false
        }
        val (s3, stop3) = startServer(data) { socket, _ ->
            order.add("s3")
            socket.getOutputStream().write("HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            socket.getOutputStream().flush()
            true
        }
        try {
            val u1 = "http://127.0.0.1:${s1.localPort}/s1"
            val u2 = "http://127.0.0.1:${s2.localPort}/s2"
            val u3 = "http://127.0.0.1:${s3.localPort}/s3"
            val dest = File(dir, "pass1-prefer.bin")
            assertTrue(Downloader.downloadCandidates(u1, listOf(u1, u2, u3), dest, true, sha, null))
            assertArrayEquals(data, dest.readBytes())
            assertEquals(listOf("s1", "s2", "s3", "s2"), order.toList())
            assertEquals(2, s2Ranges.size)
            assertTrue("pass 1 should resume s2 partial, got $s2Ranges", s2Ranges[1]?.startsWith("bytes=") == true)
        } finally {
            stop1()
            stop2()
            stop3()
        }
    }

    @Test fun slowSourceHoldingAPartialIsResumedBeforeAnyOther() {
        Downloader.parallelMinBytes = 100L shl 20
        Downloader.crawlWarmupMs = 50L
        Downloader.crawlWindowMs = 100L
        Downloader.crawlMinBytesPerSec = 10L * 1024 * 1024
        val data = ByteArray(192 * 1024) { (it * 7 + 1).toByte() }
        val sha = sha256(data)
        val kept = 64 * 1024
        for (holder in 0..1) {
            val ranges = List(2) { CopyOnWriteArrayList<String?>() }
            val servers = ranges.map { startServer(data, bytesPerSec = 160 * 1024, rangesLog = it) }
            try {
                val urls = servers.mapIndexed { i, server -> "http://127.0.0.1:${server.first.localPort}/s$i" }
                val dest = File(dir, "held-$holder.bin").apply { writeBytes(data.copyOf(kept)) }
                val props = Properties().apply {
                    setProperty("source", urls[holder])
                    setProperty("etag", "\"v1\"")
                    setProperty("sha256", sha)
                    setProperty("total", data.size.toString())
                }
                File(dest.path + ".resume.properties").outputStream().use { props.store(it, "test") }
                assertTrue(Downloader.downloadCandidates(urls[0], urls, dest, true, sha, null))
                assertArrayEquals(data, dest.readBytes())
                assertEquals(listOf<String?>("bytes=$kept-"), ranges[holder].toList())
                assertEquals(emptyList<String?>(), ranges[1 - holder].toList())
            } finally {
                servers.forEach { it.second() }
            }
        }
    }

    @Test fun corruptedChunkedResumeMarkerDiscardsCleanly() {
        Downloader.parallelMinBytes = 100L shl 20
        val data = ByteArray(256 * 1024) { (it * 5 + 9).toByte() }
        val sha = sha256(data)

        fun verifyCorruptMarker(name: String, fileSize: Int, totalProp: String, chunkSizeProp: String, doneProp: String) {
            val ranges = CopyOnWriteArrayList<String?>()
            val (srv, stop) = startServer(data, rangesLog = ranges)
            try {
                val url = "http://127.0.0.1:${srv.localPort}/$name"
                val dest = File(dir, name)
                dest.writeBytes(ByteArray(fileSize) { 0 })
                val props = Properties().apply {
                    setProperty("source", url)
                    setProperty("etag", "\"v1\"")
                    setProperty("sha256", sha)
                    setProperty("total", totalProp)
                    setProperty("chunkSize", chunkSizeProp)
                    setProperty("done", doneProp)
                }
                File(dest.path + ".resume.properties").outputStream().use { props.store(it, "corrupt") }
                File(dest.path + ".resume.properties.tmp").writeText("stale")

                assertTrue(Downloader.downloadCandidates(url, listOf(url), dest, true, sha, null))
                assertArrayEquals(data, dest.readBytes())
                assertEquals("corrupt marker $name must not send Range", listOf<String?>(null), ranges.toList())
                assertFalse(File(dest.path + ".resume.properties.tmp").exists())
            } finally {
                stop()
            }
        }

        verifyCorruptMarker("mismatch-size.bin", 128 * 1024, (4 * 1024 * 1024).toString(), (1 shl 20).toString(), "01")
        verifyCorruptMarker("small-chunk.bin", data.size, data.size.toString(), "1024", "01")
        verifyCorruptMarker("huge-chunk.bin", data.size, data.size.toString(), (64L shl 20).toString(), "01")
        verifyCorruptMarker("bad-hex.bin", 2 * 1024 * 1024, (2 * 1024 * 1024).toString(), (1 shl 20).toString(), "zz")

        val escapeRanges = CopyOnWriteArrayList<String?>()
        val (escapeSrv, stopEscape) = startServer(data, rangesLog = escapeRanges)
        try {
            val url = "http://127.0.0.1:${escapeSrv.localPort}/bad-escape.bin"
            val dest = File(dir, "bad-escape.bin")
            dest.writeBytes(ByteArray(128 * 1024) { 0 })
            File(dest.path + ".resume.properties").writeText("source=$url\netag=\"v1\"\nbad=\\uZZZZ\n")
            assertTrue(Downloader.downloadCandidates(url, listOf(url), dest, true, sha, null))
            assertArrayEquals(data, dest.readBytes())
            assertEquals(listOf<String?>(null), escapeRanges.toList())
        } finally {
            stopEscape()
        }
    }

    @Test fun unsolicitedHttp206WithHaveZeroIsRejectedWithoutAppendingOrRecursing() {
        Downloader.parallelMinBytes = 100L shl 20
        val data = ByteArray(256 * 1024) { (it * 31 + 11).toByte() }
        val sha = sha256(data)

        val (partialSrv, stopPartial) = startServer(data, dropAfterBytesOnFirstConn = 64 * 1024)
        val (unsolicitedZeroSrv, stopZero) = startServer(data) { socket, _ ->
            val out = socket.getOutputStream()
            out.write(("HTTP/1.1 206 Partial Content\r\nContent-Range: bytes 0-${data.size - 1}/${data.size}\r\n" +
                "ETag: \"v2\"\r\nContent-Length: ${data.size}\r\nConnection: close\r\n\r\n").toByteArray())
            out.write(data)
            out.flush()
            true
        }
        val (cleanSrv, stopClean) = startServer(data)
        try {
            val u1 = "http://127.0.0.1:${partialSrv.localPort}/p1"
            val u2 = "http://127.0.0.1:${unsolicitedZeroSrv.localPort}/u206-zero"
            val u3 = "http://127.0.0.1:${cleanSrv.localPort}/clean"
            val dest = File(dir, "unsolicited-zero.bin")
            assertFalse(Downloader.downloadCandidates(u1, listOf(u1), dest, true, sha, null))
            assertTrue(dest.length() in 1 until data.size)
            assertTrue(Downloader.downloadCandidates(u2, listOf(u2, u3), dest, true, sha, null))
            assertArrayEquals(data, dest.readBytes())
        } finally {
            stopPartial()
            stopZero()
            stopClean()
        }

        val nonzeroReqs = AtomicInteger(0)
        val (unsolicitedNonZeroSrv, stopNonZero) = startServer(data) { socket, _ ->
            nonzeroReqs.incrementAndGet()
            val out = socket.getOutputStream()
            val bodyLen = data.size - 100
            out.write(("HTTP/1.1 206 Partial Content\r\nContent-Range: bytes 100-${data.size - 1}/${data.size}\r\n" +
                "ETag: \"v1\"\r\nContent-Length: $bodyLen\r\nConnection: close\r\n\r\n").toByteArray())
            out.write(data, 100, bodyLen)
            out.flush()
            true
        }
        try {
            val u = "http://127.0.0.1:${unsolicitedNonZeroSrv.localPort}/u206-offset"
            val dest = File(dir, "unsolicited-offset.bin")
            assertFalse(Downloader.downloadCandidates(u, listOf(u), dest, true, sha, null))
            assertEquals("unsolicited 206 with have=0 must not recurse", 1, nonzeroReqs.get())
        } finally {
            stopNonZero()
        }
    }

    @Test fun inFlightProgressNeverEmitsOneBeforeCompletionAndNeverOnChecksumFailure() {
        Downloader.parallelMinBytes = 2L shl 20
        Downloader.parallelWorkers = 4
        val chunkSize = 1 shl 20
        val clean = ByteArray(4 * chunkSize) { (it * 13 + 29).toByte() }
        val corrupt = clean.copyOf().apply { this[chunkSize + 7] = (this[chunkSize + 7].toInt() xor 0xff).toByte() }
        val sha = sha256(clean)

        val (badSrv, stopBad) = startServer(corrupt)
        val (goodSrv, stopGood) = startServer(clean)
        try {
            val badUrl = "http://127.0.0.1:${badSrv.localPort}/bad.bin"
            val goodUrl = "http://127.0.0.1:${goodSrv.localPort}/good.bin"

            val failProgress = CopyOnWriteArrayList<Float>()
            val failDest = File(dir, "fail-progress.bin")
            assertFalse(Downloader.downloadCandidates(badUrl, listOf(badUrl), failDest, true, sha) { failProgress.add(it) })
            assertTrue("expected intermediate progress updates", failProgress.isNotEmpty())
            assertTrue("checksum failure must never emit 1.0f: $failProgress", failProgress.all { it < 1f })

            val okProgress = CopyOnWriteArrayList<Float>()
            val okDest = File(dir, "ok-progress.bin")
            assertTrue(Downloader.downloadCandidates(badUrl, listOf(badUrl, goodUrl), okDest, true, sha) { okProgress.add(it) })
            assertArrayEquals(clean, okDest.readBytes())
            assertEquals("1.0f must be emitted exactly once on completion: $okProgress", 1, okProgress.count { it == 1f })
            assertEquals(1f, okProgress.last(), 0f)
            for (i in 0 until okProgress.lastIndex) {
                assertTrue("in-flight progress must stay strictly below 1.0f: $okProgress", okProgress[i] < 1f)
            }
        } finally {
            stopBad()
            stopGood()
        }
    }

    @Test fun completeSingleStreamPartialFailingShaDiscardsWithout416() {
        Downloader.parallelMinBytes = 100L shl 20
        val data = ByteArray(256 * 1024) { (it * 17 + 4).toByte() }
        val sha = sha256(data)
        val ranges = CopyOnWriteArrayList<String?>()
        val (srv, stop) = startServer(data, rangesLog = ranges)
        try {
            val url = "http://127.0.0.1:${srv.localPort}/bad-complete.bin"
            val dest = File(dir, "bad-complete.bin")
            dest.writeBytes(ByteArray(data.size) { 0x5a })
            val props = Properties().apply {
                setProperty("source", url)
                setProperty("etag", "\"v1\"")
                setProperty("sha256", sha)
                setProperty("total", data.size.toString())
            }
            File(dest.path + ".resume.properties").outputStream().use { props.store(it, "test") }

            assertTrue(Downloader.downloadCandidates(url, listOf(url), dest, true, sha, null))
            assertArrayEquals(data, dest.readBytes())
            assertEquals("must discard and fetch fresh without Range: bytes=total-", listOf<String?>(null), ranges.toList())
        } finally {
            stop()
        }
    }

    @Test fun resumeRespectsParallelWorkersOfOne() {
        Downloader.parallelMinBytes = 2L shl 20
        Downloader.parallelWorkers = 1
        val chunkSize = 1 shl 20
        val data = ByteArray(4 * chunkSize) { (it * 29 + 1).toByte() }
        val sha = sha256(data)
        val concurrentConns = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val (srv, stop) = startServer(data) { socket, req ->
            val now = concurrentConns.incrementAndGet()
            maxConcurrent.accumulateAndGet(now, ::maxOf)
            val spec = req.range!!.removePrefix("bytes=")
            val start = spec.substringBefore('-').toInt()
            val end = spec.substringAfter('-').toInt()
            val len = end - start + 1
            val out = socket.getOutputStream()
            val headers = "HTTP/1.1 206 Partial Content\r\nContent-Range: bytes $start-$end/${data.size}\r\nETag: \"v1\"\r\nContent-Length: $len\r\nConnection: close\r\n\r\n"
            out.write(headers.toByteArray())
            out.flush()
            try {
                Thread.sleep(30)
            } finally {
                concurrentConns.decrementAndGet()
            }
            out.write(data, start, len)
            out.flush()
            true
        }
        try {
            val url = "http://127.0.0.1:${srv.localPort}/workers-one.bin"
            val dest = File(dir, "workers-one.bin")
            writeChunkedPartial(dest, data, url, "\"v1\"", sha, chunkSize, setOf(0))
            assertTrue(Downloader.downloadCandidates(url, listOf(url), dest, true, sha, null))
            assertArrayEquals(data, dest.readBytes())
            assertEquals("parallelWorkers=1 must not spawn multiple workers on resume", 1, maxConcurrent.get())
        } finally {
            stop()
        }
    }

    @Test fun fallbackSingleStreamRejectsUnsolicitedHttp206() {
        Downloader.parallelMinBytes = 2L shl 20
        Downloader.parallelWorkers = 2
        val chunkSize = 1 shl 20
        val data = ByteArray(4 * chunkSize) { (it * 19 + 5).toByte() }
        val sha = sha256(data)
        val fullGetCount = AtomicInteger(0)
        val rangeSeen = CountDownLatch(1)
        val (badSrv, stopBad) = startServer(data) { socket, req ->
            val out = socket.getOutputStream()
            if (req.range != null) {
                rangeSeen.countDown()
                out.write("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                out.flush()
                true
            } else {
                val n = fullGetCount.incrementAndGet()
                if (n == 1) {
                    val headers = "HTTP/1.1 200 OK\r\nAccept-Ranges: bytes\r\nETag: \"v1\"\r\nContent-Length: ${data.size}\r\nConnection: close\r\n\r\n"
                    out.write(headers.toByteArray())
                    out.flush()
                    rangeSeen.await(5, TimeUnit.SECONDS)
                    runCatching { out.write(data); out.flush() }
                    true
                } else {
                    out.write(("HTTP/1.1 206 Partial Content\r\nContent-Range: bytes 0-${data.size - 1}/${data.size}\r\n" +
                        "ETag: \"v1\"\r\nContent-Length: ${data.size}\r\nConnection: close\r\n\r\n").toByteArray())
                    out.write(data)
                    out.flush()
                    true
                }
            }
        }
        val (goodSrv, stopGood) = startServer(data)
        try {
            val badUrl = "http://127.0.0.1:${badSrv.localPort}/fallback-206.bin"
            val goodUrl = "http://127.0.0.1:${goodSrv.localPort}/clean.bin"
            val dest = File(dir, "fallback-206.bin")
            assertFalse(Downloader.downloadCandidates(badUrl, listOf(badUrl), dest, true, sha, null))
            assertTrue("expected fallback GET to be rejected", fullGetCount.get() >= 2)
            assertTrue(Downloader.downloadCandidates(badUrl, listOf(badUrl, goodUrl), dest, true, sha, null))
            assertArrayEquals(data, dest.readBytes())
        } finally {
            rangeSeen.countDown()
            stopBad()
            stopGood()
        }
    }

    @Test fun streamingReadExceptionAfterProgressRetriesSameSource() {
        Downloader.parallelMinBytes = 100L shl 20
        val data = ByteArray(256 * 1024) { (it * 37 + 9).toByte() }
        val sha = sha256(data)
        val primaryConns = AtomicInteger(0)
        val fallbackConns = AtomicInteger(0)
        val (primarySrv, stopPrimary) = startServer(data) { socket, req ->
            if (primaryConns.incrementAndGet() == 1 && req.range == null) {
                socket.setSoLinger(true, 0)
                val out = socket.getOutputStream()
                val headers = "HTTP/1.1 200 OK\r\nAccept-Ranges: bytes\r\nETag: \"v1\"\r\nContent-Length: ${data.size}\r\nConnection: close\r\n\r\n"
                out.write(headers.toByteArray())
                out.write(data, 0, 64 * 1024)
                out.flush()
                true
            } else {
                false
            }
        }
        val (fallbackSrv, stopFallback) = startServer(data) { _, _ ->
            fallbackConns.incrementAndGet()
            false
        }
        try {
            val u1 = "http://127.0.0.1:${primarySrv.localPort}/reset.bin"
            val u2 = "http://127.0.0.1:${fallbackSrv.localPort}/fallback.bin"
            val dest = File(dir, "reset.bin")
            assertTrue(Downloader.downloadCandidates(u1, listOf(u1, u2), dest, true, sha, null))
            assertArrayEquals(data, dest.readBytes())
            assertEquals("primary should be retried after TCP reset with progress", 2, primaryConns.get())
            assertEquals("fallback should not be contacted when same-source retry succeeds", 0, fallbackConns.get())
        } finally {
            stopPrimary()
            stopFallback()
        }
    }

    @Test fun rangeWorkerHttp404FallsBackToFullGet() {
        Downloader.parallelMinBytes = 2L shl 20
        Downloader.parallelWorkers = 2
        val chunkSize = 1 shl 20
        val data = ByteArray(4 * chunkSize) { (it * 41 + 6).toByte() }
        val sha = sha256(data)
        val fullGets = AtomicInteger(0)
        val rangeGets = AtomicInteger(0)
        val rangeSeen = CountDownLatch(1)
        val (srv, stop) = startServer(data) { socket, req ->
            if (req.range != null) {
                rangeGets.incrementAndGet()
                rangeSeen.countDown()
                val out = socket.getOutputStream()
                out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                out.flush()
                true
            } else if (fullGets.incrementAndGet() == 1) {
                val out = socket.getOutputStream()
                val headers = "HTTP/1.1 200 OK\r\nAccept-Ranges: bytes\r\nETag: \"v1\"\r\nContent-Length: ${data.size}\r\nConnection: close\r\n\r\n"
                out.write(headers.toByteArray())
                out.flush()
                rangeSeen.await(5, TimeUnit.SECONDS)
                runCatching { out.write(data); out.flush() }
                true
            } else {
                false
            }
        }
        try {
            val url = "http://127.0.0.1:${srv.localPort}/range-404.bin"
            val dest = File(dir, "range-404.bin")
            assertTrue(Downloader.downloadCandidates(url, listOf(url), dest, true, sha, null))
            assertArrayEquals(data, dest.readBytes())
            assertTrue("expected at least one range 404", rangeGets.get() >= 1)
            assertEquals("expected initial GET plus full-GET fallback", 2, fullGets.get())
        } finally {
            rangeSeen.countDown()
            stop()
        }
    }

    @Test fun parallelModeSkipsWhenChunkCountExceedsBudget() {
        Downloader.parallelMinBytes = 2L shl 20
        Downloader.parallelWorkers = 4
        Downloader.maxParallelChunks = 2
        val chunkSize = 1 shl 20
        val data = ByteArray(4 * chunkSize) { (it * 53 + 8).toByte() }
        val sha = sha256(data)
        val ranges = CopyOnWriteArrayList<String?>()
        val (srv, stop) = startServer(data, rangesLog = ranges)
        try {
            val url = "http://127.0.0.1:${srv.localPort}/budget.bin"
            val dest = File(dir, "budget.bin")
            assertTrue(Downloader.downloadCandidates(url, listOf(url), dest, true, sha, null))
            assertArrayEquals(data, dest.readBytes())
            assertEquals("chunk budget exceeded must stay single-stream", listOf<String?>(null), ranges.toList())
        } finally {
            stop()
        }
    }

    @Test fun rangeWorkerPersistent503FallsBackToFullGet() {
        Downloader.parallelMinBytes = 2L shl 20
        Downloader.parallelWorkers = 2
        val chunkSize = 1 shl 20
        val data = ByteArray(4 * chunkSize) { (it * 59 + 11).toByte() }
        val sha = sha256(data)
        val fullGets = AtomicInteger(0)
        val rangeGets = AtomicInteger(0)
        val rangeExhausted = CountDownLatch(4)
        val (srv, stop) = startServer(data) { socket, req ->
            if (req.range != null) {
                rangeGets.incrementAndGet()
                rangeExhausted.countDown()
                val out = socket.getOutputStream()
                out.write("HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                out.flush()
                true
            } else if (fullGets.incrementAndGet() == 1) {
                val out = socket.getOutputStream()
                val headers = "HTTP/1.1 200 OK\r\nAccept-Ranges: bytes\r\nETag: \"v1\"\r\nContent-Length: ${data.size}\r\nConnection: close\r\n\r\n"
                out.write(headers.toByteArray())
                out.flush()
                rangeExhausted.await(5, TimeUnit.SECONDS)
                runCatching { out.write(data); out.flush() }
                true
            } else {
                false
            }
        }
        try {
            val url = "http://127.0.0.1:${srv.localPort}/range-503.bin"
            val dest = File(dir, "range-503.bin")
            assertTrue(Downloader.downloadCandidates(url, listOf(url), dest, true, sha, null))
            assertArrayEquals(data, dest.readBytes())
            assertTrue("expected range retries on 503", rangeGets.get() >= 4)
            assertEquals("expected initial GET plus full-GET fallback", 2, fullGets.get())
        } finally {
            while (rangeExhausted.count > 0) rangeExhausted.countDown()
            stop()
        }
    }

    @Test fun completedBytesAccountsForRangedBitmapAndSingleStreamPartials() {
        val chunkSize = 1L shl 20
        val total = 4L * chunkSize
        val sha = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        val dest = File(dir, "partial.bin")
        val marker = File(dest.path + ".resume.properties")

        assertEquals(0L, Downloader.completedBytes(dest, sha))

        java.io.RandomAccessFile(dest, "rw").use { it.setLength(total) }
        assertEquals(total, Downloader.completedBytes(dest, sha))

        marker.writeText("source=http://example/a\netag=\"v1\"\nsha256=$sha\ntotal=$total\nchunkSize=$chunkSize\ndone=05\n")
        assertEquals(2L * chunkSize, Downloader.completedBytes(dest, sha))
        assertEquals(0L, Downloader.completedBytes(dest, null))
        assertEquals(0L, Downloader.completedBytes(dest, "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff"))

        marker.writeText("source=http://example/a\netag=\"v1\"\nsha256=$sha\ntotal=$total\n")
        assertEquals(total, Downloader.completedBytes(dest, sha))

        marker.writeText("source=http://example/a\netag=\"v1\"\nsha256=$sha\ntotal=$total\nchunkSize=$chunkSize\ndone=not-hex\n")
        assertEquals(0L, Downloader.completedBytes(dest, sha))
    }

    @Test fun resumedRangedPartialPreservesCompletedChunksOnTransientRange503() {
        Downloader.parallelMinBytes = 2L shl 20
        Downloader.parallelWorkers = 2
        val chunkSize = 1 shl 20
        val data = ByteArray(4 * chunkSize) { (it * 67 + 13).toByte() }
        val sha = sha256(data)
        val fullGets = AtomicInteger(0)
        val (srv, stop) = startServer(data) { socket, req ->
            val out = socket.getOutputStream()
            if (req.range == null) fullGets.incrementAndGet()
            out.write("HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            out.flush()
            true
        }
        try {
            val url = "http://127.0.0.1:${srv.localPort}/resumed-503.bin"
            val dest = File(dir, "resumed-503.bin")
            val marker = File(dest.path + ".resume.properties")
            java.io.RandomAccessFile(dest, "rw").use { raf ->
                raf.setLength(data.size.toLong())
                raf.write(data, 0, chunkSize)
            }
            marker.writeText("source=$url\netag=\"v1\"\nsha256=$sha\ntotal=${data.size}\nchunkSize=$chunkSize\ndone=01\n")

            assertFalse(Downloader.downloadCandidates(url, listOf(url), dest, true, sha, null))
            assertTrue("existing partial must be preserved on transient range failure", dest.isFile)
            assertTrue("existing bitmap marker must be preserved", marker.isFile)
            assertEquals(chunkSize.toLong(), Downloader.completedBytes(dest, sha))
            assertEquals("must not discard and issue a full GET when resuming completed chunks", 0, fullGets.get())
        } finally {
            stop()
        }
    }
}
