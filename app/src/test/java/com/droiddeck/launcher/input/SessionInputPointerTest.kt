package com.droiddeck.launcher.input

import android.hardware.input.InputManager
import android.os.Looper
import android.view.InputDevice
import android.view.MotionEvent
import android.view.SurfaceView
import android.view.View
import android.widget.FrameLayout
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.geometry.Offset
import com.droiddeck.launcher.SessionActivity
import com.droiddeck.launcher.session.SessionService
import com.droiddeck.launcher.session.SessionState
import com.droiddeck.launcher.wayland.WaylandCompositor
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.InputDeviceBuilder
import org.robolectric.util.ReflectionHelpers
import java.time.Duration
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, shadows = [SessionInputPointerTest.CompositorShadow::class, SessionInputPointerTest.WriterShadow::class])
class SessionInputPointerTest {
    private lateinit var activity: SessionActivity
    private lateinit var output: InputOutput
    private var previousSize = SessionState.outputSize
    private var previousMode = SessionState.mode

    @Before fun setUp() {
        activity = Robolectric.buildActivity(SessionActivity::class.java).get()
        output = ReflectionHelpers.getField(activity, "inputOutput")
        ReflectionHelpers.setField(activity, "surfaceView", SurfaceView(activity).apply { layout(0, 0, 1000, 600) })
        SessionState.outputSize = 1600 to 900
        SessionState.mode = SessionService.MODE_DESKTOP
        InputProfiles.resetAll(activity)
        InputProfiles.select(activity, InputProfile.DESKTOP)
        refresh()
        CompositorShadow.pointers.clear()
        CompositorShadow.events.clear()
        CompositorShadow.keys.clear()
        CompositorShadow.ordered.clear()
        CompositorShadow.cursorSerial = 0
        CompositorShadow.cursorHidden = false
        CompositorShadow.cursorSerialReads = 0
        WriterShadow.mouse.clear()
        WriterShadow.beforeWheel = null
    }

    @After fun tearDown() {
        shadowOf(Looper.getMainLooper()).idle()
        SessionState.outputSize = previousSize
        SessionState.mode = previousMode
    }

    @Test fun desktopMouseButtonsKeepTheVisibleCursorAndDeliverImmediately() {
        state<Offset>("cursorPos").value = Offset(500f, 300f)
        state<Boolean>("cursorVisible").value = true
        output.button(272, true)
        invoke("onPadInput")
        output.button(272, false)
        assertTrue(state<Boolean>("cursorVisible").value)
        assertEquals(listOf(Triple(3, 272, 1), Triple(3, 272, 0)), CompositorShadow.events)
    }

    @Test fun nativeGameInputStillHidesCursor() {
        InputProfiles.select(activity, InputProfile.GAME)
        refresh()
        state<Boolean>("cursorVisible").value = true
        invoke("onPadInput")
        assertFalse(state<Boolean>("cursorVisible").value)
    }

    @Test fun lowerScreenPointerBindingAlsoKeepsCursorVisible() {
        InputProfiles.save(activity, InputProfile(InputProfile.GAME).withBinding(InputRole.SECONDARY, InputControl.RIGHT_PAD, InputAction.Pointer()))
        InputProfiles.select(activity, InputProfile.GAME)
        refresh()
        state<Boolean>("cursorVisible").value = true
        invoke("onPadInput")
        assertTrue(state<Boolean>("cursorVisible").value)
    }

    @Test fun stickContinuesFromTrackpadPositionAndUpdatesVisibleAndGuestCoordinates() {
        output.pointer(-400f, -225f)
        output.pointer(160f, 90f)
        invoke("onPadInput")
        assertEquals(Offset(350f, 215.625f), state<Offset>("cursorPos").value)
        assertTrue(state<Boolean>("cursorVisible").value)
        assertEquals(Triple(1, InputSpace.x(350f, 1000), InputSpace.y(215.625f, 600)), CompositorShadow.pointers.last())
    }

    @Test fun firstStickMovementStartsAtCenterAndClampsToPictureBounds() {
        output.pointer(160f, 90f)
        assertEquals(Offset(600f, 356.25f), state<Offset>("cursorPos").value)
        output.pointer(10000f, -10000f)
        assertEquals(Offset(1000f, 18.75f), state<Offset>("cursorPos").value)
    }

