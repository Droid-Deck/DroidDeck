package com.droiddeck.launcher.frontend

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.GZIPOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Before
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

    @Before fun clearAppInfoCache() {
        File(app.filesDir, "steam-appinfo.json").delete()
        File(app.filesDir, "steam-appinfo.json.bak").delete()
        File(app.filesDir, "steam-appinfo.json.new").delete()
    }

    @After fun tearDown() { SteamAppInfo.pics = { SteamPics.lookup(it) } }

    @Test fun theRecordedAnswerGivesTheSharedRedistAndTheName() {
        val info = SteamPics.infoFromKeyValues(recorded)!!
        assertEquals("Dragon's Dogma 2", info.name)
        assertEquals(listOf("228988"), info.sharedDepots)
        assertEquals(listOf("vcredist2019_dll" to "VC++ 2019"), WinCompSources.steamDepots(info.sharedDepots))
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
        val context = app
        val calls = ArrayList<List<Int>>()
        val answer = requireNotNull(SteamPics.infoFromKeyValues(recorded))
        SteamAppInfo.pics = { ids -> calls.add(ids); mapOf(2054970 to answer, 7 to null) }
        assertTrue(SteamAppInfo.lookup(context, listOf(2054970, 7)))
        assertEquals(listOf(listOf(2054970, 7)), calls)
        assertEquals("hit", SteamAppInfo.state(context, 2054970))
        assertEquals(listOf("228988"), SteamAppInfo.info(context, 2054970)!!.sharedDepots)
        assertNull(SteamAppInfo.info(context, 7))
        assertFalse(SteamAppInfo.lookup(context, listOf(2054970, 7)))
        assertEquals(1, calls.size)
        assertEquals("hit", SteamAppInfo.state(context, 2054970))
        assertEquals("miss", SteamAppInfo.state(context, 7))
    }

    @Test fun anUnresolvedPicsAnswerKeepsCachedNamesAndDepots() {
        val cache = File(app.filesDir, "steam-appinfo.json")
        val missingAppinfo = File(app.cacheDir, "missing-appinfo.vdf")
        fun seed(id: Int) {
            cache.writeText(JSONObject().put(id.toString(), JSONObject()
                .put("at", 0).put("mtime", missingAppinfo.lastModified())
                .put("name", "Known $id").put("depots", JSONArray().put("228980")).put("type", "")).toString())
        }
        SteamAppInfo.pics = { ids -> ids.associateWith { null } }

        seed(991231)
        val batch = SteamAppInfo.infoBatch(app, listOf(991231), missingAppinfo).getValue(991231)
        assertEquals("Known 991231", batch?.name)
        assertEquals(listOf("228980"), batch?.sharedDepots)
        assertEquals("", batch?.type)
        assertEquals("hit", SteamAppInfo.state(app, 991231))

        seed(991232)
        assertTrue(SteamAppInfo.lookup(app, listOf(991232)))
        val single = SteamAppInfo.info(app, 991232, missingAppinfo)
        assertEquals("Known 991232", single?.name)
        assertEquals(listOf("228980"), single?.sharedDepots)
        assertEquals("", single?.type)
        assertEquals("hit", SteamAppInfo.state(app, 991232))
    }

    @Test fun aCachedGameWithoutATitleIsRetriedButANonGameIsNot() {
        val cache = File(app.filesDir, "steam-appinfo.json")
        val missingAppinfo = File(app.cacheDir, "missing-title-appinfo.vdf")
        val gameId = 991233
        val nonGameId = 991234
        val entries = JSONObject()
        fun seed(id: Int, type: String) {
            entries.put(id.toString(), JSONObject()
                .put("at", 0).put("mtime", missingAppinfo.lastModified())
                .put("name", "").put("depots", JSONArray()).put("type", type))
        }
        seed(gameId, "game")
        seed(nonGameId, "dlc")
        cache.writeText(entries.toString())
        val calls = mutableListOf<List<Int>>()
        SteamAppInfo.pics = { ids ->
            calls += ids
            ids.associateWith { id -> if (id == gameId) SteamAppInfo.Info("Recovered game", emptyList(), "game") else null }
        }

        val infos = SteamAppInfo.infoBatch(app, listOf(gameId, nonGameId), missingAppinfo)

        assertEquals(listOf(listOf(gameId)), calls)
        assertEquals("Recovered game", infos[gameId]?.name)
        assertEquals("dlc", infos[nonGameId]?.type)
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
}
