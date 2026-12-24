package com.droiddeck.launcher.session

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.LZMAOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import java.nio.file.Files
import java.nio.file.Paths
import java.security.MessageDigest
import java.util.TimeZone
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.CRC32

class SteamClientPreapplyTest {
    @get:Rule val tmp = TemporaryFolder()

    @Before fun resetPrefetchState() {
        SteamClientPrefetch.resetCancelForTest()
    }

    private data class RawZipEntry(
        val name: String,
        val data: ByteArray,
        val mode: Int,
        val platform: Int = 3,
        val dosDate: Int = packDosDate(2025, 5, 17),
        val dosTime: Int = packDosTime(10, 30, 0),
        val extra: ByteArray = ByteArray(0),
        val utf8Name: Boolean = false,
    )

    companion object {
        private fun packDosDate(year: Int, month: Int, day: Int): Int =
            ((year - 1980) shl 9) or (month shl 5) or day

        private fun packDosTime(hour: Int, minute: Int, second: Int): Int =
            (hour shl 11) or (minute shl 5) or (second / 2)
    }

    private fun infoZipUtExtra(unixSeconds: Int): ByteArray {
        val buf = ByteBuffer.allocate(9).order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort(0x5455.toShort())
        buf.putShort(5)
        buf.put(0x01)
        buf.putInt(unixSeconds)
        return buf.array()
    }

    private fun buildRawZip(entries: List<RawZipEntry>): ByteArray {
        val cp437 = Charset.forName("Cp437")
        val body = ByteArrayOutputStream()
        val central = ByteArrayOutputStream()
        for (e in entries) {
            val nameBytes = if (e.utf8Name) e.name.toByteArray(Charsets.UTF_8) else e.name.toByteArray(cp437)
            val data = if (e.name.endsWith("/")) ByteArray(0) else e.data
            val crc = CRC32().apply { update(data) }.value.toInt()
            val gpFlag = if (e.utf8Name) 0x0800 else 0
            val lfhOffset = body.size()

            val lfh = ByteBuffer.allocate(30).order(ByteOrder.LITTLE_ENDIAN)
            lfh.putInt(0x04034b50)
            lfh.putShort(20)
            lfh.putShort(gpFlag.toShort())
            lfh.putShort(0) // STORE
            lfh.putShort(e.dosTime.toShort())
            lfh.putShort(e.dosDate.toShort())
            lfh.putInt(crc)
            lfh.putInt(data.size)
            lfh.putInt(data.size)
            lfh.putShort(nameBytes.size.toShort())
            lfh.putShort(e.extra.size.toShort())
            body.write(lfh.array())
            body.write(nameBytes)
            body.write(e.extra)
            body.write(data)

            val cd = ByteBuffer.allocate(46).order(ByteOrder.LITTLE_ENDIAN)
            cd.putInt(0x02014b50)
            cd.putShort(((e.platform shl 8) or 20).toShort())
            cd.putShort(20)
            cd.putShort(gpFlag.toShort())
            cd.putShort(0) // STORE
            cd.putShort(e.dosTime.toShort())
            cd.putShort(e.dosDate.toShort())
            cd.putInt(crc)
            cd.putInt(data.size)
            cd.putInt(data.size)
            cd.putShort(nameBytes.size.toShort())
            cd.putShort(e.extra.size.toShort())
            cd.putShort(0)
            cd.putShort(0)
            cd.putShort(0)
            cd.putInt(e.mode shl 16)
            cd.putInt(lfhOffset)
            central.write(cd.array())
            central.write(nameBytes)
            central.write(e.extra)
        }
        val cdOffset = body.size()
        val cdBytes = central.toByteArray()
        body.write(cdBytes)

        val eocd = ByteBuffer.allocate(22).order(ByteOrder.LITTLE_ENDIAN)
        eocd.putInt(0x06054b50)
        eocd.putShort(0)
        eocd.putShort(0)
        eocd.putShort(entries.size.toShort())
        eocd.putShort(entries.size.toShort())
        eocd.putInt(cdBytes.size)
        eocd.putInt(cdOffset)
        eocd.putShort(0)
        body.write(eocd.array())
        return body.toByteArray()
    }

