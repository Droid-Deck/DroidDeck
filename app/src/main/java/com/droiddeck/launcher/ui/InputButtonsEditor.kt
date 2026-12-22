package com.droiddeck.launcher.ui

import android.view.KeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.droiddeck.launcher.R
import com.droiddeck.launcher.input.*
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.session.SessionState

/**
 * A game edit reads what the game uses now. Button changes become the game's overrides on top of the shared bindings; an
 * on-screen part is copied for the game when the editor saves a real change.
 */
internal data class GameInputEdit(val desktop: Boolean, val game: String, val name: String, val role: InputRole) {
    fun part(library: InputLibrary) = library.activePart(desktop, role, game)
    fun inheritedPart(library: InputLibrary) = library.inheritedGamePart(desktop, role, game)
    /** The bindings the game uses now, with its own button overrides on top. */
    fun effective(library: InputLibrary) = library.activeBindings(desktop, role, game)

    fun setPhysicalAction(library: InputLibrary, control: InputControl, action: InputAction): InputLibrary {
        require(role == InputRole.PHYSICAL)
        return library.withGameControl(desktop, game, name, control, action)
    }

    fun apply(library: InputLibrary, change: (InputLibrary, InputPart) -> InputLibrary): InputLibrary {
        val editable = library.withGamePart(desktop, game, name, role)
        return change(editable, part(editable))
    }
}

internal data class InputEditorTarget(
    val role: InputRole, val profile: String, val bindings: String, val layout: String?,
    val scope: String, val gameEdit: GameInputEdit? = null, val wasInherited: Boolean = false,
)

@Composable
internal fun InputEditorWindow(target: InputEditorTarget, onDismiss: () -> Unit, onChanged: () -> Unit) {
    if (target.role == InputRole.PHYSICAL) Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize().systemBarsPadding().padding(8.dp), color = MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(18.dp)) {
            val library by rememberInputLibrary()
            val base = library.profiles.firstOrNull { it.id == target.profile }?.binding(InputRole.PHYSICAL)
                ?.takeIf { it != target.bindings }
            InputButtonsPane(target.bindings, target.scope, base, onDismiss, onChanged, gameEdit = target.gameEdit)
        }
    } else InputSurfaceDialog(target.profile, onDismiss, onChanged, role = target.role, layoutId = target.layout,
        bindingsId = target.bindings, scope = target.scope, gameEdit = target.gameEdit)
}

private val controllerKeys = mapOf(
    KeyEvent.KEYCODE_BUTTON_A to InputControl.A, KeyEvent.KEYCODE_BUTTON_B to InputControl.B,
    KeyEvent.KEYCODE_BUTTON_X to InputControl.X, KeyEvent.KEYCODE_BUTTON_Y to InputControl.Y,
    KeyEvent.KEYCODE_BUTTON_L1 to InputControl.LB, KeyEvent.KEYCODE_BUTTON_R1 to InputControl.RB,
    KeyEvent.KEYCODE_BUTTON_L2 to InputControl.LT, KeyEvent.KEYCODE_BUTTON_R2 to InputControl.RT,
    KeyEvent.KEYCODE_BUTTON_THUMBL to InputControl.L3, KeyEvent.KEYCODE_BUTTON_THUMBR to InputControl.R3,
    KeyEvent.KEYCODE_BUTTON_SELECT to InputControl.SELECT, KeyEvent.KEYCODE_BUTTON_START to InputControl.START,
    KeyEvent.KEYCODE_BUTTON_MODE to InputControl.GUIDE,
    KeyEvent.KEYCODE_DPAD_UP to InputControl.UP, KeyEvent.KEYCODE_DPAD_RIGHT to InputControl.RIGHT,
    KeyEvent.KEYCODE_DPAD_DOWN to InputControl.DOWN, KeyEvent.KEYCODE_DPAD_LEFT to InputControl.LEFT,
)

