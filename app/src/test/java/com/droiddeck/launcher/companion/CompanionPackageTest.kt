package com.droiddeck.launcher.companion

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class CompanionPackageTest {
    @get:Rule val tmp = TemporaryFolder()

    private val isaac = """{
        "format": 1, "id": "isaac-duo", "name": "Isaac Duo", "version": "0.1.0", "author": "Kyss007",
        "games": [{ "steam": 250900 }], "page": "page/index.html",
        "link": { "listen": "tcp://127.0.0.1:19832", "framing": "lines" },
        "install": {
            "files": [{ "from": "game/mods/isaacduo", "to": "mods/isaacduo" }],
            "exe": { "replace": "isaac-ng.exe", "with": "REPENTOGONLauncher/REPENTOGONLauncher.exe" },
            "args": ["--luadebug", "--stealth-mode"]
        },
        "permissions": ["commands", "game-files:read"]
    }"""

    private fun manifest(change: JSONObject.() -> Unit) = JSONObject(isaac).apply(change).toString()

    @Test
    fun parsesAPackage() {
        val m = CompanionManifest.parse(isaac)
        assertEquals("isaac-duo", m.id)
        assertEquals(listOf(250900L), m.steamApps)
        assertEquals(CompanionManifest.Link(true, CompanionManifest.Transport.TCP, 19832, "/", CompanionManifest.Framing.LINES), m.link)
        assertEquals(listOf("--luadebug", "--stealth-mode"), m.install.args)
        assertTrue(m.install.changesLaunch)
        val launch = m.launchJson()
        assertEquals("REPENTOGONLauncher/REPENTOGONLauncher.exe", launch.getJSONObject("exe").getString("with"))
        assertEquals(2, launch.getJSONArray("args").length())
    }

    @Test
    fun refusesWhatCouldLeaveThePackageOrTheDevice() {
        val bad = listOf(
            manifest { put("format", 2) },
            manifest { put("id", "Isaac Duo") },
            manifest { put("page", "../index.html") },
            manifest { put("page", "page/app.js") },
            manifest { put("permissions", org.json.JSONArray(listOf("network"))) },
            manifest { put("link", JSONObject().put("listen", "tcp://0.0.0.0:19832")) },
            manifest { put("link", JSONObject().put("connect", "http://127.0.0.1:19832")) },
            manifest { put("link", JSONObject().put("listen", "tcp://127.0.0.1:80")) },
            manifest { getJSONObject("install").getJSONArray("files").getJSONObject(0).put("to", "../../evil") },
            manifest { getJSONObject("install").getJSONArray("files").getJSONObject(0).put("from", "page") },
            manifest { getJSONObject("install").getJSONObject("exe").put("replace", "bin/isaac-ng.exe") },
            manifest { getJSONObject("install").getJSONObject("exe").put("with", "C:/Windows/evil.exe") },
            manifest { getJSONObject("install").put("args", org.json.JSONArray(listOf("a\nb"))) },
            manifest { getJSONObject("install").put("downloads", org.json.JSONArray().put(JSONObject().put("url", "http://x/y.zip").put("sha256", "0".repeat(64)).put("to", "x"))) },
            manifest { getJSONObject("install").put("downloads", org.json.JSONArray().put(JSONObject().put("url", "https://x/y.zip").put("to", "x"))) },
        )
        for (text in bad) assertThrows(text, Exception::class.java) { CompanionManifest.parse(text) }
    }

    @Test
    fun importLiftsATopFolderAndRefusesZipSlip() {
        val target = File(tmp.root, "pkg")
        CompanionStore.unzip(zip("isaac-duo/companion.json" to isaac, "isaac-duo/page/index.html" to "<p>"), target)
        assertTrue(File(target, "companion.json").isFile)
        assertTrue(File(target, "page/index.html").isFile)

        val windows = File(tmp.root, "windows")
        CompanionStore.unzip(zip("companion.json" to isaac, "page\\" to "", "page\\index.html" to "<p>"), windows)
        assertTrue(File(windows, "page/index.html").isFile)

        for (slip in listOf("../outside.txt", "..\\outside.txt")) {
            assertThrows(IllegalArgumentException::class.java) {
                CompanionStore.unzip(zip("companion.json" to isaac, slip to "x"), File(tmp.root, "slip"))
            }
        }
        assertFalse(File(tmp.root, "outside.txt").exists())
        assertThrows(IllegalArgumentException::class.java) { CompanionStore.unzip(zip("readme.txt" to "x"), File(tmp.root, "none")) }
    }

    @Test
    fun gameFilesGoInAndComeOutWithTheGameAsItWas() {
        val pkgDir = tmp.newFolder("package")
        File(pkgDir, "game/mods/isaacduo/ds").mkdirs()
        File(pkgDir, "game/mods/isaacduo/main.lua").writeText("mod")
        File(pkgDir, "game/mods/isaacduo/ds/net.lua").writeText("net")
        val launcherZip = zip("REPENTOGONLauncher.exe" to "launcher", "launcher-data.bin" to "data").readBytes()
        val sha = MessageDigest.getInstance("SHA-256").digest(launcherZip).joinToString("") { "%02x".format(it) }
        val pkg = CompanionStore.Installed(CompanionManifest.parse(manifest {
            getJSONObject("install").put("downloads", org.json.JSONArray().put(JSONObject()
                .put("url", "https://example.invalid/REPENTOGONLauncher.zip").put("sha256", sha)
                .put("to", "REPENTOGONLauncher").put("unzip", true).put("ifMissing", "REPENTOGONLauncher/REPENTOGONLauncher.exe")))
        }), pkgDir)
        val game = tmp.newFolder("Isaac")
        File(game, "mods/isaacduo").mkdirs()
        File(game, "mods/isaacduo/main.lua").writeText("players own copy")
        File(game, "isaac-ng.exe").writeText("game")
        val state = tmp.newFolder("state")
        var fetched = 0

        CompanionGameFiles.apply(pkg, game, state, "250900", tmp.newFolder("downloads")) { _, out -> fetched++; out.writeBytes(launcherZip) }
        assertEquals(1, fetched)
        assertEquals("mod", File(game, "mods/isaacduo/main.lua").readText())
        assertEquals("net", File(game, "mods/isaacduo/ds/net.lua").readText())
        assertEquals("launcher", File(game, "REPENTOGONLauncher/REPENTOGONLauncher.exe").readText())

        CompanionGameFiles.remove(game, state, "250900")
        assertEquals("players own copy", File(game, "mods/isaacduo/main.lua").readText())
        assertFalse(File(game, "mods/isaacduo/ds").exists())
        assertFalse(File(game, "REPENTOGONLauncher").exists())
        assertEquals("game", File(game, "isaac-ng.exe").readText())
        assertEquals(0, state.listFiles()!!.size)
    }

    /** SMAPI's installer zip holds its files in a zip of their own, and a mod's zip holds them in its own folder. */
    @Test
    fun downloadsUnpackAZipInsideTheZipOrOneFolderAndCopiesUseGameFiles() {
        val inner = zip("StardewModdingAPI.exe" to "smapi", "smapi-internal/config.json" to "{}").readBytes()
        val installer = ByteArrayOutputStream().also { bytes ->
            ZipOutputStream(bytes).use { z ->
                z.putNextEntry(ZipEntry("SMAPI installer/README.txt")); z.write("read me".toByteArray())
                z.putNextEntry(ZipEntry("SMAPI installer/internal/windows/install.dat")); z.write(inner)
                z.putNextEntry(ZipEntry("SMAPI installer/internal/linux/install.dat")); z.write(inner)
            }
        }.toByteArray()
        // The real mod's zip was made on Windows, with backslashes between folders.
        val mod = zip("Dual\\" to "", "Dual\\manifest.json" to "{}", "Dual\\Dual.dll" to "dll", "Other/x.txt" to "x").readBytes()
        fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val text = """{
            "format": 1, "id": "stardew", "name": "Stardew", "version": "1", "games": [{ "steam": 413150 }], "page": "page/index.html",
            "install": {
                "downloads": [
                    { "url": "https://example.invalid/smapi.zip", "sha256": "${sha(installer)}", "unzip": true,
                      "from": "SMAPI installer/internal/windows/install.dat", "ifMissing": "StardewModdingAPI.exe" },
                    { "url": "https://example.invalid/mod.zip", "sha256": "${sha(mod)}", "to": "Mods/Dual", "unzip": true, "from": "Dual" }
                ],
                "copies": [{ "from": "Stardew Valley.deps.json", "to": "StardewModdingAPI.deps.json" }],
                "exe": { "replace": "Stardew Valley.exe", "with": "StardewModdingAPI.exe" }
            }
        }"""
        assertThrows(Exception::class.java) { CompanionManifest.parse(text.replace("\"to\": \"Mods/Dual\"", "\"to\": \"../Dual\"")) }
        assertThrows(Exception::class.java) { CompanionManifest.parse(text.replace("\"unzip\": true, \"from\": \"Dual\"", "\"from\": \"Dual\"")) }
        assertThrows(Exception::class.java) { CompanionManifest.parse(text.replace("\"unzip\": true, \"from\": \"Dual\"", "\"unzip\": true, \"from\": \"../Dual\"")) }
        val pkg = CompanionStore.Installed(CompanionManifest.parse(text), tmp.newFolder("package"))
        assertTrue(pkg.manifest.needsRestart)
        val game = tmp.newFolder("Stardew Valley")
        File(game, "Stardew Valley.deps.json").writeText("deps")
        val state = tmp.newFolder("state")
        val blobs = mapOf("https://example.invalid/smapi.zip" to installer, "https://example.invalid/mod.zip" to mod)

        CompanionGameFiles.apply(pkg, game, state, "413150", tmp.newFolder("downloads")) { url, out -> out.writeBytes(blobs.getValue(url)) }
        assertEquals("smapi", File(game, "StardewModdingAPI.exe").readText())
        assertEquals("{}", File(game, "smapi-internal/config.json").readText())
        assertFalse(File(game, "README.txt").exists())
        assertEquals("dll", File(game, "Mods/Dual/Dual.dll").readText())
        assertFalse(File(game, "Mods/Dual/x.txt").exists())
        assertEquals("deps", File(game, "StardewModdingAPI.deps.json").readText())

        CompanionGameFiles.remove(game, state, "413150")
        assertEquals(listOf("Stardew Valley.deps.json"), game.list()!!.toList())
    }

    @Test
    fun aDownloadThatDoesNotMatchItsHashIsRefused() {
        val pkg = CompanionStore.Installed(CompanionManifest.parse(manifest {
            getJSONObject("install").remove("files")
            getJSONObject("install").put("downloads", org.json.JSONArray().put(JSONObject()
                .put("url", "https://example.invalid/x.zip").put("sha256", "0".repeat(64)).put("to", "x")))
        }), tmp.newFolder("package"))
        val game = tmp.newFolder("game")
        assertThrows(IllegalStateException::class.java) {
            CompanionGameFiles.apply(pkg, game, tmp.newFolder("state"), "1", tmp.newFolder("downloads")) { _, out -> out.writeText("tampered") }
        }
        assertFalse(File(game, "x").exists())
    }

    @Test
    fun anInstallCutShortIsUndoneFromItsRecord() {
        val pkgDir = tmp.newFolder("package")
        File(pkgDir, "game").mkdirs()
        File(pkgDir, "game/first.ini").writeText("first")
        File(pkgDir, "game/second.ini").writeText("second")
        val pkg = CompanionStore.Installed(CompanionManifest.parse(manifest {
            getJSONObject("install").put("files", org.json.JSONArray()
                .put(JSONObject().put("from", "game/first.ini").put("to", "settings.ini"))
                .put(JSONObject().put("from", "game/second.ini").put("to", "settings.ini")))
            getJSONObject("install").put("downloads", org.json.JSONArray().put(JSONObject()
                .put("url", "https://example.invalid/tool.exe").put("sha256", "0".repeat(64)).put("to", "tool.exe")))
        }), pkgDir)
        val game = tmp.newFolder("game")
        File(game, "settings.ini").writeText("original")
        val state = tmp.newFolder("state")
        val downloads = tmp.newFolder("downloads")

        // The process is killed while it waits for the download: nothing after the copy runs.
        class Killed : Error()
        assertThrows(Killed::class.java) { CompanionGameFiles.apply(pkg, game, state, "1", downloads) { _, out -> out.writeText("half"); throw Killed() } }
        assertEquals("second", File(game, "settings.ini").readText())
        assertEquals(0, downloads.listFiles()!!.size)

        CompanionGameFiles.remove(game, state, "1")
        assertEquals("original", File(game, "settings.ini").readText())
        assertEquals(0, state.listFiles()!!.size)
    }

    @Test
    fun filesNamedLikeAStagingCopyAreRestoredToo() {
        val pkgDir = tmp.newFolder("package")
        File(pkgDir, "game").mkdirs()
        File(pkgDir, "game/save.part").writeText("new part")
        File(pkgDir, "game/save").writeText("new save")
        val pkg = CompanionStore.Installed(CompanionManifest.parse(manifest {
            getJSONObject("install").put("files", org.json.JSONArray().put(JSONObject().put("from", "game").put("to", "data")))
        }), pkgDir)
        val game = tmp.newFolder("game")
        File(game, "data").mkdirs()
        File(game, "data/save.part").writeText("old part")
        File(game, "data/save").writeText("old save")
        val state = tmp.newFolder("state")

        CompanionGameFiles.apply(pkg, game, state, "1", tmp.newFolder("downloads"))
        CompanionGameFiles.remove(game, state, "1")
        assertEquals("old part", File(game, "data/save.part").readText())
        assertEquals("old save", File(game, "data/save").readText())
    }

    @Test
    fun linesAreSplitAndOversizedOnesDropped() {
        val lines = ArrayList<String>()
        val big = "x".repeat(CompanionBridge.MAX_LINE + 10)
        CompanionBridge.readLines(ByteArrayInputStream("HELLO\t2\r\nMODE\tgame\n$big\nTIME\t5\npartial".toByteArray())) { lines += it }
        assertEquals(listOf("HELLO\t2", "MODE\tgame", "TIME\t5"), lines)
    }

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
}
