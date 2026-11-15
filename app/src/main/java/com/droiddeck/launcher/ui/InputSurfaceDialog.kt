package com.droiddeck.launcher.ui

import android.app.Presentation
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.View
import android.view.Window
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.setViewTreeOnBackPressedDispatcherOwner
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.composed
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import kotlin.math.abs
import kotlin.math.roundToInt
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.droiddeck.launcher.R
import com.droiddeck.launcher.SessionActivity
import com.droiddeck.launcher.input.*
import com.droiddeck.launcher.session.SessionState

private data class SurfaceSnapshot(val elements: List<InputSurfaceElement>, val actions: Map<String, InputAction>,
<<<<<<< HEAD
    val clicks: Map<String, InputAction>, val scale: Float, val aspect: Float, val hidden: Set<InputCommand>, val gamepad: GamepadScaler?)
=======
    val clicks: Map<String, InputAction>, val holds: Map<String, InputAction>, val doubles: Map<String, InputAction>, val scale: Float, val aspect: Float)
>>>>>>> ff2eac3bb (feat(input): hold and double-tap actions, autofire, and physical button bindings for screen keys)

private class GamepadScaler(private val context: android.content.Context, val width: Int, val height: Int,
    private val layout: SavedInputLayout) {
    private fun generator(scale: Float) = LegacyGamepadLayout(context, width, height, scale = scale)
    val ids = generator(1f).elements().map { it.id }.toSet()
    fun stock(scale: Float) = generator(scale).elements()
    private fun placed(scale: Float) = OnScreenLayout.editorElements(context,
        layout.copy(elements = stock(scale), aspect = 0f, rotated = emptyList(), scale = scale), width, height)
    fun rescale(stored: List<InputSurfaceElement>, from: Float, to: Float) =
        if (PadKit.forOverlay(context, layout) == null || OnScreenLayout.generatedSize(context, layout.copy(elements = stored, scale = from), width, height) != null)
            generator(to).rescale(stored, generator(from))
        else rescaleBetween(stored, placed(from), placed(to), stock(from), stock(to))
    fun reset(stored: List<InputSurfaceElement>) = generator(1f).regenerate(stored).associateBy { it.id }.let { placed -> stored.map { placed[it.id] ?: it } }
}

