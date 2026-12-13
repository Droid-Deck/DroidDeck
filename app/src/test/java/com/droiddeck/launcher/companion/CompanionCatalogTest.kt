package com.droiddeck.launcher.companion

import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class CompanionCatalogTest {
    private val sha = "a".repeat(64)

    @Test
    fun parsesEntriesAndSkipsBrokenOnes() {
        val entries = CompanionCatalog.parse("""{"version":1,"packages":[
            {"id":"isaac-duo","name":"Isaac Duo","version":"0.1.0","author":"Kyss007","description":"Map and items",
             "games":[250900],"permissions":["commands","game-files:read"],
             "url":"https://github.com/Droid-Deck/DroidDeck-Companions/releases/download/isaac-duo-0.1.0/isaac-duo-0.1.0.ddcompanion",
             "sha256":"$sha","size":34000,"screenshot":"screenshots/isaac-duo.png"},
            {"id":"no-hash","name":"x","version":"1","games":[1],"url":"https://x/y","size":1},
            {"id":"http","name":"x","version":"1","games":[1],"url":"http://x/y","sha256":"$sha","size":1},
            {"id":"../evil","name":"x","version":"1","games":[1],"url":"https://x/y","sha256":"$sha","size":1}
        ]}""")
        assertEquals(listOf("isaac-duo"), entries.map { it.id })
        val isaac = entries.single()
        assertEquals(listOf(250900L), isaac.games)
        assertEquals(setOf("commands", "game-files:read"), isaac.permissions)
        assertEquals("https://raw.githubusercontent.com/Droid-Deck/DroidDeck-Companions/main/screenshots/isaac-duo.png",
            CompanionCatalog.screenshotUrl(isaac))
    }

    @Test
    fun refusesAnUnknownCatalogVersion() {
        assertThrows(IllegalArgumentException::class.java) { CompanionCatalog.parse("""{"version":2,"packages":[]}""") }
    }

    @Test
    fun aTokenLinkPutsTheSecretAndPortInTheGamesEnvironment() {
        val manifest = CompanionManifest.parse("""{"format":1,"id":"t","name":"T","version":"1","games":[{"steam":1}],
            "page":"page/index.html","link":{"listen":"tcp://127.0.0.1:20001","token":true}}""")
        assertTrue(manifest.changesLaunch)
        val env = manifest.launchJson("secret").getJSONObject("env")
        assertEquals("secret", env.getString("DROIDDECK_COMPANION_TOKEN"))
        assertEquals("20001", env.getString("DROIDDECK_COMPANION_PORT"))
        assertThrows(IllegalArgumentException::class.java) {
            CompanionManifest.parse(JSONObject(manifestText()).put("link", JSONObject().put("listen", "tcp://127.0.0.1:20001").put("hello", "hi")).toString())
        }
        assertThrows(IllegalArgumentException::class.java) {
            CompanionManifest.parse(JSONObject(manifestText()).put("link", JSONObject().put("connect", "tcp://127.0.0.1:20001").put("hello", "PASS {token}")).toString())
        }
        assertNull(CompanionManifest.parse(manifestText()).launchJson(null).optJSONObject("env"))
    }

    @Test
    fun aConnectLinkPutsTheSecretInTheArgumentsAndSendsItFirst() = runBlocking {
        val server = ServerSocket(0)
        val manifest = CompanionManifest.parse(JSONObject(manifestText())
            .put("link", JSONObject().put("connect", "tcp://127.0.0.1:${server.localPort}").put("token", true).put("hello", "PASS {token}"))
            .put("install", JSONObject().put("args", org.json.JSONArray(listOf("-netconport", "${server.localPort}", "-netconpassword", "{token}"))))
            .toString())
        assertEquals("s3cret", manifest.launchJson("s3cret").getJSONArray("args").getString(3))
        val bridge = CompanionBridge(manifest.link!!, "s3cret")
        val messages = CopyOnWriteArrayList<String>()
        val job = async(kotlinx.coroutines.Dispatchers.IO) { bridge.run({}, { messages += it }) }
        server.use {
            it.soTimeout = 5_000
            it.accept().use { socket ->
                assertEquals("PASS s3cret", socket.getInputStream().bufferedReader().readLine())
                socket.getOutputStream().write("map: d1_trainstation_01\n".toByteArray())
                withTimeout(5_000) { while (messages.isEmpty()) kotlinx.coroutines.delay(20) }
            }
        }
        job.cancelAndJoin()
        bridge.close()
        assertEquals(listOf("map: d1_trainstation_01"), messages.toList())
    }

    @Test
    fun aTokenLinkOnlyPassesMessagesFromAModThatKnowsTheSecret() = runBlocking {
        val port = ServerSocket(0).use { it.localPort }
        val link = CompanionManifest.Link(true, CompanionManifest.Transport.TCP, port, "/", CompanionManifest.Framing.LINES, token = true)
        val bridge = CompanionBridge(link, "secret")
        val messages = CopyOnWriteArrayList<String>()
        val statuses = CopyOnWriteArrayList<CompanionBridge.Status>()
        val job = async(kotlinx.coroutines.Dispatchers.IO) { bridge.run({ statuses += it }, { messages += it }) }
        fun connect(): Socket {
            repeat(50) { runCatching { return Socket("127.0.0.1", port) }; Thread.sleep(50) }
            error("bridge never listened")
        }
        connect().use { it.getOutputStream().write("wrong\nHELLO\n".toByteArray()); it.getInputStream().read() }
        connect().use { socket ->
            socket.getOutputStream().write("secret\nHELLO\t2\n".toByteArray())
            withTimeout(5_000) { while (messages.isEmpty()) kotlinx.coroutines.delay(20) }
        }
        job.cancelAndJoin()
        bridge.close()
        assertEquals(listOf("HELLO\t2"), messages.toList())
        assertEquals(1, statuses.count { it == CompanionBridge.Status.CONNECTED })
    }

    private fun manifestText() = """{"format":1,"id":"t","name":"T","version":"1","games":[{"steam":1}],"page":"page/index.html"}"""
}
