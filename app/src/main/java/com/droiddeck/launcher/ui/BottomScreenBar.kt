package com.droiddeck.launcher.ui

import android.content.Context
import android.util.DisplayMetrics
import android.util.TypedValue
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.People
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material.icons.outlined.ViewSidebar
import androidx.compose.material.icons.outlined.Wallpaper
import androidx.compose.material.icons.outlined.CropFree
import androidx.compose.material.icons.outlined.MenuBook
import androidx.compose.material.icons.outlined.DesktopAccessDisabled
import androidx.compose.material.icons.outlined.DesktopWindows
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Keyboard
import androidx.compose.material.icons.outlined.MoreHoriz
import androidx.compose.material.icons.outlined.SportsEsports
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlin.math.ceil
import androidx.compose.ui.unit.sp
import com.droiddeck.launcher.R
import com.droiddeck.launcher.input.DeckPanel
import com.droiddeck.launcher.input.SecondScreenMode
import com.droiddeck.launcher.session.SessionService
import com.droiddeck.launcher.session.SessionState

internal class BarExtra(
    val description: String,
    val icon: Int? = null,
    val vector: ImageVector? = null,
    val active: Boolean = false,
    val tag: String? = null,
    val onClick: () -> Unit,
)

/** What the bottom screen shows: the DroidDeck menu or one of the panels, picked from the bar's dropdown. */
class ScreenPicker(
    val modes: List<SecondScreenMode>,
    val current: SecondScreenMode,
    val onPick: (SecondScreenMode) -> Unit,
    val onMenu: (() -> Unit)? = null,
    val menuShown: Boolean = false,
)

internal class BarTabs(val labels: List<String>, val selected: Int, val onSelect: (Int) -> Unit)

internal class BottomBarModel(
    val title: String?,
    val onClose: (() -> Unit)?,
    val onMenu: (() -> Unit)?,
    val onSteam: (() -> Unit)?,
    val onQam: (() -> Unit)?,
    val extras: List<BarExtra> = emptyList(),
    val menuActive: Boolean = false,
    val tabs: BarTabs? = null,
    val picker: ScreenPicker? = null,
)

@Composable
internal fun BottomScreenBar(model: BottomBarModel, modifier: Modifier = Modifier) {
    val tabs = model.tabs
    if (tabs == null) BarRow(model, modifier) else Column(modifier.fillMaxWidth().blockTouches()) {
        BarRow(model)
        Box(Modifier.fillMaxWidth().padding(start = BAR_PAD, end = BAR_PAD, bottom = 8.dp), contentAlignment = Alignment.Center) {
            TabStrip(tabs.labels, tabs.selected, tabs.onSelect, Modifier.testTag("bottom-bar-tabs"), bumpers = false)
        }
    }
}

