package com.droiddeck.launcher.input

import android.app.Activity
import android.content.Context
import android.os.Looper
import android.text.InputType
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.InputDevice
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.util.ReflectionHelpers
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class KeyboardHostTest {
    private lateinit var activity: Activity
    private lateinit var imm: InputMethodManager
    private lateinit var host: KeyboardHost
    private val keys = mutableListOf<KeyEvent>()
    private val texts = mutableListOf<String>()

    @Before fun setUp() {
        activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        host = KeyboardHost(activity, { keys += it; true }, { text, _, _, _ -> texts += text })
        activity.setContentView(FrameLayout(activity).apply { addView(host) })
        idle()
    }

    @Config(sdk = [33])
    @Test fun toggleShowsAKeyboardTheSystemDismissed() {
        host.show()
        idle()
        imm.hideSoftInputFromWindow(host.windowToken, 0)
        idle()
        host.toggle()
        idle()
        assertTrue(shadowOf(imm).isSoftInputVisible)
        assertTrue(host.shown)
    }

    @Config(sdk = [33])
    @Test fun shownEditorIsNotDescribedAsAPasswordField() {
        host.show()
        idle()

        val attrs = EditorInfo()
        val connection = host.onCreateInputConnection(attrs)

        assertNotNull("shown host must expose an input connection", connection)
        assertEquals(
            "editor must be declared as a text field",
            InputType.TYPE_CLASS_TEXT,
            attrs.inputType and InputType.TYPE_MASK_CLASS,
        )

        val variation = attrs.inputType and InputType.TYPE_MASK_VARIATION
        assertFalse(
            "text field must not be a password field",
            variation == InputType.TYPE_TEXT_VARIATION_PASSWORD,
        )
        assertFalse(
            "text field must not be a visible password field",
            variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
        )
        assertFalse(
            "text field must not be a web password field",
            variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
        )
    }

    @Config(sdk = [28])
    @Test fun toggleHidesAKeyboardThatIsShowing() {
        host.show()
        idle()
        host.toggle()
        idle()
        assertFalse(shadowOf(imm).isSoftInputVisible)
        assertFalse(host.shown)
    }

    @Config(sdk = [33])
    @Test fun mixedScriptTextIsCommittedOnceWithoutKeyEvents() {
        host.show()
        idle()
        val text = "中文ABC123，。é😀"

        assertTrue(connection().commitText(text, 1))
        idle()

        assertEquals("the whole string must reach the guest once", listOf(text), texts)
        assertTrue("non-ASCII text must not be turned into key events", keys.isEmpty())
    }

    @Config(sdk = [33])
    @Test fun latestCompositionIsCommittedOnceWhenFinished() {
        host.show()
        idle()
        val connection = connection()

        connection.setComposingText("zhong", 1)
        connection.setComposingText("中文", 1)
        assertTrue(texts.isEmpty())
        connection.finishComposingText()
        connection.finishComposingText()
        idle()

        assertTrue(keys.isEmpty())
        assertEquals(listOf("中文"), texts)
    }

    @Config(sdk = [33])
    @Test fun finishedCandidateIsCommittedExactlyOnce() {
        host.show()
        idle()
        val connection = connection()

        connection.setComposingText("zhong", 1)
        connection.deleteSurroundingText(1, 0)
        connection.commitText("中文", 1)
        connection.finishComposingText()
        connection.setComposingText("ab", 1)
        connection.deleteSurroundingText(1, 0)
        connection.setComposingText("xy", 1)
        connection.finishComposingText()
        idle()

        assertEquals(listOf("中文", "xy"), texts)
        assertTrue(keys.isEmpty())
    }

    @Config(sdk = [33])
    @Test fun emptyCompositionCancelsPendingText() {
        host.show()
        idle()
        val connection = connection()

        connection.setComposingText("zhong", 1)
        connection.setComposingText("", 1)
        connection.finishComposingText()
        idle()

        assertTrue(texts.isEmpty())
        assertTrue(keys.isEmpty())
    }

    @Config(sdk = [33])
    @Test fun deleteWithinCompositionShortensPendingTextWithoutGuestBackspace() {
        host.show()
        idle()
        val connection = connection()

        connection.setComposingText("abc", 1)
        connection.deleteSurroundingText(1, 0)
        idle()
        assertTrue(texts.isEmpty())
        assertTrue(keys.isEmpty())

        connection.finishComposingText()
        idle()

        assertEquals(listOf("ab"), texts)
        assertTrue(keys.isEmpty())
    }

    @Config(sdk = [33])
    @Test fun deleteBeyondCompositionForwardsOnlyResidualCountsWithoutResurrectingText() {
        host.show()
        idle()
        val connection = connection()

        connection.setComposingText("ab", 1)
        connection.deleteSurroundingText(3, 1)
        connection.finishComposingText()
        connection.setComposingText("cd", 0)
        connection.deleteSurroundingText(1, 3)
        connection.finishComposingText()
        idle()

        assertEquals(listOf("\b\u007f", "\b\u007f"), texts)
        assertTrue(keys.isEmpty())
    }

    @Config(sdk = [33])
    @Test fun composingCursorAtStartConsumesForwardDeleteAndForwardsBackspace() {
        host.show()
        idle()
        val connection = connection()

        connection.setComposingText("abc", 0)
        connection.deleteSurroundingText(1, 0)
        assertEquals(listOf("\b"), texts)

        connection.deleteSurroundingText(0, 1)
        connection.finishComposingText()
        idle()

        assertEquals(listOf("\b", "bc"), texts)
        assertTrue(keys.isEmpty())
    }

    @Config(sdk = [33])
    @Test fun utf16DeleteOfTrailingEmojiInCompositionPreservesChineseText() {
        host.show()
        idle()
        val connection = connection()

        connection.setComposingText("中文😀", 1)
        connection.deleteSurroundingText(2, 0)
        connection.finishComposingText()
        idle()

        assertEquals(listOf("中文"), texts)
        assertTrue(keys.isEmpty())
    }

    @Config(sdk = [33])
    @Test fun chinesePendingTextFinishesBeforeEditorActionWithoutDuplication() {
        host.show()
        idle()
        val connection = connection()

        connection.setComposingText("中文", 1)
        connection.performEditorAction(EditorInfo.IME_ACTION_SEND)
        connection.finishComposingText()
        idle()

        assertEquals(listOf("中文", "\r"), texts)
        assertTrue(keys.isEmpty())
    }

    @Config(sdk = [33])
    @Test fun chinesePendingTextFinishesBeforePlainSoftEnterWithoutDuplication() {
        host.show()
        idle()
        val connection = connection()

        connection.setComposingText("中文", 1)
        connection.sendKeyEvent(keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
        connection.sendKeyEvent(keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
        connection.finishComposingText()
        idle()

        assertEquals(listOf("中文", "\r"), texts)
        assertTrue(keys.isEmpty())
    }

    @Config(sdk = [33])
    @Test fun unknownUtf16DeleteOfCommittedEmojiIsRejectedWithoutGuestEdit() {
        host.show()
        idle()
        val connection = connection()

        assertTrue(connection.commitText("A\uD83D\uDE00", 1))
        idle()
        texts.clear()

        assertFalse("unknown committed UTF-16 deletion must be rejected",
                    connection.deleteSurroundingText(2, 0))
        idle()
        assertTrue("a rejected deletion must not edit the guest", texts.isEmpty())

        assertTrue(connection.deleteSurroundingTextInCodePoints(1, 0))
        idle()
        assertEquals(listOf("\b"), texts)
        assertTrue(keys.isEmpty())
    }

    @Config(sdk = [33])
    @Test fun codePointDeleteAtEndOfComposingSurrogateSendsOnlyTextBeforeEmoji() {
        host.show()
        idle()
        val connection = connection()

        connection.setComposingText("A\uD83D\uDE00", 1)
        assertFalse("half-surrogate UTF-16 deletion must be rejected",
                    connection.deleteSurroundingText(1, 0))
        idle()
        assertTrue("a rejected half-surrogate deletion must retain original text", texts.isEmpty())

        assertTrue(connection.deleteSurroundingTextInCodePoints(1, 0))
        connection.finishComposingText()
        idle()

        assertEquals(listOf("A"), texts)
        assertTrue(keys.isEmpty())
    }

    @Config(sdk = [33])
    @Test fun codePointDeleteBeyondCompositionForwardsBothResidualControls() {
        host.show()
        idle()
        val connection = connection()

        assertTrue(connection.commitText("abcd", 1))
        idle()
        texts.clear()

        assertTrue(connection.deleteSurroundingTextInCodePoints(2, 2))
        idle()

        assertEquals(listOf("\b\b\u007f\u007f"), texts)
        assertTrue(keys.isEmpty())
    }

    @Config(sdk = [33])
    @Test fun asciiTextIsCommittedAsOneTextCallback() {
        host.show()
        idle()

        assertTrue(connection().commitText("ab", 1))
        idle()

        assertEquals("ASCII must reach the guest as one whole commit", listOf("ab"), texts)
        assertTrue("ASCII must not take the key event path", keys.isEmpty())
    }

    @Config(sdk = [33])
    @Test fun adjacentCommitsKeepTheirOrder() {
        host.show()
        idle()
        val connection = connection()

        assertTrue(connection.commitText("中文", 1))
        assertTrue(connection.commitText("中文", 1))
        assertTrue(connection.commitText(" ", 1))
        assertTrue(connection.commitText("abc", 1))
        idle()

        assertEquals("every commit must keep the order the IME sent it", listOf("中文", "中文", " ", "abc"), texts)
        assertTrue("no commit may take the key event path", keys.isEmpty())
    }

    @Config(sdk = [33])
    @Test fun backspaceAndEnterQueueOrderedControls() {
        host.show()
        idle()
        val connection = connection()

        connection.deleteSurroundingText(1, 0)
        connection.performEditorAction(EditorInfo.IME_ACTION_SEND)
        idle()

        assertEquals(
            "soft edits must ride the ordered text FIFO, not the key event route",
            listOf("\b", "\r"), texts,
        )
        assertTrue("soft edits must not become key events", keys.isEmpty())
    }

    @Config(sdk = [33])
    @Test fun deleteSurroundingTextQueuesBackspaceThenForwardDelete() {
        host.show()
        idle()

        assertTrue(connection().deleteSurroundingText(1, 1))
        idle()

        assertEquals(listOf("\b\u007f"), texts)
        assertTrue("deletions must not become key events", keys.isEmpty())
    }

    @Config(sdk = [33])
    @Test fun commitThenDeleteThenEditorActionKeepTheirOrder() {
        host.show()
        idle()
        val connection = connection()

        assertTrue(connection.commitText("中文", 1))
        assertTrue(connection.deleteSurroundingText(1, 0))
        assertTrue(connection.performEditorAction(EditorInfo.IME_ACTION_SEND))
        idle()

        assertEquals("a Chinese commit must not be overtaken by the soft edits after it",
                     listOf("中文", "\b", "\r"), texts)
        assertTrue(keys.isEmpty())
    }

    @Config(sdk = [33])
    @Test fun softEditKeysQueueExactlyOneControlPerPress() {
        host.show()
        idle()
        val connection = connection()

        for ((keyCode, control) in listOf(
            KeyEvent.KEYCODE_DEL to "\b",
            KeyEvent.KEYCODE_FORWARD_DEL to "\u007f",
            KeyEvent.KEYCODE_ENTER to "\r",
            KeyEvent.KEYCODE_TAB to "\t",
        )) {
            texts.clear()
            assertTrue(connection.sendKeyEvent(keyEvent(KeyEvent.ACTION_DOWN, keyCode)))
            assertTrue(connection.sendKeyEvent(keyEvent(KeyEvent.ACTION_UP, keyCode)))
            assertEquals("one down plus one up must queue exactly one control",
                         listOf(control), texts)
        }
        assertTrue("soft edit keys must not reach the key event route", keys.isEmpty())
    }

    @Config(sdk = [33])
    @Test fun modifiedSoftKeysStillTravelAsKeyEvents() {
        host.show()
        idle()
        val connection = connection()

        assertTrue(connection.sendKeyEvent(
            keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER,
                     KeyEvent.META_CTRL_ON or KeyEvent.META_SHIFT_ON)))
        idle()

        assertEquals("a modifier shortcut must keep using key events",
                     listOf(KeyEvent.KEYCODE_ENTER), keys.map { it.keyCode })
        assertTrue(texts.isEmpty())
    }

    @Config(sdk = [33])
    @Test fun unmodifiedSoftDownStaysSoftWhenTheUpGainsAModifier() {
        host.show()
        idle()
        val connection = connection()

        assertTrue(connection.sendKeyEvent(keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER)))
        assertTrue(connection.sendKeyEvent(
            keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER, KeyEvent.META_CTRL_ON)))
        idle()

        assertEquals("a plain press must stay a soft edit for its whole press", listOf("\r"), texts)
        assertTrue("the matching up must follow the route picked on down", keys.isEmpty())
    }

    @Config(sdk = [33])
    @Test fun modifiedSoftDownStaysAKeyEventWhenTheUpLosesTheModifier() {
        host.show()
        idle()
        val connection = connection()

        connection.sendKeyEvent(keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, KeyEvent.META_SHIFT_ON))
        connection.sendKeyEvent(keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
        idle()

        assertEquals("a shortcut press keeps both of its key events",
                     listOf(KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_ENTER), keys.map { it.keyCode })
        assertTrue("a shortcut press must not leak into the text channel", texts.isEmpty())
    }

    @Config(sdk = [33])
    @Test fun repeatedSoftDownKeepsOneRouteAcrossModifierChanges() {
        host.show()
        idle()
        val connection = connection()

        connection.sendKeyEvent(keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL))
        connection.sendKeyEvent(
            keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL, KeyEvent.META_CTRL_ON, repeat = 2))
        connection.sendKeyEvent(
            keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DEL, KeyEvent.META_CTRL_ON))
        idle()

        assertEquals("autorepeat must stay on the soft control route", listOf("\b", "\b"), texts)
        assertTrue("autorepeat must not turn into key events", keys.isEmpty())
    }

    @Config(sdk = [33])
    @Test fun interleavedSoftKeysKeepTheirOwnRoutes() {
        host.show()
        idle()
        val connection = connection()

        connection.sendKeyEvent(keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_TAB, KeyEvent.META_CTRL_ON))
        connection.sendKeyEvent(keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL))
        connection.sendKeyEvent(keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DEL, KeyEvent.META_CTRL_ON))
        connection.sendKeyEvent(keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_TAB))
        idle()

        assertEquals("only the plain press is a soft edit", listOf("\b"), texts)
        assertEquals("the shortcut press keeps both of its key events",
                     listOf(KeyEvent.KEYCODE_TAB, KeyEvent.KEYCODE_TAB), keys.map { it.keyCode })
    }

    @Config(sdk = [33])
    @Test fun typedChatTextAndSoftEditsStayOrdered() {
        host.type("你好😀")
        host.tap(KeyEvent.KEYCODE_DEL)
        host.tap(KeyEvent.KEYCODE_ENTER)
        idle()

        assertEquals("text, delete and enter must keep their order",
                     listOf("你好😀", "\b", "\r"), texts)
        assertTrue("chat text and edits must not become key events", keys.isEmpty())
    }

    @Config(sdk = [33])
    @Test fun tappingEscapeStillSendsKeyEvents() {
        host.tap(KeyEvent.KEYCODE_ESCAPE)
        idle()

        assertEquals("escape must keep its down/up pair",
                     listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP), keys.map { it.action })
        assertEquals("escape must target the escape key",
                     listOf(KeyEvent.KEYCODE_ESCAPE, KeyEvent.KEYCODE_ESCAPE), keys.map { it.keyCode })
        assertTrue("escape must not use the text channel", texts.isEmpty())
    }

    @Config(sdk = [33])
    @Test fun androidKeyboardIsVisibleOnlyWhileShownAndReportedOnScreen() {
        assertFalse(host.visible)
        host.show()
        idle()
        assertFalse("a requested keyboard without IME insets is not on screen", host.visible)
        host.onImeVisibility(true)
        assertTrue(host.visible)
        host.onImeVisibility(false)
        assertFalse(host.visible)
        host.onImeVisibility(true)
        host.hide()
        idle()
        assertFalse("a hidden host is not on screen", host.visible)
    }

    @Config(sdk = [33])
    @Test fun physicalCharacterIsTypedThroughTheAndroidKeyboardTextChannel() {
        val down = hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)
        assertTrue(host.handlesHardwareKey(down))
        host.typeHardwareKey(down)
        idle()

        assertEquals(listOf("a"), texts)
        assertTrue("physical typing through the Android keyboard must not become guest key events", keys.isEmpty())
    }

    @Config(sdk = [33])
    @Test fun physicalShiftedCharacterFollowsTheAndroidKeyCharacter() {
        val down = hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, KeyEvent.META_SHIFT_ON)
        assertTrue(host.handlesHardwareKey(down))
        host.typeHardwareKey(down)
        idle()

        assertEquals(listOf("A"), texts)
        assertTrue(keys.isEmpty())
    }

    @Config(sdk = [33])
    @Test fun physicalEditingKeysShareTheSoftControlRoute() {
        for ((keyCode, control) in listOf(
            KeyEvent.KEYCODE_DEL to "\b",
            KeyEvent.KEYCODE_FORWARD_DEL to "\u007f",
            KeyEvent.KEYCODE_ENTER to "\r",
            KeyEvent.KEYCODE_NUMPAD_ENTER to "\r",
            KeyEvent.KEYCODE_TAB to "\t",
        )) {
            texts.clear()
            val down = hardwareKey(KeyEvent.ACTION_DOWN, keyCode)
            assertTrue("$keyCode must be accepted as a physical edit key", host.handlesHardwareKey(down))
            host.typeHardwareKey(down)
            idle()
            assertEquals("a physical edit key must ride the Android keyboard text queue", listOf(control), texts)
        }
        assertTrue(keys.isEmpty())
    }

    @Config(sdk = [33])
    @Test fun physicalShortcutsAndNavigationKeepTheirGuestRoute() {
        assertFalse(host.handlesHardwareKey(hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, KeyEvent.META_CTRL_ON)))
        assertFalse(host.handlesHardwareKey(hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_TAB, KeyEvent.META_SHIFT_ON)))
        assertFalse(host.handlesHardwareKey(hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN)))
        assertFalse(host.handlesHardwareKey(hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ESCAPE)))
        assertFalse(host.handlesHardwareKey(hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A,
            KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON)))
        assertTrue(texts.isEmpty())
    }

    @Config(sdk = [33])
    @Test fun physicalAltGrCharacterStaysOnTheAndroidKeyboardRoute() {
        val down = hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A,
            KeyEvent.META_ALT_ON or KeyEvent.META_ALT_RIGHT_ON)
        assertTrue(host.handlesHardwareKey(down))
        host.typeHardwareKey(down)
        idle()

        assertEquals(listOf("a"), texts)
        assertTrue(keys.isEmpty())
    }

    @Config(sdk = [33])
    @Test fun physicalTypingFinishesPendingImeCompositionFirst() {
        host.show()
        idle()
        val connection = connection()
        connection.setComposingText("中文", 1)

        val down = hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)
        assertTrue(host.handlesHardwareKey(down))
        host.typeHardwareKey(down)
        idle()

        assertEquals(listOf("中文", "a"), texts)
        assertTrue(keys.isEmpty())
    }

    @Config(sdk = [33])
    @Test fun physicalBackspaceTrimsCompositionBeforeEnterFinishesIt() {
        host.show()
        idle()
        val connection = connection()
        connection.setComposingText("中文", 1)

        val backspace = hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL)
        assertTrue(host.handlesHardwareKey(backspace))
        host.typeHardwareKey(backspace)
        idle()
        assertTrue("a backspace inside pending composition must not edit the guest", texts.isEmpty())

        val enter = hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER)
        assertTrue(host.handlesHardwareKey(enter))
        host.typeHardwareKey(enter)
        idle()

        assertEquals(listOf("中", "\r"), texts)
        assertTrue(keys.isEmpty())
    }

    @Config(sdk = [33])
    @Test fun physicalBackspaceRemovesWholeEmojiFromComposition() {
        host.show()
        idle()
        val connection = connection()
        connection.setComposingText("中😀", 1)

        val backspace = hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL)
        assertTrue(host.handlesHardwareKey(backspace))
        host.typeHardwareKey(backspace)
        idle()
        assertTrue("backspace inside the composition must not edit the guest", texts.isEmpty())

        val enter = hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER)
        host.typeHardwareKey(enter)
        idle()

        assertEquals(listOf("中", "\r"), texts)
        assertTrue(keys.isEmpty())
    }

    @Config(sdk = [33])
    @Test fun physicalForwardDeleteRemovesWholeEmojiBeforeTheCursor() {
        host.show()
        idle()
        val connection = connection()
        connection.setComposingText("😀中", 0)

        val forwardDelete = hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_FORWARD_DEL)
        assertTrue(host.handlesHardwareKey(forwardDelete))
        host.typeHardwareKey(forwardDelete)
        idle()
        assertTrue("forward delete inside the composition must not edit the guest", texts.isEmpty())

        val enter = hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER)
        host.typeHardwareKey(enter)
        idle()

        assertEquals(listOf("中", "\r"), texts)
        assertTrue(keys.isEmpty())
    }

    @Config(sdk = [33])
    @Test fun physicalDeleteRejectsCursorInsideSurrogatePair() {
        host.show()
        idle()
        val connection = connection()
        connection.setComposingText("a😀b", 1)
        ReflectionHelpers.setField(host, "composingCursor", 2)

        val backspace = hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL)
        assertTrue(host.handlesHardwareKey(backspace))
        assertFalse("a cursor inside a surrogate pair must be rejected", host.typeHardwareKey(backspace))
        idle()
        assertTrue(texts.isEmpty())
    }

    @Config(sdk = [33])
    @Test fun physicalTabFinishesCompositionFirst() {
        host.show()
        idle()
        val connection = connection()
        connection.setComposingText("中文", 1)

        val tab = hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_TAB)
        assertTrue(host.handlesHardwareKey(tab))
        host.typeHardwareKey(tab)
        idle()

        assertEquals(listOf("中文", "\t"), texts)
        assertTrue(keys.isEmpty())
    }

    @Config(sdk = [33])
    @Test fun softTabFinishesCompositionFirst() {
        host.show()
        idle()
        val connection = connection()
        connection.setComposingText("中文", 1)

        assertTrue(connection.sendKeyEvent(keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_TAB)))
        idle()

        assertEquals(listOf("中文", "\t"), texts)
        assertTrue(keys.isEmpty())
    }

    @Config(sdk = [33])
    @Test fun physicalDeadKeyComposesWithTheNextCharacter() {
        val dead = deadKey(KeyCharacterMap.COMBINING_ACCENT or ACUTE)
        assertTrue(host.handlesHardwareKey(dead))
        assertTrue(host.typeHardwareKey(dead))
        idle()
        assertTrue("a dead key waits for its base character", texts.isEmpty())

        assertTrue(host.typeHardwareKey(hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_E)))
        idle()

        assertEquals(listOf("\u00e9"), texts)
        assertTrue(keys.isEmpty())
    }

    @Config(sdk = [33])
    @Test fun physicalDeadAccentIsFlushedBeforeEnterAndTab() {
        host.typeHardwareKey(deadKey(KeyCharacterMap.COMBINING_ACCENT or ACUTE))
        host.typeHardwareKey(hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
        idle()
        assertEquals(listOf("\u00b4", "\r"), texts)

        texts.clear()
        host.typeHardwareKey(deadKey(KeyCharacterMap.COMBINING_ACCENT or GRAVE))
        host.typeHardwareKey(hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_TAB))
        idle()
        assertEquals(listOf("\u02cb", "\t"), texts)
        assertTrue(keys.isEmpty())
    }

    @Config(sdk = [33])
    @Test fun physicalBackspaceOnlyCancelsAPendingDeadAccent() {
        host.typeHardwareKey(deadKey(KeyCharacterMap.COMBINING_ACCENT or ACUTE))

        assertTrue(host.typeHardwareKey(hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL)))
        idle()
        assertTrue("cancelling a dead accent must not edit the guest", texts.isEmpty())

        assertTrue(host.typeHardwareKey(hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_E)))
        idle()
        assertEquals(listOf("e"), texts)
    }

    @Config(sdk = [33])
    @Test fun physicalDeadKeyAfterDeadKeyResolvesThePendingAccent() {
        host.typeHardwareKey(deadKey(KeyCharacterMap.COMBINING_ACCENT or ACUTE))
        host.typeHardwareKey(deadKey(KeyCharacterMap.COMBINING_ACCENT or GRAVE))
        idle()
        val resolved = KeyEvent.getDeadChar(ACUTE, GRAVE).let { if (it > 0) it else ACUTE }
        assertEquals(listOf(String(Character.toChars(resolved))), texts)

        texts.clear()
        host.typeHardwareKey(hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_E))
        idle()
        assertEquals(listOf("\u00e8"), texts)
    }

    @Config(sdk = [33])
    @Test fun physicalRepeatedDeadKeyEmitsTheLiteralAccentAndClearsIt() {
        val composed = KeyEvent.getDeadChar(ACUTE, ACUTE)
        host.typeHardwareKey(deadKey(KeyCharacterMap.COMBINING_ACCENT or ACUTE))
        host.typeHardwareKey(deadKey(KeyCharacterMap.COMBINING_ACCENT or ACUTE))
        idle()
        if (composed > 0) {
            assertEquals(listOf(String(Character.toChars(composed))), texts)
            texts.clear()
            host.typeHardwareKey(hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_E))
            idle()
            assertEquals(listOf("e"), texts)
        } else {
            assertTrue(texts.isEmpty())
        }
    }

    @Config(sdk = [33])
    @Test fun softwareDeletesOnlyCancelAPendingDeadAccent() {
        host.show()
        idle()
        val connection = connection()
        host.typeHardwareKey(deadKey(KeyCharacterMap.COMBINING_ACCENT or ACUTE))

        assertTrue(connection.deleteSurroundingText(1, 0))
        idle()
        assertTrue("cancelling a dead accent must not edit the guest", texts.isEmpty())

        host.typeHardwareKey(deadKey(KeyCharacterMap.COMBINING_ACCENT or ACUTE))
        assertTrue(connection.deleteSurroundingTextInCodePoints(0, 1))
        idle()
        assertTrue(texts.isEmpty())

        host.typeHardwareKey(deadKey(KeyCharacterMap.COMBINING_ACCENT or ACUTE))
        assertTrue(connection.sendKeyEvent(keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL)))
        idle()
        assertTrue(texts.isEmpty())

        host.typeHardwareKey(hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_E))
        idle()
        assertEquals(listOf("e"), texts)
    }

    @Config(sdk = [33])
    @Test fun softwareSubmitFlushesAPendingDeadAccent() {
        host.show()
        idle()
        val connection = connection()
        host.typeHardwareKey(deadKey(KeyCharacterMap.COMBINING_ACCENT or ACUTE))

        assertTrue(connection.sendKeyEvent(keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER)))
        idle()
        assertEquals(listOf("\u00b4", "\r"), texts)

        texts.clear()
        host.typeHardwareKey(deadKey(KeyCharacterMap.COMBINING_ACCENT or GRAVE))
        assertTrue(connection.sendKeyEvent(keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_TAB)))
        idle()
        assertEquals(listOf("\u02cb", "\t"), texts)

        texts.clear()
        host.typeHardwareKey(deadKey(KeyCharacterMap.COMBINING_ACCENT or ACUTE))
        assertTrue(connection.performEditorAction(EditorInfo.IME_ACTION_DONE))
        idle()
        assertEquals(listOf("\u00b4", "\r"), texts)
    }

    @Config(sdk = [33])
    @Test fun zeroLengthSoftwareDeletesPreserveAPendingDeadAccent() {
        host.show()
        idle()
        val connection = connection()
        host.typeHardwareKey(deadKey(KeyCharacterMap.COMBINING_ACCENT or ACUTE))

        assertTrue(connection.deleteSurroundingText(0, 0))
        assertTrue(connection.deleteSurroundingTextInCodePoints(0, 0))
        idle()
        assertTrue(texts.isEmpty())

        host.typeHardwareKey(hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_E))
        idle()
        assertEquals(listOf("\u00e9"), texts)
    }

    @Config(sdk = [33])
    @Test fun pendingCompositionDoesNotFollowAGuestRecipientChange() {
        var generation = 1
        val bound = KeyboardHost(activity, { keys += it; true }, { text, _, _, _ -> texts += text }) { generation }
        activity.setContentView(FrameLayout(activity).apply { addView(bound) })
        bound.show()
        idle()
        val connection = bound.onCreateInputConnection(EditorInfo())!!
        connection.setComposingText("中文", 1)

        generation = 2
        assertTrue(bound.typeHardwareKey(hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_E)))
        idle()

        assertEquals(listOf("e"), texts)
        assertTrue(keys.isEmpty())
    }

    @Config(sdk = [33])
    @Test fun pendingDeadAccentDoesNotFollowAGuestRecipientChange() {
        var generation = 1
        val bound = KeyboardHost(activity, { keys += it; true }, { text, _, _, _ -> texts += text }) { generation }
        activity.setContentView(FrameLayout(activity).apply { addView(bound) })
        bound.typeHardwareKey(deadKey(KeyCharacterMap.COMBINING_ACCENT or ACUTE))

        generation = 2
        assertTrue(bound.typeHardwareKey(hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_E)))
        idle()

        assertEquals(listOf("e"), texts)
    }

    @Config(sdk = [33])
    @Test fun physicalBackspaceEditsTheNewRecipientInsteadOfOldComposition() {
        var generation = 1
        val bound = KeyboardHost(activity, { keys += it; true }, { text, _, _, _ -> texts += text }) { generation }
        activity.setContentView(FrameLayout(activity).apply { addView(bound) })
        bound.show()
        idle()
        val connection = bound.onCreateInputConnection(EditorInfo())!!
        connection.setComposingText("abc", 1)

        generation = 2
        assertTrue(bound.typeHardwareKey(hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL)))
        idle()

        assertEquals(listOf("\b"), texts)
        assertTrue(keys.isEmpty())
        assertTrue(bound.typeHardwareKey(hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_E)))
        idle()
        assertEquals(listOf("\b", "e"), texts)
    }

    @Config(sdk = [33])
    @Test fun staleHardwareControlRepeatIsSwallowedNotRetagged() {
        var epoch = 3
        val sentEpochs = mutableListOf<Int>()
        val bound = KeyboardHost(activity, { true }, { text, _, _, _ -> texts += text },
            { text, _, _, _, value -> texts += text; sentEpochs += value }, { epoch })
        activity.setContentView(FrameLayout(activity).apply { addView(bound) })
        bound.show()
        idle()

        val down = hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER)
        val repeat = hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, repeat = 1)
        assertTrue(bound.typeHardwareKey(down, recipient = 9, capturedEpoch = 3))
        epoch = 4
        assertTrue(bound.typeHardwareKey(repeat, recipient = 9, capturedEpoch = 3))
        idle()

        assertEquals("a stale held control must not be retagged with the replacement target epoch",
            listOf(3), sentEpochs)
    }

    @Config(sdk = [33])
    @Test fun hardwarePrintableAndDeleteCarryTheCapturedTargetEpoch() {
        var epoch = 3
        val sentEpochs = mutableListOf<Int>()
        val bound = KeyboardHost(activity, { true }, { text, _, _, _ -> texts += text },
            { text, _, _, _, value -> texts += text; sentEpochs += value }, { epoch })
        activity.setContentView(FrameLayout(activity).apply { addView(bound) })
        bound.show()
        idle()

        assertTrue(bound.typeHardwareKey(hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A),
            recipient = 9, capturedEpoch = 3))
        assertTrue(bound.typeHardwareKey(hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL),
            recipient = 9, capturedEpoch = 3))
        epoch = 4
        assertTrue(bound.typeHardwareKey(hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, repeat = 1),
            recipient = 9, capturedEpoch = 3))
        idle()

        assertEquals(listOf(3, 3), sentEpochs)
        assertEquals(listOf("a", "\b"), texts)
    }

    @Config(sdk = [33])
    @Test fun compositionFromPreviousRecipientIsDiscardedOnChange() {
        var generation = 1
        val bound = KeyboardHost(activity, { true }, { text, recipient, _, _ ->
                texts += "$recipient:$text"
            }, { text, recipient, _, _, _ -> texts += "$recipient:$text" }, { 0 }, { generation })
        activity.setContentView(FrameLayout(activity).apply { addView(bound) })
        bound.show()
        idle()
        val connection = bound.onCreateInputConnection(EditorInfo())!!

        assertTrue(connection.setComposingText("旧", 1))
        generation = 2
        assertTrue(connection.setComposingText("旧新", 1))
        connection.finishComposingText()
        idle()
        assertTrue("stale composition must not be committed to the successor", texts.isEmpty())

        assertTrue(connection.setComposingText("新", 1))
        connection.finishComposingText()
        idle()
        assertEquals(listOf("2:新"), texts)
    }

    @Config(sdk = [33])
    @Test fun deadAccentFromStaleEpochIsNotCombinedWithReplacementText() {
        var epoch = 3
        val sentEpochs = mutableListOf<Int>()
        val bound = KeyboardHost(activity, { true }, { text, _, _, _ -> texts += text },
            { text, _, _, _, value -> texts += text; sentEpochs += value }, { epoch })
        activity.setContentView(FrameLayout(activity).apply { addView(bound) })
        bound.show()
        idle()

        assertTrue(bound.typeHardwareKey(deadKey(KeyCharacterMap.COMBINING_ACCENT or ACUTE),
            recipient = 9, capturedEpoch = 3))
        epoch = 4
        assertTrue(bound.typeHardwareKey(hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_E),
            recipient = 9, capturedEpoch = 4))
        idle()

        assertEquals(listOf("e"), texts)
        assertEquals(listOf(4), sentEpochs)
    }

    @Config(sdk = [33])
    @Test fun newInputConnectionStartsWithoutOldComposition() {
        host.show()
        idle()
        val first = connection()
        first.setComposingText("中文", 1)

        val second = host.onCreateInputConnection(EditorInfo())!!
        assertTrue(second.sendKeyEvent(keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER)))
        idle()

        assertEquals(listOf("\r"), texts)
    }

    private class DeadKeyEvent(keyCode: Int, private val unicode: Int) :
        KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, keyCode, 0, 0, 42, 0, 0, InputDevice.SOURCE_KEYBOARD) {
        override fun getUnicodeChar(): Int = unicode
    }

    private companion object {
        // Android's display-form accents: getDeadChar composes from these, not combining marks.
        const val ACUTE = 0x00b4
        const val GRAVE = 0x02cb
    }

    private fun deadKey(unicode: Int) = DeadKeyEvent(KeyEvent.KEYCODE_APOSTROPHE, unicode)

    private fun hardwareKey(action: Int, keyCode: Int, metaState: Int = 0, repeat: Int = 0) =
        KeyEvent(0L, 0L, action, keyCode, repeat, metaState, 42, 0, 0, InputDevice.SOURCE_KEYBOARD)

    private fun keyEvent(action: Int, keyCode: Int, metaState: Int = 0, repeat: Int = 0) =
        KeyEvent(0L, 0L, action, keyCode, repeat, metaState)

    private fun connection(): InputConnection {
        val connection = host.onCreateInputConnection(EditorInfo())
        assertNotNull("shown host must expose an input connection", connection)
        return connection!!
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
}
