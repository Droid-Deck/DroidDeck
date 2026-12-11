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
}