@Composable
private fun BarRow(model: BottomBarModel, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    BoxWithConstraints(modifier.fillMaxWidth().height(BAR_HEIGHT).blockTouches()) {
        val picker = model.picker
        val onMenu = model.onMenu.takeIf { picker == null }
        val buttons = listOfNotNull(model.onClose, onMenu, model.onQam).size + model.extras.size
        val steamWidth = if (model.onSteam != null) STEAM_WIDTH + BAR_GAP else 0.dp
        val titleWidth = when {
            picker != null -> PICKER_WIDTH + BAR_GAP
            model.title != null -> MIN_TITLE + BAR_GAP
            else -> 0.dp
        }
        val needed = BAR_PAD * 2 + BUTTON * buttons + BAR_GAP * (buttons - 1).coerceAtLeast(0) + steamWidth + titleWidth
        val fits = maxWidth >= needed
        Row(
            Modifier.fillMaxSize().then(if (fits) Modifier else Modifier.horizontalScroll(rememberScrollState()))
                .padding(horizontal = BAR_PAD, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(BAR_GAP),
        ) {
            model.onClose?.let {
                BarButton(stringResource(R.string.common_close), Modifier.testTag("bottom-bar-close"), vector = Icons.Outlined.Close, onClick = it)
            }
            if (picker != null) Box(if (fits) Modifier.weight(1f) else Modifier) {
                ScreenPickerChip(picker, Modifier.testTag("bottom-bar-screen"))
            } else if (model.title != null) Text(
                model.title, fontSize = 14.sp, fontWeight = FontWeight.Bold, color = colors.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = (if (fits) Modifier.weight(1f) else Modifier).padding(start = 4.dp),
            ) else if (fits) Spacer(Modifier.weight(1f))
            model.extras.forEach { extra ->
                BarButton(extra.description, extra.tag?.let { Modifier.testTag(it) } ?: Modifier, icon = extra.icon, vector = extra.vector,
                    active = extra.active, onClick = extra.onClick)
            }
            BarActions(onMenu, model.menuActive, model.onSteam, model.onQam)
        }
    }
}

@Composable
internal fun BarActions(
    onMenu: (() -> Unit)?,
    menuActive: Boolean,
    onSteam: (() -> Unit)?,
    onQam: (() -> Unit)?,
    menuModifier: Modifier = Modifier,
    steamModifier: Modifier = Modifier,
    qamModifier: Modifier = Modifier,
    qamInteraction: MutableInteractionSource? = null,
    onQamConfirm: (() -> Unit)? = null,
    showShortcuts: Boolean = false,
) {
    onMenu?.let {
        BarButton(stringResource(R.string.touch_droiddeck_menu), menuModifier.testTag("bottom-bar-menu"), icon = R.drawable.ic_stat_session,
            active = menuActive, onClick = it)
    }
    onSteam?.let {
        BarButton(stringResource(R.string.drawer_steam_menu), steamModifier.testTag("bottom-bar-steam"), label = "STEAM",
            shortcut = if (showShortcuts) "⧉" else null, onClick = it)
    }
    onQam?.let {
        BarButton(stringResource(R.string.drawer_open_qam), qamModifier.testTag("bottom-bar-qam"), vector = Icons.Outlined.MoreHoriz,
            shortcut = if (showShortcuts) "☰" else null,
            interactionSource = qamInteraction ?: remember { MutableInteractionSource() }, onConfirm = onQamConfirm, onClick = it)
    }
}

@Composable
internal fun BarButton(
    description: String,
    modifier: Modifier = Modifier,
    icon: Int? = null,
    vector: ImageVector? = null,
    label: String? = null,
    active: Boolean = false,
    danger: Boolean = false,
    shortcut: String? = null,
    interactionSource: MutableInteractionSource = remember { MutableInteractionSource() },
    onConfirm: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    val hot = interactionSource.collectIsFocusedAsState().value || interactionSource.collectIsHoveredAsState().value
    val shape = RoundedCornerShape(22.dp)
    val accent = if (danger) colors.error else pal.signal
    val tint = when {
        active -> pal.onSignal
        hot || danger -> accent
        else -> colors.onBackground
    }
    val fill = when {
        active -> pal.signal
        hot -> accent.copy(alpha = 0.14f)
        else -> Color.Transparent
    }
    val sized = if (label != null) Modifier.height(44.dp).widthIn(min = 44.dp) else Modifier.size(44.dp)
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier.then(sized).semantics { contentDescription = description }
            .clip(shape).background(fill)
            .glideBorder(hot, shape, accent, if (active) pal.signal else if (danger) colors.error.copy(alpha = 0.6f) else pal.line)
            .hoverable(interactionSource)
            .clickable(role = Role.Button, interactionSource = interactionSource, indication = LocalIndication.current, onClick = onClick)
            .controllerConfirm(onClick = onConfirm ?: onClick),
    ) {
        when {
            label != null -> Text(label, fontSize = 13.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp, color = tint,
                maxLines = 1, modifier = Modifier.padding(horizontal = 14.dp))
            icon != null -> Icon(painterResource(icon), contentDescription = null, tint = tint, modifier = Modifier.size(20.dp))
            vector != null -> Icon(vector, contentDescription = null, tint = tint, modifier = Modifier.size(20.dp))
        }
        if (shortcut != null) Text(
            shortcut, fontSize = 8.sp, lineHeight = 9.sp, color = colors.onSurfaceVariant,
            modifier = Modifier.align(Alignment.BottomEnd).padding(end = 8.dp, bottom = 6.dp),
        )
    }
}

