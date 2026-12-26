package com.droiddeck.launcher.ui

import androidx.compose.runtime.Composable
import com.droiddeck.launcher.stores.CatalogItem
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreGameSidecar
import com.droiddeck.launcher.stores.gog.GogInstallRecord
import com.droiddeck.launcher.stores.gog.GogMac
import com.droiddeck.launcher.stores.gog.GogMaintenance
import com.droiddeck.launcher.stores.gog.GogOperation
import java.io.File

private const val TITLE = "Cyberpunk 2077"

/** The install dialog of a GOG game that also has a macOS build, with one of the two chosen. */
@Composable
private fun GogInstallBuild(mac: Boolean) = PreviewHost {
    val item = CatalogItem(Store.GOG, "1", TITLE, null, owned = true, sizeBytes = 87_000_000_000L,
        extra = if (mac) mapOf(StoreGameSidecar.PLATFORM to StoreGameSidecar.MAC) else emptyMap())
    val sizes = mapOf("en-US" to (65_681_720_748L to 63_681_949_072L), "de-DE" to (70_916_351_436L to 68_696_590_672L))
    InstallWhereDialog(item, macBuild = GogMac.Build("1", "2.51_macOS", listOf("en-US", "de-DE"), sizes)) {}
}

@Composable
private fun GogSwitch(toMac: Boolean, removeFirst: Boolean) = PreviewHost {
    val windows = GogInstallRecord("1", "depot", build = "1", version = "2.51")
    val mac = GogInstallRecord("1", "depot", build = "2", version = "2.51_macOS", os = GogMac.OS)
    GogProposalDialog(TITLE, GogMaintenance.Proposal(File("Cyberpunk 2077"), if (toMac) windows else mac, if (toMac) mac else windows,
        GogOperation.SWITCH, 63_681_949_072L, 65_702_720_748L, removeFirst = removeFirst), enabled = true, onDismiss = {}) {}
}

@DroidDeckPreviews @Composable private fun GogInstallWindowsPreview() = GogInstallBuild(mac = false)
@DroidDeckPreviews @Composable private fun GogInstallMacPreview() = GogInstallBuild(mac = true)
@DroidDeckPreviews @Composable private fun GogSwitchToMacPreview() = GogSwitch(toMac = true, removeFirst = false)
@DroidDeckPreviews @Composable private fun GogSwitchToWindowsPreview() = GogSwitch(toMac = false, removeFirst = true)

internal val gogPreviewCases = listOf(
    PreviewCase("gog-install-windows") { GogInstallBuild(mac = false) },
    PreviewCase("gog-install-macos") { GogInstallBuild(mac = true) },
    PreviewCase("gog-switch-to-macos") { GogSwitch(toMac = true, removeFirst = false) },
    PreviewCase("gog-switch-to-windows") { GogSwitch(toMac = false, removeFirst = true) },
)
