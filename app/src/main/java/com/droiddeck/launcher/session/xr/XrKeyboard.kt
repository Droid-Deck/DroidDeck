package com.droiddeck.launcher.session.xr

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.material.icons.outlined.KeyboardHide
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.EditCommand
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.ImeOptions
import androidx.compose.ui.text.input.PlatformTextInputService
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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

    /** Return sends when the field asks for an action, and starts a new line otherwise. */
    fun returnSends(options: ImeOptions) = options.imeAction != ImeAction.Default && options.imeAction != ImeAction.None &&
        options.singleLine
}

@Composable
internal fun XrKeyboard(request: TypingRequest, onHide: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    var shift by remember { mutableStateOf(false) }
    var numbers by remember { mutableStateOf(false) }
    fun type(text: String) {
        request.send(XrKeys.insert(request.value, text))
        if (shift) shift = false
    }
    Column(
        Modifier.fillMaxSize().clip(RoundedCornerShape(18.dp)).background(colors.background).padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        XrKeys.rows(numbers, shift).forEachIndexed { index, row ->
            Row(Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (index == 2) KeyIcon(Icons.Outlined.KeyboardArrowUp, active = shift, weight = 1.5f) { shift = !shift }
                row.forEach { key -> Key(key.toString()) { type(key.toString()) } }
                if (index == 2) KeyIcon(Icons.AutoMirrored.Outlined.Backspace, weight = 1.5f) { request.send(XrKeys.backspace(request.value)) }
            }
        }
        Row(Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Key(if (numbers) "abc" else "?123", weight = 1.5f) { numbers = !numbers }
            Key(",") { type(",") }
            Key(" ", weight = 5f) { type(" ") }
            Key(".") { type(".") }
            KeyIcon(Icons.AutoMirrored.Outlined.KeyboardReturn, weight = 1.5f) {
                if (XrKeys.returnSends(request.imeOptions)) request.action() else type("\n")
            }
            KeyIcon(Icons.Outlined.KeyboardHide, weight = 1.2f, onClick = onHide)
        }
    }
}

@Composable
private fun RowScope.Key(label: String, weight: Float = 1f, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier.weight(weight).fillMaxHeight().clip(RoundedCornerShape(8.dp)).background(colors.surfaceVariant).clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Text(label, color = colors.onSurface, fontSize = 22.sp) }
}

@Composable
private fun RowScope.KeyIcon(icon: ImageVector, active: Boolean = false, weight: Float = 1f, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier.weight(weight).fillMaxHeight().clip(RoundedCornerShape(8.dp))
            .background(if (active) colors.primary else colors.surfaceVariant).clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, null, tint = if (active) colors.onPrimary else colors.onSurface) }
}
