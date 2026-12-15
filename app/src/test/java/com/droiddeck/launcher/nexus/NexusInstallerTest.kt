package com.droiddeck.launcher.nexus

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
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
        File(context.filesDir, "nexus").deleteRecursively()
        game = tmp.newFolder("Skyrim Special Edition")
        prefix = tmp.newFolder("pfx")
        File(game, "SkyrimSE.exe").writeText("game")
        File(game, "Data/scripts").mkdirs()
        File(game, "Data/scripts/Actor.pex").writeText("original")
        target = NexusInstaller.Target(489830, "Skyrim Special Edition", game, prefix)
    }

    private fun mod(modId: Int, fileId: Int, name: String) =
        NexusInstaller.Installed(489830, "skyrimspecialedition", 1704, modId, fileId, name, "$name file", "1", emptyList(), 0, 0)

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

    private fun zip(name: String, files: Map<String, String>): File {
        val out = File(tmp.newFolder(), name)
        ZipOutputStream(out.outputStream()).use { z ->
            for ((path, text) in files) {
                z.putNextEntry(ZipEntry(path))
                z.write(text.toByteArray())
                z.closeEntry()
            }
        }
        return out
    }

    private val plugins get() = File(prefix, "drive_c/users/steamuser/AppData/Local/Skyrim Special Edition/Plugins.txt")

    @Test
    fun aScriptExtenderLandsInTheGameFolderAndComesOutAgain() {
        val archive = sevenZip("skse.7z", mapOf(
            "skse64_2_03_01/skse64_loader.exe" to "loader",
            "skse64_2_03_01/Data/Scripts/Actor.pex" to "skse actor",
            "skse64_2_03_01/Data/Scripts/SKSE.pex" to "skse",
        ))
        NexusInstaller.installArchive(context, target, mod(30379, 1, "SKSE"), archive, tmp.newFolder("staged"))

        assertEquals("loader", File(game, "skse64_loader.exe").readText())
        // The game's own lowercase folder takes the files rather than a second Scripts folder beside it.
        assertEquals("skse actor", File(game, "Data/scripts/Actor.pex").readText())
        assertEquals("skse", File(game, "Data/scripts/SKSE.pex").readText())
        assertFalse(File(game, "Data").list()!!.contains("Scripts"))

        val installed = NexusInstaller.installed(context).single()
        assertEquals(3, installed.files)
        NexusInstaller.uninstall(context, installed, target)

        assertFalse(File(game, "skse64_loader.exe").exists())
        assertFalse(File(game, "Data/scripts/SKSE.pex").exists())
        assertEquals("original", File(game, "Data/scripts/Actor.pex").readText())
        assertTrue(NexusInstaller.installed(context).isEmpty())
    }

    @Test
    fun aPluginIsTurnedOnAndOffWithItsMod() {
        plugins.parentFile!!.mkdirs()
        plugins.writeText("*Unofficial Skyrim Special Edition Patch.esp\r\n")
        val archive = zip("Cool Mod-123-1-0.zip", mapOf("Cool Mod/CoolMod.esp" to "plugin", "Cool Mod/textures/a.dds" to "dds"))
        NexusInstaller.installArchive(context, target, mod(123, 2, "Cool Mod"), archive, tmp.newFolder("staged"))

        assertEquals("plugin", File(game, "Data/CoolMod.esp").readText())
        assertEquals("dds", File(game, "Data/textures/a.dds").readText())
        assertEquals("*Unofficial Skyrim Special Edition Patch.esp\r\n*CoolMod.esp\r\n", plugins.readText())

        NexusInstaller.uninstall(context, NexusInstaller.installed(context).single(), target)
        assertFalse(File(game, "Data/CoolMod.esp").exists())
        assertFalse(File(game, "Data/textures").exists())
        assertEquals("*Unofficial Skyrim Special Edition Patch.esp\r\n", plugins.readText())
    }

    @Test
    fun aNewerFileOfTheSameNameReplacesTheOldOne() {
        NexusInstaller.installArchive(context, target, mod(5, 10, "Mod"), zip("a.zip", mapOf("Old.esp" to "old")), tmp.newFolder("a"))
        NexusInstaller.installArchive(context, target, mod(5, 11, "Mod"), zip("b.zip", mapOf("New.esp" to "new")), tmp.newFolder("b"))

        assertFalse(File(game, "Data/Old.esp").exists())
        assertEquals("new", File(game, "Data/New.esp").readText())
        assertEquals(listOf(11), NexusInstaller.installed(context).map { it.fileId })
        assertEquals("*New.esp\r\n", plugins.readText())
    }
}
