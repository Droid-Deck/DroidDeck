package com.droiddeck.launcher.ui

import androidx.compose.ui.platform.testTag
import com.droiddeck.launcher.R
import com.droiddeck.launcher.core.GameEnvironment
import androidx.compose.ui.res.stringResource
import android.view.KeyEvent
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.size
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.node.currentValueOf
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.text.style.TextAlign
import kotlin.math.roundToInt
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.droiddeck.launcher.ui.GlidePopup as Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties


private val RowShape = RoundedCornerShape(12.dp)
private val GroupShape = RoundedCornerShape(14.dp)

internal object HeldKeys {
    @Volatile var confirm = false
}

internal fun Modifier.controllerConfirm(enabled: Boolean = true, onClick: () -> Unit): Modifier = onPreviewKeyEvent { event ->
    val keyEvent = event.nativeKeyEvent
    if (keyEvent.keyCode != KeyEvent.KEYCODE_BUTTON_A) {
        false
    } else {
        if (enabled && keyEvent.action == KeyEvent.ACTION_DOWN && keyEvent.repeatCount == 0) onClick()
        true
    }
}

internal fun Modifier.controllerBack(onBack: () -> Unit): Modifier = onPreviewKeyEvent { event ->
    val keyEvent = event.nativeKeyEvent
    if (keyEvent.keyCode != KeyEvent.KEYCODE_BUTTON_B && keyEvent.keyCode != KeyEvent.KEYCODE_BACK) {
        false
    } else {
        if (keyEvent.action == KeyEvent.ACTION_DOWN && keyEvent.repeatCount == 0) onBack()
        true
    }
}

internal fun Modifier.blockTouches(): Modifier = pointerInput(Unit) { detectTapGestures { } }

internal fun Modifier.tapOutside(onTap: () -> Unit): Modifier =
    pointerInput(onTap) { detectTapGestures(onTap = { onTap() }) }

internal fun Modifier.bumpers(onPrevious: () -> Unit, onNext: () -> Unit): Modifier = this then BumpersElement(onPrevious, onNext)

private data class BumpersElement(val onPrevious: () -> Unit, val onNext: () -> Unit) :
    androidx.compose.ui.node.ModifierNodeElement<BumpersNode>() {
    override fun create() = BumpersNode(onPrevious, onNext)
    override fun update(node: BumpersNode) {
        node.onPrevious = onPrevious
        node.onNext = onNext
    }
}

internal class BumpersNode(var onPrevious: () -> Unit, var onNext: () -> Unit) :
    Modifier.Node(), androidx.compose.ui.input.key.KeyInputModifierNode, androidx.compose.ui.node.CompositionLocalConsumerModifierNode {
    override fun onAttach() { PageBumpers.attached += this }
    override fun onDetach() { PageBumpers.attached -= this }
    override fun onPreKeyEvent(event: androidx.compose.ui.input.key.KeyEvent): Boolean = PageBumpers.handle(event.nativeKeyEvent, this)
    override fun onKeyEvent(event: androidx.compose.ui.input.key.KeyEvent): Boolean = false

    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    fun step(previous: Boolean) {
        releaseFocusedTextField(currentValueOf(androidx.compose.ui.platform.LocalView))
        OpenMenus.leaveAll(withPage = false)
        if (previous) onPrevious() else onNext()
        // Android keeps touch mode through gamepad buttons, and the pages move the focus only outside it.
        val input = currentValueOf(LocalInputModeManager)
        if (input.inputMode != InputMode.Keyboard) input.requestInputMode(InputMode.Keyboard)
    }
}

internal object PageBumpers {
    val attached = ArrayList<BumpersNode>()

    fun handle(event: KeyEvent, node: BumpersNode? = attached.lastOrNull()): Boolean {
        val previous = event.keyCode == KeyEvent.KEYCODE_BUTTON_L1
        if (node == null || (!previous && event.keyCode != KeyEvent.KEYCODE_BUTTON_R1)) return false
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) node.step(previous)
        return true
    }
}

