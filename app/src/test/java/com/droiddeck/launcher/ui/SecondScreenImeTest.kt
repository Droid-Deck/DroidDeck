package com.droiddeck.launcher.ui

import androidx.activity.ComponentActivity
import android.hardware.display.DisplayManager
import android.os.Looper
import android.view.Display
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import com.droiddeck.launcher.SessionActivity
import com.droiddeck.launcher.input.KeyboardHost
import com.droiddeck.launcher.input.SecondScreenMode
import com.droiddeck.launcher.session.SessionService
import com.droiddeck.launcher.session.SessionState
import com.droiddeck.launcher.wayland.WaylandCompositor
import org.junit.After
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
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.util.ReflectionHelpers
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w800dp-h600dp", shadows = [SecondScreenImeTest.CompositorShadow::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SecondScreenImeTest {
    private var previousMode = ""
    private var previousDeckPad = false

    @Before fun setUp() {
        previousMode = SessionState.mode
        previousDeckPad = SessionState.deckPad
        SessionState.deckPad = false
        CompositorShadow.commits.clear()
        CompositorShadow.keys.clear()
        CompositorShadow.heldKeys.clear()
    }

    @After fun tearDown() {
        SessionState.mode = previousMode
        SessionState.deckPad = previousDeckPad
    }

    @Test fun editorActionKeepsFieldKeyboardAvailableForRetry() {
        var closes = 0
        val fixture = keyboard(forField = true) { closes++ }
        try {
            assertTrue(fixture.connection.performEditorAction(EditorInfo.IME_ACTION_SEND))
            idle()

            assertEquals(listOf("\r"), CompositorShadow.commits)
            assertEquals(0, closes)
            assertTrue(fixture.host.shown)
            assertTrue(fixture.panel.fieldKeyboardOpen)
        } finally {
            fixture.close()
        }
    }

    @Test fun unmodifiedEnterKeyKeepsFieldKeyboardAvailableForRetry() {
        var closes = 0
        val fixture = keyboard(forField = true) { closes++ }
        try {
            assertTrue(fixture.connection.sendKeyEvent(keyEvent(KeyEvent.ACTION_DOWN)))
            assertTrue(fixture.connection.sendKeyEvent(keyEvent(KeyEvent.ACTION_UP)))
            idle()

            assertEquals(listOf("\r"), CompositorShadow.commits)
            assertEquals(0, closes)
            assertTrue(fixture.host.shown)
            assertTrue(fixture.panel.fieldKeyboardOpen)
        } finally {
            fixture.close()
        }
    }

    @Test fun ordinaryTextAndNewlineLeaveFieldKeyboardOpen() {
        var closes = 0
        val fixture = keyboard(forField = true) { closes++ }
        try {
            assertTrue(fixture.connection.commitText("hello", 1))
            assertTrue(fixture.connection.commitText("line\n", 1))
            idle()

            assertEquals(listOf("hello", "line\n"), CompositorShadow.commits)
            assertEquals(0, closes)
            assertTrue(fixture.host.shown)
            assertTrue(fixture.panel.fieldKeyboardOpen)
        } finally {
            fixture.close()
        }
    }

    @Test fun enterLeavesNonFieldKeyboardOpen() {
        var closes = 0
        val fixture = keyboard(forField = false) { closes++ }
        try {
            assertTrue(fixture.connection.sendKeyEvent(keyEvent(KeyEvent.ACTION_DOWN)))
            assertTrue(fixture.connection.sendKeyEvent(keyEvent(KeyEvent.ACTION_UP)))
            idle()

            assertEquals(listOf("\r"), CompositorShadow.commits)
            assertEquals(0, closes)
            assertTrue(fixture.host.shown)
            assertFalse(fixture.panel.fieldKeyboardOpen)
        } finally {
            fixture.close()
        }
    }

    @Test fun desktopSendsSoftEditingKeysAsOrderedKeysAndTextAsCommits() {
        SessionState.mode = SessionService.MODE_DESKTOP
        val fixture = keyboard(forField = false) {}
        try {
            assertTrue(fixture.connection.commitText("中文", 1))
            assertTrue(fixture.connection.deleteSurroundingText(1, 0))
            assertTrue(fixture.connection.performEditorAction(EditorInfo.IME_ACTION_NONE))
            idle()

            assertEquals(listOf("中文"), CompositorShadow.commits)
            assertEquals(listOf(14 to 1, 14 to 0, 28 to 1, 28 to 0), CompositorShadow.keys)
        } finally {
            fixture.close()
        }
    }

    @Test fun desktopSoftEditingKeyLeavesAPhysicallyHeldKeyDown() {
        SessionState.mode = SessionService.MODE_DESKTOP
        val fixture = keyboard(forField = false) {}
        try {
            val activity: SessionActivity = ReflectionHelpers.getField(fixture.panel, "sessionActivity")
            ReflectionHelpers.callInstanceMethod<Any?>(
                activity, "sendGuestKey",
                ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, 14),
                ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType, true),
                ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, 8),
                ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType, false),
            )
            assertTrue(fixture.connection.deleteSurroundingText(1, 0))
            idle()

            assertEquals(listOf(14 to 1), CompositorShadow.heldKeys)
            assertTrue(CompositorShadow.keys.isEmpty())
        } finally {
            fixture.close()
        }
    }

    @Test fun nonDesktopSessionsKeepSoftEditingKeysOnTheTextChannel() {
        SessionState.mode = SessionService.MODE_STEAM
        val fixture = keyboard(forField = false) {}
        try {
            assertTrue(fixture.connection.deleteSurroundingText(1, 0))
            assertTrue(fixture.connection.performEditorAction(EditorInfo.IME_ACTION_NONE))
            idle()

            assertEquals(listOf("\b", "\r"), CompositorShadow.commits)
            assertTrue(CompositorShadow.keys.isEmpty())
        } finally {
            fixture.close()
        }
    }

    private fun keyboard(forField: Boolean, onClosed: () -> Unit): Fixture {
        val activity = Robolectric.buildActivity(SessionActivity::class.java).get()
        val display = activity.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        val panel = SecondScreenPresentation(activity, display, {}, {}, {}, onKeyboardClosed = onClosed)
        panel.show()
        panel.showMode(SecondScreenMode.CUSTOM_CONTROLS)
        panel.requestKeyboard(forField)
        val host: KeyboardHost = ReflectionHelpers.getField(panel, "keyboardHost")
        val root: View = ReflectionHelpers.getField(panel, "root")
        val owner = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            (root.parent as ViewGroup).removeView(root)
            owner.get().setContentView(root)
            host.show()
            idle()
            assertTrue("Presentation root is not attached to window after host.show()", root.isAttachedToWindow)
            assertTrue(host.shown)
            val connection = host.onCreateInputConnection(EditorInfo())
            assertNotNull(connection)
            return Fixture(panel, host, connection!!, owner)
        } catch (t: Throwable) {
            panel.closeControls()
            owner.pause().stop().destroy()
            throw t
        }
    }

    private fun keyEvent(action: Int) = KeyEvent(0L, 0L, action, KeyEvent.KEYCODE_ENTER, 0)

    private fun idle() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))

    private data class Fixture(
        val panel: SecondScreenPresentation,
        val host: KeyboardHost,
        val connection: InputConnection,
        val owner: ActivityController<ComponentActivity>,
    ) {
        fun close() {
            panel.closeControls()
            owner.pause().stop().destroy()
        }
    }

    @Implements(WaylandCompositor::class, isInAndroidSdk = false)
    class CompositorShadow {
        companion object {
            val commits = mutableListOf<String>()
            val keys = mutableListOf<Pair<Int, Int>>()
            val heldKeys = mutableListOf<Pair<Int, Int>>()

            @JvmStatic @Implementation fun __staticInitializer__() {}

            @JvmStatic @Implementation fun textInputCommit(text: String) {
                commits += text
            }

            @JvmStatic @Implementation fun nativeSendKeyOrdered(evdev: Int, state: Int) {
                keys += evdev to state
            }

            @JvmStatic @Implementation
            fun nativeSendKeyOrderedFrom(evdev: Int, state: Int, generation: Int,
                                         targetEpoch: Int, keyToken: Int) {
                keys += evdev to state
            }

            @JvmStatic @Implementation fun nativeSendKey(evdev: Int, state: Int) {
                heldKeys += evdev to state
            }

            @JvmStatic @Implementation fun textInputCommit(text: String, generation: Int) {
                commits += text
            }

            @JvmStatic @Implementation fun textInputCommit(text: String, generation: Int, batch: Int) {
                commits += text
            }

            @JvmStatic @Implementation fun textInputCommit(text: String, generation: Int, batch: Int, hardware: Boolean) {
                commits += text
            }

            @JvmStatic @Implementation fun textInputCommit(text: String, generation: Int, targetEpoch: Int,
                                                           batch: Int, hardware: Boolean) {
                commits += text
            }

            @JvmStatic @Implementation fun textInputGeneration(): Int = 0

            @JvmStatic @Implementation fun textInputTargetEpoch(): Int = 0
        }
    }
}
