package com.droiddeck.launcher.frontend

import com.droiddeck.launcher.stores.Store
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class LaunchOptionSuggestionsTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun matchesBioShockRemasteredBySteamAppIdGogIdAndFolder() {
        val steam = Library.SteamGame(409720, "BioShock 2 Remastered", null, "main", source = Library.SOURCE_STEAM)
        assertEquals(listOf("-nointro"), LaunchOptionSuggestions.forGame(steam).map { it.flag })

        val gog = Library.SteamGame(12345, "BioShock 2 Remastered", null, Library.ADDED, source = Store.GOG.id, storeId = "1482265668")
        assertEquals(listOf("-nointro"), LaunchOptionSuggestions.forGame(gog).map { it.flag })

        assertEquals(listOf("-nointro"), LaunchOptionSuggestions.forExePath("Build\\Final\\Bioshock2HD.exe").map { it.flag })
        assertEquals(listOf("-nointro"), LaunchOptionSuggestions.forExePath("Build/Final/BioshockHD.exe").map { it.flag })
        assertTrue(LaunchOptionSuggestions.forExePath("Game.exe").isEmpty())

        val manualDir = tmp.newFolder("bs2-manual")
        File(manualDir, "Build/Final/Bioshock2HD.exe").apply { parentFile!!.mkdirs(); writeText("exe") }
        val manual = Library.SteamGame(888, "BioShock 2", null, Library.ADDED, source = Library.ADDED, gameFiles = manualDir)
        assertEquals(listOf("-nointro"), LaunchOptionSuggestions.forGame(manual).map { it.flag })

        val other = Library.SteamGame(42, "Other Game", null, "main", source = Library.SOURCE_STEAM)
        assertTrue(LaunchOptionSuggestions.forGame(other).isEmpty())
    }

    @Test fun togglesFlagsCleanlyWithoutDisturbingOtherArgsOrCommandWrapper() {
        assertFalse(LaunchOptionSuggestions.isEnabled("", "-nointro"))
        assertEquals("-nointro", LaunchOptionSuggestions.toggle("", "-nointro"))
        assertTrue(LaunchOptionSuggestions.isEnabled("-nointro", "-nointro"))
        assertTrue(LaunchOptionSuggestions.isEnabled("-NoIntro", "-nointro"))
        assertEquals("", LaunchOptionSuggestions.toggle("-nointro", "-nointro"))

        val withWrapper = "DXVK_HUD=fps %command% -dx11"
        val enabled = LaunchOptionSuggestions.toggle(withWrapper, "-nointro")
        assertEquals("DXVK_HUD=fps %command% -dx11 -nointro", enabled)
        assertTrue(LaunchOptionSuggestions.isEnabled(enabled, "-nointro"))
        assertEquals("DXVK_HUD=fps %command% -dx11", LaunchOptionSuggestions.toggle(enabled, "-nointro"))
    }

    @Test fun preservesQuotedArgumentsAndDoesNotMatchSubstringsOrWrapperTokens() {
        val quoted = """-path "-nointro" -nointro2"""
        assertFalse(LaunchOptionSuggestions.isEnabled(quoted, "-nointro"))
        assertEquals("""-path "-nointro" -nointro2 -nointro""", LaunchOptionSuggestions.toggle(quoted, "-nointro"))
        assertEquals(quoted, LaunchOptionSuggestions.toggle("""-path "-nointro" -nointro2 -nointro""", "-nointro"))

        val beforeCommand = "-nointro %command% -windowed"
        assertFalse(LaunchOptionSuggestions.isEnabled(beforeCommand, "-nointro"))
        assertEquals("-nointro %command% -windowed -nointro", LaunchOptionSuggestions.toggle(beforeCommand, "-nointro"))
    }
}
