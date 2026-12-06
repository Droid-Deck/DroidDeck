package com.droiddeck.launcher.stores

import com.droiddeck.launcher.frontend.SteamAppInfo
import java.util.Locale
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

class GameFactsTest {
    private val saved = Locale.getDefault()

    @Before fun english() = Locale.setDefault(Locale.US)
    @After fun restore() {
        Locale.setDefault(saved)
        GameFacts.clearCompatibilityCacheForTest()
    }

    @Test fun theSameNameMatchesWhateverItsMarksAndPunctuation() {
        assertEquals(3, TitleMatch.score("The Witcher 3: Wild Hunt", "The Witcher 3: Wild Hunt"))
        assertEquals(3, TitleMatch.score("DOOM Eternal™", "DOOM Eternal"))
        assertEquals(3, TitleMatch.score("Ori & the Will of the Wisps", "Ori and the Will of the Wisps"))
    }

    @Test fun anEditionIsTheSameGame() {
        assertEquals(2, TitleMatch.score("The Witcher 3: Wild Hunt - Complete Edition", "The Witcher 3: Wild Hunt"))
        assertEquals(2, TitleMatch.score("Control", "Control Ultimate Edition"))
        assertEquals(2, TitleMatch.score("Fallout: New Vegas - Ultimate Edition", "Fallout: New Vegas"))
    }

    @Test fun aSubtitleOnEitherSideStillMatchesButLessWell() {
        assertEquals(1, TitleMatch.score("The Witcher 3: Wild Hunt", "The Witcher 3: Wild Hunt — Remastered"))
        assertEquals(1, TitleMatch.score("Alan Wake Remastered (2021)", "Alan Wake Remastered"))
    }

    @Test fun aSequelOrASiblingIsNotTheSameGame() {
        assertEquals(0, TitleMatch.score("Hades", "Hades II"))
        assertEquals(0, TitleMatch.score("Batman: Arkham City", "Batman: Arkham Knight"))
        assertEquals(0, TitleMatch.score("Portal", "Portal 2"))
        assertEquals(0, TitleMatch.score("", "Portal"))
    }

    @Test fun thePickPrefersTheClosestNameThenTheSitesOwnOrder() {
        val results = listOf("Hades II", "The Witcher 3: Wild Hunt — Songs of the Past", "Hades", "Hades")
        assertEquals(2, TitleMatch.pick("Hades", results.withIndex().toList()) { listOf(it.value) }?.index)
        assertNull(TitleMatch.pick("Hades", listOf("Hades II", "Hadesville")) { listOf(it) })
        assertEquals("x", TitleMatch.pick("The Witcher III: Wild Hunt", listOf("x" to "The Witcher 3: Wild Hunt, The Witcher III: Wild Hunt")) { it.second.split(',') }?.first)
    }

    @Test fun theSearchTermDropsMarksAndTheEdition() {
        assertEquals("The Witcher 3 Wild Hunt", TitleMatch.searchTerm("The Witcher® 3: Wild Hunt - Game of the Year Edition"))
        assertEquals("Disco Elysium The Final Cut", TitleMatch.searchTerm("Disco Elysium - The Final Cut"))
        assertEquals("Marvel's Spider-Man Remastered", TitleMatch.searchTerm("Marvel's Spider-Man Remastered"))
        assertEquals("Deluxe Ski Jump", TitleMatch.searchTerm("Deluxe Ski Jump"))
    }

    @Test fun eachStoresDateReadsTheSameAndAPlaceholderIsDropped() {
        assertEquals("May 19, 2015", GameFacts.releaseLabel("2015-05-19T00:00:00+02:00"))
        assertEquals("May 19, 2015", GameFacts.releaseLabel("2015.05.19"))
        assertEquals("Dec 19, 2022", GameFacts.releaseLabel("2022-12-19T16:00:00.000Z"))
        assertNull(GameFacts.releaseLabel("2099-01-01T00:00:00.000Z"))
        assertNull(GameFacts.releaseLabel("null"))
        assertNull(GameFacts.releaseLabel(""))
    }

    @Test fun hoursRoundToTheNearestHalf() {
        assertEquals("51½", GameFacts.hours(186_070))
        assertEquals("52", GameFacts.hours(52 * 3600 + 500))
        assertEquals("51½", GameFacts.hours(51 * 3600 + 1900))
        assertEquals("1", GameFacts.hours(3600))
        assertNull(GameFacts.hours(2_400))
    }

    @Test fun minRamParsesSteamRequirementHtmlVariants() {
        assertEquals(
            16 * 1024,
            GameFacts.parseMinRamMb("<strong>Minimum:</strong><br><ul class=\"bb_ul\"><li><strong>Memory:</strong> 16 GB RAM<br></li><li><strong>Graphics:</strong> GTX 1070 8 GB</li></ul>"),
        )
        assertEquals(
            8 * 1024,
            GameFacts.parseMinRamMb("<ul><li><strong>Memory:</strong></li><li>8 GB RAM</li></ul>"),
        )
        assertEquals(
            2 * 1024,
            GameFacts.parseMinRamMb("<li><strong>Memory:</strong> 1.5 GB Windows XP / 2 GB Windows Vista - Windows 7</li>"),
        )
        assertEquals(512, GameFacts.parseMinRamMb("<li><strong>Memory:</strong> 512 MB RAM</li>"))
        assertEquals(2560, GameFacts.parseMinRamMb("<li><strong>Memory:</strong> 2,5 GB RAM</li>"))
        assertEquals(4 * 1024, GameFacts.parseMinRamMb("RAM: 4096 MB"))
        assertNull(GameFacts.parseMinRamMb("<li><strong>Graphics:</strong> 8 GB VRAM</li><li><strong>Storage:</strong> 75 GB available space</li>"))
        assertNull(GameFacts.parseMinRamMb("<li><strong>Memory:</strong><br>8 GB video memory</li>"))
        assertNull(GameFacts.parseMinRamMb(""))
    }

