package com.droiddeck.launcher.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.droiddeck.launcher.R
import com.droiddeck.launcher.session.UpscaleNpuCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

// The in-game upscaler's Prepare NPU row (game settings menu and in-game menu): builds the NPU graphs ahead of time
// (session.UpscaleNpuCache) and is its own progress bar. Ported from Bannerlator 175591cf.

/** The prep state, polled while shown: every 250 ms while it builds, else every second. */
@Composable
internal fun rememberNpuPrep(): UpscaleNpuCache.PrepState? {
    val context = LocalContext.current.applicationContext
    var prep by remember { mutableStateOf<UpscaleNpuCache.PrepState?>(null) }
    LaunchedEffect(Unit) {
        while (true) {
            prep = withContext(Dispatchers.IO) { runCatching { UpscaleNpuCache.state(context) }.getOrNull() }
            delay(if (prep?.running != null) 250 else 1000)
        }
    }
    return prep
}

/** The button's fill: 0..1 while it builds, full when both graphs are saved, null otherwise (a plain button). */
internal fun npuPrepFill(p: UpscaleNpuCache.PrepState?): Float? = when {
    p?.running != null -> p.fraction ?: 0f
    p?.allReady == true -> 1f
    else -> null
}

/** The row's label: "Prepare NPU", "Preparing NPU: FSR 4…", "NPU ready" or "NPU preparation failed". */
@Composable
internal fun npuPrepLabel(p: UpscaleNpuCache.PrepState?): String {
    val graph = stringResource(if (p?.running == UpscaleNpuCache.FULL.id) R.string.game_upscaler_engine_fsr4_full else R.string.game_upscaler_engine_fsr4_lite)
    return when {
        p?.running != null -> stringResource(R.string.game_upscaler_npu_prep_running, graph)
        p?.allReady == true -> stringResource(R.string.game_upscaler_npu_prep_ready)
        p?.failed != null -> stringResource(R.string.game_upscaler_npu_prep_failed)
        else -> stringResource(R.string.game_upscaler_npu_prep)
    }
}

/** The button's text: "Prepare NPU", "Preparing… 37%" (never 100 before it is done), "Ready · 100%". */
@Composable
internal fun npuPrepButton(p: UpscaleNpuCache.PrepState?): String = when {
    p?.running != null -> stringResource(R.string.game_upscaler_npu_prep_progress, ((p.fraction ?: 0f) * 100f).toInt().coerceIn(0, 99))
    p?.allReady == true -> stringResource(R.string.game_upscaler_npu_prep_button_ready, 100)
    else -> stringResource(R.string.game_upscaler_npu_prep)
}

/** The Prepare NPU button drawn inside a menu row (the row takes the press and the focus): fills from the left. */
@Composable
internal fun NpuPrepPill(text: String, fill: Float?) {
    val pal = LocalPalette.current
    val shown by animateFloatAsState((fill ?: 0f).coerceIn(0f, 1f), Motion.tw(400), label = "npuPrepFill")
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier.widthIn(min = 120.dp).heightIn(min = 32.dp).clip(Shape12)
            .background(Color.White.copy(alpha = 0.06f))
            .drawBehind { if (fill != null) drawRect(pal.signal.copy(alpha = 0.42f), size = Size(size.width * shown, size.height)) }
            .padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        Text(text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onBackground, maxLines = 1)
    }
}
