package com.droiddeck.launcher.input

import android.app.Activity
import android.content.Context
import android.graphics.Rect
import android.os.Build
import android.text.InputType
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import com.droiddeck.launcher.wayland.WaylandCompositor

class KeyboardHost(
    context: Context,
    private val sendKeyEvent: (KeyEvent) -> Boolean,
    private val sendText: (String) -> Unit,
) : View(context) {
    constructor(activity: Activity) :
        this(activity, { activity.dispatchKeyEvent(it) }, { WaylandCompositor.textInputCommit(it) })

    private val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
    var shown = false
        private set
    var imeShowing = false
        private set
    /** Requested and on screen, so physical typing belongs to this Android keyboard. */
    val visible: Boolean
        get() = shown && imeShowing
    var onImeChanged: ((Boolean) -> Unit)? = null
    val hideMeansDismissal: Boolean
        get() = Build.VERSION.SDK_INT < Build.VERSION_CODES.R || (shown && imeShowing)
    private data class HardwareKey(val deviceId: Int, val keyCode: Int)
    private class HardwarePress(val downTime: Long, val connectionId: Int,
                                var cancelled: Boolean = false)
    private val hardwarePresses = HashMap<HardwareKey, HardwarePress>()
    private var activeConnection: KeyConnection? = null
    private var activeConnectionId = 0
    private var deadAccent = 0

    init {
        isFocusable = false
        isFocusableInTouchMode = false
        visibility = VISIBLE
        layoutParams = android.widget.FrameLayout.LayoutParams(1, 1)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            viewTreeObserver.addOnGlobalLayoutListener {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) updateLegacyImeVisibility()
            }
        }
    }

    override fun onCheckIsTextEditor(): Boolean = shown

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        if (!shown) return null
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT
        outAttrs.imeOptions = EditorInfo.IME_ACTION_NONE or EditorInfo.IME_FLAG_NO_FULLSCREEN or
            EditorInfo.IME_FLAG_NO_EXTRACT_UI
        return KeyConnection().also {
            activeConnection = it
            activeConnectionId += 1
            cancelHardwareTyping()
        }
    }

    override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            setImeVisible(insets.isVisible(WindowInsets.Type.ime()))
        } else {
            updateLegacyImeVisibility()
        }
        return super.onApplyWindowInsets(insets)
    }

    private fun setImeVisible(visible: Boolean) {
        if (visible == imeShowing) return
        imeShowing = visible
        if (!visible) cancelHardwareTyping()
        onImeChanged?.invoke(visible)
    }

    private fun updateLegacyImeVisibility() {
        val rootView = rootView
        val display = resources.displayMetrics
        if (display.heightPixels <= 0) return
        val frame = Rect()
        rootView.getWindowVisibleDisplayFrame(frame)
        if (frame.bottom <= 0) return
        val hidden = display.heightPixels - frame.bottom
        val threshold = maxOf((display.heightPixels * 0.15f).toInt(), (display.density * 96f).toInt())
        setImeVisible(hidden > threshold)
    }

    override fun onKeyPreIme(keyCode: Int, event: KeyEvent): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R || keyCode != KeyEvent.KEYCODE_BACK || !shown) {
            return super.onKeyPreIme(keyCode, event)
        }
        if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) {
            hide()
            onImeChanged?.invoke(false)
        }
        return true
    }

    fun toggle() = if (shown && imeVisible()) hide() else show()

    private fun imeVisible() = Build.VERSION.SDK_INT < Build.VERSION_CODES.R ||
        rootWindowInsets?.isVisible(WindowInsets.Type.ime()) != false

    fun show() {
        cancelHardwareTyping()
        shown = true
        isFocusable = true
        isFocusableInTouchMode = true
        requestFocus()
        imm.restartInput(this)
        imm.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
    }

    fun hide() {
        cancelHardwareTyping()
        shown = false
        imm.hideSoftInputFromWindow(windowToken, 0)
        isFocusable = false
        isFocusableInTouchMode = false
        clearFocus()
    }

    fun type(text: CharSequence?) {
        if (text.isNullOrEmpty()) return
        // Text and soft editing actions share this queue to preserve IME ordering.
        sendText(text.toString())
    }

    /**
     * Types a physical keyboard event through this Android keyboard while it is on screen.
     * Returns false for navigation, shortcuts and modifiers, which keep their guest key route.
     * A press that was taken keeps ownership of its repeats and release even if visibility changes.
     */
    fun typeHardwareKey(event: KeyEvent): Boolean {
        val key = HardwareKey(event.deviceId, event.keyCode)
        if (event.action == KeyEvent.ACTION_UP) {
            val press = hardwarePresses.remove(key) ?: return false
            return press.downTime == event.downTime
        }
        if (event.action != KeyEvent.ACTION_DOWN) return false
        val existing = hardwarePresses[key]
        if (event.repeatCount > 0) {
            val press = existing ?: return false
            if (press.cancelled || press.connectionId != activeConnectionId ||
                press.downTime != event.downTime) return true
            if (!visible) return true
            sendHardwareEvent(event)
            return true
        }
        if (existing != null && existing.downTime == event.downTime) return true
        if (existing != null) hardwarePresses.remove(key)
        if (!visible || !canTypeHardware(event)) return false
        if (!sendHardwareEvent(event)) return false
        hardwarePresses[key] = HardwarePress(event.downTime, activeConnectionId)
        return true
    }

    private fun canTypeHardware(event: KeyEvent): Boolean {
        val meta = event.metaState
        val altGr = (meta and KeyEvent.META_ALT_RIGHT_ON) != 0 &&
            (meta and KeyEvent.META_ALT_LEFT_ON) == 0
        if (event.isMetaPressed || event.isSymPressed || event.isFunctionPressed) return false
        if (event.isCtrlPressed && !altGr) return false
        if (event.isAltPressed && !altGr) return false
        val control = hardwareControl(event.keyCode)
        if (control != null) return !event.isShiftPressed && !event.isAltPressed
        val ch = event.unicodeChar
        if ((ch and KeyCharacterMap.COMBINING_ACCENT) != 0) return true
        return ch > 0 && !Character.isISOControl(ch)
    }

    private fun hardwareControl(keyCode: Int): Char? =
        softControl(keyCode) ?: if (keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) ENTER else null

    private fun sendHardwareEvent(event: KeyEvent): Boolean {
        val control = hardwareControl(event.keyCode)
        if (control != null) {
            if (control == BACKSPACE || control == FORWARD_DELETE) {
                if (deadAccent != 0) {
                    deadAccent = 0
                    return true
                }
                val connection = activeConnection
                if (connection != null) {
                    return if (control == BACKSPACE) connection.deleteSurroundingTextInCodePoints(1, 0)
                    else connection.deleteSurroundingTextInCodePoints(0, 1)
                }
                type(control.toString())
                return true
            }
            if (deadAccent != 0) {
                val accent = deadAccent
                deadAccent = 0
                type(String(Character.toChars(accent)))
            }
            activeConnection?.finishComposingText()
            type(control.toString())
            return true
        }
        val ch = event.unicodeChar
        if ((ch and KeyCharacterMap.COMBINING_ACCENT) != 0) {
            val next = ch and KeyCharacterMap.COMBINING_ACCENT_MASK
            val pending = deadAccent
            val composed = if (pending != 0) KeyEvent.getDeadChar(pending, next) else 0
            deadAccent = if (pending != 0 && composed > 0) 0 else next
            if (pending != 0) {
                activeConnection?.finishComposingText()
                type(String(Character.toChars(if (composed > 0) composed else pending)))
            }
            return true
        }
        if (ch <= 0 || Character.isISOControl(ch)) return false
        val pending = deadAccent
        deadAccent = 0
        activeConnection?.finishComposingText()
        if (pending != 0) {
            val composed = KeyEvent.getDeadChar(pending, ch)
            if (composed > 0) {
                type(String(Character.toChars(composed)))
                return true
            }
            type(String(Character.toChars(pending)))
        }
        type(String(Character.toChars(ch)))
        return true
    }

    /** Drops hardware keys taken while the keyboard was on screen; their releases must not reach the guest. */
    fun cancelHardwareTyping() {
        deadAccent = 0
        for (press in hardwarePresses.values) press.cancelled = true
    }

    fun tap(keyCode: Int) {
        val control = softControl(keyCode)
        if (control != null) {
            sendText(control.toString())
            return
        }
        val t = System.currentTimeMillis()
        sendKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, keyCode, 0))
        sendKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_UP, keyCode, 0))
    }

    private inner class KeyConnection : BaseInputConnection(this, false) {
        // A press keeps the route chosen on its first down across repeats and the matching up.
        private val controlRoutes = HashMap<Int, Boolean>()

        private var composingText = ""
        private var composingCursor = 0

        override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
            composingText = ""
            composingCursor = 0
            type(text)
            return true
        }

        override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
            composingText = text?.toString().orEmpty()
            val rawCursor = if (newCursorPosition > 0) {
                composingText.length.toLong() + newCursorPosition - 1L
            } else {
                newCursorPosition.toLong()
            }
            composingCursor = rawCursor.coerceIn(0L, composingText.length.toLong()).toInt()
            return true
        }

        override fun finishComposingText(): Boolean {
            val text = composingText
            composingText = ""
            composingCursor = 0
            type(text)
            return true
        }

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
            val before = beforeLength.coerceAtLeast(0)
            val after = afterLength.coerceAtLeast(0)
            if (before == 0 && after == 0) return true
            val consumedBefore = minOf(before, composingCursor)
            val consumedAfter = minOf(after, composingText.length - composingCursor)
            val guestBefore = before - consumedBefore
            val guestAfter = after - consumedAfter
            if (guestBefore > 1 || guestAfter > 1) return false
            return applyDeletion(
                composingCursor - consumedBefore,
                composingCursor + consumedAfter,
                guestBefore,
                guestAfter,
            )
        }

        override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean {
            val before = beforeLength.coerceAtLeast(0)
            val after = afterLength.coerceAtLeast(0)
            if (before == 0 && after == 0) return true
            if (splitsPair(composingCursor)) return false
            val text = composingText
            val beforePoints = Character.codePointCount(text, 0, composingCursor)
            val afterPoints = Character.codePointCount(text, composingCursor, text.length)
            val consumedBefore = minOf(before, beforePoints)
            val consumedAfter = minOf(after, afterPoints)
            val start = Character.offsetByCodePoints(text, composingCursor, -consumedBefore)
            val end = Character.offsetByCodePoints(text, composingCursor, consumedAfter)
            if (hasUnpairedSurrogate(text, start, end)) return false
            return applyDeletion(
                start,
                end,
                before - consumedBefore,
                after - consumedAfter,
            )
        }

        private fun applyDeletion(start: Int, end: Int, guestBefore: Int, guestAfter: Int): Boolean {
            if (guestBefore > 64 || guestAfter > 64) return false
            if (splitsPair(start) || splitsPair(end)) return false
            if (start < end) {
                composingText = composingText.removeRange(start, end)
                composingCursor = start
            }
            val controls = StringBuilder()
            repeat(guestBefore) { controls.append(BACKSPACE) }
            repeat(guestAfter) { controls.append(FORWARD_DELETE) }
            if (controls.isNotEmpty()) sendText(controls.toString())
            return true
        }

        private fun splitsPair(index: Int): Boolean =
            index > 0 && index < composingText.length &&
                composingText[index - 1].isHighSurrogate() && composingText[index].isLowSurrogate()

        private fun hasUnpairedSurrogate(text: CharSequence, start: Int, end: Int): Boolean {
            var i = start
            while (i < end) {
                val c = text[i]
                if (c.isHighSurrogate()) {
                    if (i + 1 >= end || !text[i + 1].isLowSurrogate()) return true
                    i += 2
                } else if (c.isLowSurrogate()) {
                    return true
                } else {
                    i++
                }
            }
            return false
        }

        override fun sendKeyEvent(event: KeyEvent): Boolean {
            val control = softControl(event.keyCode)
            if (control == null) return this@KeyboardHost.sendKeyEvent(event)
            if (event.action == KeyEvent.ACTION_DOWN) {
                val soft = if (event.repeatCount == 0) {
                    val route = !event.isModified()
                    controlRoutes[event.keyCode] = route
                    route
                } else {
                    controlRoutes[event.keyCode] ?: !event.isModified()
                }
                if (!soft) return this@KeyboardHost.sendKeyEvent(event)
                if (control == ENTER) finishComposingText()
                sendText(control.toString())
                return true
            }
            if (event.action == KeyEvent.ACTION_UP) {
                val soft = controlRoutes.remove(event.keyCode) ?: !event.isModified()
                if (soft) return true
                return this@KeyboardHost.sendKeyEvent(event)
            }
            return this@KeyboardHost.sendKeyEvent(event)
        }

        override fun performEditorAction(actionCode: Int): Boolean {
            finishComposingText()
            sendText(ENTER.toString())
            return true
        }

        override fun getTextBeforeCursor(n: Int, flags: Int): CharSequence = ""
        override fun getTextAfterCursor(n: Int, flags: Int): CharSequence = ""
        override fun getSelectedText(flags: Int): CharSequence? = null
    }

    private fun softControl(keyCode: Int): Char? = when (keyCode) {
        KeyEvent.KEYCODE_DEL -> BACKSPACE
        KeyEvent.KEYCODE_FORWARD_DEL -> FORWARD_DELETE
        KeyEvent.KEYCODE_ENTER -> ENTER
        KeyEvent.KEYCODE_TAB -> TAB
        else -> null
    }

    private fun KeyEvent.isModified(): Boolean =
        isCtrlPressed || isShiftPressed || isAltPressed || isMetaPressed

    private companion object {
        // Control characters represent editing keys on the guest text channel.
        const val ENTER = '\r'
        const val BACKSPACE = '\b'
        const val FORWARD_DELETE = '\u007f'
        const val TAB = '\t'
    }
}
