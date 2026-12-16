package com.droiddeck.launcher.nexus

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NexusInstallerTest {
    @get:Rule val tmp = TemporaryFolder()
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var game: File
    private lateinit var prefix: File
    private lateinit var target: NexusInstaller.Target

    @Before
    fun setUp() {
        NexusInstaller.dismissChoice()
        NexusInstaller.busy = null
        File(context.filesDir, "nexus").deleteRecursively()
        game = tmp.newFolder("Skyrim Special Edition")
        prefix = tmp.newFolder("pfx")
        File(game, "SkyrimSE.exe").writeText("game")
        File(game, "Data/scripts").mkdirs()
        File(game, "Data/scripts/Actor.pex").writeText("original")
        File(game, "Data/Skyrim.esm").writeText("master")
        target = NexusInstaller.Target(489830, "Skyrim Special Edition", game, prefix)
    }

    private fun mod(modId: Int, fileId: Int, name: String, fileName: String = "$name file") =
        NexusInstaller.Installed(489830, "skyrimspecialedition", 1704, modId, fileId, name, fileName, "1", emptyList(), 0, 0)

    private fun sevenZip(name: String, files: Map<String, String>): File {
        val out = File(tmp.newFolder(), name)
        SevenZOutputFile(out).use { z ->
            for ((path, text) in files) {
                val bytes = text.toByteArray()
                val entry = z.createArchiveEntry(File(path), path)
                entry.size = bytes.size.toLong()
                z.putArchiveEntry(entry)
                z.write(bytes)
                z.closeArchiveEntry()
            }
        }
        return out
    }

    private fun zip(name: String, files: Map<String, Any>): File {
        val out = File(tmp.newFolder(), name)
        ZipOutputStream(out.outputStream()).use { z ->
            for ((path, body) in files) {
                z.putNextEntry(ZipEntry(path))
                z.write(if (body is ByteArray) body else body.toString().toByteArray())
                z.closeEntry()
            }
        }
        return out
    }

    private fun install(m: NexusInstaller.Installed, archive: File) =
        NexusInstaller.installArchive(context, target, m, archive, tmp.newFolder())

    private fun installed(modId: Int) = NexusInstaller.installed(context).single { it.modId == modId }

    /** A plugin whose TES4 header names [masters]. */
    private fun plugin(vararg masters: String): ByteArray {
        val body = ByteArrayOutputStream()
        for (m in masters) {
            val name = m.toByteArray(Charsets.ISO_8859_1) + byteArrayOf(0)
            body.write("MAST".toByteArray())
            body.write(byteArrayOf(name.size.toByte(), 0))
            body.write(name)
        }
        val size = body.size()
        val head = ByteArray(24)
        "TES4".toByteArray().copyInto(head)
        head[4] = size.toByte()
        head[5] = (size shr 8).toByte()
        return head + body.toByteArray()
    }

    private val plugins get() = File(prefix, "drive_c/users/steamuser/AppData/Local/Skyrim Special Edition/Plugins.txt")

    @Test
    fun aScriptExtenderLandsInTheGameFolderAndComesOutAgain() {
        val archive = sevenZip("skse.7z", mapOf(
            "skse64_2_03_01/skse64_loader.exe" to "loader",
            "skse64_2_03_01/Data/Scripts/Actor.pex" to "skse actor",
            "skse64_2_03_01/Data/Scripts/SKSE.pex" to "skse",
        ))
        install(mod(30379, 1, "SKSE"), archive)

        assertEquals("loader", File(game, "skse64_loader.exe").readText())
        // The game's own lowercase folder takes the files rather than a second Scripts folder beside it.
        assertEquals("skse actor", File(game, "Data/scripts/Actor.pex").readText())
        assertEquals("skse", File(game, "Data/scripts/SKSE.pex").readText())
        assertFalse(File(game, "Data").list()!!.contains("Scripts"))

        val installed = installed(30379)
        assertEquals(3, installed.files)
        assertTrue(installed.complete)
        NexusInstaller.uninstall(context, installed)

        assertFalse(File(game, "skse64_loader.exe").exists())
        assertFalse(File(game, "Data/scripts/SKSE.pex").exists())
        assertEquals("original", File(game, "Data/scripts/Actor.pex").readText())
        assertTrue(NexusInstaller.installed(context).isEmpty())
    }

    @Test
    fun aPluginIsTurnedOnAndGoesBackToHowItWas() {
        plugins.parentFile!!.mkdirs()
        plugins.writeText("*Unofficial Skyrim Special Edition Patch.esp\r\nCoolMod.esp\r\n*Last.esp\r\n")
        install(mod(123, 2, "Cool Mod"), zip("Cool Mod-123-1-0.zip", mapOf("Cool Mod/CoolMod.esp" to "plugin", "Cool Mod/textures/a.dds" to "dds")))

        assertEquals("plugin", File(game, "Data/CoolMod.esp").readText())
        assertEquals("dds", File(game, "Data/textures/a.dds").readText())
        assertEquals("*Unofficial Skyrim Special Edition Patch.esp\r\n*CoolMod.esp\r\n*Last.esp\r\n", plugins.readText())

        NexusInstaller.uninstall(context, installed(123))
        assertFalse(File(game, "Data/CoolMod.esp").exists())
        assertFalse(File(game, "Data/textures").exists())
        // It was listed but off before, and stays in its place.
        assertEquals("*Unofficial Skyrim Special Edition Patch.esp\r\nCoolMod.esp\r\n*Last.esp\r\n", plugins.readText())
    }

    @Test
    fun aNewerFileOfTheSameNameReplacesTheOldOne() {
        install(mod(5, 10, "Mod", "Main"), zip("a.zip", mapOf("Old.esp" to "old")))
        install(mod(5, 11, "Mod", "Main"), zip("b.zip", mapOf("New.esp" to "new")))

        assertFalse(File(game, "Data/Old.esp").exists())
        assertEquals("new", File(game, "Data/New.esp").readText())
        assertEquals(listOf(11), NexusInstaller.installed(context).map { it.fileId })
        assertEquals("*New.esp\r\n", plugins.readText())
    }

    @Test
    fun modsThatShareAFileComeOutInEitherOrder() {
        install(mod(1, 1, "A"), zip("a.zip", mapOf("textures/sky.dds" to "a", "a.esp" to "a")))
        install(mod(2, 2, "B"), zip("b.zip", mapOf("textures/sky.dds" to "b", "Data/scripts/Actor.pex" to "b")))
        assertEquals("b", File(game, "Data/textures/sky.dds").readText())

        // Taking out the first leaves the second's file, and the second now restores the game's own state.
        NexusInstaller.uninstall(context, installed(1))
        assertEquals("b", File(game, "Data/textures/sky.dds").readText())
        assertFalse(File(game, "Data/a.esp").exists())
        NexusInstaller.uninstall(context, installed(2))
        assertFalse(File(game, "Data/textures").exists())
        assertEquals("original", File(game, "Data/scripts/Actor.pex").readText())

        install(mod(1, 1, "A"), zip("a2.zip", mapOf("textures/sky.dds" to "a")))
        install(mod(2, 2, "B"), zip("b2.zip", mapOf("textures/sky.dds" to "b")))
        // Taking out the newer brings back the older one's file.
        NexusInstaller.uninstall(context, installed(2))
        assertEquals("a", File(game, "Data/textures/sky.dds").readText())
        NexusInstaller.uninstall(context, installed(1))
        assertFalse(File(game, "Data/textures").exists())
    }

    @Test
    fun anInstallCutShortIsListedAndRemovable() {
        val ledger = NexusLedger.open(File(context.filesDir, "nexus/games"), target.key, game)!!
        val json = JSONObject().put("domain", "skyrimspecialedition").put("gameId", 1704).put("modId", 9).put("fileId", 9)
            .put("modName", "Half").put("fileName", "Half").put("version", "1").put("at", 1L).put("plugins", JSONArray()).put("list", "")
        val layer = ledger.begin("9-9-1", json)
        ledger.write(layer, "Data/scripts/Actor.pex") { it.writeText("half") }
        ledger.write(layer, "Data/new.txt") { it.writeText("half") }

        val half = installed(9)
        assertFalse(half.complete)
        NexusInstaller.uninstall(context, half)
        assertEquals("original", File(game, "Data/scripts/Actor.pex").readText())
        assertFalse(File(game, "Data/new.txt").exists())
        assertTrue(NexusInstaller.installed(context).isEmpty())
    }

    @Test
    fun missingMastersAreNotedAndClearedWhenTheyArrive() {
        install(mod(7, 7, "Patch"), zip("p.zip", mapOf("Patch.esp" to plugin("Skyrim.esm", "Base.esm"))))
        assertEquals(listOf("Base.esm"), installed(7).missing)

        install(mod(8, 8, "Base"), zip("b.zip", mapOf("Base.esm" to plugin("Skyrim.esm"))))
        assertEquals(emptyList<String>(), installed(7).missing)
        NexusInstaller.uninstall(context, installed(8))
        assertEquals(listOf("Base.esm"), installed(7).missing)
    }

    @Test
    fun pluginsWaitForTheGamesFirstStart() {
        val fresh = target.copy(prefix = null)
        val error = runCatching {
            NexusInstaller.installArchive(context, fresh, mod(3, 3, "Mod"), zip("m.zip", mapOf("Mod.esp" to "x")), tmp.newFolder())
        }.exceptionOrNull()
        assertTrue(error is IllegalStateException)
        assertFalse(File(game, "Data/Mod.esp").exists())
        assertTrue(NexusInstaller.installed(context).isEmpty())
    }

    @Test
    fun onlyFoldersAModCreatedAreTakenAway() {
        File(game, "Data/SKSE/Plugins").mkdirs()
        install(mod(6, 6, "Mod"), zip("m.zip", mapOf("SKSE/Plugins/x.dll" to "x", "textures/sky/y.dds" to "y")))
        NexusInstaller.uninstall(context, installed(6))
        assertTrue(File(game, "Data/SKSE/Plugins").isDirectory)
        assertFalse(File(game, "Data/textures").exists())
    }

    @Test
    fun aFileAndItsPartNamesakeBothComeBack() {
        File(game, "Data/x.part").writeText("part original")
        File(game, "Data/x").writeText("x original")
        val ledger = NexusLedger.open(File(context.filesDir, "nexus/games"), target.key, game)!!
        val json = JSONObject().put("domain", "skyrimspecialedition").put("gameId", 1704).put("modId", 9).put("fileId", 9)
            .put("modName", "Pair").put("fileName", "Pair").put("version", "1").put("at", 1L).put("plugins", JSONArray()).put("list", "")
        val layer = ledger.begin("9-9-1", json)
        ledger.write(layer, "Data/x.part") { it.writeText("part new") }
        ledger.write(layer, "Data/x") { it.writeText("x new") }
        ledger.finish(layer)

        NexusInstaller.uninstall(context, installed(9))
        assertEquals("part original", File(game, "Data/x.part").readText())
        assertEquals("x original", File(game, "Data/x").readText())
    }

    @Test
    fun aGameMovedWithItsFilesTakesItsModsAlong() {
        install(mod(4, 4, "Mod"), zip("m.zip", mapOf("textures/x.dds" to "x")))
        val moved = File(tmp.newFolder("library"), game.name)
        assertTrue(game.renameTo(moved))

        NexusInstaller.uninstall(context, installed(4), moved)
        assertFalse(File(moved, "Data/textures").exists())
        assertTrue(NexusInstaller.installed(context).isEmpty())

        // With no mods left, the record follows the game wherever it is now.
        target = target.copy(dir = moved)
        install(mod(5, 5, "Next"), zip("n.zip", mapOf("textures/y.dds" to "y")))
        assertEquals("y", File(moved, "Data/textures/y.dds").readText())
    }

    @Test
    fun modsRecordedInAnotherCopyOfTheGameStopNewInstalls() {
        install(mod(4, 4, "Mod"), zip("m.zip", mapOf("textures/x.dds" to "x")))
        val copy = tmp.newFolder("copy")
        target = target.copy(dir = copy)
        val error = runCatching { install(mod(5, 5, "Next"), zip("n.zip", mapOf("textures/y.dds" to "y"))) }.exceptionOrNull()
        assertTrue(error is IllegalStateException)
        assertFalse(File(copy, "Data/textures/y.dds").exists())
        assertFalse(File(game, "Data/textures/y.dds").exists())
    }

    @Test
    fun aGameDeletedFromItsStorageIsForgotten() {
        install(mod(4, 4, "Mod"), zip("m.zip", mapOf("textures/x.dds" to "x")))
        game.deleteRecursively()
        NexusInstaller.uninstall(context, installed(4))
        assertTrue(NexusInstaller.installed(context).isEmpty())
    }

    @Test
    fun aFileTheUserDownloadedInstallsAndTheirCopyStays() {
        val download = zip("SkyUI_5_2_SE-12604-5-2SE.zip", mapOf("SkyUI_SE.esp" to plugin("Skyrim.esm")))

        assertTrue(NexusInstaller.installFile(context, target, "skyrimspecialedition", 12604, "SkyUI", download))
        val until = System.currentTimeMillis() + 30_000
        while ((NexusInstaller.busy != null || NexusInstaller.note == null) && System.currentTimeMillis() < until) Thread.sleep(50)

        assertEquals(context.getString(com.droiddeck.launcher.R.string.nexus_installed, "SkyUI", target.name), NexusInstaller.note)
        assertTrue(File(game, "Data/SkyUI_SE.esp").isFile)
        assertTrue(download.isFile)
        assertEquals("SkyUI_5_2_SE-12604-5-2SE.zip", installed(12604).fileName)
    }

    @Test
    fun aFileInstallAnswersTheSiteRequestForTheSameMod() {
        val link = NexusInstaller.Link("skyrimspecialedition", 12604, 5, "k", System.currentTimeMillis() + 60_000)
        val pending = File(context.filesDir, "nexus/pending.json")
        pending.parentFile!!.mkdirs()
        val other = "skyrimspecialedition/999/5"
        pending.writeText(org.json.JSONObject()
            .put("skyrimspecialedition/12604/5", org.json.JSONObject().put("key", target.key).put("name", target.name).put("dir", game.path).put("at", System.currentTimeMillis()))
            .put(other, org.json.JSONObject().put("key", target.key).put("name", target.name).put("dir", game.path).put("at", System.currentTimeMillis())).toString())
        assertNotNull(NexusInstaller.waitingFor(context, link))

        assertTrue(NexusInstaller.installFile(context, target, "skyrimspecialedition", 12604, "SkyUI", zip("SkyUI.zip", mapOf("SkyUI_SE.esp" to plugin("Skyrim.esm")))))
        val until = System.currentTimeMillis() + 30_000
        while ((NexusInstaller.busy != null || NexusInstaller.note == null) && System.currentTimeMillis() < until) Thread.sleep(50)

        assertNull(NexusInstaller.waitingFor(context, link))
        assertTrue(NexusInstaller.takeSuperseded(context, link))
        assertFalse(NexusInstaller.takeSuperseded(context, link))
        assertNotNull(NexusInstaller.waitingFor(context, link.copy(modId = 999)))
    }

    @Test
    fun twoDifferentFilesPickedForOneModBothStay() {
        val until = System.currentTimeMillis() + 30_000
        for ((archive, esp) in listOf("Main.zip" to "Main.esp", "Patch.zip" to "Patch.esp")) {
            assertTrue(NexusInstaller.installFile(context, target, "skyrimspecialedition", 12604, "SkyUI",
                zip(archive, mapOf(esp to plugin("Skyrim.esm")))))
            while ((NexusInstaller.busy != null || NexusInstaller.note == null) && System.currentTimeMillis() < until) Thread.sleep(50)
        }
        assertEquals(2, NexusInstaller.installed(context).count { it.modId == 12604 })
        assertTrue(File(game, "Data/Main.esp").isFile && File(game, "Data/Patch.esp").isFile)
    }

    @Test
    fun removingAModInstalledTwiceTakesOutEveryCopy() {
        val until = System.currentTimeMillis() + 30_000
        install(mod(12604, 7, "SkyUI"), zip("a.zip", mapOf("SkyUI_SE.esp" to plugin("Skyrim.esm"))))
        NexusInstaller.busy = null
        assertTrue(NexusInstaller.installFile(context, target, "skyrimspecialedition", 12604, "SkyUI",
            zip("SkyUI_5_2_SE.zip", mapOf("SkyUI_SE.esp" to plugin("Skyrim.esm")))))
        while ((NexusInstaller.busy != null || NexusInstaller.note == null) && System.currentTimeMillis() < until) Thread.sleep(50)
        val copies = NexusInstaller.installed(context).filter { it.modId == 12604 }
        assertEquals(2, copies.size)

        assertTrue(NexusInstaller.remove(context, copies, game))
        while ((NexusInstaller.busy != null || NexusInstaller.note == null) && System.currentTimeMillis() < until) Thread.sleep(50)

        assertFalse(File(game, "Data/SkyUI_SE.esp").exists())
        assertTrue(NexusInstaller.installed(context).none { it.modId == 12604 })
    }
}
