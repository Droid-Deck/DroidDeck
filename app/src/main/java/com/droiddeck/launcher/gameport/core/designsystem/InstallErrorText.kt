package com.droiddeck.launcher.gameport.core.designsystem

import com.droiddeck.launcher.R

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/designsystem/app/gameport/core/designsystem/InstallErrorText.kt

import android.text.format.Formatter
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.droiddeck.launcher.gameport.core.model.InstallError

/** The message for why an install stopped, the same wherever it is shown. */
@Composable
fun installErrorText(error: InstallError): String {
    val context = LocalContext.current
    return when (error) {
        is InstallError.NotEnoughSpace -> stringResource(
            R.string.gp_game_error_space,
            Formatter.formatFileSize(context, error.neededBytes),
            Formatter.formatFileSize(context, error.freeBytes),
        )
        InstallError.NotSignedIn -> stringResource(R.string.gp_game_error_signed_out)
        InstallError.Offline -> stringResource(R.string.gp_game_error_offline)
        InstallError.AppUpdating -> stringResource(R.string.gp_game_error_app_updating)
        InstallError.NoApk -> stringResource(R.string.gp_game_error_no_apk)
        InstallError.UnreadableApk -> stringResource(R.string.gp_game_error_unreadable)
        InstallError.VersionConflict -> stringResource(R.string.gp_game_error_conflict)
        InstallError.ExpansionStoragePermission -> stringResource(R.string.gp_game_error_expansion_storage_permission)
        InstallError.ExpansionFiles -> stringResource(R.string.gp_game_error_expansion_files)
        is InstallError.Other -> stringResource(R.string.gp_game_install_failed, error.message.orEmpty())
    }
}
