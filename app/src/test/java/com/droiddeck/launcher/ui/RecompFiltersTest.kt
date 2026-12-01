package com.droiddeck.launcher.ui

import com.droiddeck.launcher.runtime.RecompCatalog
import com.droiddeck.launcher.runtime.RecompData
import org.junit.Assert.assertEquals
import org.junit.Test

class RecompFiltersTest {
    private fun row(
        id: String, origin: String, vararg platforms: RecompCatalog.Platform, popularity: Long = 0, updated: String = "", listed: String = "",
        setup: String? = null, data: RecompData.State? = null,
    ) = RecompRow(
        RecompCatalog.Entry(id, id, id, origin, "recomp", "o/$id", "", "", null, platforms.map { RecompCatalog.Build(it, Regex("x")) },
            RecompCatalog.Data(RecompCatalog.DataKind.ROM, "rom"), listOf("recomp-launcher"), popularity, setup,
            updated = updated, listed = listed),
        data ?: RecompData.State.BringYourOwn(RecompCatalog.Data(RecompCatalog.DataKind.ROM, "rom")), null, null,
    )

    @Test fun nativeMeansTheBuildThatWouldInstallRunsWithoutFexOrProton() {
        val rows = listOf(
            row("arm", "N64", RecompCatalog.Platform.LINUX_ARM64, RecompCatalog.Platform.WINDOWS_X64),
            row("apk", "N64", RecompCatalog.Platform.ANDROID, RecompCatalog.Platform.LINUX_X64),
            row("fex", "PC", RecompCatalog.Platform.LINUX_X64),
            row("wine", "Xbox 360", RecompCatalog.Platform.WINDOWS_X64),
        )
        assertEquals(listOf("arm", "apk"), rows.filter { it.matches(RecompFilter.NATIVE) }.map { it.entry.id })
    }

    @Test fun systemChipsListOriginsByCountAndSkipSingletonsAndBlanks() {
        val rows = listOf(row("a", "N64"), row("b", "N64"), row("c", "PS1"), row("d", "PS1"), row("e", "PS1"), row("f", "Wii"), row("g", ""), row("h", ""))
        assertEquals(listOf("PS1" to 3, "N64" to 2), recompSystems(rows))
    }

    @Test fun sortsOrderByWhatTheyNameAndBestPutsWhatYouHaveFirst() {
        val owned = RecompData.State.Owned(com.droiddeck.launcher.stores.Store.STEAM, null, exact = true)
        val rows = listOf(
            row("popular", "N64", RecompCatalog.Platform.WINDOWS_X64, popularity = 900, updated = "2025-01-01", listed = "2025-01-01"),
            row("fresh", "N64", RecompCatalog.Platform.WINDOWS_X64, popularity = 10, updated = "2026-11-30", listed = "2026-11-01"),
            row("native", "PS1", RecompCatalog.Platform.LINUX_ARM64, popularity = 50, updated = "2026-01-01", listed = "2026-11-20"),
            row("mine", "PC", RecompCatalog.Platform.LINUX_X64, popularity = 1, data = owned),
        )
        fun ids(sort: RecompSort) = visibleRecomps(rows, "", emptySet(), null, sort).map { it.entry.id }
        assertEquals(listOf("mine", "native", "popular", "fresh"), ids(RecompSort.BEST))
        assertEquals(listOf("popular", "native", "fresh", "mine"), ids(RecompSort.POPULAR))
        assertEquals(listOf("fresh", "native", "popular", "mine"), ids(RecompSort.UPDATED))
        assertEquals(listOf("native", "fresh", "popular", "mine"), ids(RecompSort.LISTED))
        assertEquals(listOf("fresh", "mine", "native", "popular"), ids(RecompSort.TITLE))
    }

    @Test fun filtersCombineWithEachOtherTheSystemAndTheSearch() {
        val rows = listOf(
            row("zelda", "N64", RecompCatalog.Platform.LINUX_ARM64),
            row("banjo", "N64", RecompCatalog.Platform.LINUX_X64),
            row("setup", "N64", RecompCatalog.Platform.LINUX_ARM64, setup = "Run setup.sh"),
            row("crash", "PS1", RecompCatalog.Platform.LINUX_ARM64),
        )
        fun ids(query: String = "", filters: Set<RecompFilter> = emptySet(), system: String? = null) =
            visibleRecomps(rows, query, filters, system, RecompSort.TITLE).map { it.entry.id }
        assertEquals(listOf("crash", "setup", "zelda"), ids(filters = setOf(RecompFilter.NATIVE)))
        assertEquals(listOf("zelda"), ids(filters = setOf(RecompFilter.NATIVE, RecompFilter.NO_SETUP), system = "N64"))
        assertEquals(listOf("banjo"), ids(query = "ban", system = "N64"))
        assertEquals(emptyList<String>(), ids(filters = setOf(RecompFilter.INSTALLED)))
    }

    @Test fun buildFiltersKeepOnlyProjectsWithEveryTickedBuild() {
        val rows = listOf(
            row("all3", "N64", RecompCatalog.Platform.LINUX_ARM64, RecompCatalog.Platform.LINUX_X64, RecompCatalog.Platform.WINDOWS_X64),
            row("pc", "PC", RecompCatalog.Platform.LINUX_X64, RecompCatalog.Platform.WINDOWS_X64),
            row("apk", "N64", RecompCatalog.Platform.ANDROID, RecompCatalog.Platform.WINDOWS_X64),
        )
        fun ids(vararg f: RecompFilter) = visibleRecomps(rows, "", f.toSet(), null, RecompSort.TITLE).map { it.entry.id }
        assertEquals(listOf("all3"), ids(RecompFilter.HAS_LINUX_ARM64, RecompFilter.HAS_LINUX_X64, RecompFilter.HAS_WINDOWS))
        assertEquals(listOf("all3", "pc"), ids(RecompFilter.HAS_LINUX_X64, RecompFilter.HAS_WINDOWS))
        assertEquals(listOf("all3", "apk", "pc"), ids(RecompFilter.HAS_WINDOWS))
        assertEquals(listOf("apk"), ids(RecompFilter.HAS_ANDROID, RecompFilter.HAS_WINDOWS))
    }
}