private class SurfaceDraft(val layout: SavedInputLayout, val preset: SavedInputBindings, val defaults: List<InputSurfaceElement>? = null,
    private val defaultsFrame: Float = 0f, private var gamepad: GamepadScaler? = null, snap: Boolean = true) {
    val hasGamepad get() = gamepad != null
    val gamepadFrame get() = gamepad?.let { it.width to it.height }
    var elements by mutableStateOf(layout.elements)
    var actions by mutableStateOf(preset.elements)
    var clicks by mutableStateOf(preset.clicks)
    var holds by mutableStateOf(preset.holds)
    var doubles by mutableStateOf(preset.doubles)
    var selected by mutableStateOf<String?>(null)
    var toolsExpanded by mutableStateOf(false)
    var toolsX by mutableFloatStateOf(-1f)
    var toolsY by mutableFloatStateOf(.02f)
    var snap by mutableStateOf(snap)
    var grid by mutableIntStateOf(0)
    var hidden by mutableStateOf(layout.style.hidden)
    var adding by mutableStateOf(false)
    var properties by mutableStateOf(false)
    var actionPart by mutableStateOf<ElementSource?>(null)
    var history by mutableStateOf<List<SurfaceSnapshot>>(emptyList())
    var canvas by mutableStateOf(IntSize.Zero)
    var layoutScale by mutableFloatStateOf(layout.scale)
    var aspect by mutableFloatStateOf(layout.aspect)
    private var scaleBase by mutableStateOf<Triple<List<InputSurfaceElement>, List<InputSurfaceElement>, Float>?>(null)
    private var scaleValue by mutableIntStateOf(100)
    private var pieceBase by mutableStateOf<Triple<List<InputSurfaceElement>, List<InputSurfaceElement>, Int>?>(null)
    private var pieceLayout: List<InputSurfaceElement>? = null
    private val piece get() = element?.let { e -> (if (elements.any { it.id == e.id }) elements else shown).groupOf(e) }.orEmpty()
    val scaleRange get() = if (piece.isEmpty()) 80..125 else 50..200
    private val rescales get() = gamepad?.let { pad -> elements.any { it.id in pad.ids } } == true
    val scale get() = when {
        piece.isNotEmpty() -> pieceBase?.takeIf { it.second == piece && pieceLayout == elements }?.third ?: 100
        scaleBase?.second == elements -> scaleValue
        rescales -> ((if (canvas.width > 0 && canvas.height > 0 && aspect > 0f && (aspect < 1f) != (canvasAspect < 1f))
            OnScreenLayout.oriented(layout, canvas.width, canvas.height).scale else layoutScale) * 100).roundToInt()
        else -> 100
    }
    val positioned get() = (if (rescales) gamepad!!.reset(elements) else defaults?.let { elements.withPositionsOf(refit(it, defaultsFrame)) })
        ?.takeIf { it != elements || rescales && layoutScale != 1f }

    private fun refit(placed: List<InputSurfaceElement>, from: Float): List<InputSurfaceElement> {
        if (from <= 0f || aspect <= 0f || abs(from / aspect - 1f) < .01f) return placed
        return OnScreenLayout.fit(placed, from, 1f, (aspect * 1000).roundToInt().coerceAtLeast(1), 1000, Rect())
    }
    val element get() = elements.firstOrNull { it.id == selected } ?: shown.firstOrNull { it.id == selected }
<<<<<<< HEAD
    val dirty get() = elements != layout.elements || actions != preset.elements || clicks != preset.clicks || layoutScale != layout.scale ||
        aspect != layout.aspect || hidden != layout.style.hidden
    private var lastAssigned: String? = null
    fun checkpoint() { lastAssigned = null; history = (history + SurfaceSnapshot(elements, actions, clicks, layoutScale, aspect, hidden, gamepad)).takeLast(40) }
    fun undo() {
        val saved = history.lastOrNull() ?: return
        lastAssigned = null
        elements = saved.elements
        actions = saved.actions
        clicks = saved.clicks
        layoutScale = saved.scale
        aspect = saved.aspect
        hidden = saved.hidden
        gamepad = saved.gamepad
        scaleBase = null
        pieceBase = null
        pieceLayout = null
        history = history.dropLast(1)
    }
=======
    val dirty get() = elements != layout.elements || actions != preset.elements || clicks != preset.clicks ||
        holds != preset.holds || doubles != preset.doubles || layoutScale != layout.scale || aspect != layout.aspect
    fun checkpoint() { history = (history + SurfaceSnapshot(elements, actions, clicks, holds, doubles, layoutScale, aspect)).takeLast(40) }
    fun undo() { history.lastOrNull()?.let { elements = it.elements; actions = it.actions; clicks = it.clicks; holds = it.holds; doubles = it.doubles; layoutScale = it.scale; aspect = it.aspect; history = history.dropLast(1) } }
>>>>>>> ff2eac3bb (feat(input): hold and double-tap actions, autofire, and physical button bindings for screen keys)
    private fun adoptDisplayedFrame(context: android.content.Context): Boolean {
        if (canvas.width <= 0 || canvas.height <= 0 || shown.isEmpty() || aspect <= 0f || (aspect < 1f) == (canvasAspect < 1f)) return false
        val open = toolsExpanded
        beginEdit(shown, canvasAspect, gamepad?.let { GamepadScaler(context, canvas.width, canvas.height, layout) })
        toolsExpanded = open
        return true
    }

    fun beginEdit(displayed: List<InputSurfaceElement>, aspect: Float, scaler: GamepadScaler? = gamepad) {
        checkpoint()
        toolsExpanded = false
        elements = OnScreenLayout.editorFrame(layout.copy(elements = elements), displayed)
        if (this.aspect > 0f && aspect > 0f && (this.aspect < 1f) != (aspect < 1f)) layoutScale = OnScreenLayout.oriented(layout, (aspect * 1000).roundToInt(), 1000).scale
        this.aspect = aspect
        scaler?.let { gamepad = it }
    }
    fun scaleAll(context: android.content.Context, percent: Int) {
        val adopted = adoptDisplayedFrame(context)
        val base = scaleBase?.takeIf { it.second == elements } ?: Triple(elements, elements, if (rescales) layoutScale else 0f).also { if (!adopted) checkpoint() }
        val factor = percent / 100f
        val pad = gamepad
        elements = if (base.third > 0f && pad != null) {
            layoutScale = factor
            val others = base.first.filterNot { it.id in pad.ids }.scaled(factor / base.third).associateBy { it.id }
            pad.rescale(base.first, base.third, factor).map { others[it.id] ?: it }
        } else base.first.scaled(factor)
        scaleValue = percent; scaleBase = Triple(base.first, elements, base.third)
    }
    fun scaleSelected(context: android.content.Context, percent: Int) {
        val id = selected ?: return
        val adopted = adoptDisplayedFrame(context)
        val base = pieceBase?.takeIf { it.second == piece && pieceLayout == elements } ?: run {
            if (!adopted && canvas.width > 0 && canvas.height > 0 && shown.isNotEmpty()) {
                val open = toolsExpanded
                beginEdit(shown, canvasAspect)
                toolsExpanded = open
            } else if (!adopted) checkpoint()
            val start = elements.firstOrNull { it.id == id }?.let { elements.groupOf(it) } ?: return
            Triple(start, start, 100)
        }
        val resized = base.first.resizedAroundCentre(percent / 100f)
        val byId = resized.associateBy { it.id }
        elements = elements.map { byId[it.id] ?: it }
        pieceBase = Triple(base.first, resized, percent)
        pieceLayout = elements
    }
    var shown by mutableStateOf<List<InputSurfaceElement>>(emptyList())
    private val canvasAspect get() = canvas.width.toFloat() / canvas.height.coerceAtLeast(1)
    /** The orientation on screen; [aspect] keeps the saved frame until an edit adopts the screen's. */
    val shownAspect get() = if (canvas.width > 0 && canvas.height > 0) canvasAspect else aspect

    private fun stored(id: String): Boolean {
        if (elements.any { it.id == id }) return true
        if (shown.none { it.id == id }) return false
        beginEdit(shown, canvasAspect)
        return true
    }

    fun missing(context: android.content.Context): List<InputSurfaceElement> {
        val pad = gamepad ?: return emptyList()
        if (canvas.width <= 0 || canvas.height <= 0) return emptyList()
        val ids = shown.map { it.id }.toSet()
        return OnScreenLayout.editorElements(context, layout.copy(elements = pad.stock(layoutScale), aspect = 0f, rotated = emptyList(), scale = layoutScale),
            canvas.width, canvas.height).filter { it.id !in ids }
    }

    fun restore(context: android.content.Context, element: InputSurfaceElement) {
        val legacy = gamepad?.stock(layoutScale)?.firstOrNull { it.id == element.id }
        val generated = OnScreenLayout.generatedSize(context, layout.copy(elements = elements), canvas.width, canvas.height) != null
        if (generated && legacy != null) { checkpoint(); elements = elements + legacy }
        else { beginEdit(shown, canvasAspect); elements = elements + element }
        if (element.id == "builtin:keyboard" && actions[element.id] == null) actions = actions + (element.id to InputAction.Command(InputCommand.KEYBOARD))
        selected = element.id
    }

    fun remove(id: String) {
        if (elements.any { it.id == id }) checkpoint() else stored(id)
        elements = elements.filterNot { it.id == id }; actions = actions - id; clicks = clicks - id
        holds = holds - id; doubles = doubles - id; selected = null
    }

    fun update(element: InputSurfaceElement, checkpointed: Boolean = false) {
        val existing = elements.firstOrNull { it.id == element.id }
        if (existing == element) return
        if (existing != null) { if (!checkpointed) { val key = "look/${element.id}"; if (lastAssigned != key) { checkpoint(); lastAssigned = key } } } else if (!stored(element.id)) return
        elements = elements.map { if (it.id == element.id) element else it }
    }

    /** A D-pad arm is part of one control and can't be copied on its own. */
    fun canDuplicate(e: InputSurfaceElement): Boolean {
        if (e.dpadPiece) return false
        val frame = if (elements.any { it.id == e.id }) elements
            else OnScreenLayout.editorFrame(layout.copy(elements = elements), shown)
        return frame.size < 64 && frame.any { it.id == e.id }
    }

    /** Adds a copy of [id] next to it, doing what the original does, and selects it. */
    fun duplicate(id: String) {
        val original = (elements.firstOrNull { it.id == id } ?: shown.firstOrNull { it.id == id })?.takeIf(::canDuplicate) ?: return
        if (elements.any { it.id == id }) checkpoint() else if (!stored(id)) return
        val copy = original.copy(id = newInputId(), control = original.kind.control,
            x = original.x + .03f, y = original.y + .03f).bounded()
        fun resolved(action: InputAction) = if (action is InputAction.Native && action.target == null && original.kind != InputElementKind.DPAD)
            InputAction.Native(original.control) else action
        val action = resolved(action(original)).takeIf { it.validFor(copy) } ?: InputAction.Disabled
        elements = elements + copy
        actions = actions + (copy.id to action)
        if (copy.hasClick) clickAction(original).takeIf { it.validForClick() }?.let { clicks = clicks + (copy.id to it) }
        selected = copy.id
    }

    /** Sets what [id] does (or, with [click], what clicking it does), keeping one undo step per control. */
    fun assign(id: String, action: InputAction, click: Boolean) {
        val e = elements.firstOrNull { it.id == id } ?: shown.firstOrNull { it.id == id } ?: return
        if (if (click) clickAction(e) == action else action(e) == action) return
        val key = "$id/$click"
        if (lastAssigned != key) { checkpoint(); lastAssigned = key }
        stored(id)
        if (click) clicks = clicks + (id to action) else actions = actions + (id to action)
    }

    fun resetPositions(context: android.content.Context) {
        val adopted = adoptDisplayedFrame(context)
        positioned?.let { if (!adopted) checkpoint(); elements = it; if (rescales) layoutScale = 1f }
    }
    fun action(e: InputSurfaceElement) = preset.copy(elements = actions).action(e)
    fun clickAction(e: InputSurfaceElement) = preset.copy(elements = actions, clicks = clicks).clickAction(e)
    fun holdAction(e: InputSurfaceElement) = holds[e.id] ?: InputAction.Disabled
    fun doubleAction(e: InputSurfaceElement) = doubles[e.id] ?: InputAction.Disabled
    fun actionFor(e: InputSurfaceElement, part: ElementSource?) = when (part) {
        ElementSource.CLICK -> clickAction(e)
        ElementSource.HOLD -> holdAction(e)
        ElementSource.DOUBLE -> doubleAction(e)
        null -> action(e)
    }
}

