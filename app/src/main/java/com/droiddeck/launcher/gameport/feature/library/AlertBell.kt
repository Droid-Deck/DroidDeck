package com.droiddeck.launcher.gameport.feature.library

import com.droiddeck.launcher.R

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): feature/library/app/gameport/feature/library/AlertBell.kt

import com.droiddeck.launcher.gameport.core.designsystem.BellCard
import com.droiddeck.launcher.gameport.core.designsystem.BellLine
import com.droiddeck.launcher.gameport.core.designsystem.NotificationBell
import com.droiddeck.launcher.gameport.core.designsystem.NotificationOrange
import androidx.compose.ui.window.PopupProperties
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.Popup
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntOffset
import android.text.format.Formatter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.draw.clip
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.clickable
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DoneAll
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.droiddeck.launcher.gameport.di.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.droiddeck.launcher.gameport.core.designsystem.BackdropDialog
import com.droiddeck.launcher.gameport.core.designsystem.GlassIconButton
import com.droiddeck.launcher.gameport.core.designsystem.dialogMaxHeight
import com.droiddeck.launcher.gameport.core.designsystem.glass
import com.droiddeck.launcher.gameport.core.model.AlertDisplay
import kotlinx.coroutines.delay

/** The orange of a bell that has something to tell. */

/**
 * The bell next to the Discord button: white when there is nothing new, orange with a small shake and the number of the new ones when there is. A tap opens the list. Nothing when the player turned
 * the alerts off.
 */
@Composable
fun AlertBell(onOpenGame: (Int) -> Unit, onOpenStorage: () -> Unit, modifier: Modifier = Modifier, viewModel: AlertsViewModel = hiltViewModel()) {
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { viewModel.refreshStorage() }
    // The alerts about games can be turned off; a device that is nearly full is told anyway, it is not about a game.
    if (ui.display == AlertDisplay.OFF && ui.lowStorageBytes == null) return
    var open by remember { mutableStateOf(false) }
    val unread = ui.unread
    Box(modifier) {
        NotificationBell(count = unread, onClick = { open = true }, contentDescription = stringResource(R.string.gp_alerts_bell), size = BELL_SIZE)
        if (open) AlertsCard(ui, onClose = { open = false }, onOpenStorage = { open = false; onOpenStorage() }, onOpenGame = { id -> viewModel.onRead(id); open = false; onOpenGame(id) }, onRead = viewModel::onRead, onReadAll = viewModel::onReadAll)
    }
}

/** The card under the bell, the same one as the game page's: a line for each game, tapping it opens the game; a button marks them all as read. */
@Composable
private fun AlertsCard(ui: AlertsUi, onClose: () -> Unit, onOpenStorage: () -> Unit, onOpenGame: (Int) -> Unit, onRead: (Int) -> Unit, onReadAll: () -> Unit) {
    // The arrow stands on the straight part of the card's top edge, never on its rounded corner: so it is 32 dp from the left edge, and the card starts that much, less the bell's own half, before the bell.
    val arrow = with(LocalDensity.current) { ARROW_FROM_LEFT.toPx() }
    val shift = with(LocalDensity.current) { (ARROW_FROM_LEFT - BELL_SIZE / 2).roundToPx() }
    val gap = with(LocalDensity.current) { 6.dp.roundToPx() }
    val position = remember(gap, shift) {
        object : PopupPositionProvider {
            override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize) =
                IntOffset(anchorBounds.left - shift, anchorBounds.bottom + gap)
        }
    }
    Popup(popupPositionProvider = position, onDismissRequest = onClose, properties = PopupProperties(focusable = true)) {
        BellCard(
            title = stringResource(R.string.gp_alerts_title),
            closeLabel = stringResource(R.string.gp_alerts_close),
            arrowOffsetPx = arrow,
            arrowOnLeft = true,
            onClose = onClose,
            minWidth = 300.dp,
            maxHeight = dialogMaxHeight(),
        ) {
            val games = if (ui.display == AlertDisplay.OFF) emptyList() else ui.items
            ui.lowStorageBytes?.let { free ->
                BellLine(
                    text = stringResource(R.string.gp_alerts_low_storage, Formatter.formatFileSize(LocalContext.current, free)),
                    new = true,
                    onClick = onOpenStorage,
                    readLabel = stringResource(R.string.gp_alerts_read_all),
                    onRead = null,
                )
            }
            if (games.isEmpty() && ui.lowStorageBytes == null) {
                Text(stringResource(R.string.gp_alerts_empty), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 6.dp, horizontal = 4.dp))
            } else {
                games.forEach { item -> AlertLine(item, onOpenGame, onRead) }
                if (ui.unreadGames > 0) {
                    OutlinedButton(onClick = onReadAll, modifier = Modifier.align(Alignment.End).height(32.dp), contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp)) {
                        Icon(Icons.Filled.DoneAll, contentDescription = null, modifier = Modifier.size(16.dp))
                        Text(stringResource(R.string.gp_alerts_read_all), style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(start = 8.dp))
                    }
                }
            }
        }
    }
}

/** One line of the card: the game and why it is told, as the game page's lines are. */
@Composable
private fun AlertLine(item: AlertItem, onOpenGame: (Int) -> Unit, onRead: (Int) -> Unit) {
    val why = listOfNotNull(
        stringResource(R.string.gp_alerts_reason_wishlist).takeIf { item.wishlist },
        stringResource(R.string.gp_alerts_reason_library).takeIf { item.library },
    ).joinToString(" · ")
    BellLine(
        text = stringResource(R.string.gp_alerts_line, item.name, why),
        new = item.unread,
        onClick = { onOpenGame(item.appId) },
        readLabel = stringResource(R.string.gp_alerts_read_all),
        onRead = if (item.unread) ({ onRead(item.appId) }) else null,
    )
}

/**
 * The card of the home that tells it in words, shown when the player chose "bell and card" and it is not folded: the number of new games, and a button that folds it to the bell.
 */
@Composable
fun AlertCard(onOpenGame: (Int) -> Unit, modifier: Modifier = Modifier, viewModel: AlertsViewModel = hiltViewModel()) {
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    if (ui.display != AlertDisplay.BELL_AND_CARD || ui.folded || ui.unreadGames == 0) return
    val first = ui.items.first { it.unread }
    Row(
        modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 8.dp).glass(RoundedCornerShape(20.dp)).padding(16.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Filled.Notifications, contentDescription = null, tint = NotificationOrange, modifier = Modifier.size(26.dp))
        Text(
            if (ui.unreadGames == 1) stringResource(R.string.gp_alerts_card_one, first.name) else pluralStringResource(R.plurals.gp_alerts_card_many, ui.unreadGames, ui.unreadGames),
            style = MaterialTheme.typography.bodyMedium,
            color = Color.White,
            modifier = Modifier.weight(1f),
        )
        if (ui.unreadGames == 1) {
            OutlinedButton(onClick = { viewModel.onRead(first.appId); onOpenGame(first.appId) }) {
                Icon(Icons.Filled.OpenInNew, contentDescription = null, modifier = Modifier.size(18.dp))
                Text(stringResource(R.string.gp_alerts_view), modifier = Modifier.padding(start = 8.dp))
            }
        }
        GlassIconButton(onClick = { viewModel.onFold(true) }, modifier = Modifier.size(40.dp)) {
            Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.gp_alerts_fold))
        }
    }
}

private val BELL_SIZE = 40.dp
private val ARROW_FROM_LEFT = 32.dp
