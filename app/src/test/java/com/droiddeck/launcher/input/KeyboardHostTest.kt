package com.droiddeck.launcher.input

import android.app.Activity
import android.graphics.Rect
import android.content.Context
import android.os.Looper
import android.text.InputType
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.WindowInsets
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class KeyboardHostTest {
    private lateinit var imm: InputMethodManager
    private lateinit var host: KeyboardHost
    private val keys = mutableListOf<KeyEvent>()
    private val texts = mutableListOf<String>()

    @Before fun setUp() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        host = KeyboardHost(activity, { keys += it; true }, { texts += it })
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
    @Test fun physicalTypingUsesTheAndroidKeyboardTextChannelOnlyWhileOnScreen() {
        val down = hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)
        val up = hardwareKey(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A)

        assertFalse("a hidden Android keyboard must leave physical keys on the guest route",
            host.typeHardwareKey(down))

        host.show()
        idle()
        assertFalse("a requested keyboard that is not on screen must leave physical keys on the guest route",
            host.typeHardwareKey(down))

        ReflectionHelpers.setField(host, "imeShowing", true)
        assertTrue(host.typeHardwareKey(down))
        assertTrue(host.typeHardwareKey(up))
        idle()

        assertEquals(listOf("a"), texts)
        assertTrue("physical typing through the Android keyboard must not become guest key events", keys.isEmpty())
    }

    @Config(sdk = [33])
    @Test fun physicalShiftedCharacterFollowsTheAndroidKeyCharacter() {
        host.show()
        ReflectionHelpers.setField(host, "imeShowing", true)
        assertTrue(host.typeHardwareKey(hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, KeyEvent.META_SHIFT_ON)))
        assertTrue(host.typeHardwareKey(hardwareKey(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A, KeyEvent.META_SHIFT_ON)))
        idle()

        assertEquals(listOf("A"), texts)
        assertTrue(keys.isEmpty())
    }

    @Config(sdk = [33])
    @Test fun physicalEditingKeysShareTheSoftControlRoute() {
        host.show()
        ReflectionHelpers.setField(host, "imeShowing", true)
        for ((keyCode, control) in listOf(
            KeyEvent.KEYCODE_DEL to "\b",
            KeyEvent.KEYCODE_FORWARD_DEL to "\u007f",
            KeyEvent.KEYCODE_ENTER to "\r",
            KeyEvent.KEYCODE_NUMPAD_ENTER to "\r",
            KeyEvent.KEYCODE_TAB to "\t",
        )) {
            texts.clear()
            assertTrue(host.typeHardwareKey(hardwareKey(KeyEvent.ACTION_DOWN, keyCode)))
            assertTrue(host.typeHardwareKey(hardwareKey(KeyEvent.ACTION_UP, keyCode)))
            idle()
            assertEquals("a physical edit key must ride the Android keyboard text queue", listOf(control), texts)
        }
        assertTrue(keys.isEmpty())
    }

    @Config(sdk = [33])
    @Test fun physicalShortcutsAndNavigationKeepTheirGuestRoute() {
        host.show()
        ReflectionHelpers.setField(host, "imeShowing", true)

        assertFalse(host.typeHardwareKey(hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, KeyEvent.META_CTRL_ON)))
        assertFalse(host.typeHardwareKey(hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_TAB, KeyEvent.META_SHIFT_ON)))
        assertFalse(host.typeHardwareKey(hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN)))
        assertFalse(host.typeHardwareKey(hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ESCAPE)))
        assertTrue(texts.isEmpty())
    }

    @Config(sdk = [33])
    @Test fun physicalKeyAutoRepeatKeepsTypingWhileTheAndroidKeyboardIsShown() {
        host.show()
        ReflectionHelpers.setField(host, "imeShowing", true)
        assertTrue(host.typeHardwareKey(hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)))
        assertTrue(host.typeHardwareKey(hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, repeat = 1)))
        assertTrue(host.typeHardwareKey(hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, repeat = 2)))
        assertTrue(host.typeHardwareKey(hardwareKey(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A)))
        idle()

        assertEquals(listOf("a", "a", "a"), texts)
        assertTrue(keys.isEmpty())
    }

    @Config(sdk = [28])
    @Test fun physicalTypingWaitsForConfirmedLegacyImeVisibility() {
        host.show()
        idle()
        ReflectionHelpers.setField(host, "imeShowing", false)
        assertFalse("a show request must not mark a pre-R keyboard visible before confirmation",
            host.visible)
        assertFalse(host.typeHardwareKey(hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)))
        ReflectionHelpers.setField(host, "imeShowing", true)
        assertTrue(host.visible)
    }

    @Config(sdk = [33])
    @Test fun cancelledHardwarePressKeepsItsReleaseSuppressed() {
        host.show()
        ReflectionHelpers.setField(host, "imeShowing", true)
        assertTrue(host.typeHardwareKey(hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)))
        host.cancelHardwareTyping()
        assertTrue(host.typeHardwareKey(hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, repeat = 1)))
        assertTrue("the matching release must stay swallowed after cancellation",
            host.typeHardwareKey(hardwareKey(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A)))
        idle()
        assertEquals(listOf("a"), texts)
        assertTrue(keys.isEmpty())
    }

    @Config(sdk = [33])
    @Test fun hardwarePressIdentityIncludesTheInputDevice() {
        host.show()
        ReflectionHelpers.setField(host, "imeShowing", true)
        assertTrue(host.typeHardwareKey(hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, deviceId = 42)))
        assertTrue(host.typeHardwareKey(hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, deviceId = 43)))
        assertTrue(host.typeHardwareKey(hardwareKey(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A, deviceId = 42)))
        assertTrue(host.typeHardwareKey(hardwareKey(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A, deviceId = 43)))
        idle()
        assertEquals(listOf("a", "a"), texts)
    }

    @Config(sdk = [33])
    @Test fun physicalEnterFlushesAndBackspaceEditsPendingComposition() {
        host.show()
        ReflectionHelpers.setField(host, "imeShowing", true)
        val connection = connection()
        connection.setComposingText("中文", 1)
        assertTrue(host.typeHardwareKey(hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER)))
        assertTrue(host.typeHardwareKey(hardwareKey(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER)))
        idle()
        assertEquals(listOf("中文", "\r"), texts)

        texts.clear()
        connection.setComposingText("ab", 2)
        assertTrue(host.typeHardwareKey(hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL)))
        assertTrue(host.typeHardwareKey(hardwareKey(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DEL)))
        idle()
        assertTrue("backspace edits the pending composition instead of deleting guest text", texts.isEmpty())
        assertTrue(connection.finishComposingText())
        idle()
        assertEquals(listOf("a"), texts)
    }

    @Config(sdk = [33])
    @Test fun physicalAltGrCharacterUsesTheAndroidTextRoute() {
        host.show()
        ReflectionHelpers.setField(host, "imeShowing", true)
        val down = KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_AT, 0,
            KeyEvent.META_ALT_RIGHT_ON, 42, 0, 0, InputDevice.SOURCE_KEYBOARD)
        assertTrue(host.typeHardwareKey(down))
        assertTrue(host.typeHardwareKey(KeyEvent(0L, 0L, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_AT, 0,
            KeyEvent.META_ALT_RIGHT_ON, 42, 0, 0, InputDevice.SOURCE_KEYBOARD)))
        idle()
        assertEquals(listOf("@"), texts)
        assertTrue(keys.isEmpty())
    }

    @Config(sdk = [33])
    @Test fun physicalReleaseAfterTheKeyboardHidesIsStillConsumed() {
        host.show()
        ReflectionHelpers.setField(host, "imeShowing", true)
        assertTrue(host.typeHardwareKey(hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)))
        host.hide()
        idle()
        assertTrue(host.typeHardwareKey(hardwareKey(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A)))
        idle()

        assertEquals(listOf("a"), texts)
        assertTrue(keys.isEmpty())
    }

    @Config(sdk = [33])
    @Test fun physicalAltModifiedEditingControlKeepsTheGuestRoute() {
        host.show()
        ReflectionHelpers.setField(host, "imeShowing", true)
        val altEnter = hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER,
            KeyEvent.META_ALT_ON or KeyEvent.META_ALT_RIGHT_ON)
        val altTab = hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_TAB,
            KeyEvent.META_ALT_ON or KeyEvent.META_ALT_RIGHT_ON)
        assertFalse(host.typeHardwareKey(altEnter))
        assertFalse(host.typeHardwareKey(altTab))
        assertTrue("Alt-modified controls are shortcuts, not text edits", texts.isEmpty())
    }

    @Config(sdk = [33])
    @Test fun hardwareDeadAccentIsResolvedBeforeAnEditingControl() {
        host.show()
        ReflectionHelpers.setField(host, "imeShowing", true)
        assertTrue(host.typeHardwareKey(deadGraveKey()))
        assertTrue(host.typeHardwareKey(hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER)))
        assertTrue(host.typeHardwareKey(hardwareKey(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER)))
        assertTrue(host.typeHardwareKey(hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_E)))
        assertTrue(host.typeHardwareKey(hardwareKey(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_E)))
        idle()

        assertEquals(listOf("\u02cb", "\r", "e"), texts)
    }

    @Config(sdk = [33])
    @Test fun hidingTheKeyboardClearsAPendingHardwareAccent() {
        host.show()
        ReflectionHelpers.setField(host, "imeShowing", true)
        assertTrue(host.typeHardwareKey(deadGraveKey()))
        host.hide()
        host.show()
        ReflectionHelpers.setField(host, "imeShowing", true)
        assertTrue(host.typeHardwareKey(hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_E)))
        assertTrue(host.typeHardwareKey(hardwareKey(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_E)))
        idle()

        assertEquals(listOf("e"), texts)
    }

    @Config(sdk = [33])
    @Test fun restartingInputSwallowsRepeatsForTheOldHardwarePress() {
        host.show()
        ReflectionHelpers.setField(host, "imeShowing", true)
        assertTrue(host.typeHardwareKey(hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)))
        host.onCreateInputConnection(EditorInfo())
        assertTrue(host.typeHardwareKey(hardwareKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, repeat = 1)))
        assertTrue(host.typeHardwareKey(hardwareKey(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A)))
        idle()

        assertEquals(listOf("a"), texts)
    }

    @Config(sdk = [28])
    @Test fun legacyNavigationBarInsetDoesNotCountAsTheIme() {
        host.show()
        idle()
        ReflectionHelpers.setField(host, "imeShowing", false)
        host.onApplyWindowInsets(ReflectionHelpers.callConstructor(WindowInsets::class.java,
            ReflectionHelpers.ClassParameter.from(Rect::class.java, Rect(0, 0, 0, 48))))
        idle()
        assertFalse("a navigation-bar inset is not a visible IME", host.visible)
    }

    private fun hardwareKey(action: Int, keyCode: Int, metaState: Int = 0, repeat: Int = 0,
                            deviceId: Int = 42) =
        KeyEvent(0L, 0L, action, keyCode, repeat, metaState, deviceId, 0, 0, InputDevice.SOURCE_KEYBOARD)

    private fun deadGraveKey() = object : KeyEvent(0L, 0L, ACTION_DOWN, KEYCODE_GRAVE, 0, 0, 42, 0, 0,
        InputDevice.SOURCE_KEYBOARD) {
        override fun getUnicodeChar() = KeyCharacterMap.COMBINING_ACCENT or 0x02cb
    }

    private fun keyEvent(action: Int, keyCode: Int, metaState: Int = 0, repeat: Int = 0) =
        KeyEvent(0L, 0L, action, keyCode, repeat, metaState)

    private fun connection(): InputConnection {
        val connection = host.onCreateInputConnection(EditorInfo())
        assertNotNull("shown host must expose an input connection", connection)
        return connection!!
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
}
