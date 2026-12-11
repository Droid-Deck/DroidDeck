package com.droiddeck.launcher.files

import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.droiddeck.launcher.R
import com.droiddeck.launcher.ui.focusGlide

@Composable
internal fun AllFilesAccessDialog(driveLabel: String, onOpened: () -> Unit, onCancel: () -> Unit) {
    val context = LocalContext.current
    OutlinedAlertDialog(
        onDismissRequest = onCancel,
        title = { Text(stringResource(R.string.fm_drive_access_title, driveLabel)) },
        text = { Text(stringResource(R.string.fm_drive_access_text)) },
        confirmButton = {
            TextButton(onClick = {
                onOpened()
                AllFilesAccess.open(context)
            }, modifier = Modifier.focusGlide(CircleShape)) { Text(stringResource(R.string.upd_open_settings)) }
        },
        dismissButton = { TextButton(onClick = onCancel, modifier = Modifier.focusGlide(CircleShape)) { Text(stringResource(R.string.common_cancel)) } },
    )
}