internal val LocalRevealChecked = androidx.compose.runtime.compositionLocalOf { true }

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
internal fun TabStrip(
    tabs: List<String>, selected: Int, onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier, focusRequesters: List<FocusRequester>? = null,
    bumpers: Boolean = true, compact: Boolean = false, centered: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    val shape = RoundedCornerShape(12.dp)
    val scroll = rememberScrollState()
    var tight by remember(tabs) { mutableStateOf(false) }
    LaunchedEffect(scroll.maxValue) { if (scroll.maxValue in 1 until Int.MAX_VALUE) tight = true }
    val tabPadding = if (compact) 10.dp else if (tight) 10.dp else 16.dp
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = modifier) {
        if (bumpers) BumperKey("LB", stringResource(R.string.widgets_prev_tab)) { onSelect((selected + tabs.size - 1) % tabs.size) }
        // Centred, the bumpers sit at the edges and the tabs in the middle, as in the bottom bar.
        Box(if (centered) Modifier.weight(1f) else Modifier.weight(1f, fill = false), contentAlignment = Alignment.Center) { androidx.compose.foundation.layout.BoxWithConstraints {
        if (tabsAsMenu(maxWidth, tabs.size)) TabMenu(tabs, selected, onSelect, focus = focusRequesters) else Row(
            modifier = Modifier.clip(shape).background(colors.surfaceVariant).border(1.dp, pal.line2, shape)
                .horizontalScroll(scroll).selectableGroup().padding(3.dp),
        ) {
            tabs.forEachIndexed { i, label ->
                val on = i == selected
                val src = remember { MutableInteractionSource() }
                val hot = src.collectIsFocusedAsState().value || src.collectIsHoveredAsState().value
                val pick = { onSelect(i) }
                val tabShape = RoundedCornerShape(9.dp)
                val reveal = remember { androidx.compose.foundation.relocation.BringIntoViewRequester() }
                if (on) LaunchedEffect(Unit) { reveal.bringIntoView() }
                Text(
                    label, fontSize = if (compact) 12.sp else 14.sp, fontWeight = if (on) FontWeight.Bold else FontWeight.SemiBold, maxLines = 1,
                    color = if (on) pal.onSignal else if (hot) colors.onBackground else colors.onSurfaceVariant,
                    modifier = Modifier
                        .bringIntoViewRequester(reveal)
                        .testTag("tab-$i")
                        .then(focusRequesters?.getOrNull(i)?.let { Modifier.focusRequester(it) } ?: Modifier)
                        .clip(tabShape)
                        .background(if (on) pal.signal else if (hot) pal.signal.copy(alpha = 0.16f) else Color.Transparent)
                        .glideBorder(hot, tabShape, if (on) colors.onBackground else pal.signal)
                        .hoverable(src).selectable(selected = on, interactionSource = src, indication = null, role = Role.Tab, onClick = pick)
                        .controllerConfirm(onClick = pick)
                        .padding(horizontal = tabPadding, vertical = if (compact) 6.dp else 12.dp),
                )
            }
        } } }
        if (bumpers) BumperKey("RB", stringResource(R.string.widgets_next_tab)) { onSelect((selected + 1) % tabs.size) }
    }
}

@Composable
internal fun BumperKey(label: String, description: String, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    val cap = RoundedCornerShape(7.dp)
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier.size(44.dp)
            .focusProperties { canFocus = false }
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description },
    ) {
        Text(
            label, fontSize = 12.sp, fontWeight = FontWeight.Bold, color = colors.onSurfaceVariant,
            modifier = Modifier.clip(cap).background(colors.surfaceVariant).border(1.dp, pal.line2, cap)
                .padding(horizontal = 6.dp, vertical = 3.dp),
        )
    }
}

val LocalChipMinWidth = androidx.compose.runtime.compositionLocalOf { 150.dp }
internal val LocalCompactSettings = androidx.compose.runtime.compositionLocalOf { false }

class MenuHost {
    var open by mutableStateOf<String?>(null)
}

internal val SettingMenuAnchor = SemanticsPropertyKey<Any>("SettingMenuAnchor")
internal val SettingMenuOptions = SemanticsPropertyKey<Any>("SettingMenuOptions")

internal fun Modifier.settingAnchor(owner: Any) = semantics { this[SettingMenuAnchor] = owner }
internal fun Modifier.settingOptions(owner: Any) = semantics { this[SettingMenuOptions] = owner }

@Composable
fun rememberMenuHost(): MenuHost = remember { MenuHost() }

private class BelowStartProvider(private val gap: Int) : PopupPositionProvider {
    override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize): IntOffset {
        var x = anchorBounds.left
        if (x + popupContentSize.width > windowSize.width - 8) x = windowSize.width - 8 - popupContentSize.width
        if (x < 8) x = 8
        var y = anchorBounds.bottom + gap
        if (y + popupContentSize.height > windowSize.height - 8) y = anchorBounds.top - gap - popupContentSize.height
        if (y < 8) y = 8
        return IntOffset(x, y)
    }
}

private class BelowEndProvider(private val gap: Int) : PopupPositionProvider {
    override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize): IntOffset {
        var x = anchorBounds.right - popupContentSize.width
        if (x < 8) x = 8
        var y = anchorBounds.bottom + gap
        if (y + popupContentSize.height > windowSize.height - 8) y = anchorBounds.top - gap - popupContentSize.height
        if (y < 8) y = 8
        return IntOffset(x, y)
    }
}

private val StepKeys = setOf(KeyEvent.KEYCODE_BUTTON_L1, KeyEvent.KEYCODE_BUTTON_R1, KeyEvent.KEYCODE_BUTTON_L2, KeyEvent.KEYCODE_BUTTON_R2)

private fun launcherOf(view: android.view.View) = view.context.findActivity() as? com.droiddeck.launcher.FrontEndActivity

// A popup is a window of its own, so controller input sent to it never reaches the launcher's.
private fun Modifier.passSteps(host: android.view.View): Modifier = onPreviewKeyEvent { event ->
    event.nativeKeyEvent.keyCode in StepKeys && launcherOf(host) != null && host.rootView.dispatchKeyEvent(event.nativeKeyEvent)
}

