package com.droiddeck.launcher.frontend

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class GameRemovalTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun acf(appId: Int, name: String, installDir: String): String =
        "\"AppState\"\n{\n\t\"appid\"\t\t\"$appId\"\n\t\"name\"\t\t\"$name\"\n\t\"StateFlags\"\t\t\"4\"\n\t\"installdir\"\t\t\"$installDir\"\n}\n"

    @Test
    fun deleteKeepsSharedInstallDirUntilLastAppIsRemoved() {
        val steamapps = temp.newFolder("steamapps")
        val gameDir = File(steamapps, "common/Half-Life").apply { mkdirs() }
        val exe = File(gameDir, "hl.exe").apply { writeText("x") }
        val hlManifest = File(steamapps, "appmanifest_70.acf").apply { writeText(acf(70, "Half-Life", "Half-Life")) }
        val csManifest = File(steamapps, "appmanifest_10.acf").apply { writeText(acf(10, "Counter-Strike", "half-life")) }

        assertTrue(GameRemoval.delete(GameRemoval.SteamFiles(gameDir, hlManifest, null)))
        assertFalse(hlManifest.exists())
        assertTrue(csManifest.exists())
        assertTrue(exe.isFile)

        assertTrue(GameRemoval.delete(GameRemoval.SteamFiles(gameDir, csManifest, null)))
        assertFalse(csManifest.exists())
        assertFalse(gameDir.exists())
    }

    @Test
    fun deleteKeepsGameDirWhenSiblingManifestIsCorrupt() {
        val steamapps = temp.newFolder("steamapps")
        val gameDir = File(steamapps, "common/Brawlhalla").apply { mkdirs() }
        val exe = File(gameDir, "Brawlhalla.exe").apply { writeText("x") }
        val manifest = File(steamapps, "appmanifest_291550.acf").apply { writeText(acf(291550, "Brawlhalla", "Brawlhalla")) }
        File(steamapps, "appmanifest_999999.acf").writeText("")

        assertTrue(GameRemoval.delete(GameRemoval.SteamFiles(gameDir, manifest, null)))
        assertFalse(manifest.exists())
        assertTrue(exe.isFile)
    }

    @Test
    fun deleteKeepsGameDirWhenSiblingManifestOmitsInstallDirOrHasPaddedName() {
        val steamapps = temp.newFolder("steamapps2")
        val gameDir = File(steamapps, "common/ Shared").apply { mkdirs() }
        val exe = File(gameDir, "game.bin").apply { writeText("x") }
        val m1 = File(steamapps, "appmanifest_81.acf").apply { writeText(acf(81, "A", " Shared ")) }
        val m2 = File(steamapps, "appmanifest_82.acf").apply { writeText("\"AppState\"\n{\n\t\"appid\"\t\t\"82\"\n}\n") }

        assertTrue(GameRemoval.delete(GameRemoval.SteamFiles(gameDir, m1, null)))
        assertFalse(m1.exists())
        assertTrue(exe.isFile)

        m2.writeText(acf(82, "B", " Shared "))
        val m3 = File(steamapps, "appmanifest_83.acf").apply { writeText(acf(83, "C", " Shared ")) }
        assertTrue(GameRemoval.delete(GameRemoval.SteamFiles(gameDir, m2, null)))
        assertFalse(m2.exists())
        assertTrue(exe.isFile)

        assertTrue(GameRemoval.delete(GameRemoval.SteamFiles(gameDir, m3, null)))
        assertFalse(m3.exists())
        assertFalse(gameDir.exists())
    }

    @Test
    fun deleteSkipsNonDirectoryAliasFileAndHonorsUnicodeCase() {
        val steamapps = temp.newFolder("steamapps3")
        val gameDir = File(steamapps, "common/ÄGame").apply { mkdirs() }
        val exe = File(gameDir, "game.bin").apply { writeText("x") }
        val aliasFile = File(steamapps, "common/ ägame").apply { writeText("keep") }
        val m1 = File(steamapps, "appmanifest_91.acf").apply { writeText(acf(91, "A", "ÄGame")) }
        val m2 = File(steamapps, "appmanifest_92.acf").apply { writeText(acf(92, "B", "ägame")) }

        assertTrue(GameRemoval.delete(GameRemoval.SteamFiles(gameDir, m1, null)))
        assertFalse(m1.exists())
        assertTrue(exe.isFile)
        assertTrue(aliasFile.isFile)

        assertTrue(GameRemoval.delete(GameRemoval.SteamFiles(gameDir, m2, null)))
        assertFalse(m2.exists())
        assertFalse(gameDir.exists())
        assertTrue(aliasFile.isFile)
    }
}
