package com.droiddeck.launcher.session

import android.content.Context
import android.content.ContextWrapper
import com.droiddeck.launcher.R
import com.droiddeck.launcher.runtime.LinuxRuntime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE, application = android.app.Application::class)
class SteamClientPrefetchTest {
    @get:Rule val folder = TemporaryFolder()

    @Before fun resetState() {
        SteamClientPrefetch.resetCancelForTest()
        SessionState.running = false
    }

    private fun isolatedContext(): Context {
        val files = folder.newFolder("files")
        val base = RuntimeEnvironment.getApplication()
        return object : ContextWrapper(base) {
            override fun getFilesDir(): File = files
            override fun getApplicationContext(): Context = this
        }
    }

    private fun zipOf(name: String, content: ByteArray): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry(name))
            zos.write(content)
            zos.closeEntry()
        }
        return baos.toByteArray()
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    private fun manifestBytes(version: String, blocks: List<Pair<String, ByteArray>>): ByteArray {
        val sb = StringBuilder()
        sb.append("\"linuxarm64\"\n{\n\t\"version\"\t\t\"").append(version).append("\"\n")
        for ((index, entry) in blocks.withIndex()) {
            val (fileName, bytes) = entry
            sb.append("\t\"pkg").append(index).append("_all\"\n\t{\n")
            sb.append("\t\t\"file\"\t\t\"").append(fileName).append("\"\n")
            sb.append("\t\t\"size\"\t\t\"").append(bytes.size).append("\"\n")
            sb.append("\t\t\"sha2\"\t\t\"").append(sha256(bytes)).append("\"\n")
            sb.append("\t}\n")
        }
        sb.append("}\n")
        return sb.toString().toByteArray()
    }

    @Test fun theGuestCanLookUpHostsBeforeTheFirstSession() {
        val root = folder.newFolder("root").apply { resolve("etc").mkdirs() }
        SteamClientPrefetch.connect(RuntimeEnvironment.getApplication(), root)
        assertEquals(com.droiddeck.launcher.runtime.LinuxNetworkLinkComponent.GUEST_RESOLVER, root.resolve("etc/resolv.conf").readText())
        assertTrue(root.resolve("etc/droiddeck-net").isFile)
        assertFalse("nearby networks are for sessions only", root.resolve("etc/droiddeck-network.json").exists())
    }

    @Test fun readsPercentAndTotalFromTheInstallersStepLine() {
        val line = "== STEP 14:21:07 downloading Steam: bins_linuxarm64.zip (2/5), 120 of 480 MB"
        assertEquals(25 to 480, SteamClientPrefetch.parse(line))
    }

    @Test fun aRetryNoteDoesNotChangeTheReading() {
        val line = "== STEP 14:21:07 downloading Steam: x.zip (1/3), 10 of 40 MB - retrying in 5s"
        assertEquals(25 to 40, SteamClientPrefetch.parse(line))
    }

    @Test fun otherLinesAreIgnored() {
        assertNull(SteamClientPrefetch.parse("== STEP 14:21:07 the Steam client now follows steamdeck_stable"))
        assertNull(SteamClientPrefetch.parse("downloading Steam: x (1/1), 5 of 0 MB"))
    }

    @Test fun stampedClientPreservesInstalledStampWhenCancelledAfterOnePackage() {
        val context = isolatedContext()
        val root = LinuxRuntime.rootDir(context)
        val steamRoot = File(root, "root/.local/share/Steam")
        val stamp = File(steamRoot, "package/droiddeck-installed").apply { parentFile?.mkdirs(); writeText("1") }
        val clientBin = File(steamRoot, "steamrtarm64/steam").apply { parentFile?.mkdirs(); writeText("working-client") }

        val pkg1 = zipOf("bin/a.bin", ByteArray(4096) { 1 })
        val pkg2 = zipOf("bin/b.bin", ByteArray(2048) { 2 })
        val manifest = manifestBytes("100", listOf("first.zip" to pkg1, "second.zip" to pkg2))

        val firstServed = CountDownLatch(1)
        val releaseSecond = CountDownLatch(1)
        val cancelledDuringDownload = AtomicBoolean(false)
        val leaseCallsBeforeCancel = AtomicInteger(0)
        val pool = Executors.newCachedThreadPool()
        val server = ServerSocket(0)
        val acceptThread = Thread {
            runCatching {
                while (!server.isClosed) {
                    val socket = server.accept()
                    pool.execute {
                        socket.use { s ->
                            val reader = s.getInputStream().bufferedReader()
                            val reqLine = reader.readLine() ?: return@use
                            while (true) {
                                val h = reader.readLine() ?: break
                                if (h.isEmpty()) break
                            }
                            val path = reqLine.split(" ").getOrNull(1).orEmpty()
                            val out = s.getOutputStream()
                            when {
                                path.contains("steam_client_") -> {
                                    out.write("HTTP/1.1 200 OK\r\nContent-Length: ${manifest.size}\r\nConnection: close\r\n\r\n".toByteArray())
                                    out.write(manifest)
                                    out.flush()
                                }
                                path.endsWith("/first.zip") -> {
                                    out.write("HTTP/1.1 200 OK\r\nContent-Length: ${pkg1.size}\r\nConnection: close\r\n\r\n".toByteArray())
                                    out.write(pkg1)
                                    out.flush()
                                    firstServed.countDown()
                                }
                                path.endsWith("/second.zip") -> {
                                    firstServed.await(5, TimeUnit.SECONDS)
                                    val cacheFirst = File(SteamClientPrefetch.cacheDir(context), "first.zip")
                                    val deadline = System.currentTimeMillis() + 5_000L
                                    while (!cacheFirst.isFile && System.currentTimeMillis() < deadline) {
                                        Thread.sleep(20)
                                    }
                                    cancelledDuringDownload.set(true)
                                    SteamClientPrefetch.cancel()
                                    releaseSecond.await(5, TimeUnit.SECONDS)
                                }
                                else -> {
                                    out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                                    out.flush()
                                }
                            }
                        }
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        try {
            val result = SteamClientPrefetch.runNative(
                context = context,
                label = { "steam" },
                cdns = listOf("http://127.0.0.1:${server.localPort}"),
                reserveLease = {
                    if (!cancelledDuringDownload.get()) leaseCallsBeforeCancel.incrementAndGet()
                    AutoCloseable {}
                },
                isRuntimeInstalled = { true },
                isRuntimeBusy = { false },
            )
            assertEquals("cancelled", result)
            assertEquals(0, leaseCallsBeforeCancel.get())
            assertTrue("droiddeck-installed must survive an interrupted refresh", stamp.isFile)
            assertEquals("working-client", clientBin.readText())
            assertFalse(File(steamRoot, "bin/a.bin").exists())
        } finally {
            releaseSecond.countDown()
            server.close()
            pool.shutdownNow()
            acceptThread.join(2000)
        }
    }

    @Test fun wholeClientFreeSpacePrecheckFailsBeforeDownloadingPackages() {
        val context = isolatedContext()
        val pkg1 = zipOf("bin/a.bin", ByteArray(2048) { 1 })
        val pkg2 = zipOf("bin/b.bin", ByteArray(2048) { 2 })
        val manifest = manifestBytes("101", listOf("first.zip" to pkg1, "second.zip" to pkg2))

        val pkgRequests = AtomicInteger(0)
        val server = ServerSocket(0)
        val serverThread = Thread {
            runCatching {
                while (!server.isClosed) {
                    server.accept().use { s ->
                        val reader = s.getInputStream().bufferedReader()
                        val reqLine = reader.readLine() ?: return@use
                        while (true) {
                            val h = reader.readLine() ?: break
                            if (h.isEmpty()) break
                        }
                        val path = reqLine.split(" ").getOrNull(1).orEmpty()
                        val out = s.getOutputStream()
                        if (path.contains("steam_client_")) {
                            out.write("HTTP/1.1 200 OK\r\nContent-Length: ${manifest.size}\r\nConnection: close\r\n\r\n".toByteArray())
                            out.write(manifest)
                        } else {
                            pkgRequests.incrementAndGet()
                            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                        }
                        out.flush()
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        try {
            val result = SteamClientPrefetch.runNative(
                context = context,
                label = { "steam" },
                cdns = listOf("http://127.0.0.1:${server.localPort}"),
                reserveLease = { AutoCloseable {} },
                isRuntimeInstalled = { true },
                isRuntimeBusy = { false },
                usableSpace = { _, _ -> 16L * 1024 * 1024 },
            )
            assertEquals(context.getString(R.string.onboarding_steam_no_space), result)
            assertFalse(SteamClientPrefetch.isRetryableFailureForTest())
            assertEquals(0, pkgRequests.get())
        } finally {
            server.close()
            serverThread.join(2000)
        }
    }

    @Test fun refusedRuntimeReservationAfterDownloadIsNotReportedAsCancelled() {
        val context = isolatedContext()
        val pkg1 = zipOf("bin/a.bin", ByteArray(1024) { 3 })
        val manifest = manifestBytes("102", listOf("only.zip" to pkg1))

        val server = ServerSocket(0)
        val serverThread = Thread {
            runCatching {
                while (!server.isClosed) {
                    server.accept().use { s ->
                        val reader = s.getInputStream().bufferedReader()
                        val reqLine = reader.readLine() ?: return@use
                        while (true) {
                            val h = reader.readLine() ?: break
                            if (h.isEmpty()) break
                        }
                        val path = reqLine.split(" ").getOrNull(1).orEmpty()
                        val out = s.getOutputStream()
                        val body = if (path.contains("steam_client_")) manifest else pkg1
                        out.write("HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        out.write(body)
                        out.flush()
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        try {
            val result = SteamClientPrefetch.runNative(
                context = context,
                label = { "steam" },
                cdns = listOf("http://127.0.0.1:${server.localPort}"),
                reserveLease = { null },
                isRuntimeInstalled = { true },
                isRuntimeBusy = { false },
            )
            assertEquals("runtime busy", result)
            assertTrue(File(SteamClientPrefetch.cacheDir(context), "only.zip").isFile)
            assertTrue(SteamClientPrefetch.isRetryableFailureForTest())
        } finally {
            server.close()
            serverThread.join(2000)
        }
    }

    @Test fun guestCachedPackagesAreReusedWithoutRedownloadingOrOverestimatingSpace() {
        val context = isolatedContext()
        val root = LinuxRuntime.rootDir(context)
        val steamRoot = File(root, "root/.local/share/Steam")
        val pkg1 = zipOf("bin/a.bin", ByteArray(1024 * 1024) { 7 })
        File(steamRoot, "package/cached.zip").apply { parentFile?.mkdirs(); writeBytes(pkg1) }
        val manifest = manifestBytes("103", listOf("cached.zip" to pkg1))

        val pkgRequests = AtomicInteger(0)
        val server = ServerSocket(0)
        val serverThread = Thread {
            runCatching {
                while (!server.isClosed) {
                    server.accept().use { s ->
                        val reader = s.getInputStream().bufferedReader()
                        val reqLine = reader.readLine() ?: return@use
                        while (true) {
                            val h = reader.readLine() ?: break
                            if (h.isEmpty()) break
                        }
                        val path = reqLine.split(" ").getOrNull(1).orEmpty()
                        val out = s.getOutputStream()
                        if (path.contains("steam_client_")) {
                            out.write("HTTP/1.1 200 OK\r\nContent-Length: ${manifest.size}\r\nConnection: close\r\n\r\n".toByteArray())
                            out.write(manifest)
                        } else {
                            pkgRequests.incrementAndGet()
                            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                        }
                        out.flush()
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        val needWithReuse = pkg1.size.toLong() * 2L + 64L * 1024 * 1024
        try {
            val result = SteamClientPrefetch.runNative(
                context = context,
                label = { "steam" },
                cdns = listOf("http://127.0.0.1:${server.localPort}"),
                reserveLease = { AutoCloseable {} },
                isRuntimeInstalled = { true },
                isRuntimeBusy = { false },
                usableSpace = { _, _ -> needWithReuse },
            )
            assertNull(result)
            assertEquals(0, pkgRequests.get())
            assertTrue(File(steamRoot, "bin/a.bin").isFile)
            assertTrue(File(steamRoot, "package/droiddeck-installed").isFile)
            assertTrue(File(steamRoot, "package/droiddeck-cached").isFile)
        } finally {
            server.close()
            serverThread.join(2000)
        }
    }

    @Test fun completePartReadErrorKeepsFileWhileChecksumMismatchDeletesIt() {
        val payload = zipOf("bin/a.bin", ByteArray(4096) { 9 })
        val block = SteamClientPreapply.Block(
            name = "pkg0_all",
            file = "pkg0.zip",
            sha2 = sha256(payload),
            size = payload.size.toLong(),
            zipvz = null,
            sha2vz = null,
        )
        val cache = folder.newFolder("part-check")
        val part = File(cache, "pkg0.zip.part").apply { writeBytes(payload) }

        val readErr = SteamClientPrefetch.fetchPackageOnce(
            url = "http://127.0.0.1:1/pkg0.zip",
            part = part,
            block = block,
            enforceCrawl = false,
            reportDelta = {},
            openHashStream = { throw java.io.IOException("transient EIO") },
        )
        assertEquals(SteamClientPrefetch.PkgState.RETRY_SAME, readErr.state)
        assertTrue(part.isFile)
        assertEquals(payload.size.toLong(), part.length())

        val recovered = SteamClientPrefetch.fetchPackageOnce(
            url = "http://127.0.0.1:1/pkg0.zip",
            part = part,
            block = block,
            enforceCrawl = false,
            reportDelta = {},
        )
        assertEquals(SteamClientPrefetch.PkgState.DONE, recovered.state)
        assertTrue(part.isFile)

        val corrupt = ByteArray(payload.size) { 0x55 }
        part.writeBytes(corrupt)
        val server = ServerSocket(0)
        val serverThread = Thread {
            runCatching {
                server.accept().use { s ->
                    val reader = s.getInputStream().bufferedReader()
                    while (true) {
                        val h = reader.readLine() ?: break
                        if (h.isEmpty()) break
                    }
                    val out = s.getOutputStream()
                    out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    out.flush()
                }
            }
        }.apply { isDaemon = true; start() }
        try {
            val mismatch = SteamClientPrefetch.fetchPackageOnce(
                url = "http://127.0.0.1:${server.localPort}/pkg0.zip",
                part = part,
                block = block,
                enforceCrawl = false,
                reportDelta = {},
            )
            assertEquals(SteamClientPrefetch.PkgState.NEXT_CDN, mismatch.state)
            assertFalse(part.exists())
        } finally {
            server.close()
            serverThread.join(2000)
        }
    }

    @Test fun handoffKeepsCompletePartForLaterVerificationAndDeletesIncompletePart() {
        val payload = zipOf("bin/a.bin", ByteArray(4096) { 11 })
        val block = SteamClientPreapply.Block(
            name = "pkg0_all",
            file = "pkg0.zip",
            sha2 = sha256(payload),
            size = payload.size.toLong(),
            zipvz = null,
            sha2vz = null,
        )
        val cache = folder.newFolder("handoff-part-cache")
        val steamPkg = folder.newFolder("handoff-steam-pkg")
        val completePart = File(cache, "pkg0.zip.part").apply { writeBytes(payload) }
        val incompletePart = File(cache, "other.zip.part").apply { writeText("half") }

        SteamClientPrefetch.handoffVerifiedCacheToGuest(cache, steamPkg, listOf(block))

        assertTrue(completePart.isFile)
        assertEquals(payload.size.toLong(), completePart.length())
        assertFalse(File(steamPkg, "pkg0.zip").exists())
        assertFalse(File(steamPkg, "pkg0.zip.part").exists())
        assertFalse(incompletePart.exists())
    }
}
