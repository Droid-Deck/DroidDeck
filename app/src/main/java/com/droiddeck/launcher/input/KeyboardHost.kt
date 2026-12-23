package com.droiddeck.launcher.input

import android.app.Activity
import android.content.Context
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
import java.util.concurrent.atomic.AtomicInteger

class KeyboardHost(
    context: Context,
    private val sendKeyEvent: (KeyEvent) -> Boolean,
    private val sendText: (String, Int, Boolean, Int) -> Unit,
    private val sendTextAtEpoch: ((String, Int, Boolean, Int, Int) -> Unit)? = null,
    private val targetEpoch: () -> Int = { -1 },
    private val recipientGeneration: () -> Int = { 0 },
) : View(context) {
    constructor(activity: Activity) :
        this(
            activity,
            { activity.dispatchKeyEvent(it) },
            { text, recipient, hardware, batch -> WaylandCompositor.textInputCommit(text, recipient, batch, hardware) },
            { text, recipient, hardware, batch, epoch ->
                WaylandCompositor.textInputCommit(text, recipient, epoch, batch, hardware)
            },
            { WaylandCompositor.textInputTargetEpoch() },
        )

    private val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
    var shown = false
        private set
    var imeShowing = false
        private set
    /** Requested and on screen, so physical typing belongs to this Android keyboard. */
    val visible: Boolean
        get() = shown && imeShowing
    var onImeChanged: ((Boolean) -> Unit)? = null
    var onHidden: (() -> Unit)? = null
    val hideMeansDismissal: Boolean
        get() = Build.VERSION.SDK_INT < Build.VERSION_CODES.R || (shown && imeShowing)
    private var composingText = ""
    private var composingCursor = 0
    private var composingRecipient = 0
    private var composingTargetEpoch = -1
    private var deadAccent = 0
    private var deadAccentRecipient = 0
    private var deadAccentEpoch = Int.MIN_VALUE
    private var actionBatch = 0

    /** Groups every message emitted by one Android input callback so cleanup only drops its own submit. */
    private inline fun <T> batched(block: () -> T): T {
        if (actionBatch != 0) return block()
        actionBatch = nextBatchId()
        try {
            return block()
        } finally {
            actionBatch = 0
        }
    }

    init {
        isFocusable = false
        isFocusableInTouchMode = false
        visibility = VISIBLE
        layoutParams = android.widget.FrameLayout.LayoutParams(1, 1)
    }

    override fun onCheckIsTextEditor(): Boolean = shown

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        if (!shown) return null
        // A new input connection must not flush composition buffered for the previous one.
        composingText = ""
        composingCursor = 0
        composingRecipient = recipientGeneration()
        composingTargetEpoch = -1
        deadAccent = 0
        deadAccentRecipient = 0
        deadAccentEpoch = Int.MIN_VALUE
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT
        outAttrs.imeOptions = EditorInfo.IME_ACTION_NONE or EditorInfo.IME_FLAG_NO_FULLSCREEN or
            EditorInfo.IME_FLAG_NO_EXTRACT_UI
        return KeyConnection()
    }

    override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
        onImeVisibility(imeVisibleIn(insets))
        return super.onApplyWindowInsets(insets)
    }

    fun onImeVisibility(visible: Boolean) {
        if (visible == imeShowing) return
        imeShowing = visible
        onImeChanged?.invoke(visible)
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
        shown = true
        isFocusable = true
        isFocusableInTouchMode = true
        requestFocus()
        imm.restartInput(this)
        imm.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
    }

    fun hide() {
        shown = false
        imm.hideSoftInputFromWindow(windowToken, 0)
        isFocusable = false
        isFocusableInTouchMode = false
        clearFocus()
        onHidden?.invoke()
    }

    fun type(text: CharSequence?) = batched {
        emit(text, recipientGeneration(), false)
    }

    /** Sends text for the guest recipient and input source that produced it. */
    private fun emit(text: CharSequence?, recipient: Int, hardware: Boolean,
                     epoch: Int = Int.MIN_VALUE, checked: Boolean = false) {
        if (text.isNullOrEmpty()) return
        val batch = if (actionBatch != 0) actionBatch else nextBatchId()
        // Text and soft editing actions share this queue to preserve IME ordering.
        if (checked && sendTextAtEpoch != null && epoch >= 0) {
            sendTextAtEpoch.invoke(text.toString(), recipient, hardware, batch, epoch)
        } else {
            sendText(text.toString(), recipient, hardware, batch)
        }
    }

    private fun emitHardware(text: CharSequence?, recipient: Int, capturedEpoch: Int) {
        if (capturedEpoch != Int.MIN_VALUE && capturedEpoch >= 0)
            emit(text, recipient, true, capturedEpoch, checked = true)
        else
            emit(text, recipient, true)
    }

    /** Whether [event] is text input for this Android keyboard: a character, dead key or plain editing key. */
    fun handlesHardwareKey(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return false
        val control = hardwareControl(event.keyCode)
        if (control != null) {
            return !event.isShiftPressed && !event.isCtrlPressed && !event.isAltPressed &&
                !event.isMetaPressed && !event.isFunctionPressed && !event.isSymPressed
        }
        if (!printableModifiers(event)) return false
        val ch = event.unicodeChar
        if ((ch and KeyCharacterMap.COMBINING_ACCENT) != 0) return true
        return ch > 0 && !Character.isISOControl(ch)
    }

    /** Types a hardware key press through the Android keyboard; false when a deletion cannot be applied. */
    fun typeHardwareKey(event: KeyEvent, recipient: Int = recipientGeneration(),
                        capturedEpoch: Int = Int.MIN_VALUE): Boolean = batched {
        if (capturedEpoch != Int.MIN_VALUE && capturedEpoch >= 0 &&
            targetEpoch() != capturedEpoch) return@batched true
        val control = hardwareControl(event.keyCode)
        if (control != null) {
            if (control == BACKSPACE || control == FORWARD_DELETE) {
                // A pending dead accent has nothing to delete yet, so the key only cancels it.
                if (cancelDeadAccent(recipient, capturedEpoch)) return@batched true
                return@batched if (control == BACKSPACE) {
                    deleteSurroundingInCodePoints(1, 0, recipient, true, capturedEpoch)
                } else {
                    deleteSurroundingInCodePoints(0, 1, recipient, true, capturedEpoch)
                }
            }
            val epoch = emitPendingText(recipient, true, capturedEpoch) ?: return@batched true
            emit(control.toString(), recipient, true, epoch, checked = true)
            return@batched true
        }
        val ch = event.unicodeChar
        if ((ch and KeyCharacterMap.COMBINING_ACCENT) != 0) {
            val next = ch and KeyCharacterMap.COMBINING_ACCENT_MASK
            val accentEpoch = if (capturedEpoch != Int.MIN_VALUE) capturedEpoch else targetEpoch()
            val pending = if (deadAccent != 0 && deadAccentRecipient == recipient &&
                (deadAccentEpoch == Int.MIN_VALUE || capturedEpoch == Int.MIN_VALUE ||
                    deadAccentEpoch == capturedEpoch)) deadAccent else 0
            val composed = if (pending == 0) 0 else KeyEvent.getDeadChar(pending, next)
            // A successful composition consumes both dead keys; keep the second one only when it cannot compose.
            deadAccent = if (pending != 0 && composed > 0) 0 else next
            deadAccentRecipient = if (deadAccent != 0) recipient else 0
            deadAccentEpoch = if (deadAccent != 0) accentEpoch else Int.MIN_VALUE
            finishComposing(recipient, true, capturedEpoch)
            if (pending != 0) {
                val emitted = if (composed > 0) composed else pending
                emitHardware(String(Character.toChars(emitted)), recipient, capturedEpoch)
            }
            return@batched true
        }
        val accent = takeDeadAccent(recipient, capturedEpoch)
        finishComposing(recipient, true, capturedEpoch)
        if (accent != 0) {
            val composed = KeyEvent.getDeadChar(accent, ch)
            if (composed > 0) {
                emitHardware(String(Character.toChars(composed)), recipient, capturedEpoch)
                return@batched true
            }
            emitHardware(String(Character.toChars(accent)), recipient, capturedEpoch)
        }
        if (ch > 0 && !Character.isISOControl(ch)) {
            emitHardware(String(Character.toChars(ch)), recipient, capturedEpoch)
            return@batched true
        }
        return@batched false
    }

    private fun hardwareControl(keyCode: Int): Char? =
        softControl(keyCode) ?: if (keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) ENTER else null

    private fun printableModifiers(event: KeyEvent): Boolean {
        val meta = event.metaState
        val altGr = (meta and KeyEvent.META_ALT_RIGHT_ON) != 0 && (meta and KeyEvent.META_ALT_LEFT_ON) == 0
        if (event.isMetaPressed || event.isSymPressed || event.isFunctionPressed) return false
        if (event.isCtrlPressed && !altGr) return false
        if (event.isAltPressed && !altGr) return false
        return true
    }

    /** Drops a dead key waiting for its base character. */
    fun cancelHardwareTyping() {
        deadAccent = 0
        deadAccentRecipient = 0
        deadAccentEpoch = Int.MIN_VALUE
    }

    /** Takes the pending dead accent only while it belongs to the given recipient and epoch. */
    private fun takeDeadAccent(recipient: Int, epoch: Int = Int.MIN_VALUE): Int {
        val accent = deadAccent
        val matches = deadAccentRecipient == recipient &&
            (epoch == Int.MIN_VALUE || deadAccentEpoch == Int.MIN_VALUE || deadAccentEpoch == epoch)
        deadAccent = 0
        deadAccentRecipient = 0
        deadAccentEpoch = Int.MIN_VALUE
        return if (accent != 0 && matches) accent else 0
    }

    /** Emits a dead key that is still waiting for its base character. */
    private fun flushDeadAccent(recipient: Int, hardware: Boolean, epoch: Int = Int.MIN_VALUE) {
        val accent = takeDeadAccent(recipient, epoch)
        if (accent != 0)
            emit(String(Character.toChars(accent)), recipient, hardware, epoch,
                checked = epoch != Int.MIN_VALUE && epoch >= 0)
    }

    /** Emits pending text before a control; the whole edit is rejected if its target moved. */
    private fun emitPendingText(recipient: Int, hardware: Boolean,
                                capturedEpoch: Int = Int.MIN_VALUE): Int? {
        if (composingText.isNotEmpty() && composingTargetEpoch >= 0 &&
            targetEpoch() != composingTargetEpoch) {
            composingText = ""
            composingCursor = 0
            composingTargetEpoch = -1
            composingRecipient = 0
            deadAccent = 0
            deadAccentRecipient = 0
            deadAccentEpoch = Int.MIN_VALUE
            return null
        }
        val epoch = when {
            capturedEpoch != Int.MIN_VALUE -> capturedEpoch
            composingText.isNotEmpty() && composingTargetEpoch >= 0 -> composingTargetEpoch
            else -> targetEpoch()
        }
        flushDeadAccent(recipient, hardware, epoch)
        if (!finishComposing(recipient, hardware, epoch)) return null
        return epoch
    }

    /** A deletion only consumes a pending hardware accent; it never edits the guest. */
    private fun cancelDeadAccent(recipient: Int, epoch: Int = Int.MIN_VALUE): Boolean {
        if (deadAccent == 0) return false
        val matches = deadAccentRecipient == recipient &&
            (epoch == Int.MIN_VALUE || deadAccentEpoch == Int.MIN_VALUE || deadAccentEpoch == epoch)
        deadAccent = 0
        deadAccentRecipient = 0
        deadAccentEpoch = Int.MIN_VALUE
        return matches
    }

    private fun finishComposing(recipient: Int, hardware: Boolean,
                                batchEpoch: Int = Int.MIN_VALUE): Boolean {
        val text = composingText
        val epoch = composingTargetEpoch
        composingText = ""
        composingCursor = 0
        composingTargetEpoch = -1
        if (text.isEmpty()) return true
        if (composingRecipient != recipient) return true
        if (epoch >= 0 && targetEpoch() != epoch) return false
        val deliveryEpoch = if (epoch >= 0) epoch
            else if (batchEpoch != Int.MIN_VALUE) batchEpoch else targetEpoch()
        val checked = deliveryEpoch >= 0 && (epoch >= 0 || batchEpoch != Int.MIN_VALUE)
        emit(text, recipient, hardware, deliveryEpoch, checked)
        return true
    }

    /** Composition buffered for a previous guest recipient must not claim an edit. */
    private fun dropStaleComposition(recipient: Int) {
        if (composingText.isNotEmpty() &&
            (composingRecipient != recipient ||
                (composingTargetEpoch >= 0 && targetEpoch() != composingTargetEpoch))) {
            composingText = ""
            composingCursor = 0
            composingTargetEpoch = -1
        }
    }

    private fun deleteSurrounding(beforeLength: Int, afterLength: Int): Boolean =
        deleteSurrounding(beforeLength, afterLength, recipientGeneration(), false)

    private fun deleteSurrounding(beforeLength: Int, afterLength: Int, recipient: Int, hardware: Boolean): Boolean {
        val before = beforeLength.coerceAtLeast(0)
        val after = afterLength.coerceAtLeast(0)
        if (before == 0 && after == 0) return true
        dropStaleComposition(recipient)
        if (cancelDeadAccent(recipient)) return true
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
            recipient,
            hardware,
        )
    }

    private fun deleteSurroundingInCodePoints(beforeLength: Int, afterLength: Int): Boolean =
        deleteSurroundingInCodePoints(beforeLength, afterLength, recipientGeneration(), false)

    private fun deleteSurroundingInCodePoints(
        beforeLength: Int,
        afterLength: Int,
        recipient: Int,
        hardware: Boolean,
        capturedEpoch: Int = Int.MIN_VALUE,
    ): Boolean {
        val before = beforeLength.coerceAtLeast(0)
        val after = afterLength.coerceAtLeast(0)
        if (before == 0 && after == 0) return true
        dropStaleComposition(recipient)
        if (cancelDeadAccent(recipient, capturedEpoch)) return true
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
            recipient,
            hardware,
            capturedEpoch,
        )
    }

    private fun applyDeletion(
        start: Int,
        end: Int,
        guestBefore: Int,
        guestAfter: Int,
        recipient: Int,
        hardware: Boolean,
        capturedEpoch: Int = Int.MIN_VALUE,
    ): Boolean {
        if (guestBefore > 64 || guestAfter > 64) return false
        if (splitsPair(start) || splitsPair(end)) return false
        if (start < end) {
            composingText = composingText.removeRange(start, end)
            composingCursor = start
        }
        val controls = StringBuilder()
        repeat(guestBefore) { controls.append(BACKSPACE) }
        repeat(guestAfter) { controls.append(FORWARD_DELETE) }
        if (controls.isNotEmpty()) {
            if (capturedEpoch != Int.MIN_VALUE && capturedEpoch >= 0)
                emit(controls.toString(), recipient, hardware, capturedEpoch, checked = true)
            else
                emit(controls.toString(), recipient, hardware)
        }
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

    fun tap(keyCode: Int) {
        batched {
            val control = softControl(keyCode)
            if (control != null) {
                emit(control.toString(), recipientGeneration(), false)
                return@batched
            }
            val t = System.currentTimeMillis()
            sendKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, keyCode, 0))
            sendKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_UP, keyCode, 0))
        }
    }

    private inner class KeyConnection : BaseInputConnection(this, false) {
        // A press keeps the route chosen on its first down across repeats and the matching up.
        private val controlRoutes = HashMap<Int, Boolean>()

        override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean = batched {
            val recipient = recipientGeneration()
            val hadComposition = composingText.isNotEmpty()
            val savedEpoch = if (hadComposition) composingTargetEpoch else targetEpoch()
            val staleComposition = hadComposition &&
                (composingRecipient != recipient ||
                    (savedEpoch >= 0 && targetEpoch() != savedEpoch))
            composingText = ""
            composingCursor = 0
            composingTargetEpoch = -1
            deadAccent = 0
            deadAccentRecipient = 0
            deadAccentEpoch = Int.MIN_VALUE
            if (!staleComposition)
                emit(text, recipient, false, savedEpoch, checked = hadComposition && savedEpoch >= 0)
            return@batched true
        }

        override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
            deadAccent = 0
            deadAccentRecipient = 0
            deadAccentEpoch = Int.MIN_VALUE
            val recipient = recipientGeneration()
            if (composingText.isNotEmpty() && composingRecipient != recipient) {
                composingText = ""
                composingCursor = 0
                composingTargetEpoch = -1
                composingRecipient = recipient
                imm.restartInput(this@KeyboardHost)
                return true
            }
            val next = text?.toString().orEmpty()
            if (next.isEmpty()) composingTargetEpoch = -1
            else if (composingText.isEmpty() || composingRecipient != recipient || composingTargetEpoch < 0)
                composingTargetEpoch = targetEpoch()
            composingText = next
            composingRecipient = recipient
            val rawCursor = if (newCursorPosition > 0) {
                composingText.length.toLong() + newCursorPosition - 1L
            } else {
                newCursorPosition.toLong()
            }
            composingCursor = rawCursor.coerceIn(0L, composingText.length.toLong()).toInt()
            return true
        }

        override fun finishComposingText(): Boolean = batched {
            finishComposing(recipientGeneration(), false)
            return@batched true
        }

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean =
            batched { deleteSurrounding(beforeLength, afterLength) }

        override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean =
            batched { deleteSurroundingInCodePoints(beforeLength, afterLength) }

        override fun sendKeyEvent(event: KeyEvent): Boolean = batched {
            val control = softControl(event.keyCode)
            if (control == null) return@batched this@KeyboardHost.sendKeyEvent(event)
            if (event.action == KeyEvent.ACTION_DOWN) {
                val soft = if (event.repeatCount == 0) {
                    val route = !event.isModified()
                    controlRoutes[event.keyCode] = route
                    route
                } else {
                    controlRoutes[event.keyCode] ?: !event.isModified()
                }
                if (!soft) return@batched this@KeyboardHost.sendKeyEvent(event)
                val recipient = recipientGeneration()
                if (control == BACKSPACE || control == FORWARD_DELETE) {
                    if (cancelDeadAccent(recipient)) return@batched true
                } else {
                    val epoch = emitPendingText(recipient, false) ?: return@batched true
                    emit(control.toString(), recipient, false, epoch, checked = true)
                    return@batched true
                }
                emit(control.toString(), recipient, false)
                return@batched true
            }
            if (event.action == KeyEvent.ACTION_UP) {
                val soft = controlRoutes.remove(event.keyCode) ?: !event.isModified()
                if (soft) return@batched true
                return@batched this@KeyboardHost.sendKeyEvent(event)
            }
            return@batched this@KeyboardHost.sendKeyEvent(event)
        }

        override fun performEditorAction(actionCode: Int): Boolean = batched {
            val recipient = recipientGeneration()
            val epoch = emitPendingText(recipient, false) ?: return@batched true
            emit(ENTER.toString(), recipient, false, epoch, checked = true)
            return@batched true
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
        // Shared by every host so two keyboards cannot reuse a batch id in the same queue.
        private val batchCounter = AtomicInteger(1)

        // Control characters represent editing keys on the guest text channel.
        const val ENTER = '\r'
        const val BACKSPACE = '\b'
        const val FORWARD_DELETE = '\u007f'
        const val TAB = '\t'

        private fun nextBatchId(): Int {
            val id = batchCounter.getAndIncrement()
            if (id > 0) return id
            batchCounter.set(2)
            return 1
        }
    }
}

@Suppress("DEPRECATION")
internal fun imeVisibleIn(insets: WindowInsets): Boolean =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        insets.isVisible(WindowInsets.Type.ime())
    } else {
        insets.systemWindowInsetBottom > insets.stableInsetBottom
    }
