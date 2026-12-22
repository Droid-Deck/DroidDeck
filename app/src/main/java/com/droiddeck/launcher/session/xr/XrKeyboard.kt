package com.droiddeck.launcher.session.xr

import android.view.KeyEvent
import androidx.compose.ui.res.stringResource
import com.droiddeck.launcher.R
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Backspace
import androidx.compose.material.icons.automirrored.outlined.KeyboardReturn
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.EditCommand
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.ImeOptions
import androidx.compose.ui.text.input.PlatformTextInputService
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.droiddeck.launcher.input.PC_KEY_ROWS
import kotlinx.coroutines.delay
import com.droiddeck.launcher.ui.TypingRequest

/** Sends text fields in the floating panels to [XrKeyboard], since the system keyboard cannot show in the immersive view. */
internal class XrTextInput : PlatformTextInputService {
    private var request: TypingRequest? = null

    override fun startInput(
        value: TextFieldValue, imeOptions: ImeOptions,
        onEditCommand: (List<EditCommand>) -> Unit, onImeActionPerformed: (ImeAction) -> Unit,
    ) {
        val next = TypingRequest(value, imeOptions, { onEditCommand(TypingRequest.editsFor(it)) }, onImeActionPerformed)
        request = next
        XrPanels.startTyping(next)
    }

    override fun stopInput() {
        request?.let { XrPanels.stopTyping(it) }
        request = null
    }

    override fun showSoftwareKeyboard() {
        request?.let { XrPanels.startTyping(it) }
    }

    override fun hideSoftwareKeyboard() {
        request?.let { XrPanels.stopTyping(it) }
    }

    override fun updateState(oldValue: TextFieldValue?, newValue: TextFieldValue) {
        request?.value = newValue
    }
}

internal object XrKeys {
    private val letters = listOf("qwertyuiop", "asdfghjkl", "zxcvbnm")
    private val symbols = listOf("1234567890", "@#&*-+=()", "!?:;'\"/,")

    fun rows(numbers: Boolean, shift: Boolean): List<String> =
        (if (numbers) symbols else letters).map { if (shift && !numbers) it.uppercase() else it }

    fun insert(value: TextFieldValue, text: String): TextFieldValue {
        val start = minOf(value.selection.start, value.selection.end)
        val end = maxOf(value.selection.start, value.selection.end)
        val next = value.text.substring(0, start) + text + value.text.substring(end)
        return TextFieldValue(next, TextRange(start + text.length))
    }

    fun backspace(value: TextFieldValue): TextFieldValue {
        val start = minOf(value.selection.start, value.selection.end)
        val end = maxOf(value.selection.start, value.selection.end)
        if (start != end) return TextFieldValue(value.text.substring(0, start) + value.text.substring(end), TextRange(start))
        if (start == 0) return value
        val cut = value.text.offsetByCodePoints(start, -1)
        return TextFieldValue(value.text.substring(0, cut) + value.text.substring(start), TextRange(cut))
    }

    const val REPEAT_DELAY_MS = 450L
    const val REPEAT_MS = 50L

    /** Return sends when the field asks for an action, and starts a new line otherwise. */
    fun returnSends(options: ImeOptions) = options.imeAction != ImeAction.Default && options.imeAction != ImeAction.None &&
        options.singleLine
}

/** Where the laser keyboard's keys go: a text field in a panel, or the game. */
internal interface XrKeyTarget {
    fun type(text: String)
    fun backspace()
    fun enter()
}

internal class XrFieldTarget(private val request: TypingRequest) : XrKeyTarget {
    override fun type(text: String) = request.send(XrKeys.insert(request.value, text))
    override fun backspace() = request.send(XrKeys.backspace(request.value))
    override fun enter() = if (XrKeys.returnSends(request.imeOptions)) request.action() else type("\n")
}

internal class XrGameTarget(private val host: XrMenuHost) : XrKeyTarget {
    override fun type(text: String) = host.xrTypeText(text)
    override fun backspace() = host.xrTapKey(KeyEvent.KEYCODE_DEL)
    override fun enter() = host.xrTapKey(KeyEvent.KEYCODE_ENTER)
}

/**
 * DroidDeck's PC keyboard typing into a panel's text field: the keys that make a character type it,
 * Backspace, Enter and Space edit, and Shift and Caps Lock pick the case. The rest have nothing to do there.
 */
internal class XrPcText(private val target: XrKeyTarget, private val timer: XrTimer = XrTimer.Main) {
    private val keys = PC_KEY_ROWS.flatten()
        .filter { it.labelRes == 0 && it.label.length == 1 && it.code !in ARROWS }
        .associateBy { it.code }
    private val shifts = mutableSetOf<Int>()
    private var caps = false
    private var stopRepeat: (() -> Unit)? = null

    fun key(code: Int, down: Boolean) {
        if (code == LEFT_SHIFT || code == RIGHT_SHIFT) {
            if (down) shifts += code else shifts -= code
            return
        }
        if (!down && code != BACKSPACE) return
        stopRepeat?.invoke()
        stopRepeat = null
        if (!down) return
        val shifted = shifts.isNotEmpty()
        when (code) {
            BACKSPACE -> {
                target.backspace()
                stopRepeat = timer.after(XrKeys.REPEAT_DELAY_MS, ::repeatBackspace)
            }
            ENTER -> target.enter()
            SPACE -> target.type(" ")
            CAPS -> caps = !caps
            else -> keys[code]?.let { key ->
                target.type(when {
                    shifted && key.shifted != null -> key.shifted
                    key.label[0].isLetter() && (shifted xor caps) -> key.label.uppercase()
                    else -> key.label
                })
            }
        }
    }