@Composable
private fun PassTriggerMotion(host: android.view.View) {
    val popup = androidx.compose.ui.platform.LocalView.current
    androidx.compose.runtime.DisposableEffect(popup, host) {
        val launcher = launcherOf(host)?.takeIf { it.window.decorView === host.rootView }
        if (launcher != null) popup.setOnGenericMotionListener { _, event -> launcher.onMenuMotion(event); false }
        onDispose { popup.setOnGenericMotionListener(null) }
    }
}

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
fun AnchoredMenu(
    open: Boolean, onDismiss: () -> Unit, title: String? = null, note: String? = null,
    compact: Boolean = false, minWidth: androidx.compose.ui.unit.Dp = 120.dp, menuOwner: Any? = null,
    content: @Composable ColumnScope.(FocusRequester) -> Unit,
) {
    val state = remember { MutableTransitionState(false) }
    state.targetState = open
    if (!state.currentState && !state.targetState && state.isIdle) return
    val dismissNow = rememberUpdatedState(onDismiss)
    if (open) androidx.compose.runtime.DisposableEffect(Unit) {
        val leave = { _: Boolean -> dismissNow.value() }
        OpenMenus.leave += leave
        onDispose { OpenMenus.leave -= leave }
    }
    val hostView = androidx.compose.ui.platform.LocalView.current
    val firstItemFocus = remember { FocusRequester() }
    val inputMode = LocalInputModeManager.current.inputMode
    LaunchedEffect(open, inputMode) {
        if (open && inputMode == InputMode.Keyboard) {
            repeat(2) { androidx.compose.runtime.withFrameNanos { } }
            runCatching { firstItemFocus.requestFocus() }
            android.util.Log.i("AnchoredMenu", "requested first option focus")
        }
    }
    val density = LocalDensity.current
    val configuration = LocalConfiguration.current
    val gap = with(density) { 6.dp.roundToPx() }
    val provider = remember(gap, compact) { if (compact) BelowStartProvider(gap) else BelowEndProvider(gap) }
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    Popup(popupPositionProvider = provider, onDismissRequest = onDismiss, properties = PopupProperties(focusable = true)) {
      TrackKeyWindow()
      PassTriggerMotion(hostView)
      val popupInput = LocalInputModeManager.current
      LaunchedEffect(open, inputMode) {
          if (!open || inputMode != InputMode.Keyboard) return@LaunchedEffect
          popupInput.requestInputMode(InputMode.Keyboard)
          repeat(8) {
              androidx.compose.runtime.withFrameNanos { }
              if (runCatching { firstItemFocus.captureFocus() }.getOrDefault(false)) {
                  firstItemFocus.freeFocus()
                  return@LaunchedEffect
              }
              runCatching { firstItemFocus.requestFocus() }
          }
      }
      SolidSurfaces { CompositionLocalProvider(LocalDensity provides density, LocalConfiguration provides configuration) {
        AnimatedVisibility(
            visibleState = state,
            enter = fadeIn(Motion.tw(180)) + scaleIn(Motion.sp(0.7f), initialScale = 0.94f, transformOrigin = TransformOrigin(if (compact) 0f else 1f, 0f)),
            exit = fadeOut(Motion.tw(140)) + scaleOut(Motion.tw(140), targetScale = 0.96f, transformOrigin = TransformOrigin(if (compact) 0f else 1f, 0f)),
            label = "menu",
        ) {
            val maxHeight = (androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp * 0.86f).dp
            Column(
                modifier = (if (open && menuOwner != null) Modifier.settingOptions(menuOwner) else Modifier)
                    .then(if (compact) Modifier.widthIn(min = minWidth, max = 260.dp).width(androidx.compose.foundation.layout.IntrinsicSize.Max) else Modifier.widthIn(min = 220.dp, max = 340.dp))
                    .heightIn(max = maxHeight)
                    .shadow(24.dp, RowShape, ambientColor = Color.Black, spotColor = Color.Black)
                    .clip(RowShape)
                    .background(pal.surfaceVariant.copy(alpha = 0.95f))
                    .border(1.dp, pal.signal.copy(alpha = 0.22f), RowShape)
                    .passSteps(hostView)
                    .controllerBack(onDismiss)
                    .padding(6.dp),
            ) {
                if (title != null) Text(
                    title.uppercase(), fontSize = 12.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.5.sp, color = colors.onSurfaceVariant,
                    modifier = Modifier.padding(start = 10.dp, top = 6.dp, bottom = 6.dp),
                )
                val scroll = rememberScrollState()
                Box(Modifier.weight(1f, fill = false)) {
                    Column(
                        Modifier
                            .graphicsLayer { compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.Offscreen }
                            .drawWithContent {
                                drawContent()
                                if (scroll.canScrollForward) {
                                    val fade = 36.dp.toPx().coerceAtMost(size.height / 3)
                                    drawRect(
                                        androidx.compose.ui.graphics.Brush.verticalGradient(
                                            listOf(Color.Black, Color.Transparent), startY = size.height - fade, endY = size.height,
                                        ),
                                        topLeft = androidx.compose.ui.geometry.Offset(0f, size.height - fade),
                                        size = androidx.compose.ui.geometry.Size(size.width, fade),
                                        blendMode = androidx.compose.ui.graphics.BlendMode.DstIn,
                                    )
                                }
                            }
                            .verticalScroll(scroll),
                    ) { androidx.compose.runtime.CompositionLocalProvider(LocalRevealChecked provides true) { content(firstItemFocus) } }
                    if (scroll.canScrollForward) Icon(
                        Icons.Filled.KeyboardArrowDown, contentDescription = null, tint = colors.onSurfaceVariant,
                        modifier = Modifier.align(Alignment.BottomCenter).size(20.dp),
                    )
                }
                if (note != null) {
                    Spacer(Modifier.height(4.dp))
                    Box(Modifier.fillMaxWidth().height(1.dp).background(pal.line))
                    Text(note, fontSize = 12.sp, color = colors.onSurfaceVariant, modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp))
                }
            }
        }
      } }
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun MenuItem(
    label: String, checked: Boolean, enabled: Boolean = true, detail: String? = null,
    trailing: (@Composable () -> Unit)? = null, leading: (@Composable () -> Unit)? = null,
    focusRequester: FocusRequester? = null, modifier: Modifier = Modifier, onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    val src = remember { MutableInteractionSource() }
    val hot = src.collectIsFocusedAsState().value || src.collectIsHoveredAsState().value
    val shift by animateFloatAsState(if (hot) 2f else 0f, Motion.sp(0.5f), label = "miShift")
    val reveal = remember { androidx.compose.foundation.relocation.BringIntoViewRequester() }
    if (checked && LocalRevealChecked.current) LaunchedEffect(Unit) { reveal.bringIntoView() }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier.fillMaxWidth()
            .bringIntoViewRequester(reveal)
            .graphicsLayer { translationX = shift.dp.toPx() }
            .then(focusRequester?.let { Modifier.focusRequester(it) } ?: Modifier)
            .clip(RoundedCornerShape(8.dp))
            .background(if (hot && enabled) Color.White.copy(alpha = 0.07f) else Color.Transparent)
            .glideBorder(hot && enabled, RoundedCornerShape(8.dp), pal.signal)
            .alpha(if (enabled) 1f else 0.4f)
            .semantics { selected = checked }
            .hoverable(src).clickable(role = androidx.compose.ui.semantics.Role.Button, interactionSource = src, indication = LocalIndication.current, enabled = enabled, onClick = onClick)
            .controllerConfirm(enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 9.dp),
    ) {
        Text("✓", fontSize = 12.sp, color = pal.signal, modifier = Modifier.width(18.dp).alpha(if (checked) 1f else 0f).clearAndSetSemantics {})
        val ink = if (checked) pal.signal else colors.onBackground
        if (leading != null) {
            androidx.compose.runtime.CompositionLocalProvider(androidx.compose.material3.LocalContentColor provides ink) { leading() }
            Spacer(Modifier.width(8.dp))
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(label, fontSize = 13.5.sp, color = ink, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (detail != null) Text(detail, fontSize = 12.sp, color = colors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        if (trailing != null) { Spacer(Modifier.width(8.dp)); trailing() }
    }
}

@Composable
fun ValueChip(text: String, open: Boolean, enabled: Boolean = true, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val compact = LocalCompactSettings.current
    val colors = MaterialTheme.colorScheme
    val src = remember { MutableInteractionSource() }
    val hot = src.collectIsFocusedAsState().value || src.collectIsHoveredAsState().value
    val pal = LocalPalette.current
    val rot by animateFloatAsState(if (open) 180f else 0f, Motion.sp(0.6f), label = "chipCaret")
    Row(
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween,
        modifier = modifier
            .widthIn(min = LocalChipMinWidth.current)
            .heightIn(min = 44.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(colors.surfaceVariant)
            .glideBorder(hot, RoundedCornerShape(10.dp), pal.signal, if (open) pal.signal else pal.line2)
            .alpha(if (enabled) 1f else 0.5f)
            .hoverable(src).clickable(role = androidx.compose.ui.semantics.Role.Button, interactionSource = src, indication = LocalIndication.current, enabled = enabled, onClick = onClick)
            .controllerConfirm(enabled = enabled, onClick = onClick)
            .padding(horizontal = if (compact) 10.dp else 12.dp, vertical = if (compact) 6.dp else 8.dp),
    ) {
        AnimatedContent(
            targetState = text,
            transitionSpec = { (fadeIn(Motion.tw(260)) + slideInVertically(Motion.tw(260)) { it / 2 }) togetherWith (fadeOut(Motion.tw(160)) + slideOutVertically(Motion.tw(160)) { -it / 2 }) },
            label = "chipText",
        ) { t -> Text(t, fontSize = if (compact) 12.sp else 13.sp,
            lineHeight = if (compact) 16.sp else androidx.compose.ui.unit.TextUnit.Unspecified,
            fontWeight = FontWeight.SemiBold, color = colors.onBackground, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        Spacer(Modifier.width(8.dp))
        Text("▾", fontSize = 10.sp, color = colors.onSurfaceVariant, modifier = Modifier.rotate(rot))
    }
}

@Composable
fun SettingsGroup(
    title: String, compact: Boolean = false, detail: String? = null, key: String? = null, tag: String? = null,
    pinnedOpen: Boolean = false, content: @Composable ColumnScope.() -> Unit,
) {
    LocalDrawerSections.current?.let { sections ->
        DrawerSection(sections, key ?: title, title, detail, tag, pinnedOpen, content)
        return
    }
    val tight = compact || LocalCompactSettings.current
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    Column(Modifier.fillMaxWidth().sheetPiece()) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(if (tight) 6.dp else 10.dp),
        modifier = Modifier.fillMaxWidth().padding(top = if (tight) 4.dp else 16.dp, bottom = if (tight) 3.dp else 6.dp),
    ) {
        Text(title.uppercase(), fontSize = if (tight) 11.sp else 12.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.5.sp, color = colors.onSurfaceVariant)
        Box(modifier = Modifier.weight(1f).height(1.dp).background(pal.line))
        if (detail != null) Text(detail, fontSize = if (tight) 11.sp else 12.sp, fontWeight = FontWeight.SemiBold, color = colors.onSurfaceVariant)
    }
    Column(modifier = Modifier.fillMaxWidth().clip(GroupShape).background(colors.surface).border(1.dp, pal.line, GroupShape)) { content() }
    }
}

@Composable
fun SettingsRow(label: String, hint: String?, highlighted: Boolean = false, hintLines: Int? = null, stacked: Boolean = false, tightControlSpacing: Boolean = false, sideBySide: Boolean = false, control: @Composable () -> Unit) {
    val compact = LocalCompactSettings.current
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    val bg by animateColorAsState(if (highlighted) pal.signal.copy(alpha = 0.10f) else Color.Transparent, Motion.tw(200), label = "rowBg")
    val hintText: @Composable (androidx.compose.ui.unit.TextUnit) -> Unit = { size ->
        Text(hint ?: "", fontSize = size, color = colors.onSurfaceVariant, modifier = Modifier.padding(top = 2.dp),
            lineHeight = if (compact) 14.sp else androidx.compose.ui.unit.TextUnit.Unspecified,
            minLines = hintLines ?: 1, maxLines = hintLines ?: Int.MAX_VALUE, overflow = TextOverflow.Ellipsis)
    }
    if (compact && !stacked && !sideBySide) Column(
        modifier = Modifier.searchTarget(label).fillMaxWidth().background(bg).padding(horizontal = 10.dp, vertical = 6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(label, fontSize = 13.sp, lineHeight = 16.sp, fontWeight = FontWeight.SemiBold, color = colors.onBackground,
                modifier = Modifier.weight(1f))
            control()
        }
        if (hint != null || hintLines != null) hintText(11.sp)
    } else if (stacked || (LocalNarrowPane.current && !sideBySide)) Column(
        modifier = Modifier.searchTarget(label).fillMaxWidth().background(bg).padding(
            horizontal = if (compact) 10.dp else 14.dp,
            vertical = if (tightControlSpacing) 2.dp else if (compact) 6.dp else 12.dp),
    ) {
        Text(label, fontSize = if (compact) 13.sp else 15.sp,
            lineHeight = if (compact) 16.sp else androidx.compose.ui.unit.TextUnit.Unspecified,
            fontWeight = FontWeight.SemiBold, color = colors.onBackground)
        if (hint != null || hintLines != null) hintText(if (compact) 11.sp else 13.sp)
        Box(Modifier.padding(top = if (tightControlSpacing) 2.dp else if (compact) 6.dp else 8.dp)) { control() }
    } else Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.searchTarget(label).fillMaxWidth().background(bg).padding(horizontal = 14.dp, vertical = 11.dp),
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(label, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = colors.onBackground)
            if (hint != null || hintLines != null) hintText(12.5.sp)
        }
        control()
    }
    Box(Modifier.fillMaxWidth().height(1.dp).background(pal.line))
}

@Composable
fun <T> ChoiceRow(
    host: MenuHost, key: String, label: String, hint: String?,
    options: List<Pair<T, String>>, selected: T, enabled: Boolean = true, note: String? = null,
    chipModifier: Modifier = Modifier,
    hintLines: Int? = null,
    stacked: Boolean = false,
    sideBySide: Boolean = false,
    onPick: (T) -> Unit,
) {
    SettingsRow(label, hint, highlighted = host.open == key, hintLines = hintLines, stacked = stacked, sideBySide = sideBySide) {
        ChoiceChip(host, key, label, options, selected, enabled, note, chipModifier, onPick)
    }
}

@Composable
internal fun <T> ChoiceChip(host: MenuHost, key: String, label: String, options: List<Pair<T, String>>, selected: T,
    enabled: Boolean = true, note: String? = null, modifier: Modifier = Modifier, onPick: (T) -> Unit) {
    val open = host.open == key
    Box {
        val menuOwner = remember(key) { Any() }
        ValueChip(options.firstOrNull { it.first == selected }?.second ?: "-", open, enabled,
            modifier = modifier.testTag("setting-$key").settingAnchor(menuOwner)) { host.open = if (open) null else key }
        AnchoredMenu(open, onDismiss = { if (host.open == key) host.open = null }, title = label, note = note, menuOwner = menuOwner) { firstItemFocus ->
            options.forEachIndexed { index, (value, text) ->
                MenuItem(text, checked = value == selected, enabled = enabled, focusRequester = if (index == 0) firstItemFocus else null) {
                    onPick(value)
                    host.open = null
                }
            }
        }
    }
}

@Composable
fun UncertainMark(description: String) {
    val colors = MaterialTheme.colorScheme
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier.size(22.dp).clip(CircleShape).background(colors.surfaceVariant)
            .semantics { contentDescription = description },
    ) {
        Text("?", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = colors.onSurfaceVariant)
    }
}

@Composable
fun ToggleRow(host: MenuHost, key: String, label: String, hint: String?, checked: Boolean, enabled: Boolean = true, chipModifier: Modifier = Modifier, sideBySide: Boolean = false, onChange: (Boolean) -> Unit) =
    SettingsRow(label, hint, sideBySide = sideBySide) {
        ToggleSwitch(checked, enabled, label, chipModifier.testTag("setting-$key")) { host.open = null; onChange(it) }
    }

/** A switch that is held in place, with [note] beside it saying why. */
@Composable
fun LockedToggleRow(host: MenuHost, key: String, label: String, hint: String?, checked: Boolean, note: String, chipModifier: Modifier = Modifier) =
    SettingsRow(label, hint) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(note, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = LocalPalette.current.error, maxLines = 1)
            ToggleSwitch(checked, enabled = false, label, chipModifier.testTag("setting-$key")) { host.open = null }
        }
    }

