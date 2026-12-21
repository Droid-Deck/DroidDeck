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
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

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
    fun optionalCatalogTitlesOnlyApplyToTheListedAppIds() {
        val row = """{"id":"queens-domain-ds","name":"Queen's Domain DS","version":"1",
            "url":"https://example.invalid/package.ddcompanion","sha256":"${"a".repeat(64)}","size":1,
            "games":[1799840,620,7],"gameNames":{"1799840":" Queen's Domain ","620":5,"7":" ","999":"Not supported"}}"""
        val entry = CompanionCatalog.parse("""{"version":1,"packages":[$row]}""").single()
        assertEquals(listOf(1799840L, 620L, 7L), entry.games)
        assertEquals(mapOf(1799840L to "Queen's Domain"), entry.gameNames)
    }

    @Test
    fun projectPageUsesTheContributorRepositoryForExternallyHostedCompanions() {
        assertEquals(
            "https://github.com/TheCDJohnson/Queens-Domain-DS",
            CompanionCatalog.projectUrl(projectEntry(
                "https://github.com/TheCDJohnson/Queens-Domain-DS/releases/download/v0.3.0/queens-domain-ds-0.3.0.ddcompanion",
            )),
        )
    }

    @Test
    fun projectPageUsesTheExactReleaseForSharedCatalogAssets() {
        assertEquals(
            "https://github.com/Droid-Deck/DroidDeck-Companions/releases/tag/isaac-duo-1.0.1",
            CompanionCatalog.projectUrl(projectEntry(
                "https://github.com/Droid-Deck/DroidDeck-Companions/releases/download/isaac-duo-1.0.1/isaac-duo-1.0.1.ddcompanion",
            )),
        )
    }

    @Test
    fun doesNotInventAProjectPageForOtherDownloadLinks() {
        assertNull(CompanionCatalog.projectUrl(projectEntry("https://example.org/pack.ddcompanion")))
        assertNull(CompanionCatalog.projectUrl(projectEntry("https://github.com.example.org/user/repo/releases/download/v1/pack")))
        assertNull(CompanionCatalog.projectUrl(projectEntry("https://github.com/user/repo/raw/main/pack.ddcompanion")))
    }

    private fun projectEntry(url: String) = CompanionCatalog.Entry(
        id = "pack", name = "Pack", version = "1", author = "", description = "",
        games = listOf(620L), permissions = emptySet(), url = url, sha256 = sha, size = 1, screenshot = null,
    )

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

    @Test
    fun aHandshakeThatTricklesInIsCutOffAtTheDeadline() = runBlocking {
        val port = ServerSocket(0).use { it.localPort }
        val link = CompanionManifest.Link(true, CompanionManifest.Transport.TCP, port, "/", CompanionManifest.Framing.LINES, token = true)
        val bridge = CompanionBridge(link, "secret")
        val job = async(kotlinx.coroutines.Dispatchers.IO) { bridge.run({}, {}) }
        val socket = run {
            repeat(50) { runCatching { return@run Socket("127.0.0.1", port) }; Thread.sleep(50) }
            error("bridge never listened")
        }
        val started = System.currentTimeMillis()
        val closed = runCatching { repeat(20) { socket.getOutputStream().apply { write('s'.code); flush() }; Thread.sleep(1_000) } }.isFailure ||
            socket.getInputStream().read() < 0
        val elapsed = System.currentTimeMillis() - started
        socket.close()
        job.cancelAndJoin()
        bridge.close()
        assertTrue(closed)
        assertTrue("closed after $elapsed ms", elapsed < CompanionBridge.TOKEN_TIMEOUT_MS + 4_000)
    }

    @Test
    fun anOversizedFirstLineCannotBeSkippedToReachTheSecret() = runBlocking {
        val port = ServerSocket(0).use { it.localPort }
        val link = CompanionManifest.Link(true, CompanionManifest.Transport.TCP, port, "/", CompanionManifest.Framing.LINES, token = true)
        val bridge = CompanionBridge(link, "secret")
        val messages = CopyOnWriteArrayList<String>()
        val job = async(kotlinx.coroutines.Dispatchers.IO) { bridge.run({}, { messages += it }) }
        val socket = run {
            repeat(50) { runCatching { return@run Socket("127.0.0.1", port) }; Thread.sleep(50) }
            error("bridge never listened")
        }
        runCatching {
            socket.getOutputStream().write(("x".repeat(CompanionBridge.MAX_LINE + 1) + "\nsecret\nHELLO\n").toByteArray())
            socket.soTimeout = 5_000
            socket.getInputStream().read()
        }
        socket.close()
        job.cancelAndJoin()
        bridge.close()
        assertEquals(emptyList<String>(), messages.toList())
    }

    @Test
    fun aMismatchedCatalogDownloadLeavesTheInstalledPackageAlone() {
        val context = RuntimeEnvironment.getApplication()
        CompanionStore.import(context, zip(*packageText("1")))
        assertThrows(IllegalStateException::class.java) {
            CompanionStore.import(context, zip(*packageText("3")), expect = { check(it.version == "2") { "mismatch" } }, catalogSha = sha)
        }
        assertEquals("1", CompanionStore.get(context, "t")!!.manifest.version)
        assertNull(CompanionStore.catalogSha(context, "t"))
    }

    @Test
    fun onlyACatalogInstallIsVerifiedWhateverThePackageCarries() {
        val context = RuntimeEnvironment.getApplication()
        val forged = arrayOf(*packageText("1"), ".catalog-sha256" to sha)
        assertEquals(false, CompanionCatalog.verified(context, CompanionStore.import(context, zip(*forged))))
        assertTrue(CompanionCatalog.verified(context, CompanionStore.import(context, zip(*forged), catalogSha = sha)))
        assertEquals(false, CompanionCatalog.verified(context, CompanionStore.import(context, zip(*forged))))
    }

    private fun packageText(version: String) = arrayOf(
        "companion.json" to """{"format":1,"id":"t","name":"T","version":"$version","games":[{"steam":1}],"page":"page/index.html"}""",
        "page/index.html" to "<html></html>",
    )

    private fun zip(vararg entries: Pair<String, String>): ByteArrayInputStream {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { out ->
            for ((name, text) in entries) {
                out.putNextEntry(ZipEntry(name))
                out.write(text.toByteArray())
                out.closeEntry()
            }
        }
        return ByteArrayInputStream(bytes.toByteArray())
    }

    private fun manifestText() = """{"format":1,"id":"t","name":"T","version":"1","games":[{"steam":1}],"page":"page/index.html"}"""
}
