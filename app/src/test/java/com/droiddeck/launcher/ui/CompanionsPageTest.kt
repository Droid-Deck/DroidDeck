package com.droiddeck.launcher.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class CompanionsPageTest {
    @Test
    fun cachedAndCatalogTitlesDoNotMakeAnUninstalledGameReady() {
        val details = companionGameDetails(
            games = listOf(620L, 1799840L),
            localNames = emptyMap(),
            cachedNames = mapOf(620L to "Portal 2"),
            catalogNames = mapOf(1799840L to "Queen's Domain"),
            hasGameFiles = { false },
        )
        assertEquals(CompanionGameDetail("Portal 2", false), details[620L])
        assertEquals(CompanionGameDetail("Queen's Domain", false), details[1799840L])
    }

    @Test
    fun installReadinessDoesNotDependOnWhichTitleWeCanRead() {
        val details = companionGameDetails(
            games = listOf(620L, 1799840L, 413150L),
            localNames = mapOf(620L to "Portal 2", 413150L to "Stardew Valley"),
            cachedNames = mapOf(620L to "Older title"),
            catalogNames = emptyMap(),
            hasGameFiles = { it != 413150L },
        )
        assertEquals(CompanionGameDetail("Portal 2", true), details[620L])
        assertEquals(CompanionGameDetail(null, true), details[1799840L])
        assertEquals(CompanionGameDetail("Stardew Valley", false), details[413150L])
    }
}
