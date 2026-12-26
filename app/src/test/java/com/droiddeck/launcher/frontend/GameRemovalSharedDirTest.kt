package com.droiddeck.launcher.frontend

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class GameRemovalSharedDirTest {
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

    @Test
    fun deleteTreatsCommonAndMusicNamespacesSeparatelyInBothOrders() {
        // Order 1: remove soundtrack first, then game.
        val apps1 = temp.newFolder("steamapps_ns1")
        val music1 = File(apps1, "music/ÄGame").apply { mkdirs() }
        val common1 = File(apps1, "common/ägame").apply { mkdirs() }
        File(music1, "track.mp3").writeText("m")
        File(common1, "game.bin").writeText("g")
        val ost1 = File(apps1, "appmanifest_201.acf").apply { writeText(acf(201, "OST", "ÄGame")) }
        val game1 = File(apps1, "appmanifest_202.acf").apply { writeText(acf(202, "Game", "ägame")) }

        assertTrue(GameRemoval.delete(GameRemoval.SteamFiles(music1, ost1, null)))
        assertFalse(ost1.exists())
        assertFalse(music1.exists())
        assertTrue(File(common1, "game.bin").isFile)

        assertTrue(GameRemoval.delete(GameRemoval.SteamFiles(common1, game1, null)))
        assertFalse(game1.exists())
        assertFalse(common1.exists())

        // Order 2: remove game first, then soundtrack.
        val apps2 = temp.newFolder("steamapps_ns2")
        val music2 = File(apps2, "music/ÄGame").apply { mkdirs() }
        val common2 = File(apps2, "common/ägame").apply { mkdirs() }
        File(music2, "track.mp3").writeText("m")
        File(common2, "game.bin").writeText("g")
        val ost2 = File(apps2, "appmanifest_203.acf").apply { writeText(acf(203, "OST", "ÄGame")) }
        val game2 = File(apps2, "appmanifest_204.acf").apply { writeText(acf(204, "Game", "ägame")) }

        assertTrue(GameRemoval.delete(GameRemoval.SteamFiles(common2, game2, null)))
        assertFalse(game2.exists())
        assertFalse(common2.exists())
        assertTrue(File(music2, "track.mp3").isFile)

        assertTrue(GameRemoval.delete(GameRemoval.SteamFiles(music2, ost2, null)))
        assertFalse(ost2.exists())
        assertFalse(music2.exists())
    }

    @Test
    fun deletePreservesMusicDirWhenSiblingNamespaceIsAmbiguous() {
        // Exact-name ambiguity: common/SharedTitle and music/SharedTitle both exist while two soundtracks share it.
        val apps1 = temp.newFolder("steamapps_ambig_exact")
        val common1 = File(apps1, "common/SharedTitle").apply { mkdirs() }
        val music1 = File(apps1, "music/SharedTitle").apply { mkdirs() }
        val track1 = File(music1, "track.mp3").apply { writeText("m") }
        val ost1 = File(apps1, "appmanifest_301.acf").apply { writeText(acf(301, "OST A", "SharedTitle")) }
        val ost2 = File(apps1, "appmanifest_302.acf").apply { writeText(acf(302, "OST B", "SharedTitle")) }

        assertTrue(GameRemoval.delete(GameRemoval.SteamFiles(music1, ost1, null)))
        assertFalse(ost1.exists())
        assertTrue(ost2.exists())
        assertTrue(track1.isFile)
        assertTrue(common1.isDirectory)

        assertTrue(GameRemoval.delete(GameRemoval.SteamFiles(music1, ost2, null)))
        assertFalse(ost2.exists())
        assertFalse(music1.exists())
        assertTrue(common1.isDirectory)

        // Case-alias ambiguity: neither exact directory matches, but both common and music have case-variant dirs.
        val apps2 = temp.newFolder("steamapps_ambig_alias")
        val common2 = File(apps2, "common/sharedtitle").apply { mkdirs() }
        val music2 = File(apps2, "music/SHAREDTITLE").apply { mkdirs() }
        val track2 = File(music2, "track.mp3").apply { writeText("m") }
        val ost3 = File(apps2, "appmanifest_303.acf").apply { writeText(acf(303, "OST C", "SharedTitle")) }
        val ost4 = File(apps2, "appmanifest_304.acf").apply { writeText(acf(304, "OST D", "SharedTitle")) }

        assertTrue(GameRemoval.delete(GameRemoval.SteamFiles(music2, ost3, null)))
        assertFalse(ost3.exists())
        assertTrue(ost4.exists())
        assertTrue(track2.isFile)
        assertTrue(common2.isDirectory)

        assertTrue(GameRemoval.delete(GameRemoval.SteamFiles(music2, ost4, null)))
        assertFalse(ost4.exists())
        assertFalse(music2.exists())
        assertTrue(common2.isDirectory)
    }
}
