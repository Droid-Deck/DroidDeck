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
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.droiddeck.launcher.R
import com.droiddeck.launcher.frontend.Library
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.session.ShaderPrecompManager
import com.droiddeck.launcher.session.ShaderPrecompManager.shaderKey
import java.text.NumberFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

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
    if (game == null) return
    if (state.running == null || state.runningKey != game.shaderKey) {
        ShaderPrepButton(game, state)
        return
    }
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
private fun ShaderPrepButton(game: Library.SteamGame, state: ShaderPrecompManager.UiState) {
    val context = LocalContext.current
    val queued = game.shaderKey in ShaderPrecompManager.queuedKeys
    val offered = remember(game.shaderKey) { ShaderPrecompManager.offered(context, game) }
    var resumes by remember { mutableIntStateOf(0) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) resumes++ }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val pending by produceState(false, game.shaderKey, offered, state.running, queued, resumes) {
        value = offered && withContext(Dispatchers.IO) { runCatching { ShaderPrecompManager.pending(context, game) }.getOrDefault(false) }
    }
    if (!pending) return
    CompositionLocalProvider(LocalPillButtons provides true) {
        SecondaryButton(stringResource(R.string.shader_prep_title), enabled = !queued && !state.clearing) {
            ShaderPrecompManager.prepareGame(context, game)
        }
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
    val auto = remember(games) { games.filter { Library.fromSteamClient(it) }.mapTo(HashSet()) { it.shaderKey } }
    val requested = ShaderPrecompManager.requested
    val pending = state.ready.any { it.compilable && it.key in auto }
    val status = when {
        running != null -> runningLabel(running, state)
        requested && pending -> stringResource(R.string.shader_prep_waiting)
        state.failed != null -> stringResource(R.string.shader_prep_failed, state.failed)
        state.ready.none { it.key in auto } -> null
        !pending -> stringResource(R.string.shader_prep_complete)
        manual -> null
        else -> stringResource(R.string.shader_prep_waiting)
    }
    val canStart = manual && !requested && running == null && pending && !state.clearing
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
        SecondaryButton(stringResource(R.string.second_key_clear), enabled = running == null && !state.clearing && (state.cacheBytes > 0L || state.ready.any { it.refused })) {
            ShaderPrecompManager.clear(context, games)
        }
    }
}