internal val SecondScreenMode.icon: ImageVector get() = when (this) {
    SecondScreenMode.NONE -> Icons.Outlined.DesktopAccessDisabled
    SecondScreenMode.MENU -> Icons.Outlined.MoreHoriz
    SecondScreenMode.KEYBOARD_TRACKPAD -> Icons.Outlined.Keyboard
    SecondScreenMode.TERMINAL -> Icons.Outlined.Terminal
    SecondScreenMode.DECK_CONTROLS -> Icons.Outlined.SportsEsports
    SecondScreenMode.CUSTOM_CONTROLS -> Icons.Outlined.Tune
    SecondScreenMode.IN_GAME_STATS -> Icons.Filled.Speed
    SecondScreenMode.DOWNLOADS -> Icons.Filled.Download
    SecondScreenMode.SCREENSHOTS -> Icons.Filled.Image
    SecondScreenMode.CHAT_VOICE -> Icons.Filled.People
    SecondScreenMode.GUIDES -> Icons.Outlined.MenuBook
    SecondScreenMode.MIRROR -> Icons.Outlined.CropFree
    SecondScreenMode.STEAM_QAM -> Icons.Outlined.ViewSidebar
    SecondScreenMode.ART -> Icons.Outlined.Wallpaper
    SecondScreenMode.DESKTOP -> Icons.Outlined.DesktopWindows
}

@Composable
internal fun ScreenPickerChip(picker: ScreenPicker, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    var open by remember { mutableStateOf(false) }
    val source = remember { MutableInteractionSource() }
    val hot = source.collectIsFocusedAsState().value || source.collectIsHoveredAsState().value
    val shape = RoundedCornerShape(22.dp)
    val label = if (picker.menuShown) stringResource(R.string.touch_droiddeck_menu) else stringResource(picker.current.label)
    val description = stringResource(R.string.screen_picker_description, label)
    val toggle = { open = !open }
    Box(modifier) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.height(44.dp).widthIn(max = PICKER_MAX_WIDTH)
                .semantics { contentDescription = description }
                .clip(shape).background(if (hot || open) pal.signal.copy(alpha = 0.14f) else colors.surfaceVariant)
                .glideBorder(hot || open, shape, pal.signal, pal.line2)
                .hoverable(source)
                .clickable(role = Role.Button, interactionSource = source, indication = LocalIndication.current, onClick = toggle)
                .controllerConfirm(onClick = toggle)
                .padding(start = 14.dp, end = 10.dp),
        ) {
            if (picker.menuShown) Icon(painterResource(R.drawable.ic_stat_session), contentDescription = null, tint = colors.onBackground,
                modifier = Modifier.size(18.dp))
            else Icon(picker.current.icon, contentDescription = null, tint = colors.onBackground, modifier = Modifier.size(18.dp))
            Text(label, fontSize = 14.sp, fontWeight = FontWeight.Bold, color = colors.onBackground, maxLines = 1,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            Icon(if (open) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, contentDescription = null,
                tint = colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
        }
        ScreenPickerMenu(picker, open) { open = false }
    }
}

/** On a panel, focus starts on the menu entry; from the menu (or with no menu entry), on the panel in use. */
internal fun ScreenPicker.focusTarget(): SecondScreenMode? =
    if (onMenu != null && !menuShown) null else current.takeIf { it in modes } ?: modes.firstOrNull()

@Composable
private fun ScreenPickerMenu(picker: ScreenPicker, open: Boolean, dismiss: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    val target = picker.focusTarget()
    AnchoredMenu(open, dismiss, compact = true, minWidth = 240.dp) { first ->
        picker.onMenu?.let { menu ->
            MenuItem(
                stringResource(R.string.touch_droiddeck_menu), checked = picker.menuShown,
                leading = { Icon(painterResource(R.drawable.ic_stat_session), contentDescription = null, tint = colors.onBackground, modifier = Modifier.size(18.dp)) },
                focusRequester = first.takeIf { target == null }, modifier = Modifier.testTag("screen-picker-menu"),
            ) { dismiss(); menu() }
        }
        picker.modes.forEach { mode ->
            val current = mode == picker.current
            MenuItem(
                stringResource(mode.label), checked = current && !picker.menuShown,
                leading = { Icon(mode.icon, contentDescription = null, tint = colors.onBackground, modifier = Modifier.size(18.dp)) },
                focusRequester = first.takeIf { mode == target }, modifier = Modifier.testTag("screen-picker:${mode.id}"),
            ) { dismiss(); picker.onPick(mode) }
        }
    }
}