@Composable
fun ToggleSwitch(checked: Boolean, enabled: Boolean = true, label: String? = null, modifier: Modifier = Modifier, onChange: (Boolean) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    val src = remember { MutableInteractionSource() }
    val hot = src.collectIsFocusedAsState().value || src.collectIsHoveredAsState().value
    val track by animateColorAsState(if (checked) pal.signal else colors.surfaceVariant, Motion.tw(180), label = "switchTrack")
    val knob by animateFloatAsState(if (checked) 1f else 0f, Motion.sp(0.7f), label = "switchKnob")
    val flip = { onChange(!checked) }
    val onLabel = stringResource(R.string.widgets_on)
    val offLabel = stringResource(R.string.widgets_off)
    val shape = RoundedCornerShape(99.dp)
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .heightIn(min = 48.dp).widthIn(min = 64.dp)
            .alpha(if (enabled) 1f else 0.5f)
            .hoverable(src)
            .clickable(interactionSource = src, indication = null, enabled = enabled, role = Role.Switch, onClick = flip)
            .controllerConfirm(enabled = enabled, onClick = flip)
            .semantics { stateDescription = if (checked) onLabel else offLabel; if (label != null) contentDescription = label },
    ) {
        Box(
            Modifier.size(width = 52.dp, height = 30.dp).clip(shape).background(track)
                .glideBorder(hot, shape, if (checked) colors.onBackground else pal.signal, if (checked) pal.signal else pal.line2),
        ) {
            Box(
                Modifier.padding(4.dp).size(22.dp)
                    .graphicsLayer { translationX = knob * 22.dp.toPx() }
                    .clip(CircleShape)
                    .background(if (checked) pal.onSignal else colors.onSurfaceVariant),
            )
        }
    }
}

