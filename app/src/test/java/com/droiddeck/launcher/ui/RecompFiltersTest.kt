package com.droiddeck.launcher.ui

import com.droiddeck.launcher.runtime.RecompCatalog
import com.droiddeck.launcher.runtime.RecompData
import org.junit.Assert.assertEquals
import org.junit.Test

class RecompFiltersTest {
    private fun row(id: String, origin: String, vararg platforms: RecompCatalog.Platform) = RecompRow(
        RecompCatalog.Entry(id, id, id, origin, "recomp", "o/$id", "", "", null, platforms.map { RecompCatalog.Build(it, Regex("x")) },
            RecompCatalog.Data(RecompCatalog.DataKind.ROM, "rom"), listOf("recomp-launcher")),
        RecompData.State.BringYourOwn(RecompCatalog.Data(RecompCatalog.DataKind.ROM, "rom")), null, null,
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
}
