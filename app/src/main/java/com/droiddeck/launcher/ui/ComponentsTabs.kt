package com.droiddeck.launcher.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.droiddeck.launcher.R

const val COMP_OVERVIEW_TAB = "overview"
const val COMP_GAMES_TAB = "games"

internal val PAGE_TABS = listOf(COMP_OVERVIEW_TAB, GPU_TAB, PROTON_TAB, COMP_GAMES_TAB)

internal fun pageTab(comp: String): String = when (comp) {
    in PAGE_TABS -> comp
    in com.droiddeck.launcher.session.ComponentsManager.COMPONENTS, in COMPONENT_LINES -> PROTON_TAB
    else -> COMP_OVERVIEW_TAB
}

internal fun layerStep(current: String, by: Int): String {
    val i = PAGE_TABS.indexOf(pageTab(current))
    return PAGE_TABS[((i + by) % PAGE_TABS.size + PAGE_TABS.size) % PAGE_TABS.size]
}

private val CARD_SHAPE = RoundedCornerShape(16.dp)

private val PAGE_TAB_LABELS = mapOf(
    COMP_OVERVIEW_TAB to R.string.setup_tab_overview, GPU_TAB to R.string.mode_drivers,
    PROTON_TAB to R.string.comp_proton, COMP_GAMES_TAB to R.string.content_games,
)

/** The pill tab row of Components; [tabs], [labels] and [step] let another page (NPU) use the same row. */
@Composable
internal fun PageTabs(
    selected: String, focus: Map<String, FocusRequester>, fill: Boolean, modifier: Modifier = Modifier,
    tabs: List<String> = PAGE_TABS, labels: Map<String, Int> = PAGE_TAB_LABELS, step: (String, Int) -> String = ::layerStep,
    onPick: (String) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    val shape = RoundedCornerShape(99.dp)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = modifier) {
        if (!fill) BumperKey("LB", stringResource(R.string.widgets_prev_tab)) { onPick(step(selected, -1)) }
        Row(
            Modifier.then(if (fill) Modifier.weight(1f) else Modifier).clip(shape).background(colors.surface).border(1.dp, pal.line, shape)
                .selectableGroup().padding(3.dp),
        ) {
            for ((i, t) in tabs.withIndex()) {
                val on = t == selected
                val src = remember { MutableInteractionSource() }
                val hot = rememberHot(src)
                val pick = { onPick(t) }
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier.then(if (fill) Modifier.weight(1f) else Modifier).heightIn(min = 40.dp)
                        .testTag("tab-$i").focusRequester(focus.getValue(t)).clip(shape)
                        .background(if (on) pal.signal.copy(alpha = 0.16f) else if (hot) pal.signal.copy(alpha = 0.10f) else Color.Transparent)
                        .glideBorder(hot, shape, pal.signal, if (on) pal.signal else Color.Transparent)
                        .hoverable(src).selectable(selected = on, interactionSource = src, indication = null, role = Role.Tab, onClick = pick)
                        .controllerConfirm(onClick = pick)
                        .padding(horizontal = if (fill) 4.dp else 18.dp),
                ) {
                    Text(
                        stringResource(labels.getValue(t)), fontSize = 14.sp, maxLines = 1,
                        fontWeight = if (on) FontWeight.Bold else FontWeight.SemiBold,
                        color = if (on) pal.signal else if (hot) colors.onBackground else colors.onSurfaceVariant,
                    )
                }
            }
        }
        if (!fill) BumperKey("RB", stringResource(R.string.widgets_next_tab)) { onPick(step(selected, 1)) }
    }
}

@Composable
internal fun TagPill(text: String, color: Color) {
    Text(
        text.uppercase(), fontSize = 10.5.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.6.sp, color = color, maxLines = 1,
        modifier = Modifier.clip(RoundedCornerShape(99.dp)).background(color.copy(alpha = 0.16f)).padding(horizontal = 8.dp, vertical = 3.dp),
    )
}