/** The control a controller key press stands for, when it is one of the standard gamepad keys. */
internal fun controlForKey(keyCode: Int): InputControl? = controllerKeys[keyCode]

/**
 * The button binder while it waits for a press. Activities offer it every key before their own shoulder and trigger
 * shortcuts, because a touch tap on Press a button leaves focus outside the editor.
 */
object ButtonCapture {
    internal var listener: ((KeyEvent) -> Boolean)? = null

    fun offer(event: KeyEvent): Boolean = event.keyCode != KeyEvent.KEYCODE_BACK && listener?.invoke(event) == true
}

/**
 * Buttons and sticks: tap a control on a drawing of the controller, or press it, then set what it does. Saves into the
 * bindings [bindingsId], or as the game's overrides on top of the bindings it uses ([gameEdit]); [baseId] is the bindings a
 * control can go back to.
 */
@Composable
internal fun InputButtonsPane(bindingsId: String, scope: String, baseId: String?, onBack: () -> Unit, onChanged: () -> Unit,
    onMore: (() -> Unit)? = null, gameEdit: GameInputEdit? = null) {
    val context = LocalContext.current
    val host = rememberMenuHost()
    val library by rememberInputLibrary()
    val preset = gameEdit?.effective(library) ?: library.bindings.firstOrNull { it.id == bindingsId } ?: return
    val kit = if (SessionPrefs.steamController(context) == SessionPrefs.CONTROLLER_SWITCH_PRO) PadKit.SWITCH_PRO else null
    val base = (gameEdit?.inheritedPart(library)?.bindings ?: baseId)
        ?.let { id -> library.bindings.firstOrNull { it.id == id } }
    var selected by remember { mutableStateOf(InputControl.A) }
    var capturing by remember { mutableStateOf(false) }
    var unknownKey by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    val current = preset.controls[selected] ?: InputAction.Native()
    val draft = remember(selected) { InputActionDraft(current) }
    fun save(action: InputAction) {
        runCatching {
            InputLibraries.update(context) { latest ->
                if (gameEdit == null) latest.withPreset(latest.preset(bindingsId).let { it.copy(controls = it.controls + (selected to action)) })
                else gameEdit.setPhysicalAction(latest, selected, action)
            }
        }
            .onSuccess { onChanged() }.onFailure { draft.action = current; failure = it.message ?: context.getString(R.string.input_save_failed) }
    }
    // Every change applies as it is made, as in the layout editor, so leaving never loses an edit.
    LaunchedEffect(draft.action) { if (draft.action != current && draft.action.validFor(selected)) save(draft.action) }
    LaunchedEffect(current) { if (draft.action != current) draft.action = current }
    val changed = InputControl.entries.filter { c ->
        (preset.controls[c] ?: InputAction.Native()) != (base?.controls?.get(c) ?: InputAction.Native())
    }
    BackHandlerCompat(onBack)
    DisposableEffect(capturing) {
        val listener: (KeyEvent) -> Boolean = { key ->
            val swap = key.device?.let { device ->
                SessionState.padBridge?.usesSwitchProButtons(device)
                    ?: (SessionPrefs.steamController(context) == SessionPrefs.CONTROLLER_SWITCH_PRO &&
                        SessionPrefs.switchProInputDevice(context) == PhysicalInputKey.identity(device))
            } == true
            val control = controlForKey(if (swap) SwitchProButtons.opposite(key.keyCode) else key.keyCode)
            if (key.action == KeyEvent.ACTION_UP) { capturing = false; unknownKey = control == null; if (control != null) selected = control }
            true
        }
        if (capturing) ButtonCapture.listener = listener
        onDispose { if (ButtonCapture.listener === listener) ButtonCapture.listener = null }
    }
    // The session shows this pane in its own window, where only the focused node hears keys.
    val captureFocus = remember { FocusRequester() }
    val pressFocus = remember { FocusRequester() }
    var captured by remember { mutableStateOf(false) }
    LaunchedEffect(capturing) {
        if (capturing) { captured = true; runCatching { captureFocus.requestFocus() } }
        else if (captured) runCatching { pressFocus.requestFocus() }
    }
    BoxWithConstraints(Modifier.fillMaxSize().padding(16.dp).onPreviewKeyEvent { event ->
        capturing && ButtonCapture.offer(event.nativeKeyEvent)
    }.focusRequester(captureFocus).focusable(capturing).testTag("input-buttons")) {
        val wide = maxWidth > 700.dp
        val boxWidth = maxWidth
        val boxHeight = maxHeight
        var others by remember { mutableStateOf(false) }
        val header: @Composable () -> Unit = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(R.string.flow_buttons), fontSize = if (wide) 22.sp else 19.sp, fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface, maxLines = 1)
                    ScopePill(stringResource(R.string.flow_editing, scope))
                }
                PrimaryButton(stringResource(R.string.input_editor_done), compact = true, modifier = Modifier.testTag("input-buttons-done"), onClick = onBack)
            }
            Text(stringResource(when {
                capturing -> R.string.flow_press_now
                unknownKey && onMore != null -> R.string.flow_press_other
                else -> R.string.flow_buttons_hint
            }), fontSize = 13.sp, color = if (capturing || unknownKey) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("input-buttons-hint"))
            Text(stringResource(R.string.flow_steam_remap_hint), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        val drawing: @Composable (Modifier) -> Unit = { modifier ->
            Box(modifier.clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.background)
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(14.dp))) {
                ControllerDrawing(selected, Modifier.fillMaxSize()) { selected = it }
            }
        }
        val tools: @Composable () -> Unit = {
            @OptIn(ExperimentalLayoutApi::class)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SecondaryButton(stringResource(if (capturing) R.string.common_cancel else R.string.flow_press), compact = true,
                    modifier = Modifier.focusRequester(pressFocus).testTag("input-buttons-press")) { capturing = !capturing }
                if (!wide) SecondaryButton(stringResource(R.string.flow_other_controls) + if (others) " ▾" else " ▸", compact = true,
                    modifier = Modifier.testTag("input-buttons-others")) { others = !others }
                onMore?.let { SecondaryButton(stringResource(R.string.flow_more_buttons), compact = true, onClick = it) }
            }
            if (wide || others) OtherControls(selected, showTitle = wide) { selected = it }
        }
        val summary: @Composable () -> Unit = {
            val summaries = mutableListOf<String>()
            for (c in changed) summaries += "${kit?.label(c) ?: c.label} → ${actionLabel(preset.controls[c] ?: InputAction.Native(), kit)}"
            if (summaries.isNotEmpty()) Text(summaries.joinToString("  ·  "),
                fontSize = 13.sp, color = MaterialTheme.colorScheme.primary, modifier = Modifier.testTag("input-buttons-changed"))
        }
        val panel: @Composable (Modifier) -> Unit = { modifier ->
            Column(if (wide) modifier.verticalScroll(rememberScrollState()) else modifier) {
                Text(kit?.label(selected) ?: selected.label, fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface)
                Spacer(Modifier.height(12.dp))
                InputActionFields(host, selected, draft, kit = kit)
                Spacer(Modifier.height(12.dp))
                val profileAction = base?.controls?.get(selected) ?: InputAction.Native()
                if (base != null && current != profileAction) Actions {
                    SecondaryButton(stringResource(R.string.flow_profile_binding, actionLabel(profileAction, kit)),
                        modifier = Modifier.testTag("input-buttons-reset")) { save(profileAction) }
                }
            }
        }
        if (wide) Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
            // The drawing keeps a fixed share of the height; the controls under it scroll rather than squeezing it.
            Column(Modifier.weight(1.2f).fillMaxHeight().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                header(); drawing(Modifier.fillMaxWidth().height((boxHeight * .55f).coerceAtLeast(180.dp))); tools(); summary()
            }
            panel(Modifier.weight(1f))
        }
        // A narrow screen stacks everything, with the action right under the drawing and the rarer controls folded away.
        else Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            header(); drawing(Modifier.fillMaxWidth().height(boxWidth * .62f)); tools()
            CompositionLocalProvider(LocalCompactSettings provides true) { panel(Modifier.fillMaxWidth()) }
            summary()
        }
    }
    failure?.let { message -> androidx.compose.material3.AlertDialog(onDismissRequest = { failure = null }, title = { Text(stringResource(R.string.input_save_failed)) },
        text = { Text(message) }, confirmButton = { PadTextButton(onClick = { failure = null }) { Text(stringResource(R.string.common_ok)) } }) }
}

