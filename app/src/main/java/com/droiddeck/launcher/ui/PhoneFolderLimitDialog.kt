package com.droiddeck.launcher.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FolderOff
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.droiddeck.launcher.R

/** A program started that the phone folders' file layer cannot follow (PhoneFolderLimits). */
@Composable
internal fun PhoneFolderLimitDialog(program: String, onDismiss: () -> Unit) {
    val shown = rememberShown(onDismiss)
    val close = { shown.targetState = false }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    AppDialog(shown, close, "phoneFolderLimit", wide = false, maxWidth = 520.dp) {
        DialogTitleRow(stringResource(R.string.phone_folder_limit_title), close) {
            Icon(Icons.Filled.FolderOff, null, tint = LocalPalette.current.signal, modifier = Modifier.size(20.dp))
        }
        Text(
            stringResource(R.string.phone_folder_limit_body, program),
            fontSize = 13.sp, lineHeight = 18.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
            PrimaryButton(stringResource(android.R.string.ok), modifier = Modifier.focusRequester(focus), onClick = close)
        }
    }
}
