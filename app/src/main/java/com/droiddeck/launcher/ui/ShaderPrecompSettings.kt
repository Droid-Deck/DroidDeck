package com.droiddeck.launcher.ui

import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.droiddeck.launcher.R
import com.droiddeck.launcher.frontend.Library
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.session.ShaderPrecompManager
import java.text.NumberFormat

@Composable
private fun runningLabel(name: String, state: ShaderPrecompManager.UiState): String {
    if (state.pipelinesTotal <= 0) return name
    val format = NumberFormat.getIntegerInstance()
    return stringResource(R.string.shader_prep_running, name, format.format(state.pipelinesDone), format.format(state.pipelinesTotal))
}

private fun ShaderPrecompManager.UiState.gameFraction(): Float =
    if (pipelinesTotal > 0) pipelinesDone.coerceIn(0, pipelinesTotal).toFloat() / pipelinesTotal else 0f

private fun ShaderPrecompManager.UiState.fraction(): Float {
    val games = total.coerceAtLeast(1)
    return ((done.coerceIn(0, games) + gameFraction()) / games).coerceIn(0f, 1f)
}

@Composable
internal fun ShaderPrepProgress(game: Library.SteamGame?, modifier: Modifier = Modifier) {
    val state = ShaderPrecompManager.uiState
    if (game == null || state.running == null || state.runningKey != game.profileKey) return
    Column(modifier.widthIn(max = 480.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            runningLabel(stringResource(R.string.shader_prep_preparing), state),
            fontSize = 13.sp, fontWeight = FontWeight.Medium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        LinearProgressIndicator(progress = { state.gameFraction() }, modifier = Modifier.fillMaxWidth())
    }
}

@Composable
internal fun ShaderPrecompRows(host: MenuHost, games: List<Library.SteamGame>) {
    val context = LocalContext.current
    LaunchedEffect(games) { ShaderPrecompManager.refreshAsync(context, games) }
    val state = ShaderPrecompManager.uiState
    if (!state.supported) return
    var manual by remember { mutableStateOf(SessionPrefs.shaderPrepManual(context)) }
    ToggleRow(host, "shaderPrepManual", stringResource(R.string.shader_prep_manual), null, manual, sideBySide = true) { on ->
        SessionPrefs.setShaderPrepManual(context, on)
        manual = on
        if (on) ShaderPrecompManager.stop() else ShaderPrecompManager.request(context)
    }
    val running = state.running
    val pending = state.ready.any { !it.prepared }
    val status = when {
        running != null -> runningLabel(running, state)
        state.failed != null -> stringResource(R.string.shader_prep_failed, state.failed)
        state.ready.isEmpty() -> null
        !pending -> stringResource(R.string.shader_prep_complete)
        manual -> null
        else -> stringResource(R.string.shader_prep_waiting)
    }
    val canStart = manual && running == null && pending && !state.clearing
    if (status != null || canStart) SettingsRow(stringResource(R.string.shader_prep_title), status, sideBySide = canStart) {
        if (canStart) SecondaryButton(stringResource(R.string.shader_prep_start)) { ShaderPrecompManager.request(context, manual = true) }
    }
    if (running != null) LinearProgressIndicator(
        progress = { state.fraction() },
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
    )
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