@Composable
fun SliderRow(
    label: String, hint: String?, value: Int, range: IntRange, step: Int = 1, enabled: Boolean = true,
    format: (Int) -> String = { it.toString() }, modifier: Modifier = Modifier, onChange: (Int) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    Column(Modifier.searchTarget(label).fillMaxWidth()) {
        ValueSlider(value, range, step, enabled, label, format,
            modifier = modifier.padding(horizontal = 6.dp, vertical = 3.dp), onChange = onChange)
        if (hint != null) Text(hint, fontSize = 12.5.sp, color = colors.onSurfaceVariant,
            modifier = Modifier.padding(start = 14.dp, end = 14.dp, bottom = 8.dp))
        Box(Modifier.fillMaxWidth().height(1.dp).background(pal.line))
    }
}

@Composable
fun ValueSlider(
    value: Int, range: IntRange, step: Int, enabled: Boolean, label: String?, format: (Int) -> String,
    modifier: Modifier = Modifier, track: Dp = 40.dp, onChange: (Int) -> Unit,
) {
    val compact = LocalCompactSettings.current
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    val source = remember { MutableInteractionSource() }
    val hot = source.collectIsFocusedAsState().value || source.collectIsHoveredAsState().value
    val currentOnChange by rememberUpdatedState(onChange)
    val span = (range.last - range.first).coerceAtLeast(1)
    val fraction = ((value - range.first).toFloat() / span).coerceIn(0f, 1f)
    val thumbInset = with(LocalDensity.current) { 8.dp.toPx() }
    var trackPx by remember { mutableIntStateOf(0) }
    val text = format(value)
    val shape = RoundedCornerShape(8.dp)
    fun stepped(v: Int) = (((v - range.first).toFloat() / step).roundToInt() * step + range.first).coerceIn(range.first, range.last)
    fun fromX(x: Float) {
        val width = trackPx - 2 * thumbInset
        if (width > 0) {
            val position = ((x - thumbInset) / width).coerceIn(0f, 1f)
            currentOnChange(stepped(range.first + (position * span).roundToInt()))
        }
    }
    Column(
        modifier = modifier.fillMaxWidth().heightIn(min = track + if (compact) 24.dp else 32.dp)
            .clip(shape).background(if (hot) pal.signal.copy(alpha = 0.12f) else Color.Transparent)
            .glideBorder(hot, shape, pal.signal)
            .alpha(if (enabled) 1f else 0.5f)
            .hoverable(source).focusable(enabled, source)
            .onPreviewKeyEvent { event ->
                val keyEvent = event.nativeKeyEvent
                val left = keyEvent.keyCode == KeyEvent.KEYCODE_DPAD_LEFT
                if (!left && keyEvent.keyCode != KeyEvent.KEYCODE_DPAD_RIGHT) false
                else {
                    if (enabled && keyEvent.action == KeyEvent.ACTION_DOWN) {
                        val next = stepped(value + if (left) -step else step)
                        if (next != value) currentOnChange(next)
                    }
                    true
                }
            }
            .semantics {
                stateDescription = text
                progressBarRangeInfo = ProgressBarRangeInfo(value.toFloat(), range.first.toFloat()..range.last.toFloat())
                if (label != null) contentDescription = label
                if (!enabled) disabled()
                setProgress { next ->
                    if (!enabled) false else { currentOnChange(stepped(next.roundToInt())); true }
                }
            }
            .padding(horizontal = 8.dp, vertical = 6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (label != null) Text(label, fontSize = if (compact) 13.sp else 15.sp, fontWeight = FontWeight.SemiBold,
                color = colors.onBackground, modifier = Modifier.weight(1f))
            else Spacer(Modifier.weight(1f))
            Text(text, fontSize = if (compact) 12.sp else 14.sp, fontWeight = FontWeight.SemiBold, color = colors.onBackground, maxLines = 1)
        }
        Canvas(
            Modifier.fillMaxWidth().height(track).onSizeChanged { trackPx = it.width }
                .pointerInput(enabled, range, step, thumbInset) { if (enabled) detectTapGestures { fromX(it.x) } }
                .pointerInput(enabled, range, step, thumbInset) {
                    if (enabled) detectHorizontalDragGestures { change, _ -> fromX(change.position.x); change.consume() }
                },
        ) {
            val start = Offset(thumbInset, size.height / 2f)
            val end = Offset(size.width - thumbInset, start.y)
            val thumb = Offset(start.x + (end.x - start.x) * fraction, start.y)
            val fill = if (hot) pal.signal else colors.onBackground
            drawLine(colors.onSurfaceVariant.copy(alpha = 0.35f), start, end, strokeWidth = 4.dp.toPx(), cap = StrokeCap.Round)
            if (fraction > 0) drawLine(fill, start, thumb, strokeWidth = 4.dp.toPx(), cap = StrokeCap.Round)
            drawCircle(fill, radius = 7.dp.toPx(), center = thumb)
        }
    }
}

