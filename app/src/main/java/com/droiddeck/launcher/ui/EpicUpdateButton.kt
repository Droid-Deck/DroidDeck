package com.droiddeck.launcher.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.droiddeck.launcher.R
import com.droiddeck.launcher.stores.InstalledStoreGame
import com.droiddeck.launcher.stores.StoresState
import com.droiddeck.launcher.stores.download.DownloadQueue
import com.droiddeck.launcher.stores.download.DownloadState
import com.droiddeck.launcher.stores.epic.EpicUpdates

@Composable
internal fun EpicUpdateButton(installed: InstalledStoreGame, enabled: Boolean) {
    val ctx = LocalContext.current
    LaunchedEffect(installed.key, installed.sidecar.installVersion) { EpicUpdates.checkGame(ctx, installed) }
    val failed = StoresState.download(installed.key)?.takeIf { it.state == DownloadState.FAILED }
    when {
        EpicUpdates.available[installed.key] != null ->
            SecondaryButton(stringResource(R.string.common_update), enabled = enabled) { EpicUpdates.start(ctx, installed) }
        failed != null -> {
            ActionChip(stringResource(R.string.stores_dl_failed), ok = false)
            SecondaryButton(stringResource(R.string.stores_dl_resume), enabled = enabled) { DownloadQueue.retry(ctx, failed.key) }
            ConfirmButton(stringResource(R.string.stores_dl_clear), stringResource(R.string.stores_dl_cancel_confirm), compact = true) {
                DownloadQueue.clear(ctx, failed.key)
                EpicUpdates.checkGame(ctx, installed, force = true)
            }
        }
    }
}