    @Test fun stickFrameNotifiesCursorDrawingBeforeReturningToTheLooper() {
        val position = state<Offset>("cursorPos")
        Snapshot.sendApplyNotifications()
        var changed = false
        val observer = Snapshot.registerApplyObserver { objects, _ ->
            if (position in objects) changed = true
        }
        try {
            output.pointer(20f, 10f)
            assertTrue(changed)
        } finally { observer.dispose() }
    }

    @Test fun pointerLockKeepsRelativeMotionAndHiddenCursor() {
        ReflectionHelpers.setField(activity, "pointerLocked", true)
        state<Boolean>("cursorVisible").value = true
        output.pointer(2.5f, -1.25f)
        assertEquals(listOf(Triple(6, 640, -320)), CompositorShadow.events)
        assertTrue(CompositorShadow.pointers.isEmpty())
        assertFalse(state<Boolean>("cursorVisible").value)
    }

    @Test fun clientRequestedHiddenCursorStaysHidden() {
        ReflectionHelpers.setField(activity, "clientHidesCursor", true)
        output.pointer(1f, 1f)
        assertFalse(state<Boolean>("cursorVisible").value)
    }

    @Test fun mappedPointerStaysVisibleWithDirectTouchSelected() {
        ReflectionHelpers.setField(activity, "routedTouchMode", com.droiddeck.launcher.session.SessionPrefs.TOUCH_DIRECT)
        state<Boolean>("directCursorOn").value = false
        output.pointer(20f, 10f)
        assertTrue(state<Boolean>("cursorVisible").value)
    }