@Composable
fun MultiRow(
    host: MenuHost, key: String, label: String, hint: String?,
    items: List<Pair<Int, String>>, selected: Set<Int>, enabled: Boolean = true, note: String? = null,
    sideBySide: Boolean = false,
    onToggle: (Int, Boolean) -> Unit,
) {
    val open = host.open == key
    val summary = when {
        selected.size >= items.size -> stringResource(R.string.widgets_all_n, items.size)
        selected.isEmpty() -> stringResource(R.string.widgets_none)
        else -> stringResource(R.string.widgets_n_of_m, selected.size, items.size)
    }
    SettingsRow(label, hint, highlighted = open, sideBySide = sideBySide) {
        Box {
            ValueChip(summary, open, enabled) { host.open = if (open) null else key }
            AnchoredMenu(open, onDismiss = { if (host.open == key) host.open = null }, title = label, note = note) { firstItemFocus ->
                items.forEachIndexed { index, (value, text) ->
                    val on = value in selected
                    MenuItem(text, checked = on, focusRequester = if (index == 0) firstItemFocus else null) { onToggle(value, !on) }
                }
            }
        }
    }
}

@Composable
fun ActionRow(label: String, hint: String?, button: String, onClick: () -> Unit, progress: Float? = null, modifier: Modifier = Modifier, sideBySide: Boolean = false, fill: Float? = null, enabled: Boolean = true) {
    SettingsRow(label, hint, sideBySide = sideBySide) {
        SecondaryButton(button, enabled = enabled, compact = sideBySide, modifier = modifier, progress = progress, fillLevel = fill, onClick = onClick)
    }
}