@Composable
internal fun InputSurfaceDialog(profile: String, onDismiss: () -> Unit, onChanged: () -> Unit,
    role: InputRole = InputRole.SECONDARY, layoutId: String? = null, bindingsId: String? = null, initialSelection: String? = null,
    scope: String? = null, gameEdit: GameInputEdit? = null) {
    val context = LocalContext.current
    val host = LocalInputActivity.current ?: context.findActivity() as? ComponentActivity
    val library = remember { InputLibraries.read(context) }
    val savedLayout = remember { library.layouts.first { it.id == (layoutId ?: library.profile(profile).parts.getValue(role).layout) } }
    val savedBindings = remember { library.preset(bindingsId ?: library.profile(profile).binding(role)) }
    val layoutUsers = if (gameEdit == null) library.usersOfLayout(savedLayout.id).size else 1
    val bindingUsers = if (gameEdit == null) library.usersOfBindings(savedBindings.id).size else 1
    val draft = remember {
        val (display, metrics) = InputLibraries.primaryDisplay(context)
        val gamepad = savedLayout.elements.takeIf { e -> e.any { it.id.startsWith("legacy:") } }?.let {
            val (w, h) = OnScreenLayout.generatedSize(context, savedLayout, metrics.widthPixels, metrics.heightPixels) ?: (metrics.widthPixels to metrics.heightPixels)
            GamepadScaler(display, w, h, savedLayout)
        }
        val defaults = InputLibraries.defaultPositions(context, library, savedLayout)
        SurfaceDraft(savedLayout, savedBindings, defaults?.first, defaults?.second ?: 0f, gamepad, ControllerPrefs.snap(context))
            .also { it.grid = ControllerPrefs.editorGrid(context); it.selected = initialSelection }
    }
    val manager = remember { context.getSystemService(DisplayManager::class.java) }
    var revision by remember { mutableIntStateOf(0) }
    var discard by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    val target = remember(revision, role) {
        if (host is SessionActivity) host.inputEditorDisplay(role)
        else if (role == InputRole.PRIMARY) host?.window?.decorView?.display
        else {
            val displays = SecondScreenDisplays.available(manager, host?.window?.decorView?.display?.displayId ?: Display.DEFAULT_DISPLAY)
            manager.getDisplay(displays.firstOrNull { it.id == SessionState.secondScreenDisplay }?.id ?: displays.firstOrNull()?.id ?: -1)
        }
    }
    val remote = target != null && target.displayId != host?.window?.decorView?.display?.displayId
    fun leave() { if (draft.dirty) discard = true else onDismiss() }
    fun save() {
        if (!draft.dirty) {
            onDismiss()
            return
        }
        fun change(library: InputLibrary, layoutId: String, bindingsId: String): InputLibrary {
            val layout = library.layouts.first { it.id == layoutId }
            check(layout.editable)
            val bindings = library.preset(bindingsId)
            // A name cleared while typing keeps the control's earlier name rather than failing the save.
            val named = draft.elements.map { e -> if (e.name.isNotBlank()) e
                else e.copy(name = savedLayout.elements.firstOrNull { it.id == e.id }?.name?.takeIf { it.isNotBlank() } ?: e.control.label) }
            val framed = OnScreenLayout.withFrame(context, layout, named, draft.aspect, draft.layoutScale, draft.gamepadFrame)
            return library.withLayout(framed.copy(style = framed.style.copy(hidden = draft.hidden))).withPreset(bindings.copy(
                    elements = draft.actions.filterKeys { id -> draft.elements.any { it.id == id } },
                    clicks = draft.clicks.filterKeys { id -> draft.elements.any { it.id == id && it.hasClick } },
                ))
        }
        var forked: String? = null
        runCatching {
            InputLibraries.update(context) { latest ->
<<<<<<< HEAD
                if (gameEdit == null) change(latest, savedLayout.id, savedBindings.id)
                else gameEdit.apply(latest) { editable, part ->
                    forked = requireNotNull(part.layout).takeIf { it != savedLayout.id }
                    change(editable, requireNotNull(part.layout), part.bindings)
                }
=======
                val l = latest.layouts.first { it.id == savedLayout.id }
                val p = latest.preset(savedBindings.id)
                latest.withLayout(OnScreenLayout.withFrame(context, l, draft.elements, draft.aspect, draft.layoutScale)).withPreset(p.copy(elements = draft.actions.filterKeys { id -> draft.elements.any { it.id == id } },
                    clicks = draft.clicks.filterKeys { id -> draft.elements.any { it.id == id && it.hasClick } },
                    holds = draft.holds.filterKeys { id -> draft.elements.any { it.id == id && it.hasHold } },
                    doubles = draft.doubles.filterKeys { id -> draft.elements.any { it.id == id && it.hasHold } }))
>>>>>>> ff2eac3bb (feat(input): hold and double-tap actions, autofire, and physical button bindings for screen keys)
            }
        }.onSuccess {
            forked?.let { com.droiddeck.launcher.input.AirTriggerPrefs.copyLayout(context, savedLayout.id, it) }
            onChanged(); onDismiss()
        }.onFailure { failure = it.message ?: context.getString(R.string.input_save_failed) }
    }
    DisposableEffect(manager) {
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(id: Int) { revision++ }
            override fun onDisplayRemoved(id: Int) { revision++ }
            override fun onDisplayChanged(id: Int) = Unit
        }
        manager.registerDisplayListener(listener, Handler(Looper.getMainLooper()))
        onDispose { manager.unregisterDisplayListener(listener) }
    }
    if (remote && host != null) DisposableEffect(target!!.displayId, host) {
        val presentation = SurfaceEditorPresentation(host, target, transparent = host is SessionActivity && role == InputRole.PRIMARY) {
            SurfaceCanvas(draft, transparent = host is SessionActivity && role == InputRole.PRIMARY)
        }
        (host as? SessionActivity)?.inputWindowShown(target.displayId)
        runCatching { presentation.show() }.onFailure { failure = it.message }
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP && !host.screenIsOff()) presentation.hide()
            if (event == Lifecycle.Event.ON_START) runCatching { presentation.show() }
        }
        host.lifecycle.addObserver(observer)
        onDispose {
            host.lifecycle.removeObserver(observer)
            presentation.dismiss()
            (host as? SessionActivity)?.inputWindowClosed(target.displayId)
        }
    }
    // Compose 1.6 custom dialog sizing subtracts system bars even when they are hidden.
    Dialog(onDismissRequest = ::leave, properties = DialogProperties(usePlatformDefaultWidth = true, decorFitsSystemWindows = false)) {
        val editorWindow = (LocalView.current.parent as? DialogWindowProvider)?.window
        DisposableEffect(editorWindow) {
            editorWindow?.prepareInputEditor()
            if (host is SessionActivity && role == InputRole.PRIMARY) editorWindow?.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            onDispose { }
        }
        Surface(Modifier.fillMaxSize(), color = if (host is SessionActivity && role == InputRole.PRIMARY && !draft.properties && !remote)
            androidx.compose.ui.graphics.Color.Transparent else MaterialTheme.colorScheme.surface) {
            val element = draft.element
            BackHandler { if (draft.properties) draft.properties = false else leave() }
            when {
                draft.properties && element != null -> {
                    var properties by remember(element.id) { mutableStateOf(element) }
                    var holdRepeat by remember(element.id) { mutableStateOf(element.repeat) }
                    val menuHost = rememberMenuHost()
                    InputActionEditor(if (draft.actionPart == ElementSource.CLICK) InputControl.A else element.control,
                        draft.actionFor(element, draft.actionPart),
                        when (draft.actionPart) {
                            ElementSource.CLICK -> stringResource(R.string.input_click_name, element.name)
                            ElementSource.HOLD -> stringResource(R.string.input_hold_name, element.name)
                            ElementSource.DOUBLE -> stringResource(R.string.input_double_name, element.name)
                            null -> element.name
                        },
                        onBack = { draft.properties = false }, element = element, click = draft.actionPart == ElementSource.CLICK,
                        tapOnly = draft.actionPart == ElementSource.HOLD || draft.actionPart == ElementSource.DOUBLE,
                        properties = { action ->
                            if (draft.actionPart == null) InputElementProperties(properties, action) { properties = it }
                            if (draft.actionPart == ElementSource.HOLD) ToggleRow(menuHost, "hold-repeat", stringResource(R.string.input_repeat), null, holdRepeat, enabled = !properties.toggle) { holdRepeat = it }
                            if (layoutUsers > 1) Text(stringResource(R.string.input_editor_shared, layoutUsers),
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(bottom = 12.dp))
                        }, detail = if (bindingUsers > 1) stringResource(R.string.input_shared_detail, savedBindings.name, bindingUsers)
                            else "${library.profile(profile).name} · ${roleLabel(role)}", onSave = { action ->
                            draft.checkpoint()
<<<<<<< HEAD
                            if (draft.clickProperties) draft.clicks = draft.clicks + (element.id to action) else draft.actions = draft.actions + (element.id to action)
                            draft.update(properties.copy(name = properties.name.trim().ifBlank { element.name }), checkpointed = true)
=======
                            when (draft.actionPart) {
                                ElementSource.CLICK -> draft.clicks = draft.clicks + (element.id to action)
                                ElementSource.HOLD -> draft.holds = if (action is InputAction.Disabled) draft.holds - element.id else draft.holds + (element.id to action)
                                ElementSource.DOUBLE -> draft.doubles = if (action is InputAction.Disabled) draft.doubles - element.id else draft.doubles + (element.id to action)
                                null -> draft.actions = draft.actions + (element.id to action)
                            }
                            draft.update(properties.copy(name = properties.name.trim().ifBlank { element.name },
                                repeat = if (draft.actionPart == ElementSource.HOLD) holdRepeat else properties.repeat))
>>>>>>> ff2eac3bb (feat(input): hold and double-tap actions, autofire, and physical button bindings for screen keys)
                            draft.properties = false
                        })
                }
                target == null -> SettingsPage(rememberMenuHost(), savedLayout.name, ::leave) {
                    Text(stringResource(R.string.input_display_unavailable))
                    PrimaryButton(stringResource(R.string.input_editor_done)) { save() }
                }
                remote -> SettingsPage(rememberMenuHost(), stringResource(R.string.input_editor_remote), ::leave,
                    lede = if (layoutUsers > 1) stringResource(R.string.input_editor_shared, layoutUsers) else savedLayout.name) {
                    SurfaceToolbar(draft, ::save, ::leave)
                    SurfaceSelection(draft)
                }
                else -> Box(Modifier.fillMaxSize()) {
                    val session = (host as? SessionActivity)?.takeIf { role == InputRole.PRIMARY }
                    var frame by remember(session) { mutableStateOf(session?.inputEditorFrame()) }
                    if (session != null) DisposableEffect(session) {
                        val stop = session.watchInputEditorFrame { frame = session.inputEditorFrame() }
                        onDispose { stop() }
                    }
                    SurfaceCanvas(draft, transparent = host is SessionActivity && role == InputRole.PRIMARY,
                        modifier = frame?.let { Modifier.onScreenFrame(it) } ?: Modifier.fillMaxSize())
                    val selected = draft.element
                    if (selected != null) DockedElementPanel(draft, selected, ::save, scope)
                    else FloatingSurfaceTools(draft, ::save, ::leave, scope)
                }
            }
        }
    }
    if (draft.adding) AlertDialog(onDismissRequest = { draft.adding = false }, title = { Text(stringResource(R.string.input_add_element)) }, confirmButton = {}, text = { Column(Modifier.verticalScroll(rememberScrollState())) {
        for (kind in InputElementKind.entries) PadTextButton(onClick = { draft.checkpoint()
            val w = if (kind.control.dimensions == 2) .4f else .2f
            val h = .3f
            val name = context.getString(kind.label()) + " " + (draft.elements.count { it.kind == kind } + 1)
            val element = InputSurfaceElement(kind.control, (1f - w) / 2, (1f - h) / 2, w, h, newInputId(), kind, name)
            draft.elements = draft.elements + element; draft.selected = element.id
            draft.adding = false; draft.toolsExpanded = false }) { Text(stringResource(kind.label())) }
        val missing = remember(draft.elements, draft.canvas) { draft.missing(context) }
        if (missing.isNotEmpty()) HorizontalDivider()
        for (element in missing) PadTextButton(onClick = { draft.restore(context, element); draft.adding = false; draft.toolsExpanded = false }) {
            Text(PadKit.forOverlay(context, savedLayout)?.name(element.control)?.takeIf { element.name == element.control.label } ?: element.name)
        }
    } })
    if (discard) AlertDialog(onDismissRequest = { discard = false }, title = { Text(stringResource(R.string.input_editor_discard)) },
        confirmButton = { PadTextButton(onClick = onDismiss) { Text(stringResource(R.string.common_ok)) } },
        dismissButton = { PadTextButton(onClick = { discard = false }) { Text(stringResource(R.string.common_cancel)) } })
    failure?.let { AlertDialog(onDismissRequest = { failure = null }, title = { Text(stringResource(R.string.input_save_failed)) }, text = { Text(it) },
        confirmButton = { PadTextButton(onClick = { failure = null }) { Text(stringResource(R.string.common_ok)) } }) }
}

