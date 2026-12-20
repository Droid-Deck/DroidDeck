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

        val exeParentDir = tmp.newFolder("bs2-exe-parent")
        File(exeParentDir, "Bioshock2HD.exe").writeText("exe")
        val exeParent = Library.SteamGame(889, "BioShock 2", null, Library.ADDED, source = Library.ADDED, gameFiles = exeParentDir)
        assertEquals(listOf("-nointro"), LaunchOptionSuggestions.forGame(exeParent).map { it.flag })

        val selectedOnlyDir = tmp.newFolder("bs-selected")
        val selectedOnly = Library.SteamGame(890, "BioShock", null, Library.ADDED, source = Library.ADDED, gameFiles = selectedOnlyDir)
        assertEquals(
            listOf("-nointro"),
            LaunchOptionSuggestions.forGame(selectedOnly, selectedExe = "${selectedOnlyDir.path}/BioshockHD.exe").map { it.flag },
        )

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

    @Test fun preservesQuotedAndEscapedArgumentsAndOriginalSeparators() {
        val quoted = """-path "-nointro" -nointro2"""
        assertFalse(LaunchOptionSuggestions.isEnabled(quoted, "-nointro"))
        assertEquals("""-path "-nointro" -nointro2 -nointro""", LaunchOptionSuggestions.toggle(quoted, "-nointro"))
        assertEquals(quoted, LaunchOptionSuggestions.toggle("""-path "-nointro" -nointro2 -nointro""", "-nointro"))

        val escapedQuote = """-path "a\"b" -nointro"""
        assertTrue(LaunchOptionSuggestions.isEnabled(escapedQuote, "-nointro"))
        assertEquals("""-path "a\"b"""", LaunchOptionSuggestions.toggle(escapedQuote, "-nointro"))

        val escapedBackslashBeforeQuote = """-path "a\\" -nointro"""
        assertTrue(LaunchOptionSuggestions.isEnabled(escapedBackslashBeforeQuote, "-nointro"))
        assertEquals("""-path "a\\"""", LaunchOptionSuggestions.toggle(escapedBackslashBeforeQuote, "-nointro"))

        val escapedSpaceArg = """-label=keep\ -nointro -windowed"""
        assertFalse(LaunchOptionSuggestions.isEnabled(escapedSpaceArg, "-nointro"))
        val escapedSpaceEnabled = LaunchOptionSuggestions.toggle(escapedSpaceArg, "-nointro")
        assertEquals("""-label=keep\ -nointro -windowed -nointro""", escapedSpaceEnabled)
        assertEquals(escapedSpaceArg, LaunchOptionSuggestions.toggle(escapedSpaceEnabled, "-nointro"))

        val escapedSpaceEnv = """FOO=a\  %command% -nointro"""
        assertTrue(LaunchOptionSuggestions.isEnabled(escapedSpaceEnv, "-nointro"))
        assertEquals("""FOO=a\  %command%""", LaunchOptionSuggestions.toggle(escapedSpaceEnv, "-nointro"))

        val trailingEscapedSpace = """FOO=a\ """
        val appended = LaunchOptionSuggestions.toggle(trailingEscapedSpace, "-nointro")
        assertEquals("""FOO=a\  -nointro""", appended)
        val removed = LaunchOptionSuggestions.toggle(appended, "-nointro")
        assertEquals("""FOO=a" """", removed)
        assertEquals(removed, removed.trim())

        assertEquals("-dx11   -windowed", LaunchOptionSuggestions.toggle("-dx11   -nointro -windowed", "-nointro"))
        assertEquals("-windowed", LaunchOptionSuggestions.toggle("-nointro  -windowed", "-nointro"))

        val beforeCommand = "-nointro %command% -windowed"
        assertFalse(LaunchOptionSuggestions.isEnabled(beforeCommand, "-nointro"))
        assertEquals("-nointro %command% -windowed -nointro", LaunchOptionSuggestions.toggle(beforeCommand, "-nointro"))

        val quotedCommand = """-nointro "%command%" -windowed"""
        assertFalse(LaunchOptionSuggestions.isEnabled(quotedCommand, "-nointro"))
        assertEquals("""-nointro "%command%" -windowed -nointro""", LaunchOptionSuggestions.toggle(quotedCommand, "-nointro"))

        assertEquals("-dx11 -nointro", LaunchOptionSuggestions.setEnabled("-dx11 -nointro", "-nointro", enabled = true))
        assertEquals("-dx11", LaunchOptionSuggestions.setEnabled("-dx11", "-nointro", enabled = false))

        val nbspArg = "-label=keep\u00A0-nointro"
        assertFalse(LaunchOptionSuggestions.isEnabled(nbspArg, "-nointro"))
        assertEquals(nbspArg, LaunchOptionSuggestions.setEnabled(nbspArg, "-nointro", enabled = false))
        val nbspEnabled = LaunchOptionSuggestions.setEnabled(nbspArg, "-nointro", enabled = true)
        assertEquals("$nbspArg -nointro", nbspEnabled)
        assertEquals(nbspArg, LaunchOptionSuggestions.setEnabled(nbspEnabled, "-nointro", enabled = false))

        val escapedNbsp = "-label=keep\\\u00A0 -nointro"
        val escapedNbspDisabled = LaunchOptionSuggestions.setEnabled(escapedNbsp, "-nointro", enabled = false)
        assertEquals("-label=keep\"\u00A0\"", escapedNbspDisabled)
        assertEquals(escapedNbspDisabled, escapedNbspDisabled.trim())

        val unescapedTrailingNbsp = "-label=keep\u00A0 -nointro"
        val unescapedDisabled = LaunchOptionSuggestions.setEnabled(unescapedTrailingNbsp, "-nointro", enabled = false)
        assertEquals("-label=keep\"\u00A0\"", unescapedDisabled)
        assertEquals(unescapedDisabled, unescapedDisabled.trim())

        val leadingNbsp = "-nointro \u00A0foo"
        val leadingNbspDisabled = LaunchOptionSuggestions.setEnabled(leadingNbsp, "-nointro", enabled = false)
        assertEquals("\"\u00A0\"foo", leadingNbspDisabled)
        assertEquals(leadingNbspDisabled, leadingNbspDisabled.trim())

        val leadingSpaceThenNbsp = " \u00A0foo -nointro"
        val leadingSpaceThenNbspDisabled = LaunchOptionSuggestions.setEnabled(leadingSpaceThenNbsp, "-nointro", enabled = false)
        assertEquals(" \"\u00A0\"foo", leadingSpaceThenNbspDisabled)
        assertEquals("\"\u00A0\"foo", leadingSpaceThenNbspDisabled.trim())

        val trailingNbspThenSpace = "-nointro x\u00A0 "
        val trailingNbspThenSpaceDisabled = LaunchOptionSuggestions.setEnabled(trailingNbspThenSpace, "-nointro", enabled = false)
        assertEquals("x\"\u00A0\" ", trailingNbspThenSpaceDisabled)
        assertEquals("x\"\u00A0\"", trailingNbspThenSpaceDisabled.trim())
    }

    @Test fun refusesToMutateMalformedShlexSyntax() {
        val trailingBackslash = """-logpath C:\logs\"""
        assertFalse(LaunchOptionSuggestions.canEdit(trailingBackslash))
        assertFalse(LaunchOptionSuggestions.isEnabled(trailingBackslash, "-nointro"))
        assertEquals(trailingBackslash, LaunchOptionSuggestions.setEnabled(trailingBackslash, "-nointro", enabled = true))
        assertEquals(trailingBackslash, LaunchOptionSuggestions.toggle(trailingBackslash, "-nointro"))

        val unclosedDoubleQuote = """-path "C:\Games"""
        assertFalse(LaunchOptionSuggestions.canEdit(unclosedDoubleQuote))
        assertEquals(unclosedDoubleQuote, LaunchOptionSuggestions.setEnabled(unclosedDoubleQuote, "-nointro", enabled = true))

        val unclosedSingleQuote = """-path 'C:\Games"""
        assertFalse(LaunchOptionSuggestions.canEdit(unclosedSingleQuote))
        assertEquals(unclosedSingleQuote, LaunchOptionSuggestions.setEnabled(unclosedSingleQuote, "-nointro", enabled = true))

        val escapedBackslash = """-logpath C:\logs\\"""
        assertTrue(LaunchOptionSuggestions.canEdit(escapedBackslash))
        assertEquals("""-logpath C:\logs\\ -nointro""", LaunchOptionSuggestions.setEnabled(escapedBackslash, "-nointro", enabled = true))

        val singleQuotedTrailingBackslash = """-path 'C:\logs\'"""
        assertTrue(LaunchOptionSuggestions.canEdit(singleQuotedTrailingBackslash))
        assertEquals("""-path 'C:\logs\' -nointro""", LaunchOptionSuggestions.setEnabled(singleQuotedTrailingBackslash, "-nointro", enabled = true))
    }
}
