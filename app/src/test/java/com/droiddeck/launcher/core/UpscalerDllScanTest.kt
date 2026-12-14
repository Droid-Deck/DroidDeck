package com.droiddeck.launcher.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class UpscalerDllScanTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun file(root: File, path: String) = File(root, path).apply { parentFile?.mkdirs(); writeText("x") }

    @Test fun findsDlssInUnrealPluginsAndFsrBesideTheExe() {
        val root = tmp.newFolder("game")
        file(root, "Engine/Plugins/Runtime/Nvidia/DLSS/Binaries/ThirdParty/Win64/nvngx_dlss.dll")
        file(root, "Game/Binaries/Win64/ffx_fsr2_api_x64.dll")
        assertEquals(setOf(UpscalerDllScan.Kind.DLSS, UpscalerDllScan.Kind.FSR), UpscalerDllScan.scan(root))
    }

    @Test fun namesAreMatchedWithoutCase() {
        val root = tmp.newFolder("game")
        file(root, "LIBXESS.DLL")
        assertEquals(setOf(UpscalerDllScan.Kind.XESS), UpscalerDllScan.scan(root))
    }

    @Test fun dataFoldersAreSkipped() {
        val root = tmp.newFolder("game")
        file(root, "Content/Paks/nvngx_dlss.dll")
        file(root, "Saved/libxess.dll")
        assertEquals(emptySet<UpscalerDllScan.Kind>(), UpscalerDllScan.scan(root))
    }

    @Test fun findsDlssDeepInAGamesOwnPlugins() {
        val root = tmp.newFolder("game")
        file(root, "SwGame/Plugins/Marketplace/DLSS/Binaries/ThirdParty/Win64/nvngx_dlss.dll")
        assertEquals(setOf(UpscalerDllScan.Kind.DLSS), UpscalerDllScan.scan(root))
    }

    @Test fun stopsBelowTheDepthLimit() {
        val root = tmp.newFolder("game")
        file(root, (1..UpscalerDllScan.GAME_DEPTH + 2).joinToString("/") { "d$it" } + "/nvngx_dlss.dll")
        assertEquals(emptySet<UpscalerDllScan.Kind>(), UpscalerDllScan.scan(root))
    }

    @Test fun aScanThatRunsOutOfTimeIsUnknownNotNone() {
        val root = tmp.newFolder("game")
        file(root, "a/nvngx_dlss.dll")
        var t = 0L
        assertNull(UpscalerDllScan.scan(root) { t.also { t += UpscalerDllScan.BUDGET_MS } })
    }

    @Test fun anUnknownScanIsNotKept() {
        val root = tmp.newFolder("slow")
        file(root, "a/nvngx_dlss.dll")
        var t = 0L
        assertNull(UpscalerDllScan.scan(root) { t.also { t += UpscalerDllScan.BUDGET_MS } })
        assertNull(UpscalerDllScan.cached(root))
        assertEquals(setOf(UpscalerDllScan.Kind.DLSS), UpscalerDllScan.scanCached(root))
        assertEquals(setOf(UpscalerDllScan.Kind.DLSS), UpscalerDllScan.cached(root))
    }

    @Test fun aCompleteScanWithNothingIsNone() {
        val root = tmp.newFolder("plain")
        file(root, "game.exe")
        assertEquals(emptySet<UpscalerDllScan.Kind>(), UpscalerDllScan.scan(root))
    }

    @Test fun aMissingFolderIsUnknown() {
        assertNull(UpscalerDllScan.scan(File(tmp.root, "missing")))
    }
}