@Composable
private fun SurfaceCanvas(draft: SurfaceDraft, transparent: Boolean = false, modifier: Modifier = Modifier.fillMaxSize()) {
    AndroidView(factory = { InputSurfaceEditorView(it) }, modifier = modifier.testTag("input-layout-canvas"),
        update = { view ->
            view.setBackgroundColor(if (transparent) android.graphics.Color.TRANSPARENT else android.graphics.Color.rgb(10, 11, 13))
            view.style = draft.layout.style.copy(hidden = emptySet()); view.sourceLayout = draft.layout.copy(scale = draft.layoutScale); view.aspect = draft.aspect; view.elements = draft.elements; view.selected = draft.selected; view.snap = draft.snap
            view.isEnabled = !draft.properties && !draft.adding
            view.grid = if (draft.grid > 0) 1f / draft.grid else 0f
            view.onSelect = { if (!draft.properties) draft.selected = it }
            view.onBeginEdit = { e, w, h -> draft.beginEdit(e, w.toFloat() / h, if (draft.hasGamepad) GamepadScaler(view.context, w, h, draft.layout) else null) }
            view.onResize = { w, h -> draft.canvas = IntSize(w, h) }
            view.onDisplayed = { draft.shown = it }
            view.onChange = { changed -> if (!draft.properties) changed.associateBy { it.id }.let { byId -> draft.elements = draft.elements.map { byId[it.id] ?: it } } }

        })
}

