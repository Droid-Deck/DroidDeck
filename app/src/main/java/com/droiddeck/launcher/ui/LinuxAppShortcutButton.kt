package com.droiddeck.launcher.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.droiddeck.launcher.R
import com.droiddeck.launcher.frontend.LinuxAppShortcuts
import kotlinx.coroutines.launch

@Composable
internal fun LinuxAppShortcutButton(appKey: String, enabled: Boolean) {
    val activity = LocalContext.current.findActivity() ?: return
    val scope = rememberCoroutineScope()
    var requesting by remember(appKey) { mutableStateOf(false) }
    SecondaryButton(stringResource(R.string.game_shortcut_add), enabled = enabled && !requesting) {
        if (requesting) return@SecondaryButton
        requesting = true
        scope.launch {
            try {
                LinuxAppShortcuts.pin(activity, appKey)
            } finally {
                requesting = false
            }
        }
    }
}
