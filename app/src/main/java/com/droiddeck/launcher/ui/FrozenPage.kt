package com.droiddeck.launcher.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Save
import androidx.compose.material.icons.outlined.Restore
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.droiddeck.launcher.R
import kotlin.math.roundToInt

/** A session saved to storage, as the Frozen tab lists it. */
data class FrozenEntry(
    val id: String, val name: String, val savedAt: Long, val bytes: Long, val picture: ImageBitmap?,
    val gameId: String? = null, val held: Boolean = false, val auto: Boolean = false,
)

/** The frozen sessions: each with its last picture, when it was frozen and what it takes, to thaw or discard. */
@Composable
internal fun FrozenTabPage(s: FrontEndState, a: FrontEndActions, modifier: Modifier) {
    val context = LocalContext.current
    var shattering by remember { mutableStateOf<String?>(null) }
    val actions by rememberUpdatedState(a)
    // a discard confirmed while its row still breaks up is done when the page goes (another tab), not dropped
    DisposableEffect(Unit) { onDispose { shattering?.let { actions.onDiscardSlot(it) } } }
    var settings by remember { mutableStateOf(false) }
    val host = rememberMenuHost()
    Column(modifier.verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
        PageHeader(stringResource(R.string.frozen_session)) {
            Spacer(Modifier.weight(1f))
            HeaderAction(Icons.Outlined.Settings, stringResource(R.string.drawer_page_settings), selected = settings, size = 36.dp, tag = "frozen-settings") {
                settings = !settings
            }
        }
        if (settings) SettingsGroup(stringResource(R.string.drawer_page_settings)) {
            ToggleRow(host, "session-snapshots", stringResource(R.string.session_snapshots),
                stringResource(R.string.session_snapshots_hint), s.sessionSnapshots, onChange = a.onSessionSnapshots)
        }
        val sessions = s.frozenSessions
        if (sessions.isEmpty()) {
            Text(stringResource(R.string.frozen_empty), fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            return@Column
        }
        Text(
            stringResource(R.string.frozen_build_warning), fontSize = 14.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(bottom = 12.dp),
        )
        val total = android.text.format.Formatter.formatShortFileSize(context, sessions.sumOf { it.bytes })
        SettingsGroup(stringResource(R.string.frozen_session), detail = total) {
            sessions.forEachIndexed { index, entry ->
                key(entry.id) {
                    FrozenRow(
                        entry, divider = index > 0, thawEnabled = !s.sessionRunning && !s.busy && shattering == null,
                        discardEnabled = shattering == null && !entry.held, busyHint = s.sessionRunning,
                        shattering = shattering == entry.id,
                        onThaw = { a.onThawSlot(entry.id) }, onDiscard = { shattering = entry.id },
                        onShattered = { shattering = null; a.onDiscardSlot(entry.id) },
                    )
                }
            }
        }
    }
}

/**
 * One frozen session. [shattering] breaks its ice off and drops the picture, then folds the row away and calls
 * [onShattered].
 */
@Composable
private fun FrozenRow(
    entry: FrozenEntry, divider: Boolean, thawEnabled: Boolean, discardEnabled: Boolean, busyHint: Boolean, shattering: Boolean,
    onThaw: () -> Unit, onDiscard: () -> Unit, onShattered: () -> Unit,
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val tileShape = RoundedCornerShape(10.dp)
    val shatter = remember { Animatable(0f) }
    val fold = remember { Animatable(1f) }
    val done by rememberUpdatedState(onShattered)
    // Manual saves require a second tap to discard.
    var armed by remember { mutableStateOf(false) }
    LaunchedEffect(armed) {
        if (!armed) return@LaunchedEffect
        kotlinx.coroutines.delay(3_000)
        armed = false
    }
    LaunchedEffect(shattering) {
        if (!shattering) return@LaunchedEffect
        if (Motion.scale == 0f) {
            done()
            return@LaunchedEffect
        }
        shatter.animateTo(1f, Motion.tw(700, easing = FastOutLinearInEasing))
        fold.animateTo(0f, Motion.tw(300, easing = FastOutSlowInEasing))
        done()
    }
    DisposableEffect(entry.id) { onDispose { FrozenHandoff.tiles.remove(entry.id) } }
    val hidden = FrozenHandoff.inFlight == entry.id || FrozenHandoff.landing?.slot == entry.id
    Column(
        Modifier
            .layout { measurable, constraints ->
                val placeable = measurable.measure(constraints)
                val height = (placeable.height * fold.value).roundToInt()
                layout(placeable.width, height) { placeable.place(0, 0) }
            }
            .graphicsLayer { alpha = fold.value; clip = true },
    ) {
        if (divider) Box(Modifier.fillMaxWidth().padding(horizontal = 12.dp).size(1.dp).background(LocalPalette.current.line))
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            // a narrow pane puts the buttons under the picture and the title, which keep the width
            val stacked = maxWidth < 520.dp
            val picture: @Composable () -> Unit = {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier.width(if (stacked) 120.dp else 144.dp).aspectRatio(16f / 9f)
                        .onGloballyPositioned { FrozenHandoff.tiles[entry.id] = it.boundsInRoot() },
                ) {
                    // the picture breaks up and drops while its ice goes; nothing of the tile stays behind it
                    Box(
                        Modifier.matchParentSize()
                            .graphicsLayer {
                                val gone = ((shatter.value - 0.3f) / 0.7f).coerceIn(0f, 1f)
                                alpha = if (hidden) 0f else 1f - gone
                                translationY = shatter.value * shatter.value * 26.dp.toPx()
                                rotationZ = shatter.value * 4f
                                val k = 1f - 0.06f * shatter.value
                                scaleX = k
                                scaleY = k
                                shape = tileShape
                                clip = true
                            }
                            .background(Brush.linearGradient(listOf(IceDeep.copy(alpha = 0.5f), Color(0xFF10202C)))),
                    ) {
                        if (entry.picture != null) FrozenPicture(entry.picture, Modifier.matchParentSize(), shatter = shatter.value)
                        else Icon(Icons.Outlined.Save, contentDescription = null, tint = Ice, modifier = Modifier.size(28.dp).align(Alignment.Center))
                    }
                }
            }
            val info: @Composable (Modifier) -> Unit = { infoModifier ->
                Column(infoModifier) {
                    if (entry.auto) Text(
                        stringResource(R.string.frozen_hibernated), fontSize = 12.sp, fontWeight = FontWeight.Medium,
                        color = colors.primary, modifier = Modifier.testTag("hibernated-${entry.id}"),
                    )
                    Text(entry.name, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = colors.onBackground, maxLines = if (stacked) 2 else 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        stringResource(
                            R.string.frozen_detail,
                            android.text.format.DateUtils.getRelativeTimeSpanString(entry.savedAt, System.currentTimeMillis(), android.text.format.DateUtils.MINUTE_IN_MILLIS).toString(),
                            android.text.format.Formatter.formatShortFileSize(context, entry.bytes),
                        ),
                        fontSize = 13.sp, color = colors.onSurfaceVariant, modifier = Modifier.padding(top = 2.dp),
                    )
                    if (busyHint) Text(stringResource(R.string.frozen_busy), fontSize = 12.sp, color = AttentionAmber, modifier = Modifier.padding(top = 4.dp))
                }
            }
            val buttons: @Composable () -> Unit = {
                PrimaryButton(stringResource(R.string.frozen_thaw), enabled = thawEnabled, main = true, compact = true,
                    icon = Icons.Outlined.Restore, modifier = Modifier.testTag("thaw-${entry.id}"), onClick = onThaw)
                SecondaryButton(
                    if (armed) stringResource(R.string.frozen_discard) + " " + android.text.format.Formatter.formatShortFileSize(context, entry.bytes)
                    else stringResource(R.string.frozen_discard),
                    enabled = discardEnabled && !hidden, compact = true, modifier = Modifier.testTag("discard-${entry.id}"),
                    onClick = { if (entry.auto || armed) { armed = false; onDiscard() } else armed = true },
                )
            }
            if (stacked) {
                Column(
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.fillMaxWidth().padding(12.dp).testTag("frozen-${entry.id}"),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        picture()
                        info(Modifier.weight(1f))
                    }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
                        modifier = Modifier.fillMaxWidth(),
                    ) { buttons() }
                }
            } else {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    modifier = Modifier.fillMaxWidth().padding(12.dp).testTag("frozen-${entry.id}"),
                ) {
                    picture()
                    info(Modifier.weight(1f))
                    buttons()
                }
            }
        }
    }
}
