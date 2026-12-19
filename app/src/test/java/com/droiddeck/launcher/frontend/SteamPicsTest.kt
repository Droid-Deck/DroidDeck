package com.droiddeck.launcher.frontend

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.GZIPOutputStream
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SteamPicsTest {
    private val app get() = RuntimeEnvironment.getApplication()

    private val recorded: String get() = javaClass.classLoader!!.getResource("steam-pics/app_2054970.vdf")!!.readText()

    @After fun tearDown() { SteamAppInfo.pics = { SteamPics.lookup(it) } }

    @Test fun theRecordedAnswerGivesTheSharedRedistAndTheName() {
        val info = SteamPics.infoFromKeyValues(recorded)!!
        assertEquals("Dragon's Dogma 2", info.name)
        assertEquals(listOf("228988"), info.sharedDepots)
        assertEquals(listOf("vcredist2019_dll" to "VC++ 2019"), WinCompSources.steamDepots(info.sharedDepots))
    }

    @Test fun macBuildFilterUsesThePlatformTokenNotAnArmCompatibilityClaim() {
        fun flag(systems: String) =
            SteamAppInfo.infoOf(mapOf("common" to mapOf("oslist" to systems))).hasMacBuild
        assertEquals(true, flag("windows,macos"))
        assertEquals(true, flag(" macos , linux "))
        assertEquals(false, flag("windows,linux"))
        assertEquals(false, flag("notmacos"))
    }

    @Test fun filterBackfillsOldCacheWithoutDroppingSharedDepotMetadata() {
        File(app.filesDir, "steam-appinfo.json").writeText(
            """{"1562430":{"name":"DREDGE","depots":["228988"]}}"""
        )
        SteamAppInfo.pics = { ids ->
            assertEquals(listOf(1562430), ids)
            mapOf(1562430 to SteamAppInfo.Info("DREDGE", emptyList(), true))
        }
        assertNull(SteamAppInfo.info(app, 1562430)?.hasMacBuild)
        assertTrue(SteamAppInfo.lookup(app, listOf(1562430), requireMacBuild = true))
        assertEquals(true, SteamAppInfo.info(app, 1562430)?.hasMacBuild)
        assertEquals(listOf("228988"), SteamAppInfo.info(app, 1562430)?.sharedDepots)
        assertFalse(SteamAppInfo.lookup(app, listOf(1562430), requireMacBuild = true))
    }

    private fun message(emsg: Int, body: ByteArray): ByteArray =
        ByteBuffer.allocate(8 + body.size).order(ByteOrder.LITTLE_ENDIAN).putInt(emsg or 0x80000000.toInt()).putInt(0).put(body).array()

    @Test fun aProductInfoResponseInsideAGzippedMultiIsRead() {
        val appEntry = SteamPics.Proto().varint(1, 2054970).varint(2, 123).bytes(5, recorded.toByteArray() + byteArrayOf(0)).bytes()
        val response = SteamPics.Proto().bytes(1, appEntry).varint(2, 999).bytes()
        val inner = message(8904, response)
        val packed = ByteBuffer.allocate(4 + inner.size).order(ByteOrder.LITTLE_ENDIAN).putInt(inner.size).put(inner).array()
        val gz = ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { it.write(packed) } }.toByteArray()
        val multi = message(1, SteamPics.Proto().varint(1, packed.size.toLong()).bytes(2, gz).bytes())

        val msgs = SteamPics.messages(multi)
        assertEquals(listOf(8904), msgs.map { it.first })
        val r = SteamPics.parseInfoResponse(msgs.single().third)
        assertEquals(listOf("228988"), r.apps.getValue(2054970).sharedDepots)
        assertEquals(listOf(999), r.unknown)
        assertFalse(r.pending)
    }

    @Test fun requestsAreBatchedByTwentyFive() {
        val ids = (1..60).toList() + listOf(5, 6)
        val batches = SteamPics.batches(ids)
        assertEquals(listOf(25, 25, 10), batches.map { it.size })
        assertEquals((1..60).toList(), batches.flatten())
    }

    @Test fun answersAreKeptAndAMissIsAskedAgainOnlyAfterAWeek() {
        val calls = ArrayList<List<Int>>()
        SteamAppInfo.pics = { ids -> calls.add(ids); mapOf(2054970 to SteamPics.infoFromKeyValues(recorded), 7 to null) }
        assertTrue(SteamAppInfo.lookup(app, listOf(2054970, 7)))
        assertEquals(listOf(listOf(2054970, 7)), calls)
        assertEquals(listOf("228988"), SteamAppInfo.info(app, 2054970)!!.sharedDepots)
        assertNull(SteamAppInfo.info(app, 7))
        assertFalse(SteamAppInfo.lookup(app, listOf(2054970, 7)))
        assertEquals(1, calls.size)
        assertEquals("hit", SteamAppInfo.state(app, 2054970))
        assertEquals("miss", SteamAppInfo.state(app, 7))
    }

    @Test fun noNetworkWhenTheClientsCacheHasTheApp() {
        val file = SteamAppInfo.appinfoFile(app)
        WinCompSourcesTest.writeAppinfo(file, 1145360)
        SteamAppInfo.pics = { fail("asked Steam"); null }
        assertTrue(SteamAppInfo.needLookup(app, listOf(1145360)).isEmpty())
        assertFalse(SteamAppInfo.lookup(app, listOf(1145360)))
        assertEquals(listOf("228986", "228990"), SteamAppInfo.info(app, 1145360)!!.sharedDepots)
    }

    @Test fun anUnreachableSteamKeepsNothingAndTriesAgain() {
        SteamAppInfo.pics = { null }
        assertFalse(SteamAppInfo.lookup(app, listOf(42)))
        assertEquals(listOf(42), SteamAppInfo.needLookup(app, listOf(42)))
    }

    private fun writeMultiV29Appinfo(file: File, entries: List<Triple<Int, String, Int>>) {
        val strings = listOf("appinfo", "common", "name", "depots", "228986", "depotfromapp", "pad")
        fun key(s: String) = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(strings.indexOf(s)).array()
        val recs = ByteArrayOutputStream()
        for ((appId, name, padLen) in entries) {
            val kv = ByteArrayOutputStream().apply {
                fun map(k: String) { write(0x00); write(key(k)) }
                fun str(k: String, v: String) { write(0x01); write(key(k)); write(v.toByteArray()); write(0) }
                fun end() = write(0x08)
                map("appinfo"); map("common"); str("name", name)
                if (padLen > 0) str("pad", "x".repeat(padLen))
                end()
                map("depots"); map("228986"); str("depotfromapp", "228980"); end(); end()
                end(); end()
            }.toByteArray()
            val body = ByteArray(60) + kv
            recs.write(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(appId).putInt(body.size).array())
            recs.write(body)
        }
        recs.write(ByteArray(4))
        val recBytes = recs.toByteArray()
        val table = ByteArrayOutputStream().apply {
            write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(strings.size).array())
            strings.forEach { write(it.toByteArray()); write(0) }
        }.toByteArray()
        val head = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0x07564429).putInt(1).putLong(16L + recBytes.size).array()
        file.parentFile!!.mkdirs()
        file.writeBytes(head + recBytes + table)
    }

    @Test fun macBuildFlagRefreshesBothWaysWhenSteamAppinfoChanges() {
        val file = SteamAppInfo.appinfoFile(app)
        val id = 1562430
        val start = System.currentTimeMillis() - 20_000
        fun write(oslist: String, mtime: Long) {
            writeInlineAppinfo(file, 0x28, listOf(id to "DREDGE"), oslist)
            assertTrue(file.setLastModified(mtime))
        }
        fun flag() = SteamAppInfo.infos(app, listOf(id), requireMacBuild = true)[id]?.hasMacBuild

        write("windows", start)
        assertEquals(false, flag())
        write("windows,macos", start + 2_000)
        assertEquals(true, flag())
        file.writeBytes(byteArrayOf(1))
        assertTrue(file.setLastModified(start + 4_000))
        assertEquals(true, flag())
        write("windows", start + 6_000)
        assertEquals(false, flag())
        assertEquals(listOf("228986"), SteamAppInfo.info(app, id)?.sharedDepots)
    }

    @Test fun macRefreshRetainsCachedWindowsPrerequisitesWhenDepotsAreMissing() {
        val file = SteamAppInfo.appinfoFile(app)
        val id = 1562430
        SteamAppInfo.pics = { mapOf(id to SteamAppInfo.Info("DREDGE", listOf("228988"))) }
        assertTrue(SteamAppInfo.lookup(app, listOf(id)))

        writeInlineAppinfo(file, 0x28, listOf(id to "DREDGE"), "windows,macos", withDepots = false)
        val refreshed = SteamAppInfo.infos(app, listOf(id), requireMacBuild = true).getValue(id)
        assertEquals(true, refreshed.hasMacBuild)
        assertEquals(listOf("228988"), refreshed.sharedDepots)
        assertEquals(listOf("228988"), SteamAppInfo.info(app, id)?.sharedDepots)
    }

    @Test fun negativePicsReplyDoesNotHideLocalAppinfoWrittenDuringLookup() {
        val file = SteamAppInfo.appinfoFile(app)
        val id = 1562430
        SteamAppInfo.pics = {
            writeInlineAppinfo(file, 0x28, listOf(id to "DREDGE"), "windows,macos")
            emptyMap()
        }
        SteamAppInfo.lookup(app, listOf(id), requireMacBuild = true)
        val refreshed = SteamAppInfo.infos(app, listOf(id), requireMacBuild = true).getValue(id)
        assertEquals(true, refreshed.hasMacBuild)
        assertEquals(listOf("228986"), refreshed.sharedDepots)
    }

    private fun writeInlineAppinfo(
        file: File,
        version: Int,
        entries: List<Pair<Int, String>>,
        oslist: String? = null,
        withDepots: Boolean = true,
    ) {
        val fixed = if (version >= 0x28) 60 else 40
        val recs = ByteArrayOutputStream()
        for ((appId, name) in entries) {
            val kv = ByteArrayOutputStream().apply {
                fun map(k: String) { write(0x00); write(k.toByteArray()); write(0) }
                fun str(k: String, v: String) { write(0x01); write(k.toByteArray()); write(0); write(v.toByteArray()); write(0) }
                fun end() = write(0x08)
                map("appinfo"); map("common"); str("name", name); oslist?.let { str("oslist", it) }; end()
                if (withDepots) { map("depots"); map("228986"); str("depotfromapp", "228980"); end(); end() }
                end(); end()
            }.toByteArray()
            val body = ByteArray(fixed) + kv
            recs.write(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(appId).putInt(body.size).array())
            recs.write(body)
        }
        recs.write(ByteArray(4))
        val head = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
            .putInt((0x075644 shl 8) or version).putInt(1).array()
        file.parentFile!!.mkdirs()
        file.writeBytes(head + recs.toByteArray())
    }

    @Test fun batchReadSpansMultipleScanBuffersAndMatchesSingleReads() {
        val file = SteamAppInfo.appinfoFile(app)
        val records = ArrayList<Triple<Int, String, Int>>()
        records.add(Triple(1001, "Early Game", 200))
        for (i in 1..40) records.add(Triple(2000 + i, "Filler $i", 2048))
        records.add(Triple(3001, "Huge Skipped Game", 80_000))
        records.add(Triple(3002, "Huge Matched Game", 80_000))
        for (i in 1..40) records.add(Triple(4000 + i, "Tail Filler $i", 2048))
        records.add(Triple(5001, "Late Game", 500))
        writeMultiV29Appinfo(file, records)

        val queried = setOf(1001, 3002, 5001, 99999)
        val batch = SteamAppInfo.readAll(file, queried)
        assertEquals(setOf(1001, 3002, 5001), batch.keys)
        for (id in queried) {
            val single = SteamAppInfo.read(file, id)
            assertEquals(single?.name, batch[id]?.name)
            assertEquals(single?.sharedDepots, batch[id]?.sharedDepots)
        }

        val missing = SteamAppInfo.needLookup(app, listOf(0, -5, 1001, 99998, 3002, 99999, 99998, 5001))
        assertEquals(listOf(99998, 99999), missing)
        assertEquals("hit", SteamAppInfo.state(app, 3002))
        assertEquals("miss", SteamAppInfo.state(app, 99998))

        val cacheFile = File(app.filesDir, "steam-appinfo.json")
        cacheFile.setLastModified(1_500_000_000_000L)
        assertEquals("Huge Matched Game", SteamAppInfo.info(app, 3002)!!.name)
        assertEquals(listOf(99998, 99999), SteamAppInfo.needLookup(app, listOf(1001, 99998, 3002, 99999)))
        assertEquals(1_500_000_000_000L, cacheFile.lastModified())
    }

    @Test fun batchReadSupportsV27V28AndPreservesPicsAtAcrossMtimeRefresh() {
        val dir = File(app.filesDir, "vdf-versions").apply { mkdirs() }
        for (version in listOf(0x27, 0x28)) {
            val vdf = File(dir, "appinfo_$version.vdf")
            writeInlineAppinfo(vdf, version, listOf(10 to "Game Ten $version", 20 to "Game Twenty $version"))
            val res = SteamAppInfo.readAll(vdf, setOf(10, 20, 30))
            assertEquals("Game Ten $version", res[10]?.name)
            assertEquals(listOf("228986"), res[20]?.sharedDepots)
            assertNull(res[30])
        }

        val vdf = SteamAppInfo.appinfoFile(app)
        writeMultiV29Appinfo(vdf, listOf(Triple(100, "Other", 10)))
        vdf.setLastModified(1_000_000_000_000L)
        val picsCalls = ArrayList<List<Int>>()
        SteamAppInfo.pics = { ids -> picsCalls.add(ids); ids.associateWith { null } }
        assertTrue(SteamAppInfo.lookup(app, listOf(200, 201)))
        assertEquals(listOf(listOf(200, 201)), picsCalls)

        writeMultiV29Appinfo(vdf, listOf(Triple(100, "Other", 10), Triple(200, "Now Local", 10)))
        vdf.setLastModified(1_000_000_100_000L)
        assertTrue(SteamAppInfo.needLookup(app, listOf(200, 201)).isEmpty())
        assertEquals("Now Local", SteamAppInfo.info(app, 200)?.name)
        assertNull(SteamAppInfo.info(app, 201))
        assertEquals("hit", SteamAppInfo.state(app, 200))
        assertEquals("miss", SteamAppInfo.state(app, 201))
    }

    @Test fun cacheReloadsWhenDiskFileChangesOrRecoversBackup() {
        val file = SteamAppInfo.appinfoFile(app)
        WinCompSourcesTest.writeAppinfo(file, 1145360)
        assertEquals("Some Game", SteamAppInfo.info(app, 1145360)?.name)

        val cacheFile = File(app.filesDir, "steam-appinfo.json")
        assertTrue(cacheFile.delete())
        assertEquals("none", SteamAppInfo.state(app, 1145360))

        val backup = File(cacheFile.path + ".bak")
        backup.writeText("""{"777":{"at":1,"mtime":0,"name":"From Backup","depots":["228988"]}}""")
        assertEquals("From Backup", SteamAppInfo.info(app, 777)?.name)
        assertFalse(backup.exists())
    }

    @Test fun stateAndInfoDoNotBlockOnPicsNetworkWaitAndPreserveConcurrentHits() {
        val vdf = SteamAppInfo.appinfoFile(app)
        writeMultiV29Appinfo(vdf, listOf(Triple(1145360, "Hades", 10)))
        vdf.setLastModified(1_000_000_000_000L)
        assertEquals("Hades", SteamAppInfo.info(app, 1145360)?.name)

        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val lookupResult = java.util.concurrent.atomic.AtomicBoolean(false)
        SteamAppInfo.pics = {
            entered.countDown()
            assertTrue(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
            mapOf(2054970 to SteamPics.infoFromKeyValues(recorded), 888 to null)
        }

        val worker = Thread { lookupResult.set(SteamAppInfo.lookup(app, listOf(2054970, 888))) }
        worker.start()
        assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))

        assertEquals("hit", SteamAppInfo.state(app, 1145360))
        writeMultiV29Appinfo(vdf, listOf(Triple(1145360, "Hades", 10), Triple(888, "Resolved Locally", 10)))
        vdf.setLastModified(1_000_000_100_000L)
        assertEquals("Resolved Locally", SteamAppInfo.info(app, 888)?.name)

        release.countDown()
        worker.join(5_000)
        assertFalse(worker.isAlive)
        assertTrue(lookupResult.get())
        assertEquals("Dragon's Dogma 2", SteamAppInfo.info(app, 2054970)?.name)
        assertEquals("Resolved Locally", SteamAppInfo.info(app, 888)?.name)
        assertEquals("hit", SteamAppInfo.state(app, 888))
    }

    @Test fun unreadableCacheIsNotCachedAsEmptyOrOverwrittenAndUnwritableCacheKeepsResolvedInfos() {
        val vdf = SteamAppInfo.appinfoFile(app)
        writeMultiV29Appinfo(vdf, listOf(Triple(1145360, "Hades", 10), Triple(2054970, "DD2", 10)))
        val cacheFile = File(app.filesDir, "steam-appinfo.json")
        assertTrue(cacheFile.mkdirs())

        SteamAppInfo.pics = { ids -> ids.associateWith { SteamAppInfo.Info("From PICS", emptyList()) } }
        assertEquals("none", SteamAppInfo.state(app, 1145360))
        assertEquals("Hades", SteamAppInfo.info(app, 1145360)?.name)
        assertFalse(SteamAppInfo.lookup(app, listOf(999)))
        assertTrue(cacheFile.isDirectory)

        assertTrue(cacheFile.delete())
        cacheFile.writeText("""{"1145360":{"at":1,"mtime":0,"name":"Cached Hades","depots":[]}}""")
        assertEquals("hit", SteamAppInfo.state(app, 1145360))

        val blocker = File(cacheFile.path + ".new").apply { mkdirs(); File(this, "keep").writeText("x") }
        try {
            val resolved = SteamAppInfo.infos(app, listOf(1145360, 2054970))
            assertEquals("Cached Hades", resolved[1145360]?.name)
            assertEquals("DD2", resolved[2054970]?.name)
        } finally {
            blocker.deleteRecursively()
        }
    }

    @Test fun unreadableV29StringTableDoesNotCacheEmptyHit() {
        val vdf = SteamAppInfo.appinfoFile(app)
        val kv = ByteArrayOutputStream().apply {
            write(0x00); write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(0).array())
            write(0x08)
        }.toByteArray()
        val body = ByteArray(60) + kv
        val recs = ByteBuffer.allocate(8 + body.size + 4).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(1145360).putInt(body.size).put(body).putInt(0).array()
        val head = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0x07564429).putInt(1).putLong(16L + recs.size).array()
        val brokenTable = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(1).array()
        vdf.parentFile!!.mkdirs()
        vdf.writeBytes(head + recs + brokenTable)

        assertTrue(SteamAppInfo.readAll(vdf, setOf(1145360)).isEmpty())
        assertNull(SteamAppInfo.info(app, 1145360))
        assertEquals("none", SteamAppInfo.state(app, 1145360))
    }

    @Test fun truncatedBatchPreservesCompletedRecordWithoutSuppressingUnreadApps() {
        val vdf = SteamAppInfo.appinfoFile(app)
        val strings = listOf("appinfo", "common", "name")
        fun key(s: String) = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(strings.indexOf(s)).array()
        val kv1 = ByteArrayOutputStream().apply {
            write(0x00); write(key("appinfo"))
            write(0x00); write(key("common"))
            write(0x01); write(key("name")); write("First Game".toByteArray()); write(0)
            write(0x08); write(0x08); write(0x08)
        }.toByteArray()
        val body1 = ByteArray(60) + kv1
        val recs = ByteArrayOutputStream().apply {
            write(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(10).putInt(body1.size).array())
            write(body1)
            write(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(20).putInt(5000).array())
            write(ByteArray(12))
        }.toByteArray()
        val table = ByteArrayOutputStream().apply {
            write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(strings.size).array())
            strings.forEach { write(it.toByteArray()); write(0) }
        }.toByteArray()
        val head = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0x07564429).putInt(1).putLong(16L + recs.size).array()
        vdf.parentFile!!.mkdirs()
        vdf.writeBytes(head + recs + table)

        val resolved = SteamAppInfo.infos(app, listOf(10, 20))
        assertEquals("First Game", resolved[10]?.name)
        assertNull(resolved[20])
        assertEquals("hit", SteamAppInfo.state(app, 10))
        assertEquals("none", SteamAppInfo.state(app, 20))
    }
}
