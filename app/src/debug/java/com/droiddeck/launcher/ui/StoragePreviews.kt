package com.droiddeck.launcher.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.droiddeck.launcher.storage.Bucket
import com.droiddeck.launcher.storage.FlatpakUsage
import com.droiddeck.launcher.storage.StorageReport
import com.droiddeck.launcher.storage.StorageState
import com.droiddeck.launcher.storage.StorageSummary

private val sampleStorageReport = StorageReport(
    at = 1_700_000_000_000L,
    total = 128L shl 30,
    free = 64L shl 30,
    buckets = mapOf(
        Bucket.GAMES to (18L shl 30),
        Bucket.GAME_DATA to (3L shl 30),
        Bucket.TOOLS to (4L shl 30),
        Bucket.COMPONENTS to (420L shl 20),
        Bucket.STORES to (2L shl 30),
        Bucket.DESKTOP to (1_850L shl 20) + (620L shl 20),
        Bucket.SYSTEM to (1_900L shl 20),
        Bucket.DROIDDECK to (180L shl 20),
    ),
    prefixes = 2L shl 30,
    shaders = 700L shl 20,
    workshop = 300L shl 20,
    flatpak = 620L shl 20,
    games = emptyList(),
    tools = emptyList(),
    leftovers = emptyList(),
    logs = emptyList(),
    logBytes = 12L shl 20,
    components = emptyList(),
    flatpakApps = listOf(
        FlatpakUsage("org.mozilla.firefox", "Firefox", 240L shl 20),
        FlatpakUsage("com.heroicgameslauncher.hgl", "Heroic", 110L shl 20),
    ),
    flatpakRuntimes = 210L shl 20,
    kept = emptyList(),
    leftoversChecked = true,
    desktopPresent = true,
    desktopBytes = 1_850L shl 20,
)

@DroidDeckPreviews
@Composable
private fun StorageOverviewPreview() = PreviewHost {
    remember {
        StorageState.scanner = { sampleStorageReport }
        StorageState.setTestSnapshot(report = sampleStorageReport, saved = StorageSummary.of(sampleStorageReport))
    }
    DisposableEffect(Unit) {
        onDispose { StorageState.resetForTest() }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState(10_000)).padding(16.dp)) {
        StoragePanel(sampleState(), sampleActions)
    }
}

@DroidDeckPreviews
@Composable
private fun StorageDesktopPreview() = PreviewHost {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        DesktopView(sampleStorageReport, sampleState(), sampleActions) {}
    }
}

internal val storagePreviewCases: List<PreviewCase> = listOf(
    PreviewCase("storage-overview") { StorageOverviewPreview() },
    PreviewCase("storage-desktop") { StorageDesktopPreview() },
)
