package com.droiddeck.launcher.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.droiddeck.launcher.storage.Bucket
import com.droiddeck.launcher.storage.GameUsage
import com.droiddeck.launcher.storage.KeptPrefix
import com.droiddeck.launcher.storage.PrefixOwner
import com.droiddeck.launcher.storage.StorageReport
import java.io.File

private const val GB = 1024L * 1024L * 1024L
private const val MB = 1024L * 1024L

private val sampleGameDataReport = StorageReport(
    at = 1_700_000_000_000L,
    total = 256L * GB,
    free = 64L * GB,
    buckets = Bucket.entries.associateWith { 0L } + mapOf(
        Bucket.GAMES to 110L * GB,
        Bucket.GAME_DATA to 6L * GB,
    ),
    prefixes = 4_800L * MB,
    shaders = 900L * MB,
    workshop = 300L * MB,
    flatpak = 0L,
    games = listOf(
        GameUsage(1145360, "Hades", null, "Internal", true, 0L, 11L * GB, 1_450L * MB, 320L * MB, 0L, emptyList(), prefixDir = File("/preview/compatdata/1145360")),
        GameUsage(413150, "Stardew Valley", null, "Internal", true, 0L, 650L * MB, 1_200L * MB, 180L * MB, 300L * MB, emptyList(), prefixDir = File("/preview/compatdata/413150")),
        GameUsage(620, "Portal 2", null, "SD card", false, 0L, 12L * GB, 1_150L * MB, 400L * MB, 0L, emptyList(), prefixDir = File("/preview/compatdata/620")),
    ),
    tools = emptyList(),
    leftovers = emptyList(),
    logs = emptyList(),
    logBytes = 0L,
    components = emptyList(),
    flatpakApps = emptyList(),
    flatpakRuntimes = 0L,
    kept = listOf(
        KeptPrefix(File("/preview/compatdata/0"), PrefixOwner.SHARED, null, 1_000L * MB, "Internal", false),
    ),
    leftoversChecked = true,
)

@Composable
private fun StorageGameDataPreviewBody() = PreviewHost {
    FrontEndScreen(sampleState(pageKey = "storage"), sampleActions) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            GameDataView(sampleGameDataReport, sessionRunning = false, onCleanUp = {}, onBack = {})
        }
    }
}

@DroidDeckPreviews @Composable private fun StorageGameDataPreview() = StorageGameDataPreviewBody()

internal val storagePreviewCases: List<PreviewCase> = listOf(
    PreviewCase("storage-game-data") { StorageGameDataPreviewBody() },
)