@Composable
fun SettingsPage(
    host: MenuHost,
    title: String?,
    onBack: () -> Unit,
    eyebrow: String? = null,
    lede: String? = null,
    action: (@Composable () -> Unit)? = null,
    scroll: androidx.compose.foundation.ScrollState? = null,
    scrollContent: Boolean = true,
    compactLayout: Boolean = false,
    showBack: Boolean = true,
    header: (@Composable () -> Unit)? = null,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    val scrollState = scroll ?: rememberScrollState()
    val colors = MaterialTheme.colorScheme
    val dim by animateFloatAsState(if (host.open != null) 0.6f else 1f, Motion.tw(220), label = "pageDim")
    val narrow = LocalNarrowPane.current && !compactLayout
    Column(
        modifier = modifier.fillMaxSize().padding(
            horizontal = if (compactLayout) 14.dp else if (narrow) 16.dp else 22.dp,
            vertical = if (compactLayout) 6.dp else if (narrow) 12.dp else 18.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(if (compactLayout) 2.dp else 0.dp),
    ) {
        if (title == null) {
            Rise(0) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    if (showBack) BackLink(stringResource(R.string.mode_back), compact = true, onClick = onBack)
                    if (header != null) Box(Modifier.weight(1f)) { header() }
                }
            }
        } else if (narrow) {
            Rise(0) {
                Row(
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.padding(bottom = 6.dp),
                ) {
                    if (showBack) BackLink(stringResource(R.string.mode_back), compact = true, onClick = onBack)
                    Text(
                        title, fontSize = 20.sp, fontWeight = FontWeight.Bold, color = colors.onBackground,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                    )
                    if (action != null) action()
                }
            }
            if (lede != null) Rise(1) { Lede(lede) }
        } else {
            Rise(0) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (showBack) BackLink(stringResource(R.string.mode_back), compact = compactLayout, onClick = onBack)
                    if (eyebrow != null) {
                        Spacer(Modifier.width(10.dp))
                        Eyebrow(eyebrow)
                    }
                }
            }
            Rise(1) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) {
                        if (compactLayout) {
                            Text(
                                title,
                                fontSize = 20.sp,
                                fontWeight = FontWeight.Bold,
                                color = colors.onBackground,
                                modifier = Modifier.padding(vertical = 2.dp),
                            )
                        } else {
                            Title(title)
                        }
                    }
                    if (action != null) action()
                }
            }
            if (lede != null) Rise(2) {
                if (compactLayout) {
                    Text(
                        lede,
                        fontSize = 12.sp,
                        color = colors.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = 3.dp),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                } else {
                    Lede(lede)
                }
            }
        }
        if (header != null && title != null) header()
        Rise(3, Modifier.weight(1f).fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer { alpha = dim }
                    .then(if (scrollContent) Modifier.verticalScroll(scrollState) else Modifier)
                    .padding(bottom = if (compactLayout) 0.dp else 24.dp),
            ) { content() }
        }
    }
}