@Composable
private fun BackHandlerCompat(onBack: () -> Unit) = androidx.activity.compose.BackHandler(onBack = onBack)

/** What an editor saves into and for which orientation, since portrait and landscape keep their own positions. */
@Composable
internal fun editingLabel(scope: String, aspect: Float): String = stringResource(R.string.flow_editing,
    scope + " · " + stringResource(if (aspect > 0f && aspect < 1f) R.string.flow_portrait else R.string.flow_landscape))

@Composable
internal fun ScopePill(text: String) {
    Text(text, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.primary.copy(alpha = .14f)).padding(horizontal = 8.dp, vertical = 4.dp))
}

/** The standard pad, drawn with the selected virtual controller's art; tapping a control picks it. */
@Composable
private fun ControllerDrawing(selected: InputControl, modifier: Modifier, onPick: (InputControl) -> Unit) {
    val context = LocalContext.current
    val pick by rememberUpdatedState(onPick)
    val current by rememberUpdatedState(selected)
    AndroidView(factory = { InputSurfaceEditorView(it).apply { selectOnly = true; setBackgroundColor(android.graphics.Color.TRANSPARENT) } },
        modifier = modifier.testTag("input-buttons-pad"), update = { view ->
            view.onSelect = { id ->
                val control = id?.removePrefix("legacy:")?.let(InputControl::fromId)
                if (control != null) pick(control) else view.selected = "legacy:${current.id}"
            }
            fun place() {
                if (view.width <= 0 || view.height <= 0) return
                val stock = LegacyGamepadLayout(context, view.width, view.height).elements().filter { it.id.startsWith("legacy:") }
                val layout = SavedInputLayout(InputLibraries.OVERLAY, "", stock)
                view.sourceLayout = layout
                view.aspect = view.width.toFloat() / view.height
                view.elements = OnScreenLayout.editorElements(context, layout, view.width, view.height).filter { it.id.startsWith("legacy:") }
            }
            view.onResize = { _, _ -> place() }
            view.selected = "legacy:${selected.id}"
            if (view.elements.isEmpty()) view.post { place() }
        })
}

/** Controls the drawing doesn't show: back buttons, Steam and Quick Access, stick clicks and trackpads. */
@Composable
private fun OtherControls(selected: InputControl, showTitle: Boolean = true, onPick: (InputControl) -> Unit) {
    val others = listOf(InputControl.L3, InputControl.R3, InputControl.L4, InputControl.R4, InputControl.L5, InputControl.R5,
        InputControl.GUIDE, InputControl.QAM, InputControl.LEFT_PAD, InputControl.RIGHT_PAD, InputControl.LEFT_CLICK, InputControl.RIGHT_CLICK)
    if (showTitle) Text(stringResource(R.string.flow_other_controls), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    @OptIn(ExperimentalLayoutApi::class)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (control in others) {
            if (control == selected) PrimaryButton(control.label, compact = true, modifier = Modifier.testTag("input-other-${control.id}")) { onPick(control) }
            else SecondaryButton(control.label, compact = true, modifier = Modifier.testTag("input-other-${control.id}")) { onPick(control) }
        }
    }
}
