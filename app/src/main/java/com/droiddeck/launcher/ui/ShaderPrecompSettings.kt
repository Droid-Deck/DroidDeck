package com.droiddeck.launcher.ui

import android.text.format.Formatter
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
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
    val status = when {
        running != null -> running
        state.failed != null -> stringResource(R.string.shader_prep_failed, state.failed)
        state.ready.isEmpty() -> null
        state.ready.all { it.prepared } -> stringResource(R.string.shader_prep_complete)
        else -> stringResource(R.string.shader_prep_waiting)
    }
    if (status != null) SettingsRow(stringResource(R.string.shader_prep_title), status) {}
    if (running != null) {
        val total = state.total.coerceAtLeast(1)
        LinearProgressIndicator(
            progress = { state.done.coerceIn(0, total).toFloat() / total },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
        )
    }
    SettingsRow(
        stringResource(R.string.shader_prep_clear),
        Formatter.formatShortFileSize(context, state.cacheBytes),
        sideBySide = true,
    ) {
        SecondaryButton(stringResource(R.string.second_key_clear), enabled = running == null && !state.clearing && state.cacheBytes > 0L) {
            ShaderPrecompManager.clear(context, games)
        }
    }
}
