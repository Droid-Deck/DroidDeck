package com.droiddeck.launcher.nexus

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class NexusLayoutTest {
    private fun files(domain: String, vararg paths: String, archive: String = "mod.7z") =
        (NexusLayout.plan(domain, paths.toList(), archive) as NexusLayout.Plan.Files).files

    @Test
    fun scriptExtenderGoesInTheGameFolderWithItsDataMerged() {
        val placed = files(
            "skyrimspecialedition",
            "skse64_2_03_01/skse64_loader.exe", "skse64_2_03_01/skse64_1_7_104.dll", "skse64_2_03_01/readme.txt",
            "skse64_2_03_01/Data/Scripts/SKSE.pex",
        )
        assertEquals("skse64_loader.exe", placed["skse64_2_03_01/skse64_loader.exe"])
        assertEquals("Data/Scripts/SKSE.pex", placed["skse64_2_03_01/Data/Scripts/SKSE.pex"])
    }

    @Test
    fun looseDataContentGoesUnderData() {
        val placed = files("skyrimspecialedition", "SKSE/Plugins/versionlib-1-7-104-0.bin")
        assertEquals("Data/SKSE/Plugins/versionlib-1-7-104-0.bin", placed.values.single())
    }

    @Test
    fun aWrappingFolderComesOffBeforePluginsGoUnderData() {
        val plan = NexusLayout.plan("fallout4", listOf("Cool Mod 1.2/CoolMod.esp", "Cool Mod 1.2/CoolMod - Main.ba2"), "x.zip") as NexusLayout.Plan.Files
        assertEquals(setOf("Data/CoolMod.esp", "Data/CoolMod - Main.ba2"), plan.files.values.toSet())
        assertEquals(listOf("CoolMod.esp"), plan.plugins())
    }

    @Test
    fun morrowindLoadsFromDataFiles() {
        val plan = NexusLayout.plan("morrowind", listOf("textures/a.dds", "Better.esp"), "x.zip") as NexusLayout.Plan.Files
        assertEquals(setOf("Data Files/textures/a.dds", "Data Files/Better.esp"), plan.files.values.toSet())
        assertEquals(listOf("Better.esp"), plan.plugins("Data Files"))
        assertEquals("Data Files/meshes/b.nif", files("morrowind", "Data Files/meshes/b.nif", "MWSE.dll").getValue("Data Files/meshes/b.nif"))
    }

    @Test
    fun aLowercaseDataFolderMapsToData() {
        assertEquals("Data/meshes/a.nif", files("skyrimspecialedition", "data/meshes/a.nif").values.single())
    }

    @Test
    fun smapiModsGoInModsUnderTheirOwnFolder() {
        val placed = files("stardewvalley", "ContentPatcher/manifest.json", "ContentPatcher/ContentPatcher.dll",
            "ContentPatcher/[CP] Pack/manifest.json")
        assertEquals("Mods/ContentPatcher/manifest.json", placed["ContentPatcher/manifest.json"])
        assertEquals("Mods/ContentPatcher/[CP] Pack/manifest.json", placed["ContentPatcher/[CP] Pack/manifest.json"])
    }

    @Test
    fun aSmapiModWithoutAFolderIsNamedAfterItsArchive() {
        assertEquals("Mods/Lookup Anything/manifest.json", files("stardewvalley", "manifest.json", archive = "Lookup Anything-541-1-40.zip")["manifest.json"])
    }

    @Test
    fun modsWithATomlManifestGoInTheirOwnFolder() {
        val mod = files("fieldsofmistria", "Fridge/manifest.toml", "Fridge/images/a.png")
        assertEquals(mapOf("Fridge/manifest.toml" to "mods/Fridge/manifest.toml", "Fridge/images/a.png" to "mods/Fridge/images/a.png"), mod)
        assertEquals("mods/Fridge/manifest.toml", files("fieldsofmistria", "mods/Fridge/manifest.toml")["mods/Fridge/manifest.toml"])
        assertEquals("mods/Fridge/manifest.json", files("fieldsofmistria", "manifest.json", archive = "Fridge-12-1.zip")["manifest.json"])
    }

    @Test
    fun modsWithTheSameFolderNameStayApart() {
        for ((domain, dir) in listOf("fieldsofmistria" to "mods", "stardewvalley" to "Mods")) {
            val placed = files(domain, "Day/Lamp/manifest.json", "Night/lamp/manifest.json", "Night/lamp/a.png", "Night/Chair/manifest.json")
            assertEquals(
                mapOf(
                    "Day/Lamp/manifest.json" to "$dir/Day-Lamp/manifest.json",
                    "Night/lamp/manifest.json" to "$dir/Night-lamp/manifest.json",
                    "Night/lamp/a.png" to "$dir/Night-lamp/a.png",
                    "Night/Chair/manifest.json" to "$dir/Chair/manifest.json",
                ),
                placed,
            )
        }
        val both = files("fieldsofmistria", "Pack/Lamp/manifest.toml", "Pack/Lamp/manifest.json")
        assertEquals(setOf("mods/Lamp/manifest.toml", "mods/Lamp/manifest.json"), both.values.toSet())
    }

    @Test
    fun aProgramWithoutAManifestStaysInTheGameFolder() {
        assertEquals("Installer.exe", files("fieldsofmistria", "Installer.exe", archive = "Installer-12-1.zip")["Installer.exe"])
        assertEquals("manifest.toml", files("stardewvalley", "manifest.toml")["manifest.toml"])
    }

    @Test
    fun otherGamesKeepTheArchiveLayoutBelowItsWrapper() {
        val placed = files("cyberpunk2077", "MyMod/archive/pc/mod/x.archive", "MyMod/r6/scripts/y.reds")
        assertEquals(setOf("archive/pc/mod/x.archive", "r6/scripts/y.reds"), placed.values.toSet())
    }

    @Test
    fun anInstallerWithOptionsIsNotGuessed() {
        assertSame(NexusLayout.Plan.Choices, NexusLayout.plan("skyrimspecialedition", listOf("fomod/ModuleConfig.xml", "00 Core/a.esp"), "a.7z"))
    }

    @Test
    fun macArchiveJunkIsLeftOut() {
        assertEquals(listOf("Data/a.esp"), files("skyrimspecialedition", "__MACOSX/._a.esp", "a.esp", ".DS_Store").values.toList())
    }

    @Test
    fun pluginsKeepTheirPlaceAndGoBackToTheirEarlierState() {
        val before = "*Unofficial Skyrim Special Edition Patch.esp\r\ncoolmod.esp\r\n*Last.esp\r\n"
        assertEquals(NexusLedger.Before.INACTIVE, NexusLayout.pluginState(before, "CoolMod.esp", starred = true))
        assertEquals(NexusLedger.Before.ABSENT, NexusLayout.pluginState(before, "Other.esp", starred = true))
        val on = NexusLayout.withPluginState(before, "CoolMod.esp", NexusLedger.Before.ACTIVE, starred = true)
        assertEquals("*Unofficial Skyrim Special Edition Patch.esp\r\n*CoolMod.esp\r\n*Last.esp\r\n", on)
        assertEquals("*Unofficial Skyrim Special Edition Patch.esp\r\nCoolMod.esp\r\n*Last.esp\r\n",
            NexusLayout.withPluginState(on, "CoolMod.esp", NexusLedger.Before.INACTIVE, starred = true))
        assertEquals("*Unofficial Skyrim Special Edition Patch.esp\r\n*Last.esp\r\n",
            NexusLayout.withPluginState(on, "CoolMod.esp", NexusLedger.Before.ABSENT, starred = true))
        assertEquals("Mod.esp\r\n", NexusLayout.withPluginState("", "Mod.esp", NexusLedger.Before.ACTIVE, starred = false))
    }

    @Test
    fun aScriptExtenderWithLooseDataFilesPutsThemInData() {
        val placed = files("skyrimspecialedition", "skse64_loader.exe", "skse64_1_6.dll", "Scripts/SKSE.pex", "SKSE.esp", "skse64.ba2")
        assertEquals("skse64_loader.exe", placed["skse64_loader.exe"])
        assertEquals("skse64_1_6.dll", placed["skse64_1_6.dll"])
        assertEquals("Data/Scripts/SKSE.pex", placed["Scripts/SKSE.pex"])
        assertEquals("Data/SKSE.esp", placed["SKSE.esp"])
        assertEquals("Data/skse64.ba2", placed["skse64.ba2"])
    }

    @Test
    fun searchesReadNexusLinksAndModNumbers() {
        assertEquals(30379, NexusMods.modLink("https://www.nexusmods.com/skyrimspecialedition/mods/30379?tab=files"))
        assertEquals(32444, NexusMods.modLink(" 32444 "))
        assertNull(NexusMods.modLink("address library"))
    }

    @Test
    fun bbcodeBecomesPlainText() {
        assertEquals("Description\n\nUse the all-in-one file & go.",
            NexusMods.plainText("[color=#ff7700][size=4][b]Description[/b][/size][/color]<br />\n[url=https://x]Use[/url] the all-in-one file &amp; go."))
    }

    @Test
    fun steamNamesAreTriedPlainAndWithoutTheirSeriesPrefix() {
        assertEquals(listOf("The Elder Scrolls V: Skyrim Special Edition", "Skyrim Special Edition", "The Elder Scrolls V", "Elder Scrolls V: Skyrim Special Edition"),
            NexusGames.candidates("The Elder Scrolls V: Skyrim Special Edition"))
        assertEquals(listOf("Stardew Valley"), NexusGames.candidates("Stardew Valley™"))
    }
}