internal val BAR_HEIGHT = 64.dp

internal fun deckDockMinHeight(metrics: DisplayMetrics): Int {
    // Keep 120dp of input beyond the bar, tab padding, and one line of tab text.
    val tabText = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 22f, metrics)
    return ceil((BAR_HEIGHT.value + 38f + 120f) * metrics.density + tabText).toInt()
}

private val BAR_PAD = 12.dp
private val BAR_GAP = 8.dp
private val BUTTON = 44.dp
private val STEAM_WIDTH = 80.dp
private val MIN_TITLE = 72.dp
private val PICKER_WIDTH = 180.dp
private val PICKER_MAX_WIDTH = 240.dp

internal fun sessionBarModel(
    title: String?,
    onClose: (() -> Unit)?,
    onMenu: (() -> Unit)?,
    onSteam: () -> Unit,
    onQam: () -> Unit,
    extras: List<BarExtra> = emptyList(),
    tabs: BarTabs? = null,
    picker: ScreenPicker? = null,
): BottomBarModel {
    val steam = SessionState.mode == SessionService.MODE_STEAM
    return BottomBarModel(title, onClose, onMenu, onSteam.takeIf { steam }, onQam.takeIf { steam }, extras, tabs = tabs, picker = picker)
}

internal fun deckPanelTabs(context: Context, selected: DeckPanel, onSelect: (DeckPanel) -> Unit) =
    BarTabs(DeckPanel.entries.map { context.getString(it.label) }, selected.ordinal) { onSelect(DeckPanel.entries[it]) }

internal fun padKeysView(
    context: Context, steam: Boolean, onMenu: () -> Unit, onSteam: () -> Unit, onQam: () -> Unit,
    onClose: () -> Unit, keyboard: () -> (() -> Unit)?,
): ComposeView = ComposeView(context).apply {
    setContent { DroidDeckTheme { PadKeys(steam, onMenu, onSteam, onQam, onClose, keyboard()) } }
}

@Composable
internal fun PadKeys(
    steam: Boolean, onMenu: () -> Unit, onSteam: () -> Unit, onQam: () -> Unit,
    onClose: () -> Unit, onKeyboard: (() -> Unit)? = null,
) {
    Row(
        Modifier.fillMaxWidth().blockTouches().horizontalScroll(rememberScrollState())
            .padding(horizontal = BAR_PAD, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(BAR_GAP, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BarButton(stringResource(R.string.common_close), Modifier.testTag("inline-dock-close"),
            vector = Icons.Outlined.Close, onClick = onClose)
        if (steam) BarActions(null, false, onSteam, null)
        onKeyboard?.let {
            BarButton(stringResource(R.string.second_show_keyboard), Modifier.testTag("unfolded-keyboard"),
                icon = R.drawable.ic_bottom_keyboard, onClick = it)
        }
        BarActions(onMenu, false, null, null)
        if (steam) BarActions(null, false, null, onQam)
    }
}

internal fun bottomScreenBarView(context: Context, model: () -> BottomBarModel): ComposeView = ComposeView(context).apply {
    setContent { DroidDeckTheme { BottomScreenBar(model()) } }
}

internal fun inlineDockActionsView(context: Context, onClose: () -> Unit, onMenu: () -> Unit): ComposeView =
    ComposeView(context).apply {
        setContent {
            DroidDeckTheme {
                Row(Modifier.blockTouches(), horizontalArrangement = Arrangement.spacedBy(BAR_GAP),
                    verticalAlignment = Alignment.CenterVertically) {
                    BarButton(stringResource(R.string.common_close), Modifier.testTag("inline-dock-close"),
                        vector = Icons.Outlined.Close, onClick = onClose)
                    BarActions(onMenu, false, null, null)
                }
            }
        }
    }