@Composable
private fun FloatingSurfaceTools(draft: SurfaceDraft, onSave: () -> Unit, onLeave: () -> Unit, scope: String? = null) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val density = LocalDensity.current
        val screenWidth = with(density) { maxWidth.toPx() }
        val screenHeight = with(density) { maxHeight.toPx() }
        val margin = with(density) { 8.dp.toPx() }
        var panelSize by remember { mutableStateOf(IntSize.Zero) }
        val x = (if (draft.toolsX < 0f) (screenWidth - panelSize.width) / 2f else draft.toolsX * screenWidth)
            .coerceIn(margin, (screenWidth - panelSize.width - margin).coerceAtLeast(margin))
        val y = (draft.toolsY * screenHeight).coerceIn(margin, (screenHeight - panelSize.height - margin).coerceAtLeast(margin))
        val position by rememberUpdatedState(Offset(x, y))
        val expandedWidth = minOf(420.dp, maxWidth - 16.dp)
        val panelWidth by animateDpAsState(if (draft.toolsExpanded) expandedWidth else 152.dp, label = "input-tools-width")
        Surface(Modifier.offset { IntOffset(x.roundToInt(), y.roundToInt()) }
            .width(panelWidth).clipToBounds()
            .heightIn(max = maxHeight - 16.dp).onSizeChanged { panelSize = it },
            shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp, shadowElevation = 10.dp) {
            Column {
                Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).testTag("input-editor-tools")
                    .pointerInput(screenWidth, screenHeight, panelSize) {
                        var dragPosition = Offset.Zero
                        detectDragGestures(onDragStart = { dragPosition = position }) { change, delta ->
                            change.consume()
                            dragPosition = Offset((dragPosition.x + delta.x).coerceIn(margin, (screenWidth - panelSize.width - margin).coerceAtLeast(margin)),
                                (dragPosition.y + delta.y).coerceIn(margin, (screenHeight - panelSize.height - margin).coerceAtLeast(margin)))
                            draft.toolsX = dragPosition.x / screenWidth
                            draft.toolsY = dragPosition.y / screenHeight
                        }
                    }
                    .clickable { draft.toolsExpanded = !draft.toolsExpanded }.padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("⠿", color = MaterialTheme.colorScheme.primary)
                    Text(stringResource(if (draft.toolsExpanded) R.string.input_hide_tools else R.string.input_tools), style = MaterialTheme.typography.titleSmall, maxLines = 1)
                    if (draft.toolsExpanded && scope != null) ScopePill(editingLabel(scope, draft.shownAspect))
                }
                AnimatedVisibility(draft.toolsExpanded, enter = expandVertically(expandFrom = Alignment.Top) + fadeIn(),
                    exit = shrinkVertically(shrinkTowards = Alignment.Top) + fadeOut()) {
                    Column(Modifier.requiredWidth(expandedWidth).verticalScroll(rememberScrollState())) {
                        HorizontalDivider()
                        SurfaceToolbar(draft, onSave, onLeave)
                        HorizontalDivider()
                        SurfaceSelection(draft)
                    }
                }
            }
        }
    }
}

