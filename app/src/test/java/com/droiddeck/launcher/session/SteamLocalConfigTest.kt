package com.droiddeck.launcher.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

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

    @get:Rule val temporary = TemporaryFolder()

    private val signed = -2140075815
    private val shortcut = """
        "UserLocalConfigStore"
        {
            "apps"
            {
                "2154891481" { "BadgeData" "020000000808" }
                "$signed" { "UseSteamControllerConfig" "2" }
            }
            "Software"
            {
                "Valve"
                {
                    "Steam"
                    {
                        "apps"
                        {
                            "$signed"
                            {
                                "Playtime2wks" "120"
                                "Playtime" "120"
                            }
                        }
                    }
                }
            }
        }
    """.trimIndent()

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
    fun zeroesPlaytimeInItsOwnSectionWithoutChangingOtherValues() {
        val updated = SteamLocalConfig.setPlaytime(shortcut, signed, 0L)!!
        assertEquals(shortcut.replace("\"Playtime\" \"120\"", "\"Playtime\" \"0\""), updated)
        assertEquals(0L, SteamLocalConfig.appStats(updated, signed)?.playtimeMinutes)
    }

    @Test
    fun ignoresBracesAndQuotesInLineComments() {
        val commented = shortcut.replace("\"Playtime\" \"120\"", "// { \"\n\t\t\t\t\t\t\t\"Playtime\" \"120\" // }")
        assertEquals(mapOf(signed to 120L), SteamLocalConfig.playtimes(commented))
        assertEquals(commented.replace("\"Playtime\" \"120\"", "\"Playtime\" \"90\""), SteamLocalConfig.setPlaytime(commented, signed, 90L))
    }

    @Test
    fun createsSignedPlaytimeBlockUnderSteam() {
        val text = shortcut.replace(signed.toString(), "123456")
        val updated = SteamLocalConfig.setPlaytime(text, signed, 90L)!!
        assertEquals(90L, SteamLocalConfig.appStats(updated, signed)?.playtimeMinutes)
        assertEquals(120L, SteamLocalConfig.appStats(updated, 123456)?.playtimeMinutes)
        assertEquals(text.substringBefore("\"Software\""), updated.substringBefore("\"Software\""))
        assertNull(SteamLocalConfig.setPlaytime(text, signed, 0L))
    }

    @Test
    fun configWriteKeepsTheNewerFile() {
        val file = temporary.newFile("localconfig.vdf")
        file.writeText(shortcut)
        val updated = SteamLocalConfig.setPlaytime(shortcut, signed, 90L)!!
        val staleOther = SteamLocalConfig.setPlaytime(shortcut, signed, 150L)!!
        assertTrue(SteamLocalConfig.writeConfig(file, shortcut, updated))
        assertFalse(SteamLocalConfig.writeConfig(file, shortcut, shortcut))
        assertFalse(SteamLocalConfig.writeConfig(file, shortcut, staleOther))
        assertEquals(updated, file.readText())
        assertEquals(listOf("localconfig.vdf"), file.parentFile!!.list()?.toList())
    }

    @Test
    fun readsEveryPlaytimeInOnePass() {
        assertEquals(mapOf(620 to 754L), SteamLocalConfig.playtimes(config))
        assertEquals(mapOf(signed to 120L), SteamLocalConfig.playtimes(shortcut))
        val both = shortcut.replace("\"UseSteamControllerConfig\" \"2\"", "\"UseSteamControllerConfig\" \"2\" \"Playtime\" \"7\"")
        assertEquals(mapOf(signed to 120L), SteamLocalConfig.playtimes(both))
        // An unreadable Steam counter shadows the root one instead of borrowing it, and is not the same as no counter.
        val unreadable = """
            "UserLocalConfigStore"
            {
                "apps" { "620" { "Playtime" "754" } "123456" { "Playtime" "9" } }
                "Software" { "Valve" { "Steam" { "apps" { "620" { "Playtime" "abc" } "123456" { "LastPlayed" "1" } } } } }
            }
        """.trimIndent()
        assertEquals(mapOf(620 to null, 123456 to 9L), SteamLocalConfig.playtimes(unreadable))
        assertEquals(0L, SteamLocalConfig.appStats(unreadable, 620)?.playtimeMinutes)
    }

    @Test
    fun insertsPlaytimeIntoInlineBlocksAndInlineParents() {
        val inline = """"UserLocalConfigStore" { "apps" { "620" { "LastPlayed" "1" } } }"""
        val added = SteamLocalConfig.setPlaytime(inline, 620, 45L)!!
        assertEquals(45L, SteamLocalConfig.appStats(added, 620)?.playtimeMinutes)
        assertEquals(1L, SteamLocalConfig.appStats(added, 620)?.lastPlayed)

        val emptyParent = """"UserLocalConfigStore" { "apps" { } }"""
        val created = SteamLocalConfig.setPlaytime(emptyParent, 620, 12L)!!
        assertEquals(12L, SteamLocalConfig.appStats(created, 620)?.playtimeMinutes)
    }
}
