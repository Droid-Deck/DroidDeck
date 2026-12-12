package com.droiddeck.launcher.ui

import android.content.res.Configuration
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material3.Icon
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val TAB_MENU_BELOW = 600.dp
private val TAB_MIN_WIDTH = 96.dp

/** Whether [count] tabs in [width] become a [TabMenu]: on a narrow page, when they would not fit side by side. */
internal fun tabsAsMenu(width: Dp, count: Int): Boolean =
    count > 2 && width < TAB_MENU_BELOW && width / count < TAB_MIN_WIDTH

@Composable
internal fun sourceTabsAsMenu(width: Dp, count: Int): Boolean {
    val orientation = LocalConfiguration.current.orientation
    val automatic = count > 1 && (orientation == Configuration.ORIENTATION_PORTRAIT ||
        (width < TAB_MENU_BELOW && width / count < TAB_MIN_WIDTH))
    return rememberLauncherTabLayout().usesDropdown(count, orientation, automatic)
}

private class TabSwap(var menu: Boolean) {
    var held = false
}

@Composable
internal fun KeepTabFocus(menu: Boolean, within: () -> Boolean, target: () -> FocusRequester?) {
    val inputMode = LocalInputModeManager.current
    val swap = remember { TabSwap(menu) }
    if (swap.menu != menu) {
        swap.menu = menu
        swap.held = within()
    }
    LaunchedEffect(menu) {
        if (!swap.held) return@LaunchedEffect
        swap.held = false
        if (inputMode.inputMode == InputMode.Keyboard) holdFocus(within, target)
    }
}

/**
 * Tabs as one chip naming the shown tab, which opens the list of them, as the second screen's
 * picker does. Each of [focus] lands on the chip, so callers that focus a tab still reach it.
 */
@Composable
internal fun TabMenu(
    labels: List<String>, selected: Int, onPick: (Int) -> Unit,
    modifier: Modifier = Modifier, focus: List<FocusRequester>? = null,
    chipModifier: Modifier = Modifier, descriptions: List<String>? = null,
    leading: (@Composable (index: Int, inList: Boolean) -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    var open by remember { mutableStateOf(false) }
    val source = remember { MutableInteractionSource() }
    val hot = source.collectIsFocusedAsState().value || source.collectIsHoveredAsState().value
    val shape = RoundedCornerShape(22.dp)
    val label = labels.getOrNull(selected).orEmpty()
    val description = descriptions?.getOrNull(selected) ?: label
    val toggle = { open = !open }
    Box(modifier) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = focus.orEmpty().fold(chipModifier.height(44.dp)) { m, r -> m.focusRequester(r) }
                .testTag("tab-menu")
                .semantics { contentDescription = description }
                .clip(shape).background(if (hot || open) pal.signal.copy(alpha = 0.14f) else colors.surfaceVariant)
                .glideBorder(hot || open, shape, pal.signal, pal.line2)
                .hoverable(source)
                .clickable(role = Role.Button, interactionSource = source, indication = LocalIndication.current, onClick = toggle)
                .controllerConfirm(onClick = toggle)
                .padding(start = 14.dp, end = 10.dp),
        ) {
            if (selected in labels.indices) androidx.compose.runtime.CompositionLocalProvider(androidx.compose.material3.LocalContentColor provides colors.onBackground) {
                leading?.invoke(selected, false)
            }
            Text(label, fontSize = 14.sp, fontWeight = FontWeight.Bold, color = colors.onBackground, maxLines = 1,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            Icon(if (open) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, contentDescription = null,
                tint = colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
        }
        AnchoredMenu(open, { open = false }, compact = true, minWidth = 200.dp) { first ->
            labels.forEachIndexed { i, item ->
                MenuItem(
                    item, checked = i == selected,
                    leading = leading?.let { { it(i, true) } },
                    focusRequester = first.takeIf { i == selected || (i == 0 && selected !in labels.indices) },
                    modifier = Modifier.testTag("tab-menu:$i")
                        .then(descriptions?.getOrNull(i)?.let { d -> Modifier.semantics { contentDescription = d } } ?: Modifier),
                ) { open = false; onPick(i) }
            }
        }
    }
}
