package com.droiddeck.launcher.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SteamLocalConfigTest {
    private val config = """
        "UserLocalConfigStore"
        {
            "Software"
            {
                "Valve"
                {
                    "Steam"
                    {
                        "apps"
                        {
                            "620"
                            {
                                "cloud"
                                {
                                    "last_sync_state"   "synchronized"
                                }
                                "LastPlayed"        "1764000000"
                                "Playtime"          "754"
                            }
                            "1145360"
                            {
                                "LastPlayed"        "1764100000"
                            }
                        }
                    }
                }
            }
            "1145360" { "Playtime" "9999" }
        }
    """.trimIndent()

    // the layout Steam itself writes for a non-Steam shortcut: tabs, BadgeData under the unsigned id,
    // playtime under the signed one (2154891481 wraps to -2140075815)
    private val unsigned = 2154891481L
    private val signed = -2140075815L

    private fun shortcutFixture(hasSignedBlock: Boolean, hasPlaytime: Boolean): String = buildString {
        append("\"UserLocalConfigStore\"\n{\n\t\"Software\"\n\t{\n\t\t\"Valve\"\n\t\t{\n")
        append("\t\t\t\"Steam\"\n\t\t\t{\n\t\t\t\t\"apps\"\n\t\t\t\t{\n")
        append("\t\t\t\t\t\"$unsigned\"\n\t\t\t\t\t{\n")
        append("\t\t\t\t\t\t\"BadgeData\"\t\t\"020000000808\"\n\t\t\t\t\t}\n")
        if (hasSignedBlock) {
            append("\t\t\t\t\t\"$signed\"\n\t\t\t\t\t{\n")
            if (hasPlaytime) append("\t\t\t\t\t\t\"Playtime2wks\"\t\t\"120\"\n\t\t\t\t\t\t\"Playtime\"\t\t\"120\"\n")
            append("\t\t\t\t\t}\n")
        }
        append("\t\t\t\t}\n\t\t\t}\n\t\t}\n\t}\n}\n")
    }

    @Test
    fun readsPlaytimeAndLastPlayedPastNestedBlocks() {
        val stats = SteamLocalConfig.appStats(config, 620)!!
        assertEquals(754L, stats.playtimeMinutes)
        assertEquals(1764000000L, stats.lastPlayed)
    }

    @Test
    fun onlyReadsTheAppsBlock() {
        val stats = SteamLocalConfig.appStats(config, 1145360)!!
        assertEquals(0L, stats.playtimeMinutes)
        assertEquals(1764100000L, stats.lastPlayed)
    }

    @Test
    fun unknownAppIsNull() {
        assertNull(SteamLocalConfig.appStats(config, 413150))
        assertNull(SteamLocalConfig.appStats("not vdf", 620))
    }

    @Test
    fun updatesAnExistingPlaytimeValueInPlace() {
        val text = shortcutFixture(hasSignedBlock = true, hasPlaytime = true)
        val next = SteamLocalConfig.setPlaytime(text, signed.toInt(), 1721L)!!
        assertTrue(next.contains("\"Playtime\"\t\t\"1721\""))
        assertFalse(next.contains("\"Playtime\"\t\t\"120\""))
        // the rest of the file, including Playtime2wks and BadgeData, is untouched
        assertEquals(text, next.replace("\"1721\"", "\"120\""))
        assertEquals(1721L, SteamLocalConfig.appStats(next, signed.toInt())?.playtimeMinutes)
    }

    @Test
    fun doesNotTouchPlaytime2wks() {
        val next = SteamLocalConfig.setPlaytime(shortcutFixture(true, true), signed.toInt(), 5L)!!
        assertTrue(next.contains("\"Playtime2wks\"\t\t\"120\""))
        assertEquals(5L, SteamLocalConfig.appStats(next, signed.toInt())?.playtimeMinutes)
    }

    @Test
    fun insertsPlaytimeIntoAnEmptyAppBlock() {
        val text = shortcutFixture(hasSignedBlock = true, hasPlaytime = false)
        val next = SteamLocalConfig.setPlaytime(text, signed.toInt(), 45L)!!
        assertTrue(next.contains("\"Playtime\"\t\t\"45\""))
        assertEquals(45L, SteamLocalConfig.appStats(next, signed.toInt())?.playtimeMinutes)
        assertTrue(next.contains("\"BadgeData\"\t\t\"020000000808\""))
    }

    @Test
    fun createsTheAppBlockWhenSteamHasNone() {
        val text = shortcutFixture(hasSignedBlock = false, hasPlaytime = false)
        val next = SteamLocalConfig.setPlaytime(text, signed.toInt(), 90L)!!
        assertTrue(next.contains("\"$signed\"\n\t\t\t\t\t{\n\t\t\t\t\t\t\"Playtime\"\t\t\"90\"\n\t\t\t\t\t}"))
        assertEquals(90L, SteamLocalConfig.appStats(next, signed.toInt())?.playtimeMinutes)
        // everything except the inserted block is untouched
        assertEquals(text, next.replace("\n\t\t\t\t\t\"$signed\"\n\t\t\t\t\t{\n\t\t\t\t\t\t\"Playtime\"\t\t\"90\"\n\t\t\t\t\t}", ""))
    }

    @Test
    fun zeroesAnExistingPlaytimeBlock() {
        val next = SteamLocalConfig.setPlaytime(shortcutFixture(true, true), signed.toInt(), 0L)!!
        assertTrue(next.contains("\"Playtime\"\t\t\"0\""))
        assertEquals(0L, SteamLocalConfig.appStats(next, signed.toInt())?.playtimeMinutes)
        assertTrue(next.contains("\"Playtime2wks\"\t\t\"120\""))
    }

    @Test
    fun rejectsNegativeMinutesAndMissingApps() {
        assertNull(SteamLocalConfig.setPlaytime(shortcutFixture(true, true), signed.toInt(), -5L))
        assertNull(SteamLocalConfig.setPlaytime(shortcutFixture(false, false), signed.toInt(), 0L))
        assertNull(SteamLocalConfig.setPlaytime("nothing here", signed.toInt(), 10L))
    }

    @Test
    fun otherAppBlocksSurviveAnEdit() {
        val text = shortcutFixture(true, true).replace(
            "\t\t\t\t\t\"$unsigned\"\n",
            "\t\t\t\t\t\"123456\"\n\t\t\t\t\t{\n\t\t\t\t\t\t\"Playtime\"\t\t\"7\"\n\t\t\t\t\t}\n\t\t\t\t\t\"$unsigned\"\n",
        )
        val next = SteamLocalConfig.setPlaytime(text, signed.toInt(), 1721L)!!
        assertEquals(7L, SteamLocalConfig.appStats(next, 123456)?.playtimeMinutes)
        assertEquals(1721L, SteamLocalConfig.appStats(next, signed.toInt())?.playtimeMinutes)
    }
}