    private fun buildVZip(payload: ByteArray, useEndMarker: Boolean = true, dictSize: Int = 1 shl 20): ByteArray {
        val opts = LZMA2Options(3).apply { this.dictSize = dictSize }
        val lzmaOut = ByteArrayOutputStream()
        val props: Int
        LZMAOutputStream(lzmaOut, opts, useEndMarker).use { out ->
            props = out.props
            out.write(payload)
            out.finish()
        }
        val compressed = lzmaOut.toByteArray()
        val crc = CRC32().apply { update(payload) }.value.toInt()
        val out = ByteBuffer.allocate(12 + compressed.size + 10).order(ByteOrder.LITTLE_ENDIAN)
        out.put('V'.code.toByte()).put('Z'.code.toByte()).put('a'.code.toByte())
        out.putInt(0)
        out.put(props.toByte())
        out.putInt(dictSize)
        out.put(compressed)
        out.putInt(crc)
        out.putInt(payload.size)
        out.put('z'.code.toByte()).put('v'.code.toByte())
        return out.array()
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    private fun findPreapplyScript(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").canonicalFile
        while (dir != null) {
            val candidate = File(dir, "tools/linuxfs/overlay/usr/local/bin/droiddeck-steam-preapply")
            if (candidate.isFile) return candidate
            dir = dir.parentFile
        }
        throw AssertionError("could not locate tools/linuxfs/overlay/usr/local/bin/droiddeck-steam-preapply")
    }

    @Test fun parseManifestReadsBlocksAndPreferredVZipFields() {
        val text = """
            "linuxarm64"
            {
            	"version"		"1793740892"
            	"bins_linuxarm64_linuxarm64"
            	{
            		"file"		"bins_linuxarm64.zip.abc"
            		"size"		"50000"
            		"sha2"		"${"a".repeat(64)}"
            		"zipvz"		"bins_linuxarm64.zip.vz.def_12345"
            		"sha2vz"		"${"b".repeat(64)}"
            	}
            	"plain_all"
            	{
            		"file"		"plain_all.zip.xyz"
            		"size"		"777"
            		"sha2"		"${"c".repeat(64)}"
            	}
            	"nosuffix_all"
            	{
            		"file"		"nosuffix.zip"
            		"size"		"8000"
            		"sha2"		"${"d".repeat(64)}"
            		"zipvz"		"nosuffix.zip.vz"
            		"sha2vz"		"${"e".repeat(64)}"
            	}
            }
        """.trimIndent()
        val parsed = SteamClientPreapply.parseManifest(text)
        assertEquals("1793740892", parsed.version)
        assertEquals(3, parsed.blocks.size)
        assertEquals("bins_linuxarm64.zip.vz.def_12345", parsed.blocks[0].preferredFile)
        assertEquals("b".repeat(64), parsed.blocks[0].preferredSha256)
        assertEquals(12345L, parsed.blocks[0].preferredSize)
        assertEquals("plain_all.zip.xyz", parsed.blocks[1].preferredFile)
        assertEquals(777L, parsed.blocks[1].preferredSize)
        assertEquals(0L, parsed.blocks[2].preferredSize)
        assertEquals(8000L, parsed.blocks[2].estimatedBytes)
    }

    @Test fun pythonParityGoldenTestMatchesByteForByteUnderDstTimezone() {
        val script = findPreapplyScript()
        val pkgDir = tmp.newFolder("parity-pkgs")
        val kotlinHome = tmp.newFolder("parity-kotlin-home")
        val kotlinSteam = File(kotlinHome, ".local/share/Steam")
        val pyHome = tmp.newFolder("parity-py-home")
        val pySteam = File(pyHome, ".local/share/Steam")

        // 2025-03-09 02:30:00 falls directly inside the America/New_York spring-forward DST gap.
        val dstDate = packDosDate(2025, 3, 9)
        val dstTime = packDosTime(2, 30, 0)
        val otherDate = packDosDate(2025, 5, 17)
        val otherTime = packDosTime(10, 30, 0)
        val fakeUtExtra = infoZipUtExtra(1_600_000_000)

        val zip1 = buildRawZip(listOf(
            RawZipEntry("bin/", ByteArray(0), 0x41ED, platform = 3, dosDate = dstDate, dosTime = dstTime, extra = fakeUtExtra),
            RawZipEntry("bin/unix_exec", "#!/bin/sh\necho unix\n".toByteArray(), 0x81ED, platform = 3, dosDate = dstDate, dosTime = dstTime, extra = fakeUtExtra),
            RawZipEntry("bin/dos_exec", "#!/bin/sh\necho dos\n".toByteArray(), 0x81ED, platform = 0, dosDate = dstDate, dosTime = dstTime, extra = fakeUtExtra),
            RawZipEntry("bin/dos_link", "dos_exec".toByteArray(), 0xA1FF, platform = 0, dosDate = otherDate, dosTime = otherTime),
            RawZipEntry("bin/unix_link", "unix_exec".toByteArray(), 0xA1FF, platform = 3, dosDate = otherDate, dosTime = otherTime),
            RawZipEntry("win\\backslash.txt", "bs".toByteArray(), 0x81A4, platform = 0, dosDate = otherDate, dosTime = otherTime),
            RawZipEntry("ties/Foo.txt", "upper".toByteArray(), 0x81A4, platform = 3, dosDate = otherDate, dosTime = otherTime),
            RawZipEntry("ties/foo.txt", "lower".toByteArray(), 0x81A4, platform = 3, dosDate = otherDate, dosTime = otherTime),
            RawZipEntry("shared/override.txt", "old-from-block-0".toByteArray(), 0x81A4, platform = 3, dosDate = otherDate, dosTime = otherTime),
        ))
        val zip2 = buildRawZip(listOf(
            RawZipEntry("cp437/", ByteArray(0), 0x41ED, platform = 0, dosDate = otherDate, dosTime = otherTime),
            RawZipEntry("cp437/caf\u00e9.txt", "coffee".toByteArray(), 0x81A4, platform = 0, dosDate = dstDate, dosTime = dstTime, utf8Name = false),
            RawZipEntry("shared/override.txt", "winner-from-block-1".toByteArray(), 0x81ED, platform = 0, dosDate = dstDate, dosTime = dstTime),
            RawZipEntry("shared/dos_sym_override", "override.txt".toByteArray(), 0xA1FF, platform = 0, dosDate = dstDate, dosTime = dstTime),
        ))
        val zip2Vz = buildVZip(zip2, useEndMarker = false)

        val zip1Name = "bins_linuxarm64_linuxarm64.zip.1111"
        val zip2PlainName = "public_all.zip.2222"
        val zip2VzName = "public_all.zip.vz.2222_${zip2Vz.size}"
        File(pkgDir, zip1Name).writeBytes(zip1)
        File(pkgDir, zip2VzName).writeBytes(zip2Vz)

        val manifestName = "steam_client_steamdeck_publicbeta_linuxarm64"
        val manifestText = """
            "linuxarm64"
            {
            	"version"		"1793740892"
            	"bins_linuxarm64_linuxarm64"
            	{
            		"file"		"$zip1Name"
            		"size"		"${zip1.size}"
            		"sha2"		"${sha256(zip1)}"
            	}
            	"public_all"
            	{
            		"file"		"$zip2PlainName"
            		"size"		"${zip2.size}"
            		"sha2"		"${sha256(zip2)}"
            		"zipvz"		"$zip2VzName"
            		"sha2vz"		"${sha256(zip2Vz)}"
            	}
            }
        """.trimIndent() + "\n"
        val manifestFile = File(tmp.root, "parity.manifest").apply { writeText(manifestText) }

        val prevTz = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"))
        try {
            SteamClientPreapply.apply(
                packageDir = pkgDir,
                steamRoot = kotlinSteam,
                guestHome = kotlinHome,
                manifestName = manifestName,
                manifestText = manifestText,
                channel = "steamdeck_publicbeta",
            )
        } finally {
            TimeZone.setDefault(prevTz)
        }

        val pyProc = ProcessBuilder(
            "python3", "-I", script.absolutePath,
            pkgDir.absolutePath, pySteam.absolutePath, manifestFile.absolutePath, manifestName,
        ).apply {
            environment()["TZ"] = "America/New_York"
            redirectErrorStream(true)
        }.start()
        val pyOut = pyProc.inputStream.bufferedReader().readText()
        assertEquals("python preapply failed: $pyOut", 0, pyProc.waitFor())

        val kotlinInstalled = File(kotlinSteam, "package/$manifestName.installed").readBytes()
        val pyInstalled = File(pySteam, "package/$manifestName.installed").readBytes()
        assertEquals(String(pyInstalled), String(kotlinInstalled))
        assertArrayEquals(pyInstalled, kotlinInstalled)

        // Verify SHA-1 line explicitly matches.
        assertEquals(
            String(pyInstalled).trimEnd().lines().last(),
            String(kotlinInstalled).trimEnd().lines().last(),
        )

        // Verify symlinks (both platform=0 DOS and platform=3 Unix).
        for (rel in listOf("bin/dos_link", "bin/unix_link", "shared/dos_sym_override")) {
            val kPath = File(kotlinSteam, rel).toPath()
            val pPath = File(pySteam, rel).toPath()
            assertTrue("expected symlink at $rel", Files.isSymbolicLink(kPath))
            assertEquals(Files.readSymbolicLink(pPath).toString(), Files.readSymbolicLink(kPath).toString())
        }

        // Verify executable bits (including platform=0 DOS entries and overwritten block).
        for (rel in listOf("bin/unix_exec", "bin/dos_exec", "shared/override.txt")) {
            assertTrue("expected executable $rel", File(kotlinSteam, rel).canExecute())
            assertEquals(File(pySteam, rel).canExecute(), File(kotlinSteam, rel).canExecute())
        }
        assertFalse(File(kotlinSteam, "win/backslash.txt").canExecute())

        // Verify overlapping last-block-wins and Cp437 non-ASCII filename contents.
        assertEquals("winner-from-block-1", File(kotlinSteam, "shared/override.txt").readText())
        assertEquals(File(pySteam, "shared/override.txt").readText(), File(kotlinSteam, "shared/override.txt").readText())
        assertEquals("coffee", File(kotlinSteam, "cp437/caf\u00e9.txt").readText())
        assertEquals(File(pySteam, "cp437/caf\u00e9.txt").readText(), File(kotlinSteam, "cp437/caf\u00e9.txt").readText())
    }

    @Test fun decompressVZipHandlesValidRelaxedErrorsAndCancel() {
        val payload = ByteArray(256 * 1024) { ((it * 31) xor (it ushr 5)).toByte() }

        // Valid VZip with EOPM.
        val withEopm = tmp.newFile("valid-eopm.vz").apply { writeBytes(buildVZip(payload, useEndMarker = true)) }
        val out1 = File(tmp.root, "out-eopm.zip")
        SteamClientPreapply.decompressVZip(withEopm, out1)
        assertArrayEquals(payload, out1.readBytes())

        // Valid VZip without EOPM (relaxed end condition).
        val noEopm = tmp.newFile("valid-noeopm.vz").apply { writeBytes(buildVZip(payload, useEndMarker = false)) }
        val out2 = File(tmp.root, "out-noeopm.zip")
        SteamClientPreapply.decompressVZip(noEopm, out2)
        assertArrayEquals(payload, out2.readBytes())

        // Bad CRC32.
        val badCrcBytes = buildVZip(payload).also { it[it.size - 10] = (it[it.size - 10].toInt() xor 0xFF).toByte() }
        val badCrc = tmp.newFile("bad-crc.vz").apply { writeBytes(badCrcBytes) }
        val outBadCrc = File(tmp.root, "out-bad-crc.zip")
        assertThrows(IOException::class.java) { SteamClientPreapply.decompressVZip(badCrc, outBadCrc) }
        assertFalse(outBadCrc.exists())

        // Bad uncompressed size.
        val badSizeBytes = buildVZip(payload)
        ByteBuffer.wrap(badSizeBytes, badSizeBytes.size - 6, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(payload.size + 17)
        val badSize = tmp.newFile("bad-size.vz").apply { writeBytes(badSizeBytes) }
        val outBadSize = File(tmp.root, "out-bad-size.zip")
        assertThrows(IOException::class.java) { SteamClientPreapply.decompressVZip(badSize, outBadSize) }
        assertFalse(outBadSize.exists())

        // Truncated stream (keep header + truncated payload + trailer).
        val full = buildVZip(payload)
        val truncatedBytes = full.copyOfRange(0, 64) + full.copyOfRange(full.size - 10, full.size)
        val truncated = tmp.newFile("truncated.vz").apply { writeBytes(truncatedBytes) }
        val outTrunc = File(tmp.root, "out-trunc.zip")
        assertThrows(IOException::class.java) { SteamClientPreapply.decompressVZip(truncated, outTrunc) }
        assertFalse(outTrunc.exists())

        // Over memory limit.
        val outMem = File(tmp.root, "out-mem.zip")
        assertThrows(IOException::class.java) {
            SteamClientPreapply.decompressVZip(withEopm, outMem, memoryLimitKiB = 1)
        }
        assertFalse(outMem.exists())

        // Cancel mid-decompress deletes partial dest.
        val calls = AtomicInteger(0)
        val outCancel = File(tmp.root, "out-cancel.zip")
        assertThrows(InterruptedException::class.java) {
            SteamClientPreapply.decompressVZip(withEopm, outCancel, cancelled = { calls.incrementAndGet() >= 3 })
        }
        assertFalse(outCancel.exists())
    }

    @Test fun sessionSubmitConcurrentTenThreadsExtractsBlockExactlyOnce() {
        val pkgDir = tmp.newFolder("conc-pkgs")
        val guestHome = tmp.newFolder("conc-home")
        val steamRoot = File(guestHome, ".local/share/Steam")

        val zipBytes = buildRawZip(listOf(
            RawZipEntry("bin/", ByteArray(0), 0x41ED),
            RawZipEntry("bin/app", "payload".toByteArray(), 0x81ED),
        ))
        val archive = File(pkgDir, "a.zip").apply { writeBytes(zipBytes) }
        val manifestText = """
            "linuxarm64"
            {
            	"version"		"100"
            	"a_all"
            	{
            		"file"		"a.zip"
            		"size"		"${zipBytes.size}"
            		"sha2"		"${sha256(zipBytes)}"
            	}
            }
        """.trimIndent()
        val manifest = SteamClientPreapply.parseManifest(manifestText)
        val extractCount = AtomicInteger(0)

        SteamClientPreapply.Session(
            steamRoot = steamRoot,
            guestHome = guestHome,
            packageDir = pkgDir,
            manifestName = "steam_client_steamdeck_publicbeta_linuxarm64",
            manifestText = manifestText,
            manifest = manifest,
            channel = "steamdeck_publicbeta",
            fallbackChannel = false,
            cancelled = { false },
            onBlockExtract = {
                extractCount.incrementAndGet()
                Thread.sleep(30)
            },
        ).use { session ->
            val threads = 10
            val ready = CountDownLatch(threads)
            val go = CountDownLatch(1)
            val done = CountDownLatch(threads)
            val pool = Executors.newFixedThreadPool(threads)
            try {
                repeat(threads) {
                    pool.execute {
                        ready.countDown()
                        go.await(5, TimeUnit.SECONDS)
                        session.submit(0, archive)
                        done.countDown()
                    }
                }
                assertTrue(ready.await(5, TimeUnit.SECONDS))
                go.countDown()
                assertTrue(done.await(5, TimeUnit.SECONDS))
                session.finish()
            } finally {
                pool.shutdownNow()
            }
        }
        assertEquals(1, extractCount.get())
        assertEquals("payload", File(steamRoot, "bin/app").readText())
    }

    @Test fun cancelMidApplyLeavesNoInstalledOrCachedAndTerminatesWorkers() {
        val pkgDir = tmp.newFolder("cancel-pkgs")
        val guestHome = tmp.newFolder("cancel-home")
        val steamRoot = File(guestHome, ".local/share/Steam")
        val manifestName = "steam_client_steamdeck_publicbeta_linuxarm64"

        // Pre-seed stale .installed, droiddeck-cached, droiddeck-installed, and legacy bannerlator-installed.
        val pkgMeta = File(steamRoot, "package").apply { mkdirs() }
        val installedFile = File(pkgMeta, "$manifestName.installed").apply { writeText("stale\n") }
        val cachedFile = File(pkgMeta, "droiddeck-cached").apply { writeText("old\n") }
        val stampFile = File(pkgMeta, "droiddeck-installed").apply { writeText("old\n") }
        val legacyStampFile = File(pkgMeta, "bannerlator-installed").apply { writeText("old\n") }

        val big = ByteArray(512 * 1024) { (it % 239).toByte() }
        val z0 = buildRawZip(listOf(RawZipEntry("big0.bin", big, 0x81A4)))
        val z1 = buildRawZip(listOf(RawZipEntry("big1.bin", big, 0x81A4)))
        File(pkgDir, "b0.zip").writeBytes(z0)
        File(pkgDir, "b1.zip").writeBytes(z1)
        val manifestText = """
            "linuxarm64"
            {
            	"version"		"200"
            	"b0_all"
            	{
            		"file"		"b0.zip"
            		"size"		"${z0.size}"
            		"sha2"		"${sha256(z0)}"
            	}
            	"b1_all"
            	{
            		"file"		"b1.zip"
            		"size"		"${z1.size}"
            		"sha2"		"${sha256(z1)}"
            	}
            }
        """.trimIndent()
        val manifest = SteamClientPreapply.parseManifest(manifestText)

        val cancelled = AtomicBoolean(false)
        val entered = CountDownLatch(1)
        val session = SteamClientPreapply.Session(
            steamRoot = steamRoot,
            guestHome = guestHome,
            packageDir = pkgDir,
            manifestName = manifestName,
            manifestText = manifestText,
            manifest = manifest,
            channel = "steamdeck_publicbeta",
            fallbackChannel = false,
            cancelled = { cancelled.get() },
            onBlockExtract = {
                entered.countDown()
                cancelled.set(true)
            },
        )
        assertFalse(installedFile.exists())
        assertFalse(cachedFile.exists())
        assertFalse(stampFile.exists())
        assertFalse(legacyStampFile.exists())

        assertThrows(InterruptedException::class.java) {
            session.use { it.finish() }
        }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        assertFalse(installedFile.exists())
        assertFalse(cachedFile.exists())
        assertFalse(stampFile.exists())
        assertFalse(legacyStampFile.exists())
        assertFalse(File(pkgDir, ".preapply-tmp").exists())
    }

    @Test fun fetchManifestFallsBackOnlyOn404OrBlocklessNeverOnUnreachable() {
        val validStable = """
            "linuxarm64"
            {
            	"version"		"555"
            	"bins_linuxarm64_linuxarm64"
            	{
            		"file"		"bins.zip"
            		"size"		"10"
            		"sha2"		"${"a".repeat(64)}"
            	}
            }
        """.trimIndent()
        val blocklessBeta = """
            "linuxarm64"
            {
            	"version"		"999"
            	"only_win32"
            	{
            		"file"		"win.zip"
            		"size"		"10"
            		"sha2"		"${"b".repeat(64)}"
            	}
            }
        """.trimIndent()

        fun withServer(handler: (String) -> Pair<Int, String>, block: (String, List<String>) -> Unit) {
            val requests = CopyOnWriteArrayList<String>()
            val server = ServerSocket(0)
            val pool = Executors.newCachedThreadPool()
            val accept = Thread {
                runCatching {
                    while (!server.isClosed) {
                        val s = server.accept()
                        pool.execute {
                            s.use {
                                val r = it.getInputStream().bufferedReader()
                                val reqLine = r.readLine() ?: return@use
                                val path = reqLine.split(' ')[1]
                                requests.add(path)
                                while (true) {
                                    val l = r.readLine() ?: break
                                    if (l.isEmpty()) break
                                }
                                val (code, body) = handler(path)
                                val bytes = body.toByteArray()
                                val status = when (code) {
                                    200 -> "200 OK"
                                    404 -> "404 Not Found"
                                    else -> "$code Error"
                                }
                                val o = it.getOutputStream()
                                o.write("HTTP/1.1 $status\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                                o.write(bytes)
                                o.flush()
                            }
                        }
                    }
                }
            }.apply { isDaemon = true; start() }
            try {
                block("http://127.0.0.1:${server.localPort}", requests)
            } finally {
                server.close(); pool.shutdownNow(); accept.interrupt()
            }
        }

        // 1. 404 on beta falls back to steamdeck_stable.
        withServer({ path ->
            if (path.contains("steamdeck_publicbeta")) 404 to ""
            else 200 to validStable
        }) { cdn, _ ->
            val fetched = SteamClientPrefetch.fetchManifest("steamdeck_publicbeta", pinned = false, cdns = listOf(cdn), retryDelayMs = 1L)
            assertNotNull(fetched)
            assertEquals("steamdeck_stable", fetched!!.channel)
            assertTrue(fetched.fallback)
        }

        // 2. Blockless 200 manifest (no _all or _linuxarm64_linuxarm64 blocks) falls back to steamdeck_stable.
        withServer({ path ->
            if (path.contains("steamdeck_publicbeta")) 200 to blocklessBeta
            else 200 to validStable
        }) { cdn, _ ->
            val fetched = SteamClientPrefetch.fetchManifest("steamdeck_publicbeta", pinned = false, cdns = listOf(cdn), retryDelayMs = 1L)
            assertNotNull(fetched)
            assertEquals("steamdeck_stable", fetched!!.channel)
            assertTrue(fetched.fallback)
        }

        // 3. HTTP 500 on beta is Unreachable: must NOT fall back to steamdeck_stable.
        withServer({ path ->
            if (path.contains("steamdeck_publicbeta")) 500 to "boom"
            else 200 to validStable
        }) { cdn, requests ->
            val fetched = SteamClientPrefetch.fetchManifest("steamdeck_publicbeta", pinned = false, cdns = listOf(cdn), retryDelayMs = 1L)
            assertNull(fetched)
            assertTrue("expected retries on 500, got $requests", requests.size >= 3)
            assertFalse("must never request stable after 500", requests.any { it.contains("steamdeck_stable") })
        }

        // 4. Connection refused is Unreachable: must NOT fall back to steamdeck_stable.
        val closedPort = ServerSocket(0).use { it.localPort }
        val refused = SteamClientPrefetch.fetchManifest(
            "steamdeck_publicbeta",
            pinned = false,
            cdns = listOf("http://127.0.0.1:$closedPort"),
            retryDelayMs = 1L,
        )
        assertNull(refused)
    }

    @Test fun handoffVerifiedCacheMovesVerifiedFilesAndCleansTemps() {
        val cache = tmp.newFolder("handoff-cache")
        val steamPkg = tmp.newFolder("handoff-steam-pkg")

        val goodVz = "verified-vzip-content".toByteArray()
        val goodZip = "verified-zip-content".toByteArray()
        val corrupt = "corrupt-bytes".toByteArray()

        val vzName = "a.zip.vz.111_${goodVz.size}"
        val zipName = "b.zip.222"
        val corruptName = "c.zip.333"

        File(cache, vzName).writeBytes(goodVz)
        File(cache, zipName).writeBytes(goodZip)
        File(cache, corruptName).writeBytes(corrupt)
        File(cache, "partial.zip.part").writeText("half")
        File(cache, ".preapply-tmp").apply { mkdirs(); File(this, "b-0.zip").writeText("tmp") }

        val blocks = listOf(
            SteamClientPreapply.Block("a_all", "a.zip.111", "00", 999L, vzName, sha256(goodVz)),
            SteamClientPreapply.Block("b_all", zipName, sha256(goodZip), goodZip.size.toLong(), null, null),
            SteamClientPreapply.Block("c_all", corruptName, sha256("expected".toByteArray()), 8L, null, null),
        )

        SteamClientPrefetch.handoffVerifiedCacheToGuest(cache, steamPkg, blocks)

        assertArrayEquals(goodVz, File(steamPkg, vzName).readBytes())
        assertArrayEquals(goodZip, File(steamPkg, zipName).readBytes())
        assertFalse(File(steamPkg, corruptName).exists())
        assertFalse(File(cache, vzName).exists())
        assertFalse(File(cache, zipName).exists())
        assertFalse(File(cache, "partial.zip.part").exists())
        assertFalse(File(cache, ".preapply-tmp").exists())
    }

    @Test fun cleanupCacheIfNotPendingDeletesCacheWhenReadyAndKeepsWhenPending() {
        val rootDir = tmp.newFolder("cleanup-rootfs")
        val cache = tmp.newFolder("cleanup-cache")
        File(cache, "pkg.zip.vz").writeText("cached")

        // Pending initially -> cache must be kept.
        assertTrue(SteamClientPrefetch.pendingIn(rootDir))
        SteamClientPrefetch.cleanupCacheIfNotPending(rootDir, cache)
        assertTrue(cache.exists())

        // Mark Steam installed & cached so pendingIn becomes false.
        val steamRoot = File(rootDir, "root/.local/share/Steam")
        File(steamRoot, "steamrtarm64").apply {
            mkdirs()
            File(this, "steam").apply { writeText("#!/bin/sh\n"); setExecutable(true, false) }
        }
        File(steamRoot, "package").apply {
            mkdirs()
            File(this, "droiddeck-installed").writeText("123\n")
            File(this, "droiddeck-cached").writeText("123\n")
        }

        assertFalse(SteamClientPrefetch.pendingIn(rootDir))
        SteamClientPrefetch.cleanupCacheIfNotPending(rootDir, cache)
        assertFalse(cache.exists())
    }

    @Test fun replaceSymlinkDoesNotFollowSymlinksInsideRealDirectory() {
        val outside = tmp.newFolder("outside-target")
        val precious = File(outside, "precious.txt").apply { writeText("keep me") }

        val dir = tmp.newFolder("real-dir")
        val innerLink = File(dir, "link-to-outside").toPath()
        Files.createSymbolicLink(innerLink, outside.toPath())

        // Non-empty real directory must NOT be deleted and inner symlink must NOT be followed.
        assertFalse(SteamClientPreapply.replaceSymlink(dir, "/some/target"))
        assertTrue(dir.isDirectory)
        assertTrue(Files.isSymbolicLink(innerLink))
        assertTrue(precious.isFile)
        assertEquals("keep me", precious.readText())

        // Existing symlink IS replaced cleanly.
        val existingLink = File(tmp.root, "existing-link")
        Files.createSymbolicLink(existingLink.toPath(), Paths.get("/old/target"))
        assertTrue(SteamClientPreapply.replaceSymlink(existingLink, "/new/target"))
        assertEquals("/new/target", Files.readSymbolicLink(existingLink.toPath()).toString())

        // Empty real directory IS replaced cleanly.
        val emptyDir = tmp.newFolder("empty-dir")
        assertTrue(SteamClientPreapply.replaceSymlink(emptyDir, "/empty/target"))
        assertTrue(Files.isSymbolicLink(emptyDir.toPath()))
        assertEquals("/empty/target", Files.readSymbolicLink(emptyDir.toPath()).toString())
    }

    @Test fun unsafePathTraversalAndSymlinkDirEscapeInZipAreRejected() {
        val pkgDir = tmp.newFolder("bad-pkgs")
        val guestHome = tmp.newFolder("bad-home")
        val steamRoot = File(guestHome, ".local/share/Steam")

        val badZip = buildRawZip(listOf(RawZipEntry("../escaped.txt", "nope".toByteArray(), 0x81A4)))
        File(pkgDir, "bad.zip").writeBytes(badZip)
        val manifestText = """
            "linuxarm64"
            {
            	"version"		"1"
            	"bad_all"
            	{
            		"file"		"bad.zip"
            		"size"		"${badZip.size}"
            		"sha2"		"${sha256(badZip)}"
            	}
            }
        """.trimIndent()
        assertThrows(IOException::class.java) {
            SteamClientPreapply.apply(pkgDir, steamRoot, guestHome, "m", manifestText, "steamdeck_publicbeta")
        }
        assertFalse(File(steamRoot.parentFile, "escaped.txt").exists())

        // Directory entry traversing through a symlink that points outside Steam root must be rejected without creating the outside dir.
        val outside = tmp.newFolder("dir-escape-outside")
        val symlinkEscapeZip = buildRawZip(listOf(
            RawZipEntry("escape", outside.absolutePath.toByteArray(), 0xA1FF),
            RawZipEntry("escape/pwned/", ByteArray(0), 0x41ED),
        ))
        File(pkgDir, "escape.zip").writeBytes(symlinkEscapeZip)
        val escapeManifest = """
            "linuxarm64"
            {
            	"version"		"2"
            	"esc_all"
            	{
            		"file"		"escape.zip"
            		"size"		"${symlinkEscapeZip.size}"
            		"sha2"		"${sha256(symlinkEscapeZip)}"
            	}
            }
        """.trimIndent()
        assertThrows(IOException::class.java) {
            SteamClientPreapply.apply(pkgDir, steamRoot, guestHome, "m2", escapeManifest, "steamdeck_publicbeta")
        }
        assertFalse(File(outside, "pwned").exists())
    }

    @Test fun rankCdnsPutsFasterServerFirstWithoutWaitingForSlowCdn() {
        val payload = ByteArray(512 * 1024) { (it % 251).toByte() }
        val pool = Executors.newCachedThreadPool()
        val fast = ServerSocket(0)
        val slow = ServerSocket(0)
        val slowGate = CountDownLatch(1)
        val t1 = Thread {
            runCatching {
                while (!fast.isClosed) {
                    val s = fast.accept()
                    pool.execute {
                        s.use {
                            val r = it.getInputStream().bufferedReader()
                            while (true) { val l = r.readLine() ?: break; if (l.isEmpty()) break }
                            val o = it.getOutputStream()
                            o.write("HTTP/1.1 206 Partial Content\r\nContent-Length: ${payload.size}\r\nConnection: close\r\n\r\n".toByteArray())
                            o.write(payload)
                            o.flush()
                        }
                    }
                }
            }
        }.apply { isDaemon = true; start() }
        val t2 = Thread {
            runCatching {
                while (!slow.isClosed) {
                    val s = slow.accept()
                    pool.execute {
                        s.use {
                            val r = it.getInputStream().bufferedReader()
                            while (true) { val l = r.readLine() ?: break; if (l.isEmpty()) break }
                            slowGate.await(10, TimeUnit.SECONDS)
                        }
                    }
                }
            }
        }.apply { isDaemon = true; start() }
        try {
            val slowUrl = "http://127.0.0.1:${slow.localPort}"
            val fastUrl = "http://127.0.0.1:${fast.localPort}"
            val started = System.nanoTime()
            val ranked = SteamClientPrefetch.rankCdns(listOf(slowUrl, fastUrl), "sample.bin")
            val elapsedMs = (System.nanoTime() - started) / 1_000_000L
            assertEquals(listOf(fastUrl, slowUrl), ranked)
            assertTrue("probe should not wait for full 10s slow server, took ${elapsedMs}ms", elapsedMs < 5_000L)
        } finally {
            slowGate.countDown()
            fast.close(); slow.close(); pool.shutdownNow(); t1.interrupt(); t2.interrupt()
        }
    }

    @Test fun downloadPackagesParallelFetchesAllAndVerifiesSha256() {
        val aBytes = ByteArray(200_000) { (it * 3).toByte() }
        val bBytes = ByteArray(150_000) { (it * 5).toByte() }
        val files = mapOf("a.zip" to aBytes, "b.zip" to bBytes)
        val server = ServerSocket(0)
        val pool = Executors.newCachedThreadPool()
        val accept = Thread {
            runCatching {
                while (!server.isClosed) {
                    val s = server.accept()
                    pool.execute {
                        s.use {
                            val r = it.getInputStream().bufferedReader()
                            val path = (r.readLine() ?: return@use).split(' ')[1].removePrefix("/")
                            while (true) { val l = r.readLine() ?: break; if (l.isEmpty()) break }
                            val body = files[path]
                            val o = it.getOutputStream()
                            if (body == null) {
                                o.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                            } else {
                                o.write("HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                                o.write(body)
                            }
                            o.flush()
                        }
                    }
                }
            }
        }.apply { isDaemon = true; start() }
        try {
            val cache = tmp.newFolder("cache")
            val blocks = listOf(
                SteamClientPreapply.Block("a_all", "a.zip", sha256(aBytes), aBytes.size.toLong(), null, null),
                SteamClientPreapply.Block("b_all", "b.zip", sha256(bBytes), bBytes.size.toLong(), null, null),
            )
            val err = SteamClientPrefetch.downloadPackagesParallel(
                cache = cache,
                blocks = blocks,
                cdns = listOf("http://127.0.0.1:${server.localPort}"),
                totalBytes = (aBytes.size + bBytes.size).toLong(),
            )
            assertNull(err)
            assertEquals(aBytes.size.toLong(), File(cache, "a.zip").length())
            assertEquals(bBytes.size.toLong(), File(cache, "b.zip").length())
        } finally {
            server.close(); pool.shutdownNow(); accept.interrupt()
        }
    }

    @Test fun downloadPackagesParallelPropagatesOnBlockReadyException() {
        val aBytes = ByteArray(16_384) { (it * 7).toByte() }
        val server = ServerSocket(0)
        val pool = Executors.newCachedThreadPool()
        val accept = Thread {
            runCatching {
                while (!server.isClosed) {
                    val s = server.accept()
                    pool.execute {
                        s.use {
                            val r = it.getInputStream().bufferedReader()
                            while (true) { val l = r.readLine() ?: break; if (l.isEmpty()) break }
                            val o = it.getOutputStream()
                            o.write("HTTP/1.1 200 OK\r\nContent-Length: ${aBytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                            o.write(aBytes)
                            o.flush()
                        }
                    }
                }
            }
        }.apply { isDaemon = true; start() }
        try {
            val cache = tmp.newFolder("cache-err")
            val verified = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
            val blocks = listOf(
                SteamClientPreapply.Block("a_all", "a.zip", sha256(aBytes), aBytes.size.toLong(), null, null),
            )
            val err = SteamClientPrefetch.downloadPackagesParallel(
                cache = cache,
                blocks = blocks,
                cdns = listOf("http://127.0.0.1:${server.localPort}"),
                totalBytes = aBytes.size.toLong(),
                verifiedInSession = verified,
                onBlockReady = { _, _ -> throw IOException("preapply boom") },
            )
            assertNotNull(err)
            assertTrue("expected propagated message, got: $err", err!!.contains("preapply boom"))
            assertTrue(verified.contains("a.zip"))
        } finally {
            server.close(); pool.shutdownNow(); accept.interrupt()
        }
    }

    @Test fun handoffVerifiedCacheFastPathsVerifiedInSessionFiles() {
        val cache = tmp.newFolder("fast-handoff-cache")
        val steamPkg = tmp.newFolder("fast-handoff-pkg")

        val fastBytes = "already-verified-in-session".toByteArray()
        val unverifiedBytes = "not-verified-in-session".toByteArray()
        val wrongSizeBytes = "short".toByteArray()

        val fastName = "fast.zip.vz.1_${fastBytes.size}"
        val unverifiedName = "unverified.zip.2"
        val wrongSizeName = "wrongsize.zip.vz.3_999"

        File(cache, fastName).writeBytes(fastBytes)
        File(cache, unverifiedName).writeBytes(unverifiedBytes)
        File(cache, wrongSizeName).writeBytes(wrongSizeBytes)

        val blocks = listOf(
            // Deliberately mismatched sha2vz proves verifiedInSession skips re-hashing while still checking file size.
            SteamClientPreapply.Block("a_all", "fast.zip.1", "00", 999L, fastName, "f".repeat(64)),
            SteamClientPreapply.Block("b_all", unverifiedName, "e".repeat(64), unverifiedBytes.size.toLong(), null, null),
            SteamClientPreapply.Block("c_all", "wrongsize.zip.3", "00", 999L, wrongSizeName, "d".repeat(64)),
        )

        SteamClientPrefetch.handoffVerifiedCacheToGuest(
            cache = cache,
            steamPackageDir = steamPkg,
            blocks = blocks,
            verifiedInSession = setOf(fastName, wrongSizeName),
        )

        assertArrayEquals(fastBytes, File(steamPkg, fastName).readBytes())
        assertFalse(File(cache, fastName).exists())
        assertFalse(File(steamPkg, unverifiedName).exists())
        assertFalse(File(steamPkg, wrongSizeName).exists())

        val validUnverifiedBytes = "valid-sha-but-not-verified-this-session".toByteArray()
        val validUnverifiedName = "valid-unverified.zip.4"
        File(cache, validUnverifiedName).writeBytes(validUnverifiedBytes)
        val validUnverifiedSha = com.droiddeck.launcher.core.Hashes.sha256(File(cache, validUnverifiedName))
        val noHashBlock = listOf(
            SteamClientPreapply.Block("d_all", validUnverifiedName, validUnverifiedSha, validUnverifiedBytes.size.toLong(), null, null),
        )
        SteamClientPrefetch.handoffVerifiedCacheToGuest(
            cache = cache,
            steamPackageDir = steamPkg,
            blocks = noHashBlock,
            verifiedInSession = emptySet(),
            allowHashing = false,
        )
        assertFalse(File(steamPkg, validUnverifiedName).exists())
        assertTrue(File(cache, validUnverifiedName).exists())
    }

    @Test fun openHttpThrowsCancelledWithoutConnectingWhenAlreadyCancelled() {
        val accepted = AtomicBoolean(false)
        val server = ServerSocket(0)
        val accept = Thread {
            runCatching {
                server.accept().use { accepted.set(true) }
            }
        }.apply { isDaemon = true; start() }
        try {
            SteamClientPrefetch.cancel()
            val ex = assertThrows(IOException::class.java) {
                SteamClientPrefetch.openHttp("http://127.0.0.1:${server.localPort}/manifest", 1000, 1000)
            }
            assertEquals("cancelled", ex.message)
            assertFalse("cancelled openHttp must not connect", accepted.get())
        } finally {
            SteamClientPrefetch.resetCancelForTest()
            server.close()
            accept.interrupt()
        }
    }

    @Test fun openHttpThrowsCancelledWhenAbortFiresBeforeOrAfterRegistration() {
        val accepted = AtomicBoolean(false)
        val server = ServerSocket(0)
        val accept = Thread {
            runCatching {
                server.accept().use { accepted.set(true) }
            }
        }.apply { isDaemon = true; start() }
        try {
            val immediate = assertThrows(IOException::class.java) {
                SteamClientPrefetch.openHttp("http://127.0.0.1:${server.localPort}/pkg", 1000, 1000) { true }
            }
            assertEquals("cancelled", immediate.message)
            var checks = 0
            val afterRegister = assertThrows(IOException::class.java) {
                SteamClientPrefetch.openHttp("http://127.0.0.1:${server.localPort}/pkg", 1000, 1000) { ++checks >= 2 }
            }
            assertEquals("cancelled", afterRegister.message)
            assertEquals(2, checks)
            assertFalse("aborted openHttp must not connect", accepted.get())
        } finally {
            server.close()
            accept.interrupt()
        }
    }

    @Test fun parseManifestAndHandoffRejectUnsafePackageFilenames() {
        val traversalManifest = """
            "linuxarm64"
            {
            	"version"		"1"
            	"evil_all"
            	{
            		"file"		"../outside.zip"
            		"size"		"10"
            		"sha2"		"${"a".repeat(64)}"
            	}
            }
        """.trimIndent()
        val parsed1 = SteamClientPreapply.parseManifest(traversalManifest)
        assertTrue(parsed1.blocks.isEmpty())

        val badVzManifest = """
            "linuxarm64"
            {
            	"version"		"1"
            	"evil_all"
            	{
            		"file"		"ok.zip"
            		"size"		"10"
            		"sha2"		"${"a".repeat(64)}"
            		"zipvz"		"sub/escape.zip.vz_10"
            		"sha2vz"		"${"b".repeat(64)}"
            	}
            }
        """.trimIndent()
        val parsed2 = SteamClientPreapply.parseManifest(badVzManifest)
        assertTrue(parsed2.blocks.isEmpty())

        val cache = tmp.newFolder("unsafe-handoff-cache")
        val steamPkg = tmp.newFolder("unsafe-handoff-pkg")
        val outside = File(cache.parentFile, "victim.zip").apply { writeText("keep") }
        val evilBlock = SteamClientPreapply.Block("evil_all", "../victim.zip", sha256("keep".toByteArray()), 4L, null, null)
        SteamClientPrefetch.handoffVerifiedCacheToGuest(cache, steamPkg, listOf(evilBlock), verifiedInSession = setOf("../victim.zip"))
        assertTrue(outside.isFile)
        assertEquals("keep", outside.readText())
    }

    @Test fun hasClientBlocksRequiresSha256OnClientBlocks() {
        val missingSha = SteamClientPreapply.parseManifest(
            """
            "linuxarm64"
            {
            	"version"		"100"
            	"bins_linuxarm64_linuxarm64"
            	{
            		"file"		"bins.zip"
            		"size"		"10"
            	}
            }
            """.trimIndent(),
        )
        assertFalse(SteamClientPrefetch.hasClientBlocks(missingSha))

        val validSha = SteamClientPreapply.parseManifest(
            """
            "linuxarm64"
            {
            	"version"		"100"
            	"bins_linuxarm64_linuxarm64"
            	{
            		"file"		"bins.zip"
            		"size"		"10"
            		"sha2"		"${"a".repeat(64)}"
            	}
            }
            """.trimIndent(),
        )
        assertTrue(SteamClientPrefetch.hasClientBlocks(validSha))
    }

    @Test fun preExistingTempSymlinksAreUnlinkedInsteadOfFollowed() {
        val pkgDir = tmp.newFolder("sym-tmp-pkgs")
        val guestHome = tmp.newFolder("sym-tmp-home")
        val steamRoot = File(guestHome, ".local/share/Steam").apply { mkdirs() }
        val outside = tmp.newFolder("sym-tmp-outside")
        val victimFile = File(outside, "victim.txt").apply { writeText("do-not-overwrite") }
        val victimMeta = File(outside, "meta.txt").apply { writeText("do-not-overwrite-meta") }

        val zipBytes = buildRawZip(listOf(
            RawZipEntry("bin/", ByteArray(0), 0x41ED),
            RawZipEntry("bin/app", "new-app-bytes".toByteArray(), 0x81ED),
        ))
        File(pkgDir, "a.zip").writeBytes(zipBytes)

        // Pre-plant predictable temp symlinks inside steamRoot for both regular extraction and writeAtomic.
        val binDir = File(steamRoot, "bin").apply { mkdirs() }
        Files.createSymbolicLink(File(binDir, "app.dd-tmp-0").toPath(), victimFile.toPath())
        val pkgMeta = File(steamRoot, "package").apply { mkdirs() }
        Files.createSymbolicLink(File(pkgMeta, "beta.dd-tmp").toPath(), victimMeta.toPath())

        val manifestText = """
            "linuxarm64"
            {
            	"version"		"100"
            	"a_all"
            	{
            		"file"		"a.zip"
            		"size"		"${zipBytes.size}"
            		"sha2"		"${sha256(zipBytes)}"
            	}
            }
        """.trimIndent()
        SteamClientPreapply.apply(pkgDir, steamRoot, guestHome, "m", manifestText, "steamdeck_publicbeta")

        assertEquals("do-not-overwrite", victimFile.readText())
        assertEquals("do-not-overwrite-meta", victimMeta.readText())
        assertEquals("new-app-bytes", File(steamRoot, "bin/app").readText())
    }

    @Test fun siblingFailureAbortsAndJoinsAllExtractionWorkersBeforeCloseReturns() {
        val pkgDir = tmp.newFolder("sibling-pkgs")
        val guestHome = tmp.newFolder("sibling-home")
        val steamRoot = File(guestHome, ".local/share/Steam")

        val payload = ByteArray(1024 * 1024) { (it * 13).toByte() }
        val goodZip = buildRawZip(listOf(RawZipEntry("big.bin", payload, 0x81A4)))
        val badZip = "not-a-zip".toByteArray()
        File(pkgDir, "good.zip").writeBytes(goodZip)
        File(pkgDir, "bad.zip").writeBytes(badZip)

        val manifestText = """
            "linuxarm64"
            {
            	"version"		"300"
            	"good_all"
            	{
            		"file"		"good.zip"
            		"size"		"${goodZip.size}"
            		"sha2"		"${sha256(goodZip)}"
            	}
            	"bad_all"
            	{
            		"file"		"bad.zip"
            		"size"		"${badZip.size}"
            		"sha2"		"${sha256(badZip)}"
            	}
            }
        """.trimIndent()
        val manifest = SteamClientPreapply.parseManifest(manifestText)

        val goodStarted = CountDownLatch(1)
        val goodExited = AtomicBoolean(false)
        assertThrows(IOException::class.java) {
            SteamClientPreapply.Session(
                steamRoot = steamRoot,
                guestHome = guestHome,
                packageDir = pkgDir,
                manifestName = "m",
                manifestText = manifestText,
                manifest = manifest,
                channel = "steamdeck_publicbeta",
                fallbackChannel = false,
                cancelled = { false },
                onBlockExtract = { idx ->
                    if (idx == 0) {
                        goodStarted.countDown()
                        try {
                            Thread.sleep(30_000)
                        } catch (e: InterruptedException) {
                            goodExited.set(true)
                            throw e
                        }
                    } else {
                        goodStarted.await(5, TimeUnit.SECONDS)
                    }
                },
            ).use { it.finish() }
        }
        assertTrue("sibling worker must have terminated before Session.close() returned", goodExited.get())
        assertFalse(File(pkgDir, ".preapply-tmp").exists())
    }

    @Test fun withGuestScriptLeaseMarksApplyingAndClosesLeaseOnReturnAndThrow() {
        val closed = AtomicBoolean(false)
        var applyingInside = false
        val result = SteamClientPrefetch.withGuestScriptLease(AutoCloseable { closed.set(true) }) {
            applyingInside = SteamClientPrefetch.applying()
            "ok"
        }
        assertEquals("ok", result)
        assertTrue(applyingInside)
        assertFalse(SteamClientPrefetch.applying())
        assertTrue(closed.get())

        val closedOnError = AtomicBoolean(false)
        assertThrows(IllegalStateException::class.java) {
            SteamClientPrefetch.withGuestScriptLease(AutoCloseable { closedOnError.set(true) }) {
                assertTrue(SteamClientPrefetch.applying())
                throw IllegalStateException("boom")
            }
        }
        assertFalse(SteamClientPrefetch.applying())
        assertTrue(closedOnError.get())
    }

    @Test fun concurrentOnboardingReportAndFinishKeepActiveMapConsistent() {
        Onboarding.active.value = emptyMap()
        Onboarding.failed.value = emptyMap()
        try {
            repeat(200) { iter ->
                Onboarding.report(Onboarding.Step.RUNTIME, "rt", 50)
                val ready = CountDownLatch(2)
                val go = CountDownLatch(1)
                val t1 = Thread {
                    ready.countDown()
                    go.await()
                    Onboarding.finish(Onboarding.Step.RUNTIME)
                }
                val t2 = Thread {
                    ready.countDown()
                    go.await()
                    Onboarding.report(Onboarding.Step.STEAM, "steam-$iter", iter % 100)
                }
                t1.start()
                t2.start()
                ready.await(5, TimeUnit.SECONDS)
                go.countDown()
                t1.join(5_000)
                t2.join(5_000)
                assertFalse("RUNTIME remained active after finish on iteration $iter", Onboarding.Step.RUNTIME in Onboarding.active.value)
                assertTrue(Onboarding.Step.STEAM in Onboarding.active.value)
                Onboarding.finish(Onboarding.Step.STEAM)
            }
        } finally {
            Onboarding.active.value = emptyMap()
            Onboarding.failed.value = emptyMap()
        }
    }
}