// A white ring unless it blends into the selected pill. 2.5 rather than 3 keeps it white on Graphite's blue (2.8:1).
internal fun selectedSegmentFocusColor(fill: Color, fallback: Color): Color =
    if (ThemeColors.contrast(fill, Color.White) >= 2.5f) Color.White else fallback

@Composable
fun <T> SegmentedTabs(options: List<Pair<T, String>>, selected: T?, modifier: Modifier = Modifier,
    tabModifier: (T) -> Modifier = { Modifier }, enabled: Boolean = true, onPick: (T) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    val index = options.indexOfFirst { it.first == selected }
    val shape = RoundedCornerShape(12.dp)
    val pillShape = RoundedCornerShape(9.dp)
    BoxWithConstraints(modifier) {
        val segment = minOf(92.dp, (maxWidth - 8.dp) / options.size)
        val slide by animateDpAsState(segment * index.coerceAtLeast(0), Motion.sp(0.75f), label = "tabPill")
        val shown by animateFloatAsState(if (index >= 0) 1f else 0f, Motion.tw(180), label = "tabPillShown")
        Box(
            modifier = Modifier
                .height(48.dp).width(segment * options.size + 8.dp)
                .alpha(if (enabled) 1f else 0.5f)
                .clip(shape).background(colors.surfaceVariant).border(1.dp, pal.line2, shape)
                .padding(4.dp),
        ) {
            Box(
                Modifier.offset(x = slide).width(segment).fillMaxHeight()
                    .graphicsLayer { alpha = shown }
                    .clip(pillShape).background(pal.signal),
            )
            Row(Modifier.selectableGroup()) {
                options.forEachIndexed { i, (value, label) ->
                    val src = remember { MutableInteractionSource() }
                    val hot = src.collectIsFocusedAsState().value || src.collectIsHoveredAsState().value
                    val chosen = i == index
                    val ink by animateColorAsState(
                        when {
                            chosen -> pal.onSignal
                            hot -> colors.onBackground
                            else -> colors.onSurfaceVariant
                        },
                        Motion.tw(220), label = "tabInk",
                    )
                    val pick = { onPick(value) }
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = tabModifier(value).width(segment).fillMaxHeight()
                            .clip(pillShape)
                            .glideBorder(
                                hot, pillShape,
                                if (chosen) selectedSegmentFocusColor(pal.signal, pal.onSignal) else pal.signal,
                                // Keep the selected pill fill unchanged so the ring retains its contrast.
                                hotFillAlpha = if (chosen) 0f else DEFAULT_FOCUS_RING_FILL,
                            )
                            .hoverable(src)
                            .selectable(selected = chosen, enabled = enabled, role = Role.Tab, interactionSource = src, indication = LocalIndication.current, onClick = pick)
                            .controllerConfirm(enabled = enabled, onClick = pick),
                    ) {
                        Text(label, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = ink, maxLines = 1, softWrap = false)
                    }
                }
            }
        }
    }
}

internal fun localeLabel(tag: String) = GameEnvironment.localeName(tag) ?: tag