/** The selected control's settings, docked on the side of the screen away from it so it never covers what is being edited. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DockedElementPanel(draft: SurfaceDraft, element: InputSurfaceElement, onSave: () -> Unit, scope: String? = null) {
    val context = LocalContext.current
    val host = rememberMenuHost()
    val onRight = element.x + element.width / 2 < .5f
    var click by remember(element.id) { mutableStateOf(false) }
    val clicking = click && element.hasClick
    val current = if (clicking) draft.clickAction(element) else draft.action(element)
    val actionDraft = remember(element.id, clicking) { InputActionDraft(current) }
    val control = if (clicking) InputControl.A else element.control
    LaunchedEffect(actionDraft.action) {
        if (actionDraft.action.validAs(control, element.takeUnless { clicking }, clicking)) draft.assign(element.id, actionDraft.action, clicking)
    }
    // Undo, or any other change to the saved action, shows here too.
    LaunchedEffect(current) { if (actionDraft.action != current) actionDraft.action = current }
    var appearance by remember(element.id) { mutableStateOf(false) }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        // A tall screen has no room beside a control, so the panel spans the half above or below it instead.
        val tall = maxHeight > maxWidth
        val below = element.y + element.height / 2 < .5f
        val placement = when {
            tall -> Modifier.align(if (below) Alignment.BottomCenter else Alignment.TopCenter).fillMaxWidth().heightIn(max = maxHeight * .46f)
            else -> Modifier.align(if (onRight) Alignment.CenterEnd else Alignment.CenterStart).width(minOf(380.dp, maxWidth * .48f)).fillMaxHeight()
        }
        Surface(placement.padding(8.dp).testTag("input-editor-panel"),
            shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surface, tonalElevation = 6.dp, shadowElevation = 10.dp) {
            CompositionLocalProvider(LocalCompactSettings provides true, LocalNarrowPane provides false) {
            Column {
            Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    // The D-pad is picked by one arm but moves and sizes as one control.
                    Text(if (element.dpadPiece) stringResource(R.string.input_element_dpad) else element.name, style = MaterialTheme.typography.titleMedium,
                        maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    scope?.let { ScopePill(editingLabel(it, draft.shownAspect)) }
                }
                SecondaryButton(stringResource(R.string.input_editor_undo), enabled = draft.history.isNotEmpty(), compact = true) { draft.undo() }
                PrimaryButton(stringResource(R.string.input_editor_done), compact = true, modifier = Modifier.testTag("input-editor-done"), onClick = onSave)
            }
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (element.hasClick) SheetChips(listOf(stringResource(R.string.input_action), stringResource(R.string.input_click_name, element.name)),
                    if (clicking) 1 else 0) { click = it == 1 }
                InputActionFields(host, control, actionDraft, element.takeUnless { clicking }, click = clicking)
                SliderRow(stringResource(R.string.flow_size_control), null, draft.scale, draft.scaleRange, step = 5,
                    format = { "$it%" }, modifier = Modifier.testTag("input-editor-scale")) { draft.scaleSelected(context, it) }
                if (!clicking) {
                    Row(Modifier.fillMaxWidth().focusRow { appearance = !appearance }.padding(horizontal = 10.dp, vertical = 10.dp).testTag("input-editor-appearance"),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.flow_appearance), fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                            style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                        Text(if (appearance) "▾" else "▸", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (appearance) InputElementProperties(element, actionDraft.action) { draft.update(it) }
                }
            }
            // Kept outside the scroll so a short panel on a tall phone never hides them.
            FlowRow(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                SecondaryButton(stringResource(R.string.flow_duplicate), enabled = draft.canDuplicate(element), compact = true,
                    modifier = Modifier.testTag("input-editor-duplicate")) { draft.duplicate(element.id) }
                SecondaryButton(stringResource(R.string.input_remove_element), compact = true) { draft.remove(element.id) }
                SecondaryButton(stringResource(R.string.common_close), compact = true) { draft.selected = null }
            }
            }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SurfaceToolbar(draft: SurfaceDraft, onSave: () -> Unit, onLeave: () -> Unit) {
    val context = LocalContext.current
    val host = rememberMenuHost()
    FlowRow(Modifier.fillMaxWidth().padding(8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        SecondaryButton(stringResource(R.string.common_cancel), compact = true, onClick = onLeave)
        SecondaryButton(stringResource(R.string.input_editor_add), enabled = draft.elements.size < 64, compact = true) { draft.adding = true }
        SecondaryButton(stringResource(R.string.input_editor_undo), enabled = draft.history.isNotEmpty(), compact = true) { draft.undo() }
        if (draft.defaults != null) SecondaryButton(stringResource(R.string.input_reset_positions), enabled = draft.positioned != null, compact = true) { draft.resetPositions(context) }
        PrimaryButton(stringResource(R.string.input_editor_done), compact = true, onClick = onSave)
    }
    if (draft.elements.isNotEmpty()) SliderRow(stringResource(if (draft.element != null) R.string.flow_size_control else R.string.flow_size_layout), null, draft.scale, draft.scaleRange, step = 5,
        format = { "$it%" }, modifier = Modifier.testTag("input-editor-scale")) { if (draft.element != null) draft.scaleSelected(context, it) else draft.scaleAll(context, it) }
    // One choice for both kinds of snapping: lining up with other controls, and lining up with other controls or a grid.
    val snapping = when { draft.grid == 50 -> "fine"; draft.grid == 25 -> "coarse"; draft.snap -> "controls"; else -> "off" }
    ChoiceRow(host, "editor-snap", stringResource(R.string.ctrl_editor_snap), null, listOf("off" to stringResource(R.string.widgets_off),
        "controls" to stringResource(R.string.flow_snap_controls), "fine" to stringResource(R.string.flow_grid_fine),
        "coarse" to stringResource(R.string.flow_grid_coarse)), snapping) { pick ->
        draft.snap = pick != "off"; ControllerPrefs.setSnap(context, draft.snap)
        draft.grid = when (pick) { "fine" -> 50; "coarse" -> 25; else -> 0 }; ControllerPrefs.setEditorGrid(context, draft.grid)
    }
    for (button in QUICK_BUTTONS.filter { b -> draft.elements.any { it.quickButton == b } }) {
        ToggleRow(host, "editor-quick-${button.name.lowercase()}", stringResource(quickButtonLabel(button)), null, button !in draft.hidden) { shown ->
            draft.checkpoint(); draft.hidden = if (shown) draft.hidden - button else draft.hidden + button
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SurfaceSelection(draft: SurfaceDraft) {
    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        draft.element?.let { e ->
            Text(e.name, style = MaterialTheme.typography.titleMedium)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                PrimaryButton(stringResource(R.string.input_properties), compact = true) { draft.actionPart = null; draft.properties = true }
                if (e.hasClick) SecondaryButton(stringResource(R.string.input_click_properties), compact = true) { draft.actionPart = ElementSource.CLICK; draft.properties = true }
                if (e.hasHold && !e.toggle) SecondaryButton(stringResource(R.string.input_hold_properties), compact = true) { draft.actionPart = ElementSource.HOLD; draft.properties = true }
                if (e.hasHold && !e.toggle) SecondaryButton(stringResource(R.string.input_double_properties), compact = true) { draft.actionPart = ElementSource.DOUBLE; draft.properties = true }
                SecondaryButton(stringResource(R.string.input_remove_element), compact = true) { draft.remove(e.id) }
            }
        } ?: Text(stringResource(R.string.flow_editor_hint) + " " + stringResource(if (draft.shownAspect > 0f && draft.shownAspect < 1f) R.string.flow_landscape_separate else R.string.flow_portrait_separate))
    }
}

private fun InputElementKind.label() = when (this) {
    InputElementKind.BUTTON -> R.string.input_element_button
    InputElementKind.STICK -> R.string.input_element_stick
    InputElementKind.TRACKPAD -> R.string.input_element_trackpad
    InputElementKind.DPAD -> R.string.input_element_dpad
    InputElementKind.TRIGGER -> R.string.input_element_trigger
}

private class SurfaceEditorPresentation(private val host: ComponentActivity, display: Display, private val transparent: Boolean, private val content: @Composable () -> Unit) : Presentation(host, display) {
    private var view: ComposeView? = null
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setCancelable(false)
        window?.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        window?.prepareInputEditor()
        window?.decorView?.let {
            it.setViewTreeLifecycleOwner(host); it.setViewTreeViewModelStoreOwner(host)
            it.setViewTreeSavedStateRegistryOwner(host); it.setViewTreeOnBackPressedDispatcherOwner(host)
        }
        window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
        view = ComposeView(context).also { it.setContent { DroidDeckTheme {
            Surface(Modifier.fillMaxSize(), color = if (transparent) androidx.compose.ui.graphics.Color.Transparent else MaterialTheme.colorScheme.surface) { content() }
        } }; setContentView(it) }
    }
    override fun dismiss() { view?.disposeComposition(); view = null; super.dismiss() }
}

@Suppress("DEPRECATION")
internal fun Window.prepareInputEditor() {
    addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or WindowManager.LayoutParams.FLAG_FULLSCREEN)
    setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
    decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
        View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
}

/**
 * Places this node over [frame], given in screen pixels. The session leaves room for system bars that the editor's
 * full-screen window hides, so its controls are laid out in a smaller frame than the editor's own.
 */
private fun Modifier.onScreenFrame(frame: android.graphics.Rect): Modifier = composed {
    val view = LocalView.current
    var origin by remember { mutableStateOf<IntOffset?>(null) }
    onGloballyPositioned { coordinates ->
        val screen = IntArray(2).also(view::getLocationOnScreen)
        val window = IntArray(2).also(view::getLocationInWindow)
        val at = coordinates.positionInWindow()
        origin = IntOffset(screen[0] - window[0] + at.x.roundToInt(), screen[1] - window[1] + at.y.roundToInt())
    }.layout { measurable, constraints ->
        val o = origin
        val width = if (o == null) constraints.maxWidth else frame.width().coerceIn(0, constraints.maxWidth)
        val height = if (o == null) constraints.maxHeight else frame.height().coerceIn(0, constraints.maxHeight)
        val placeable = measurable.measure(Constraints.fixed(width, height))
        layout(constraints.maxWidth, constraints.maxHeight) {
            placeable.place(if (o == null) 0 else frame.left - o.x, if (o == null) 0 else frame.top - o.y)
        }
    }
}