    @Test fun desktopCursorHidesWhenClientAutohidesAfterIdleResyncWindow() {
        val wasStarted = com.droiddeck.launcher.wayland.CompositorHost.isStarted
        ReflectionHelpers.setStaticField(com.droiddeck.launcher.wayland.CompositorHost::class.java, "started", true)
        try {
            CompositorShadow.cursorSerial = 1
            CompositorShadow.cursorHidden = false
            output.pointer(20f, 10f)
            assertTrue(state<Boolean>("cursorVisible").value)

            // Past 33 * 60 ms = 1980 ms active resync window, client has not hidden the cursor yet.
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(3000))
            assertTrue(state<Boolean>("cursorVisible").value)

            // Fullscreen video player hides the Wayland cursor after 3 s of inactivity.
            CompositorShadow.cursorSerial = 2
            CompositorShadow.cursorHidden = true
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
            assertFalse(state<Boolean>("cursorVisible").value)

            // Polling stops once the cursor is hidden without an external mouse owning it.
            val readsAfterHide = CompositorShadow.cursorSerialReads
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1000))
            assertEquals(readsAfterHide, CompositorShadow.cursorSerialReads)
        } finally {
            ReflectionHelpers.setStaticField(com.droiddeck.launcher.wayland.CompositorHost::class.java, "started", wasStarted)
        }
    }

    @Test fun desktopDirectTouchCursorAlsoAutohidesWhenClientHides() {
        val wasStarted = com.droiddeck.launcher.wayland.CompositorHost.isStarted
        ReflectionHelpers.setStaticField(com.droiddeck.launcher.wayland.CompositorHost::class.java, "started", true)
        try {
            ReflectionHelpers.setField(activity, "routedTouchMode", com.droiddeck.launcher.session.SessionPrefs.TOUCH_DIRECT)
            state<Boolean>("directCursorOn").value = true
            CompositorShadow.cursorSerial = 1
            CompositorShadow.cursorHidden = false
            ReflectionHelpers.callInstanceMethod<Unit>(activity, "showCursor",
                ReflectionHelpers.ClassParameter.from(Float::class.javaPrimitiveType, 100f),
                ReflectionHelpers.ClassParameter.from(Float::class.javaPrimitiveType, 100f),
                ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType, false))
            assertTrue(state<Boolean>("cursorVisible").value)

            CompositorShadow.cursorSerial = 2
            CompositorShadow.cursorHidden = true
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
            assertFalse(state<Boolean>("cursorVisible").value)
        } finally {
            ReflectionHelpers.setStaticField(com.droiddeck.launcher.wayland.CompositorHost::class.java, "started", wasStarted)
        }
    }

    @Test fun touchpadZoomDoesNotReleaseCtrlHeldByTheProfileOrScreenKeys() {
        val held = ReflectionHelpers.getField<HeldInput>(activity, "heldKeys")
        output.key(29, true)
        held.set(64, 29, true)
        ReflectionHelpers.getField<PointerGestures.Listener>(activity, "pointerListener").onZoom(1)
        assertEquals(listOf(29 to 1), CompositorShadow.keys)
        output.key(29, false)
        assertEquals(listOf(29 to 1), CompositorShadow.keys)
        held.set(64, 29, false)
        assertEquals(listOf(29 to 1, 29 to 0), CompositorShadow.keys)
        assertEquals(listOf(Triple(4, 1, 0)), CompositorShadow.events)
    }

    @Test fun desktopRightCtrlUsesUpstreamAliasWithoutReleasingTheProfileHold() {
        fun hardwareCtrl(down: Boolean) = ReflectionHelpers.callInstanceMethod<Unit>(activity, "sendGuestKey",
            ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, 97),
            ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType, down),
            ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, 8),
            ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType, false))
        output.key(29, true)
        hardwareCtrl(true)
        hardwareCtrl(false)
        assertEquals(listOf(29 to 1), CompositorShadow.keys)
        output.key(29, false)
        assertEquals(listOf(29 to 1, 29 to 0), CompositorShadow.keys)
    }

    @Test fun routedMouseUsesRawBackendAndKeepsSharedButtonOwnership() {
        ReflectionHelpers.setField(activity, "mouseWriter", FakeInputWriter(activity.cacheDir.path, FakeInputWriter.MOUSE_SLOT))
        ReflectionHelpers.setField(activity, "evdevMouseActive", true)
        ReflectionHelpers.setField(activity, "pointerLocked", true)
        val held = ReflectionHelpers.getField<HeldInput>(activity, "heldButtons")
        output.button(272, true)
        held.set(2, 272, true)
        output.button(272, false)
        assertEquals(listOf("button:272:true"), WriterShadow.mouse)
        held.set(2, 272, false)
        output.pointer(2.5f, -1.25f)
        output.scroll(2)
        assertEquals(listOf("button:272:true", "button:272:false", "delta:2.5:-1.25", "wheel:-2:0:120"), WriterShadow.mouse)
        assertTrue(CompositorShadow.events.isEmpty())
    }

    @Test fun focusCleanupReleasesHardwareAndKeyboardKeysWithoutReleasingAnotherOwner() {
        val held = ReflectionHelpers.getField<HeldInput>(activity, "heldKeys")
        output.key(29, true)
        for ((owner, code) in listOf(8 to 30, 16 to 31, 32 to 32, 16 to 29)) held.set(owner, code, true)
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "releaseHeldGuestInput")
        assertEquals(setOf(30 to 0, 31 to 0, 32 to 0), CompositorShadow.keys.filter { it.second == 0 }.toSet())
        output.key(29, false)
        assertEquals(29 to 0, CompositorShadow.keys.last())
    }

    @Test fun losingPointerCaptureReleasesMouseButtonsButKeepsKeyboardKeysHeld() {
        ReflectionHelpers.getField<androidx.compose.runtime.MutableState<Boolean>>(activity, "resumed\$delegate").value = true
        val keys = ReflectionHelpers.getField<HeldInput>(activity, "heldKeys")
        val buttons = ReflectionHelpers.getField<HeldInput>(activity, "heldButtons")
        output.key(17, true)
        keys.set(8, 30, true)
        buttons.set(2, 272, true)
        CompositorShadow.keys.clear()
        CompositorShadow.events.clear()
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "releaseHeldInputOnCaptureLoss")
        assertTrue(CompositorShadow.keys.none { it.second == 0 })
        assertTrue(CompositorShadow.events.contains(Triple(3, 272, 0)))
        output.key(17, false)
        assertEquals(17 to 0, CompositorShadow.keys.last())
    }

    @Test fun losingPointerCaptureToAnotherInputSurfaceReleasesKeyboardKeys() {
        ReflectionHelpers.getField<androidx.compose.runtime.MutableState<Boolean>>(activity, "resumed\$delegate").value = true
        for (state in listOf("drawerOpenState", "wowChatOnTop")) {
            val open: androidx.compose.runtime.MutableState<Boolean> = ReflectionHelpers.getField(activity, state + "\$delegate")
            open.value = true
            ReflectionHelpers.getField<HeldInput>(activity, "heldKeys").set(16, 17, true)
            CompositorShadow.keys.clear()
            ReflectionHelpers.callInstanceMethod<Unit>(activity, "releaseHeldInputOnCaptureLoss")
            assertEquals(state, 17 to 0, CompositorShadow.keys.last())
            open.value = false
        }
    }

    @Test fun holdingTheMiddleButtonOfACapturedMouseOpensTheMenu() {
        assertTrue(captured(MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.BUTTON_TERTIARY))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(MouseMenuHold.HOLD_MS))
        assertTrue(state<Boolean>("drawerOpenState").value)
    }

    @Test fun movingTheCapturedMouseWhileHoldingTheMiddleButtonKeepsTheMenuClosed() {
        assertTrue(captured(MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.BUTTON_TERTIARY))
        assertTrue(captured(MotionEvent.ACTION_MOVE, x = MouseMenuHold.SLOP + 1f))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(MouseMenuHold.HOLD_MS))
        assertFalse(state<Boolean>("drawerOpenState").value)
    }

    @Test fun holdingTheMiddleButtonOfACapturedTouchpadKeepsTheMenuClosed() {
        assertTrue(captured(MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.BUTTON_TERTIARY, source = InputDevice.SOURCE_TOUCHPAD))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(MouseMenuHold.HOLD_MS))
        assertFalse(state<Boolean>("drawerOpenState").value)
    }

    @Test fun openingTheSessionMenuReleasesHeldKeyboardKeys() {
        ReflectionHelpers.getField<HeldInput>(activity, "heldKeys").set(16, 17, true)
        CompositorShadow.keys.clear()
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "setDrawerOpen", ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType, true))
        assertEquals(17 to 0, CompositorShadow.keys.last())
    }

    @Test fun horizontalWheelUsesTheSameDirectionInBothMouseBackends() {
        output.scrollHorizontal(2)
        assertEquals(listOf(Triple(11, 0, 240)), CompositorShadow.events)
        CompositorShadow.events.clear()
        ReflectionHelpers.setField(activity, "mouseWriter", FakeInputWriter(activity.cacheDir.path, FakeInputWriter.MOUSE_SLOT))
        ReflectionHelpers.setField(activity, "evdevMouseActive", true)
        output.scrollHorizontal(2)
        assertEquals(listOf("wheel:0:2:120"), WriterShadow.mouse)
        assertTrue(CompositorShadow.events.isEmpty())
    }

    @Test fun leavingRawMouseReleasesItsHoldBeforeReturningToTheWaylandSeat() {
        ReflectionHelpers.setField(activity, "mouseWriter", FakeInputWriter(activity.cacheDir.path, FakeInputWriter.MOUSE_SLOT))
        ReflectionHelpers.setField(activity, "evdevMouseActive", true)
        output.button(272, true)
        invoke("closeEvdevMouse")
        output.button(272, false)
        assertEquals(listOf("button:272:true", "button:272:false", "release"), WriterShadow.mouse)
        assertTrue(CompositorShadow.events.isEmpty())
        output.button(272, true)
        output.button(272, false)
        assertEquals(listOf(Triple(3, 272, 1), Triple(3, 272, 0)), CompositorShadow.events)
    }

    @Test fun wowFieldSelectionPreservesCtrlHeldByTheInputProfile() {
        output.key(29, true)
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "selectGameField",
            ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType, true))
        assertEquals(listOf("select:true"), CompositorShadow.ordered)
        assertEquals(listOf(29 to 1), CompositorShadow.keys)
        output.key(29, false)
        assertEquals(listOf(29 to 1, 29 to 0), CompositorShadow.keys)
    }

    @Test fun wowChatQueuesCaretKeysBeforeAtomicTextAndSubmit() {
        ReflectionHelpers.setField(activity, "keyboard",
            KeyboardHost(activity, { false }, WaylandCompositor::textInputCommit))
        fun send(replace: Boolean) = ReflectionHelpers.callInstanceMethod<Unit>(activity, "sendWowChat",
            ReflectionHelpers.ClassParameter.from(String::class.java, "中文"),
            ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType!!, replace))
        send(true)
        assertEquals(listOf("select:false", "submit:中文"),
            CompositorShadow.ordered)
        CompositorShadow.ordered.clear()
        send(false)
        assertEquals(listOf("key:107:1", "key:107:0", "submit:中文"), CompositorShadow.ordered)
        assertEquals(emptyList<Pair<Int, Int>>(), CompositorShadow.keys)
    }

    @Test fun horizontalWheelFinishesBeforeRawMouseDestruction() {
        checkWheelTransition(horizontal = true, transition = "releaseEvdevMouse", marker = "destroy")
    }

    @Test fun verticalWheelFinishesBeforeRawMouseSoftRelease() {
        checkWheelTransition(horizontal = false, transition = "closeEvdevMouse", marker = "release")
    }

    @Config(sdk = [34])
    @Test fun glassesOutputAllowsRelativeMouseCaptureAndHidesPlatformPointer() {
        val root = FrameLayout(activity)
        ReflectionHelpers.setField(activity, "sessionRoot", root)
        shadowOf(activity.getSystemService(InputManager::class.java)).addInputDevice(
            InputDeviceBuilder.newBuilder().setId(12).setName("bt-mouse").setSources(InputDevice.SOURCE_MOUSE).build())
        state<Boolean>("glassesOutputActive").value = true

        assertTrue(ReflectionHelpers.callInstanceMethod(activity, "relativeMouseAttached"))
        assertFalse(ReflectionHelpers.callInstanceMethod(activity, "appUiOwnsPointer"))
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "applyPlatformPointer",
            ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType, false))
        assertEquals(false, ReflectionHelpers.getField<Boolean?>(activity, "platformPointerShown"))
        assertNotNull(root.pointerIcon)

        state<Boolean>("drawerOpenState").value = true
        assertTrue(ReflectionHelpers.callInstanceMethod(activity, "appUiOwnsPointer"))
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "applyPlatformPointer",
            ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType, true))
        assertEquals(true, ReflectionHelpers.getField<Boolean?>(activity, "platformPointerShown"))
        assertNull(root.pointerIcon)
    }

    @Test fun glassesOutputRoutesMouseClicksToGuestWhileFingerStillReachesPhonePanel() {
        val panelActions = mutableListOf<Int>()
        val panelButton = View(activity).apply {
            setOnTouchListener { _, ev ->
                panelActions += ev.actionMasked
                true
            }
        }
        val container = FrameLayout(activity).apply { addView(panelButton, FrameLayout.LayoutParams(1000, 600)) }
        activity.setContentView(container)
        val decor = activity.window.decorView
        decor.measure(
            View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY),
        )
        decor.layout(0, 0, 1000, 600)
        state<Boolean>("glassesOutputActive").value = true

        fun pointerEvent(action: Int, source: Int, tool: Int, buttonState: Int = 0, actionButton: Int = 0): MotionEvent {
            val props = arrayOf(MotionEvent.PointerProperties().apply { id = 0; toolType = tool })
            val coords = arrayOf(MotionEvent.PointerCoords().apply { x = 200f; y = 200f })
            val event = MotionEvent.obtain(0, 0, action, 1, props, coords, 0, buttonState, 1f, 1f, 7, 0, source, 0)
            if (actionButton != 0) {
                ReflectionHelpers.callInstanceMethod<Unit>(event, "setActionButton",
                    ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, actionButton))
            }
            return event
        }

        val mouseDown = pointerEvent(MotionEvent.ACTION_DOWN, InputDevice.SOURCE_MOUSE, MotionEvent.TOOL_TYPE_MOUSE, MotionEvent.BUTTON_PRIMARY)
        val mousePress = pointerEvent(MotionEvent.ACTION_BUTTON_PRESS, InputDevice.SOURCE_MOUSE, MotionEvent.TOOL_TYPE_MOUSE, MotionEvent.BUTTON_PRIMARY, MotionEvent.BUTTON_PRIMARY)
        val mouseRelease = pointerEvent(MotionEvent.ACTION_BUTTON_RELEASE, InputDevice.SOURCE_MOUSE, MotionEvent.TOOL_TYPE_MOUSE, 0, MotionEvent.BUTTON_PRIMARY)
        val mouseUp = pointerEvent(MotionEvent.ACTION_UP, InputDevice.SOURCE_MOUSE, MotionEvent.TOOL_TYPE_MOUSE, 0)
        try {
            assertTrue(activity.dispatchTouchEvent(mouseDown))
            assertTrue(activity.dispatchGenericMotionEvent(mousePress))
            assertTrue(activity.dispatchGenericMotionEvent(mouseRelease))
            assertTrue(activity.dispatchTouchEvent(mouseUp))
        } finally {
            mouseDown.recycle()
            mousePress.recycle()
            mouseRelease.recycle()
            mouseUp.recycle()
        }
        assertTrue(panelActions.isEmpty())
        assertTrue(CompositorShadow.pointers.isNotEmpty())
        assertEquals(listOf(Triple(3, PointerGestures.BTN_LEFT, 1), Triple(3, PointerGestures.BTN_LEFT, 0)), CompositorShadow.events)

        val fingerDown = pointerEvent(MotionEvent.ACTION_DOWN, InputDevice.SOURCE_TOUCHSCREEN, MotionEvent.TOOL_TYPE_FINGER)
        val fingerUp = pointerEvent(MotionEvent.ACTION_UP, InputDevice.SOURCE_TOUCHSCREEN, MotionEvent.TOOL_TYPE_FINGER)
        try {
            assertTrue(activity.dispatchTouchEvent(fingerDown))
            assertTrue(activity.dispatchTouchEvent(fingerUp))
        } finally {
            fingerDown.recycle()
            fingerUp.recycle()
        }
        assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP), panelActions)
    }

    private fun checkWheelTransition(horizontal: Boolean, transition: String, marker: String) {
        ReflectionHelpers.setField(activity, "mouseWriter", FakeInputWriter(activity.cacheDir.path, FakeInputWriter.MOUSE_SLOT))
        ReflectionHelpers.setField(activity, "evdevMouseActive", true)
        val entered = CountDownLatch(1)
        val continueWrite = CountDownLatch(1)
        val transitioning = CountDownLatch(1)
        val finished = CountDownLatch(1)
        WriterShadow.beforeWheel = {
            entered.countDown()
            check(continueWrite.await(5, TimeUnit.SECONDS))
        }
        val executor = Executors.newFixedThreadPool(2)
        fun scroll() { if (horizontal) output.scrollHorizontal(2) else output.scroll(2) }
        try {
            val writing = executor.submit { scroll() }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val closing = executor.submit {
                transitioning.countDown()
                invoke(transition)
                finished.countDown()
            }
            assertTrue(transitioning.await(5, TimeUnit.SECONDS))
            assertFalse(finished.await(100, TimeUnit.MILLISECONDS))
            continueWrite.countDown()
            writing.get(5, TimeUnit.SECONDS)
            closing.get(5, TimeUnit.SECONDS)
            assertEquals(listOf(if (horizontal) "wheel:0:2:120" else "wheel:-2:0:120", marker), WriterShadow.mouse)
            scroll()
            assertEquals(2, WriterShadow.mouse.size)
            assertEquals(listOf(if (horizontal) Triple(11, 0, 240) else Triple(4, 2, 0)), CompositorShadow.events)
        } finally {
            continueWrite.countDown()
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
            WriterShadow.beforeWheel = null
        }
    }

    private fun captured(action: Int, button: Int = 0, x: Float = 0f, source: Int = InputDevice.SOURCE_MOUSE_RELATIVE): Boolean {
        val tool = if (source == InputDevice.SOURCE_TOUCHPAD) MotionEvent.TOOL_TYPE_FINGER else MotionEvent.TOOL_TYPE_MOUSE
        val properties = arrayOf(MotionEvent.PointerProperties().apply { id = 0; toolType = tool })
        val coords = arrayOf(MotionEvent.PointerCoords().apply { this.x = x })
        val event = MotionEvent.obtain(0, 0, action, 1, properties, coords, 0, button, 1f, 1f, 6, 0,
            source, 0)
        ReflectionHelpers.callInstanceMethod<Unit>(event, "setActionButton",
            ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, button))
        return try {
            ReflectionHelpers.callInstanceMethod(activity, "onCapturedPointer", ReflectionHelpers.ClassParameter.from(MotionEvent::class.java, event))
        } finally {
            event.recycle()
        }
    }

    private fun refresh() = invoke("refreshInputProfile")
    private fun invoke(name: String) = ReflectionHelpers.callInstanceMethod<Unit>(activity, name)
    private fun <T> state(name: String): MutableState<T> = ReflectionHelpers.getField(activity, "$name\$delegate")

    @Implements(value = WaylandCompositor::class, isInAndroidSdk = false)
    class CompositorShadow {
        companion object {
            val pointers = mutableListOf<Triple<Int, Int, Int>>()
            val events = mutableListOf<Triple<Int, Int, Int>>()
            val keys = mutableListOf<Pair<Int, Int>>()
            val ordered = mutableListOf<String>()
            var cursorSerial = 0
            var cursorHidden = false
            var cursorSerialReads = 0
            @JvmStatic @Implementation fun __staticInitializer__() {}
            @JvmStatic @Implementation fun nativeSendPointer(action: Int, x: Int, y: Int) { pointers += Triple(action, x, y) }
            @JvmStatic @Implementation fun nativeSendSceneInput(type: Int, code: Int, value: Int) { events += Triple(type, code, value) }
            @JvmStatic @Implementation fun nativeSendKey(code: Int, value: Int) { keys += code to value }
            @JvmStatic @Implementation fun nativeSendKeyOrdered(code: Int, value: Int) { ordered += "key:$code:$value" }
            @JvmStatic @Implementation fun nativeSelectGameField(copy: Boolean) { ordered += "select:$copy" }
            @JvmStatic @Implementation fun textInputCommit(text: String) { ordered += "text:$text" }
            @JvmStatic @Implementation fun textInputCommitAndSubmit(text: String) { ordered += "submit:$text" }
            @JvmStatic @Implementation fun nativeCursorSerial(): Int { cursorSerialReads++; return cursorSerial }
            @JvmStatic @Implementation fun nativeCursorSnapshot(out: IntArray): Int {
                out[0] = cursorSerial
                out[1] = if (cursorHidden) 1 else 0
                out[2] = 0
                out[3] = 0
                out[4] = 0
                out[5] = 0
                return 6
            }
            @JvmStatic @Implementation fun nativeCursorInputPos(out: IntArray): Boolean = false
        }
    }

    @Implements(value = FakeInputWriter::class, isInAndroidSdk = false)
    class WriterShadow {
        @Implementation fun writeMouseButton(code: Short, down: Boolean) { mouse += "button:$code:$down" }
        @Implementation fun writeMouseDelta(dx: Float, dy: Float) { mouse += "delta:$dx:$dy" }
        @Implementation fun writeMouseWheel(vertical: Int, horizontal: Int, value120: Int) {
            beforeWheel?.invoke()
            mouse += "wheel:$vertical:$horizontal:$value120"
        }
        @Implementation fun softRelease() { mouse += "release" }
        @Implementation fun destroy() { mouse += "destroy" }
        companion object {
            val mouse: MutableList<String> = Collections.synchronizedList(mutableListOf())
            @Volatile var beforeWheel: (() -> Unit)? = null
            @JvmStatic @Implementation fun __staticInitializer__() {}
            @JvmStatic @Implementation fun writeDeckControls(index: Int, mask: Int, pads: ShortArray, pressure: ShortArray) {}
        }
    }
}
