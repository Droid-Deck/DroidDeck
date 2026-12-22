package com.droiddeck.launcher.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.droiddeck.launcher.R
import com.droiddeck.launcher.core.RedmagicPerformance

private const val MENU = "redmagic-perf"

@Composable
internal fun redmagicModeLabel(mode: Int): String = stringResource(
    when (mode) {
        RedmagicPerformance.ECO -> R.string.redmagic_perf_eco
        RedmagicPerformance.BALANCE -> R.string.redmagic_perf_balance
        RedmagicPerformance.RISE -> R.string.redmagic_perf_rise
        else -> R.string.redmagic_perf_leave
    },
)

@Composable
internal fun RedmagicPerformanceCard(
    host: MenuHost, game: String?, paired: Boolean, modifier: Modifier,
    card: @Composable (value: String, onClick: () -> Unit) -> Unit,
) {
    val ctx = LocalContext.current
    var default by remember { mutableStateOf(RedmagicPerformance.default(ctx)) }
    var own by remember(game) { mutableStateOf(game?.let { RedmagicPerformance.forGame(ctx, it) }) }
    // A mode picked in the in-game menu is this same setting, so read it again on the way back from a session.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, game) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                default = RedmagicPerformance.default(ctx)
                own = game?.let { RedmagicPerformance.forGame(ctx, it) }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val shown = if (game == null) default else own ?: default
    val cardLabel = if (paired) redmagicModeLabel(shown) else stringResource(R.string.redmagic_perf_needs_pairing)
    val pick: (Int?) -> Unit = { mode ->
        host.open = null
        if (game == null) {
            val value = mode ?: RedmagicPerformance.LEAVE
            RedmagicPerformance.setDefault(ctx, value)
            default = value
        } else {
            RedmagicPerformance.setForGame(ctx, game, mode)
            own = mode
        }
    }
    val title = stringResource(R.string.redmagic_perf_title)
    Box(modifier) {
        card(cardLabel) { host.open = if (host.open == MENU) null else MENU }
        AnchoredMenu(
            host.open == MENU, onDismiss = { if (host.open == MENU) host.open = null }, title = title,
            note = stringResource(if (paired) R.string.redmagic_perf_hint else R.string.redmagic_perf_unpaired),
        ) { first ->
            if (game != null) MenuItem(
                stringResource(R.string.redmagic_perf_default, redmagicModeLabel(default)),
                checked = own == null, focusRequester = first,
            ) { pick(null) }
            for (mode in RedmagicPerformance.CHOICES) MenuItem(
                redmagicModeLabel(mode),
                checked = if (game == null) default == mode else own == mode,
                focusRequester = first.takeIf { game == null && mode == RedmagicPerformance.CHOICES.first() },
            ) { pick(mode) }
        }
    }
}