    private fun repeatBackspace() {
        target.backspace()
        stopRepeat = timer.after(XrKeys.REPEAT_MS, ::repeatBackspace)
    }

    private companion object {
        const val LEFT_SHIFT = 42
        const val RIGHT_SHIFT = 54
        const val BACKSPACE = 14
        const val ENTER = 28
        const val SPACE = 57
        const val CAPS = 58
        val ARROWS = setOf(103, 105, 106, 108)
    }
}

/** Runs an action later on the main thread; the function it returns cancels it. */
internal fun interface XrTimer {
    fun after(ms: Long, action: () -> Unit): () -> Unit

    companion object {
        private val handler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
        val Main = XrTimer { ms, action ->
            val runnable = Runnable(action)
            handler.postDelayed(runnable, ms)
            ({ handler.removeCallbacks(runnable) })
        }
    }
}

/** The Android-style text keyboard. */
@Composable
internal fun XrKeyboard(target: XrKeyTarget) {
    var shift by remember { mutableStateOf(false) }
    var numbers by remember { mutableStateOf(false) }
    fun type(text: String) {
        target.type(text)
        if (shift) shift = false
    }
    Column(Modifier.fillMaxSize().padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        XrKeys.rows(numbers, shift).forEachIndexed { index, row ->
            Row(Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (index == 2) KeyIcon(Icons.Outlined.KeyboardArrowUp, stringResource(R.string.pckb_key_shift), active = shift, weight = 1.5f) { shift = !shift }
                row.forEach { key -> Key(key.toString()) { type(key.toString()) } }
                if (index == 2) KeyIcon(Icons.AutoMirrored.Outlined.Backspace, stringResource(R.string.pckb_key_backspace), weight = 1.5f, repeats = true) { target.backspace() }
            }
        }
        Row(Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Key(if (numbers) "abc" else "?123", weight = 1.5f) { numbers = !numbers }
            Key(",") { type(",") }
            Key(" ", weight = 5f) { type(" ") }
            Key(".") { type(".") }
            KeyIcon(Icons.AutoMirrored.Outlined.KeyboardReturn, stringResource(R.string.pckb_key_enter), weight = 1.5f) { target.enter() }
        }
    }
}

/** A key that lights while the laser is over it and dips while it is pressed; [repeats] keeps acting while held. */
@Composable
private fun RowScope.KeyBox(
    weight: Float, active: Boolean, onClick: () -> Unit, repeats: Boolean = false, content: @Composable (Color) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val source = remember { MutableInteractionSource() }
    val (pointedAt, pointed) = rememberXrPointed()
    val hovered = pointed.value
    val pressed by source.collectIsPressedAsState()
    val action by rememberUpdatedState(onClick)
    var repeated by remember { mutableStateOf(false) }
    if (repeats) LaunchedEffect(pressed) {
        if (!pressed) return@LaunchedEffect
        repeated = false
        delay(XrKeys.REPEAT_DELAY_MS)
        repeated = true
        while (true) {
            action()
            delay(XrKeys.REPEAT_MS)
        }
    }
    val fill by animateColorAsState(
        when {
            pressed -> colors.primary
            active -> colors.primary.copy(alpha = 0.8f)
            hovered -> colors.onSurface.copy(alpha = 0.22f).compositeOver(colors.surfaceVariant)
            else -> colors.surfaceVariant
        }, tween(if (pressed) 40 else 140), label = "keyFill",
    )
    val scale by animateFloatAsState(if (pressed) 0.9f else if (hovered) 1.05f else 1f, tween(if (pressed) 40 else 140), label = "keyScale")
    Box(
        Modifier.weight(weight).fillMaxHeight()
            .then(pointedAt)
            .graphicsLayer { scaleX = 1f + (scale - 1f) * size.height / size.width; scaleY = scale }
            .clip(RoundedCornerShape(8.dp)).background(fill)
            .border(if (hovered) 2.dp else 0.dp, if (hovered) colors.primary else Color.Transparent, RoundedCornerShape(8.dp))
            .clickable(interactionSource = source, indication = null) { if (repeated) repeated = false else onClick() },
        contentAlignment = Alignment.Center,
    ) { content(if (pressed || active) colors.onPrimary else colors.onSurface) }
}

@Composable
private fun RowScope.Key(label: String, weight: Float = 1f, onClick: () -> Unit) =
    KeyBox(weight, active = false, onClick) { tint -> Text(label, color = tint, fontSize = 22.sp, maxLines = 1) }

@Composable
private fun RowScope.KeyIcon(icon: ImageVector, label: String, active: Boolean = false, weight: Float = 1f, repeats: Boolean = false, onClick: () -> Unit) =
    KeyBox(weight, active, onClick, repeats) { tint -> Icon(icon, label, tint = tint) }