    @Test fun strictTitleMatchRejectsSubtitleOnlyMatches() {
        assertNull(TitleMatch.pick("Foo", listOf("Foo: Bar"), minScore = 2) { listOf(it) })
        assertEquals("Control", TitleMatch.pick("Control Ultimate Edition", listOf("Control"), minScore = 2) { listOf(it) })
    }

    @Test fun peekCompatibilityRespectsTtlAndLocalFallback() {
        val now = System.currentTimeMillis()
        val sample = GameFacts.Compatibility(GameFacts.ControllerSupport.FULL, 8 * 1024)
        GameFacts.seedCompatibilityCacheForTest("FreshGame", value = sample, at = now - 1000L)
        assertEquals(Lookup.Found(sample), GameFacts.peekCompatibility("FreshGame"))

        val expiredHitAt = now - 15L * 24 * 60 * 60 * 1000
        GameFacts.seedCompatibilityCacheForTest("StaleGame", value = sample, at = expiredHitAt)
        assertNull(GameFacts.peekCompatibility("StaleGame"))

        val expiredMissAt = now - 3L * 24 * 60 * 60 * 1000
        GameFacts.seedCompatibilityCacheForTest("StaleMiss", value = null, at = expiredMissAt)
        assertNull(GameFacts.peekCompatibility("StaleMiss"))

        val local = GameFacts.Compatibility(GameFacts.ControllerSupport.PARTIAL, null)
        GameFacts.seedCompatibilityCacheForTest("LocalSteam", steamAppId = 205100, value = null, at = now - 1000L, fallback = local)
        assertEquals(Lookup.Found(local), GameFacts.peekCompatibility("LocalSteam", steamAppId = 205100))
    }

    @Test fun controllerSupportLabelParsesKnownValues() {
        assertEquals(GameFacts.ControllerSupport.FULL, GameFacts.parseControllerLabel("full"))
        assertEquals(GameFacts.ControllerSupport.PARTIAL, GameFacts.parseControllerLabel("Partial"))
        assertEquals(GameFacts.ControllerSupport.NONE, GameFacts.parseControllerLabel("none"))
        assertNull(GameFacts.parseControllerLabel(""))
        assertNull(GameFacts.parseControllerLabel(null))

        assertEquals(GameFacts.ControllerSupport.FULL, GameFacts.resolveController(setOf(2, 28), null))
        assertEquals(GameFacts.ControllerSupport.PARTIAL, GameFacts.resolveController(setOf(2, 18), ""))
        assertEquals(GameFacts.ControllerSupport.NONE, GameFacts.resolveController(setOf(2), ""))
        assertEquals(GameFacts.ControllerSupport.NONE, GameFacts.resolveController(emptySet(), null))
        assertNull(GameFacts.resolveController(null, null))
    }

    @Test fun ramFitAccountsForKernelReservedMemoryAndSharedVram() {
        val gib = 1024L * 1024L * 1024L
        val phone8Gb = (7.45 * gib).toLong()
        val phone10Gb = (9.6 * gib).toLong()
        val above8Gb = (8.3 * gib).toLong()
        val phone12Gb = (11.2 * gib).toLong()
        val phone16Gb = (15.1 * gib).toLong()

        assertEquals(8 * 1024, GameFacts.nominalRamMb(phone8Gb))
        assertEquals(9 * 1024, GameFacts.nominalRamMb(above8Gb))
        assertEquals(10 * 1024, GameFacts.nominalRamMb(phone10Gb))
        assertEquals(12 * 1024, GameFacts.nominalRamMb(phone12Gb))
        assertEquals(16 * 1024, GameFacts.nominalRamMb(phone16Gb))

        assertEquals(GameFacts.RamFit.LOW, GameFacts.ramFit(10 * 1024, above8Gb))

        assertEquals(GameFacts.RamFit.OK, GameFacts.ramFit(4 * 1024, phone8Gb))
        assertEquals(GameFacts.RamFit.TIGHT, GameFacts.ramFit(8 * 1024, phone8Gb))
        assertEquals(GameFacts.RamFit.LOW, GameFacts.ramFit(12 * 1024, phone8Gb))

        assertEquals(GameFacts.RamFit.OK, GameFacts.ramFit(8 * 1024, phone12Gb))
        assertEquals(GameFacts.RamFit.TIGHT, GameFacts.ramFit(12 * 1024, phone12Gb))
        assertEquals(GameFacts.RamFit.LOW, GameFacts.ramFit(16 * 1024, phone12Gb))

        assertEquals(GameFacts.RamFit.OK, GameFacts.ramFit(8 * 1024, phone16Gb))
        assertEquals(GameFacts.RamFit.TIGHT, GameFacts.ramFit(16 * 1024, phone16Gb))
        assertEquals(GameFacts.RamFit.LOW, GameFacts.ramFit(24 * 1024, phone16Gb))
    }

    @Test fun ramFormatUsesMbBelowOneGbAndGbAbove() {
        assertEquals("512 MB", GameFacts.formatRam(512))
        assertEquals("1.5 GB", GameFacts.formatRam(1536))
        assertEquals("16 GB", GameFacts.formatRam(16 * 1024))
    }

    @Test fun steamAppInfoExtractsControllerSupport() {
        val full = SteamAppInfo.infoOf(mapOf("common" to mapOf("name" to "Avowed", "controller_support" to "full")))
        assertEquals("full", full.controllerSupport)
        val none = SteamAppInfo.infoOf(mapOf("common" to mapOf("name" to "AC2")))
        assertNull(none.controllerSupport)
    }
}
