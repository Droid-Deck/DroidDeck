package com.droiddeck.launcher.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.droiddeck.launcher.session.ComponentUpdates
import com.droiddeck.launcher.session.ComponentsManager
import java.io.File

// Components with three Protons (the first is the default), Auto builds of DXVK, VKD3D-Proton and FEX, and Auto drivers.

private fun proton(id: String, name: String, version: String, swapped: Boolean) = ComponentsManager.ProtonView(
    proton = ComponentsManager.Proton(id, name, File("/preview/$id"), "/preview/$id", version, valve = false),
    components = ComponentsManager.COMPONENTS.associateWith { c ->
        val build = mapOf("dxvk" to "DD-3.2.1+8-arm64ec-nightly", "vkd3d" to "DD-3.2+1-arm64ec-nightly", "fex" to "DD-2612+49-nightly")[c] ?: "Original"
        ComponentsManager.Component(
            detected = "Original", detail = "", inUse = if (swapped) build else "Original", selected = if (swapped) build else "",
            activeFile = if (swapped) "$build.wcp" else null, queued = null,
        )
    },
    originals = emptyList(), inUseByGame = false,
)

private val previewSnapshot = ComponentsManager.Snapshot(
    protons = listOf(
        proton("dd-11", "DroidDeck-Proton 11-14.6 (Compatible)", "DroidDeck-Proton-11-14.6", swapped = true),
        proton("dd-11-x86", "DroidDeck-Proton 11-14.6 x86-64 (Compatible)", "DroidDeck-Proton-11-14.6-x86_64", swapped = false),
        proton("experimental", "Proton Experimental (ARM64)", "experimental-11.0-20261209-arm64", swapped = false),
    ),
    packages = emptyList(),
)

private val previewGpu = GpuDriversState(
    gpuName = "Adreno 830", gpuFamily = "Adreno 8xx", supportText = "tested", mode = GPU_MODE_AUTO,
    display = DriverSlot("DD-Turnip 1.5.0", "Auto", status = "Draws the screen. Applies from the next session."),
    runtime = DriverSlot("DD-Turnip 1.5.0", "Auto", status = "Used by games and the desktop."),
)

private val previewFex = FexBuildsState(
    summary = "DD-2612+49-nightly",
    linux = DriverSlot("FEX 2612", "Auto", status = "Runs the Linux side of every game."),
    windows = DriverSlot("DD-2612+49-nightly", "Auto", status = "Loaded by Proton for Windows games."),
)

private val previewProtonsActive = ProtonsState(
    rows = listOf(
        ProtonRow("droiddeck", "DroidDeck-Proton", "DroidDeck-Proton-11-14.6", queued = false, update = "DroidDeck-Proton-11-15.0"),
        ProtonRow("ge", "GE-Proton", "GE-Proton11-10", queued = false, update = "GE-Proton11-12", paused = true, partialPercent = 42),
        ProtonRow("cachyos", "proton-cachyos", null, queued = false),
    ),
    busyId = "droiddeck",
    stage = "Downloading DroidDeck-Proton DroidDeck-Proton-11-15.0",
    percent = 63,
    cancellable = true,
)

private val previewProtonsPaused = ProtonsState(
    rows = listOf(
        ProtonRow("ge", "GE-Proton", "GE-Proton11-10", queued = false, update = "GE-Proton11-12", paused = true, partialPercent = 42),
    ),
)

@Composable
private fun Components(
    start: String,
    protons: ProtonsState = ProtonsState(),
    protonAutoUpdates: Boolean = true,
    snapshot: ComponentsManager.Snapshot = previewSnapshot,
) = PreviewHost {
    var comp by remember { mutableStateOf(start) }
    var viewed by remember { mutableStateOf(snapshot.protons.firstOrNull()?.proton?.id) }
    var autoUpdates by remember { mutableStateOf(protonAutoUpdates) }
    FrontEndScreen(sampleState(pageKey = "components"), sampleActions) {
        ComponentsPage(
            snapshot = snapshot, catalog = emptyList(), catalogAt = 0, protonId = viewed, comp = comp, checking = false, busy = null,
            downloads = emptyMap(), onProton = {}, onViewProton = { viewed = it }, onComp = { comp = it }, onSwap = {}, onRestore = {},
            onCancelQueued = {}, onDeletePackage = {}, onDeleteOriginal = {}, onDownload = {}, onRefresh = {}, onImport = {}, onBack = {},
            games = sampleGames, requestInitialFocus = false, gpu = previewGpu,
            compModes = ComponentsManager.COMPONENTS.associateWith { ComponentUpdates.AUTO }, defaultProtonId = "dd-11", fex = previewFex,
            protons = protons,
            protonOptions = {
                ProtonOptions(
                    syncBackend = "ntsync", fexPreset = "default", forceSsbs = false,
                    onSyncBackend = {}, onFexPreset = {}, onForceSsbs = {},
                    protonAutoUpdates = autoUpdates,
                    onProtonAutoUpdates = { autoUpdates = it },
                )
            },
        )
    }
}

@DroidDeckPreviews @Composable private fun ComponentsOverviewPreview() = Components(COMP_OVERVIEW_TAB)
@DroidDeckPreviews @Composable private fun ComponentsProtonPreview() = Components(PROTON_TAB)
@DroidDeckPreviews @Composable private fun ComponentsProtonControlsPreview() = Components(PROTON_TAB, protons = previewProtonsActive, protonAutoUpdates = false)
@DroidDeckPreviews @Composable private fun ComponentsProtonPausedPreview() =
    Components(PROTON_TAB, protons = previewProtonsPaused, protonAutoUpdates = false, snapshot = ComponentsManager.Snapshot(emptyList(), emptyList()))

internal val componentsPreviewCases: List<PreviewCase> = listOf(
    PreviewCase("components-overview") { Components(COMP_OVERVIEW_TAB) },
    PreviewCase("components-drivers") { Components(GPU_TAB) },
    PreviewCase("components-proton") { Components(PROTON_TAB) },
    PreviewCase("components-proton-controls") { Components(PROTON_TAB, protons = previewProtonsActive, protonAutoUpdates = false) },
    PreviewCase("components-proton-paused") {
        Components(PROTON_TAB, protons = previewProtonsPaused, protonAutoUpdates = false, snapshot = ComponentsManager.Snapshot(emptyList(), emptyList()))
    },
    PreviewCase("components-proton-dxvk") { Components("dxvk") },
    PreviewCase("components-proton-fex") { Components(FEX_TAB) },
    PreviewCase("components-games") { Components(COMP_GAMES_TAB) },
)
