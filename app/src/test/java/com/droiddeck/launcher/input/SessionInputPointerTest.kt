package com.droiddeck.launcher.input

import android.os.Looper
import android.view.InputDevice
import android.view.MotionEvent
import android.view.SurfaceView
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.geometry.Offset
import com.droiddeck.launcher.SessionActivity
import com.droiddeck.launcher.gpu.Cardboard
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
        CompositorShadow.pointerCountsAtButton.clear()
        WriterShadow.mouse.clear()
        WriterShadow.canOpen = true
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

    @Test fun overlappingMiddleHoldsHaveIndependentTimersAndOneGuestButton() {
        showMainSurface()
        grantCapture()
        val clock = shadowOf(Looper.getMainLooper())
        val half = Duration.ofMillis(MouseMenuHold.HOLD_MS / 2)
        assertTrue(captured(MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.BUTTON_TERTIARY, device = 6))
        clock.idleFor(half)
        assertTrue(captured(MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.BUTTON_TERTIARY, device = 7))
        assertTrue(captured(MotionEvent.ACTION_BUTTON_RELEASE, MotionEvent.BUTTON_TERTIARY, device = 6))
        clock.idleFor(half)
        assertFalse(state<Boolean>("drawerOpenState").value)
        assertEquals(listOf(Triple(3, PointerGestures.BTN_MIDDLE, 1)), CompositorShadow.events)
        clock.idleFor(half)
        assertTrue(state<Boolean>("drawerOpenState").value)
    }

    @Test fun anotherMousesTravelDoesNotCancelACapturedMenuHold() {
        showMainSurface()
        grantCapture()
        assertTrue(captured(MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.BUTTON_TERTIARY, device = 6))
        assertTrue(captured(MotionEvent.ACTION_MOVE, x = MouseMenuHold.SLOP + 1f, device = 7))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(MouseMenuHold.HOLD_MS))
        assertTrue(state<Boolean>("drawerOpenState").value)
    }

    @Test fun losingPointerCaptureCancelsTheMiddleButtonMenuHold() {
        assertTrue(captured(MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.BUTTON_TERTIARY))
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "onSessionPointerCaptureChanged",
            ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType!!, false))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(MouseMenuHold.HOLD_MS))
        assertFalse(state<Boolean>("drawerOpenState").value)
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

    private fun showMainSurface() {
        val view = object : SurfaceView(activity) { override fun isShown() = true }
        view.layout(0, 0, 1000, 600)
        ReflectionHelpers.setField(activity, "surfaceView", view)
    }

    private fun surfaceButton(device: Int, down: Boolean, x: Float = 400f, button: Int = MotionEvent.BUTTON_PRIMARY) {
        val action = if (down) MotionEvent.ACTION_BUTTON_PRESS else MotionEvent.ACTION_BUTTON_RELEASE
        val props = arrayOf(MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_MOUSE })
        val coords = arrayOf(MotionEvent.PointerCoords().apply { this.x = x; y = 300f })
        val event = MotionEvent.obtain(0, 1, action, 1, props, coords, 0, if (down) button else 0,
            1f, 1f, device, 0, InputDevice.SOURCE_MOUSE, 0)
        try {
            ReflectionHelpers.callInstanceMethod<Unit>(event, "setActionButton",
                ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType!!, button))
            assertTrue(activity.dispatchGenericMotionEvent(event))
        } finally {
            event.recycle()
        }
    }

    @Test fun surfaceButtonsReachTheGuestAfterTheirPointerPositions() {
        showMainSurface()
        surfaceButton(1, true, 1100f)
        surfaceButton(1, false, 500f)
        assertTrue(CompositorShadow.pointers.isEmpty())
        assertTrue(CompositorShadow.events.isEmpty())
        surfaceButton(1, true, 300f)
        surfaceButton(1, false, 700f)
        assertEquals(listOf(1, 2), CompositorShadow.pointerCountsAtButton)
        assertTrue(CompositorShadow.pointers[0].second < CompositorShadow.pointers[1].second)
    }

    private fun grantCapture() {
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "onSessionPointerCaptureChanged",
            ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType!!, true))
    }

    private fun usbListener(): UsbMouse.Listener {
        val usb = ReflectionHelpers.getField<UsbMouse>(activity, "usbMouse")
        return ReflectionHelpers.getField(usb, "listener")
    }

    @Test fun capturedReleaseFollowsThePressAcrossOpticalViewportChanges() {
        showMainSurface()
        grantCapture()
        for (enabled in listOf(true, false)) {
            ReflectionHelpers.setField(activity, "activeCardboard", Cardboard(enabled = enabled))
            assertTrue(captured(MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.BUTTON_PRIMARY))
            assertEquals(listOf(Triple(3, PointerGestures.BTN_LEFT, 1)), CompositorShadow.events)
            ReflectionHelpers.setField(activity, "activeCardboard", Cardboard(enabled = !enabled))
            assertTrue(captured(MotionEvent.ACTION_BUTTON_RELEASE, MotionEvent.BUTTON_PRIMARY))
            assertEquals(listOf(1, 0), CompositorShadow.events.map { it.third })
            CompositorShadow.events.clear()
        }
    }

    @Test fun switchingOpticalModeNeverPromotesARejectedPress() {
        showMainSurface()
        surfaceButton(6, true, 1100f)
        grantCapture()
        ReflectionHelpers.setField(activity, "activeCardboard", Cardboard(enabled = true))
        assertTrue(captured(MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.BUTTON_PRIMARY))
        assertTrue(captured(MotionEvent.ACTION_BUTTON_RELEASE, MotionEvent.BUTTON_PRIMARY))
        assertTrue(CompositorShadow.events.isEmpty())
    }

    @Test fun capturedMouseContinuesTheSurfaceDragWithoutInterruptingAnotherMouse() {
        showMainSurface()
        surfaceButton(6, true)
        surfaceButton(7, true)
        grantCapture()
        assertEquals(listOf(1), CompositorShadow.events.map { it.third })
        assertTrue(captured(MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.BUTTON_PRIMARY))
        assertTrue(captured(MotionEvent.ACTION_BUTTON_RELEASE, MotionEvent.BUTTON_PRIMARY))
        assertEquals(listOf(1), CompositorShadow.events.map { it.third })
        assertTrue(captured(MotionEvent.ACTION_BUTTON_RELEASE, MotionEvent.BUTTON_PRIMARY, device = 7))
        assertEquals(listOf(1, 0), CompositorShadow.events.map { it.third })
    }

    @Test fun captureDoesNotTurnAnOutsideHoldIntoAClickOrMenu() {
        showMainSurface()
        surfaceButton(6, true, 1100f, MotionEvent.BUTTON_TERTIARY)
        grantCapture()
        assertTrue(captured(MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.BUTTON_TERTIARY))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(MouseMenuHold.HOLD_MS))
        assertFalse(state<Boolean>("drawerOpenState").value)
        assertTrue(captured(MotionEvent.ACTION_BUTTON_RELEASE, MotionEvent.BUTTON_TERTIARY))
        assertTrue(CompositorShadow.events.isEmpty())
    }

    @Test fun capturePreservesASurfaceMiddleHoldAndOpensTheMenu() {
        showMainSurface()
        surfaceButton(6, true, button = MotionEvent.BUTTON_TERTIARY)
        grantCapture()
        assertEquals(listOf(Triple(3, PointerGestures.BTN_MIDDLE, 1)), CompositorShadow.events)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(MouseMenuHold.HOLD_MS))
        assertTrue(state<Boolean>("drawerOpenState").value)
    }

    @Test fun usbClaimWaitsForAcceptedAndRejectedButtonsToFinish() {
        showMainSurface()
        val listener = usbListener()
        surfaceButton(1, true)
        surfaceButton(2, true, 1100f)
        assertFalse(listener.canClaim(setOf(1)))
        assertFalse(listener.canClaim(setOf(2)))
        assertTrue(listener.canClaim(setOf(3)))
        surfaceButton(1, false)
        assertTrue(listener.canClaim(setOf(1)))
        assertFalse(listener.canClaim(setOf(1, 2)))
        surfaceButton(2, false)
        assertTrue(listener.canClaim(setOf(1, 2)))
    }

    @Test fun usbHandoffArmsTheMenuOnlyForAnAcceptedMiddleButton() {
        showMainSurface()
        val listener = usbListener()
        surfaceButton(2, true, 1100f, MotionEvent.BUTTON_TERTIARY)
        assertEquals(MotionEvent.BUTTON_TERTIARY, listener.onReady(2))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(MouseMenuHold.HOLD_MS))
        assertFalse(state<Boolean>("drawerOpenState").value)
        listener.onButton(MouseMenuHold.MIDDLE, false)
        assertTrue(CompositorShadow.events.isEmpty())
        surfaceButton(2, true, button = MotionEvent.BUTTON_TERTIARY)
        assertEquals(MotionEvent.BUTTON_TERTIARY, listener.onReady(2))
        assertEquals(listOf(Triple(3, PointerGestures.BTN_MIDDLE, 1)), CompositorShadow.events)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(MouseMenuHold.HOLD_MS))
        assertTrue(state<Boolean>("drawerOpenState").value)
    }

    @Test fun usbHandoffKeepsTheMatchingDragUntilItsPhysicalRelease() {
        showMainSurface()
        val listener = usbListener()
        surfaceButton(1, true)
        assertEquals(0, listener.onReady(null))
        assertEquals(0, listener.onReady(2))
        assertEquals(listOf(Triple(3, 272, 1)), CompositorShadow.events)
        surfaceButton(1, false)
        surfaceButton(2, true)
        assertEquals(MotionEvent.BUTTON_PRIMARY, listener.onReady(2))
        assertEquals(listOf(1, 0, 1), CompositorShadow.events.map { it.third })
        surfaceButton(2, false)
        assertEquals(listOf(1, 0, 1), CompositorShadow.events.map { it.third })
        listener.onButton(0, false)
        assertEquals(listOf(1, 0, 1, 0), CompositorShadow.events.map { it.third })
    }

    @Test fun usbHandoffPreservesSharedHoldsAndReleasesOnReaderLoss() {
        showMainSurface()
        val listener = usbListener()
        surfaceButton(1, true)
        surfaceButton(2, true)
        assertEquals(MotionEvent.BUTTON_PRIMARY, listener.onReady(2))
        surfaceButton(1, false)
        assertEquals(listOf(1), CompositorShadow.events.map { it.third })
        listener.onLost()
        assertEquals(listOf(1, 0), CompositorShadow.events.map { it.third })
    }

    @Test fun anOutsidePressDoesNotBecomeAGuestClickOnUsbHandoff() {
        showMainSurface()
        val listener = usbListener()
        surfaceButton(2, true, 1100f)
        assertEquals(MotionEvent.BUTTON_PRIMARY, listener.onReady(2))
        listener.onButton(0, false)
        assertTrue(CompositorShadow.events.isEmpty())
    }

    @Test fun switchingMouseBackendsLetsAnotherDevicePressBeforeCapture() {
        showMainSurface()
        state<Boolean>("evdevMouseOn").value = true
        surfaceButton(1, true)
        WriterShadow.canOpen = false
        invoke("openEvdevMouse")
        assertEquals(listOf(Triple(3, 272, 1)), CompositorShadow.events)
        WriterShadow.canOpen = true
        invoke("openEvdevMouse")
        assertEquals(listOf(Triple(3, 272, 1), Triple(3, 272, 0)), CompositorShadow.events)
        surfaceButton(2, true)
        invoke("closeEvdevMouse")
        assertEquals(listOf("button:272:true", "button:272:false", "release"), WriterShadow.mouse)
        surfaceButton(3, true)
        assertEquals(Triple(3, 272, 1), CompositorShadow.events.last())
        invoke("openEvdevMouse")
        surfaceButton(4, true)
        invoke("releaseEvdevMouse")
        assertEquals(listOf("button:272:true", "button:272:false", "destroy"), WriterShadow.mouse.takeLast(3))
        surfaceButton(5, true)
        assertEquals(Triple(3, 272, 1), CompositorShadow.events.last())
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

    private fun captured(action: Int, button: Int = 0, x: Float = 0f, source: Int = InputDevice.SOURCE_MOUSE_RELATIVE,
                         device: Int = 6): Boolean {
        val tool = if (source == InputDevice.SOURCE_TOUCHPAD) MotionEvent.TOOL_TYPE_FINGER else MotionEvent.TOOL_TYPE_MOUSE
        val properties = arrayOf(MotionEvent.PointerProperties().apply { id = 0; toolType = tool })
        val coords = arrayOf(MotionEvent.PointerCoords().apply { this.x = x })
        val event = MotionEvent.obtain(0, 0, action, 1, properties, coords, 0, button, 1f, 1f, device, 0,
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
            val pointerCountsAtButton = mutableListOf<Int>()
            val events = mutableListOf<Triple<Int, Int, Int>>()
            val keys = mutableListOf<Pair<Int, Int>>()
            val ordered = mutableListOf<String>()
            @JvmStatic @Implementation fun __staticInitializer__() {}
            @JvmStatic @Implementation fun nativeSendPointer(action: Int, x: Int, y: Int) { pointers += Triple(action, x, y) }
            @JvmStatic @Implementation fun nativeSendSceneInput(type: Int, code: Int, value: Int) {
                if (type == 3) pointerCountsAtButton += pointers.size
                events += Triple(type, code, value)
            }
            @JvmStatic @Implementation fun nativeSendKey(code: Int, value: Int) { keys += code to value }
            @JvmStatic @Implementation fun nativeSendKeyOrdered(code: Int, value: Int) { ordered += "key:$code:$value" }
            @JvmStatic @Implementation fun nativeSelectGameField(copy: Boolean) { ordered += "select:$copy" }
            @JvmStatic @Implementation fun textInputCommit(text: String) { ordered += "text:$text" }
            @JvmStatic @Implementation fun textInputCommitAndSubmit(text: String) { ordered += "submit:$text" }
        }
    }

    @Implements(value = FakeInputWriter::class, isInAndroidSdk = false)
    class WriterShadow {
        @Implementation fun open(): Boolean = canOpen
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
            var canOpen = true
            @Volatile var beforeWheel: (() -> Unit)? = null
            @JvmStatic @Implementation fun __staticInitializer__() {}
            @JvmStatic @Implementation fun writeDeckControls(index: Int, mask: Int, pads: ShortArray, pressure: ShortArray) {}
        }
    }
}