@Composable
internal fun ModePill(mode: String?) {
    when (mode) {
        null -> Unit
        com.droiddeck.launcher.session.ComponentUpdates.AUTO -> TagPill(stringResource(R.string.common_auto), LocalPalette.current.signal)
        else -> TagPill(stringResource(R.string.drivers_manual), MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun SectionLabel(text: String, modifier: Modifier = Modifier, trailing: String? = null) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, bottom = 6.dp)) {
        Text(
            text.uppercase(), fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.2.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, modifier = Modifier.weight(1f),
        )
        if (trailing != null) Text(trailing, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
    }
}

/** A rounded card; clickable when [onClick] is set. */
@Composable
internal fun TabCard(
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    val src = remember { MutableInteractionSource() }
    val hot = rememberHot(src)
    Column(
        modifier.fillMaxWidth().clip(CARD_SHAPE)
            .background(if (selected) pal.signal.copy(alpha = 0.08f) else colors.surface)
            .then(if (hot) Modifier.background(pal.signal.copy(alpha = 0.10f)) else Modifier)
            .glideBorder(hot, CARD_SHAPE, pal.signal, if (selected) pal.signal.copy(alpha = 0.8f) else pal.line)
            .then(
                if (onClick != null) Modifier.hoverable(src)
                    .clickable(interactionSource = src, indication = null, role = Role.Button, onClick = onClick)
                    .confirmAfterChildren(onClick)
                else Modifier,
            ),
        content = content,
    )
}

// A card holds its own buttons and rows, which take A first; controllerConfirm is a preview handler and would take it from them.
private fun Modifier.confirmAfterChildren(onClick: () -> Unit): Modifier = onKeyEvent { event ->
    val key = event.nativeKeyEvent
    if (key.keyCode != android.view.KeyEvent.KEYCODE_BUTTON_A) return@onKeyEvent false
    if (key.action == android.view.KeyEvent.ACTION_DOWN && key.repeatCount == 0) onClick()
    true
}

@Composable
internal fun Chevron() {
    Icon(
        Icons.AutoMirrored.Outlined.KeyboardArrowRight, contentDescription = null,
        tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(22.dp),
    )
}

/** Title and detail on two lines, with optional trailing content and a chevron when it opens something. */
@Composable
internal fun TwoLine(
    title: String, detail: String?, modifier: Modifier = Modifier, titleSize: Int = 15, chevron: Boolean = true,
    trailing: @Composable RowScope.() -> Unit = {},
) {
    val colors = MaterialTheme.colorScheme
    Row(
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
        modifier = modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = 16.dp, end = if (chevron) 10.dp else 16.dp, top = 10.dp, bottom = 10.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = titleSize.sp, fontWeight = FontWeight.Bold, color = colors.onBackground, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (!detail.isNullOrEmpty()) Text(detail, fontSize = 12.5.sp, color = colors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        trailing()
        if (chevron) Chevron()
    }
}

/** One component of a Proton: name, what is in use, its update mode. */
@Composable
internal fun ComponentLine(
    label: String, value: String, mode: String?, swapped: Boolean, modifier: Modifier = Modifier, divider: Boolean = true, onClick: (() -> Unit)?,
) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    val src = remember { MutableInteractionSource() }
    val hot = rememberHot(src)
    val shape = RoundedCornerShape(12.dp)
    Column(modifier.fillMaxWidth()) {
        if (divider) Box(Modifier.padding(horizontal = 16.dp).fillMaxWidth().height(1.dp).background(pal.line))
        Row(
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 4.dp).clip(shape)
                .then(if (hot) Modifier.background(pal.signal.copy(alpha = 0.12f)) else Modifier)
                .glideBorder(hot, shape, pal.signal, Color.Transparent)
                .then(
                    if (onClick != null) Modifier.hoverable(src)
                        .clickable(interactionSource = src, indication = null, role = Role.Button, onClick = onClick)
                        .controllerConfirm(onClick = onClick)
                    else Modifier,
                )
                .padding(start = 12.dp, end = 6.dp),
        ) {
            if (swapped) Box(Modifier.size(7.dp).clip(CircleShape).background(pal.signal))
            Text(label, fontSize = 14.5.sp, fontWeight = FontWeight.Bold, color = colors.onBackground, maxLines = 1)
            Box(Modifier.weight(1f, fill = true))
            ModePill(mode)
            Text(value, fontSize = 12.5.sp, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 170.dp))
            if (onClick != null) Chevron() else Box(Modifier.width(4.dp))
        }
    }
}

/** Small rounded label for a per-game setting. */
@Composable
internal fun SettingChip(text: String) {
    val colors = MaterialTheme.colorScheme
    Text(
        text, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = colors.onBackground, maxLines = 1, overflow = TextOverflow.Ellipsis,
        modifier = Modifier.clip(RoundedCornerShape(99.dp)).background(colors.surfaceVariant).padding(horizontal = 10.dp, vertical = 5.dp),
    )
}

/** A dashed-looking outline button, used for "add" actions. */
@Composable
internal fun AddButton(text: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val pal = LocalPalette.current
    val src = remember { MutableInteractionSource() }
    val hot = rememberHot(src)
    val shape = RoundedCornerShape(99.dp)
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier.fillMaxWidth().heightIn(min = 46.dp).clip(shape)
            .then(if (hot) Modifier.background(pal.signal.copy(alpha = 0.12f)) else Modifier)
            .glideBorder(hot, shape, pal.signal, pal.line2)
            .hoverable(src).clickable(interactionSource = src, indication = null, role = Role.Button, onClick = onClick)
            .controllerConfirm(onClick = onClick),
    ) { Text("+  $text", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = pal.signal) }
}

@Composable
internal fun Modifier.pressable(shape: androidx.compose.ui.graphics.Shape, onClick: () -> Unit): Modifier {
    val pal = LocalPalette.current
    val src = remember { MutableInteractionSource() }
    val hot = rememberHot(src)
    return this.clip(shape)
        .then(if (hot) Modifier.background(pal.signal.copy(alpha = 0.10f)) else Modifier)
        .glideBorder(hot, shape, pal.signal, Color.Transparent)
        .hoverable(src).clickable(interactionSource = src, indication = null, role = Role.Button, onClick = onClick)
        .controllerConfirm(onClick = onClick)
}
