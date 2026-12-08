package com.droiddeck.launcher.ui

import android.text.format.Formatter
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.droiddeck.launcher.R
import com.droiddeck.launcher.frontend.Library
import com.droiddeck.launcher.session.ShaderPrecompManager

@Composable
internal fun ShaderPrecompRows(games: List<Library.SteamGame>) {
    val context = LocalContext.current
    LaunchedEffect(games) { ShaderPrecompManager.refreshAsync(context, games) }
    val state = ShaderPrecompManager.uiState
    if (!state.supported) return
    val running = state.running
    val hint = when {
        running != null -> running
        state.failed != null -> stringResource(R.string.shader_prep_failed, state.failed)
        state.ready.isEmpty() -> stringResource(R.string.shader_prep_none)
        else -> pluralStringResource(R.plurals.shader_prep_ready, state.ready.size, state.ready.size)
    }
    SettingsRow(stringResource(R.string.shader_prep_title), hint, sideBySide = true) {
        if (running != null) {
            SecondaryButton(stringResource(R.string.drawer_stop)) { ShaderPrecompManager.stop() }
        } else {
            SecondaryButton(stringResource(R.string.shader_prep_button), enabled = state.ready.isNotEmpty()) {
                ShaderPrecompManager.start(context, games)
            }
        }
    }
    if (running != null) {
        LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp))
    }
    SettingsRow(
        stringResource(R.string.shader_prep_clear),
        Formatter.formatShortFileSize(context, state.cacheBytes),
        sideBySide = true,
    ) {
        SecondaryButton(stringResource(R.string.second_key_clear), enabled = running == null && state.cacheBytes > 0L) {
            ShaderPrecompManager.clear(context, games)
        }
    }
}
