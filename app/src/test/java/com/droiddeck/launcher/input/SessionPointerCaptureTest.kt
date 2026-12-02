package com.droiddeck.launcher.input

import android.content.Context
import android.hardware.input.InputManager
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.InputDevice
import android.view.SurfaceView
import android.view.View
import androidx.compose.runtime.MutableState
import com.droiddeck.launcher.SessionActivity
import com.droiddeck.launcher.session.LinuxWindows
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.session.SessionService
import com.droiddeck.launcher.session.SessionState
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
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowInputDevice
import org.robolectric.shadows.ShadowPhoneWindow
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 34], manifest = Config.NONE, shadows = [
    SessionPointerCaptureTest.CaptureWindowShadow::class,
    SessionPointerCaptureTest.UsbMouseShadow::class,
    SessionInputPointerTest.CompositorShadow::class,
])
class SessionPointerCaptureTest {
    private lateinit var activity: SessionActivity
    private lateinit var capture: CaptureView
    private lateinit var usb: UsbMouseShadow
    private val previousMode = SessionState.mode
    private val enabled: MutableState<Boolean> = ReflectionHelpers.getField(LinuxWindows, "enabled\$delegate")
    private val previousEnabled = enabled.value

    @Before fun setUp() {
        activity = Robolectric.buildActivity(SessionActivity::class.java).get()
        ReflectionHelpers.setField(activity, "surfaceView", SurfaceView(activity).apply { layout(0, 0, 1000, 600) })
        ReflectionHelpers.getField<MutableState<Boolean>>(activity, "resumed\$delegate").value = true
        ReflectionHelpers.setField(activity, "desktopGrabTapAt", -1000L)
        capture = Shadow.extract<CaptureWindowShadow>(activity.window).capture
        usb = Shadow.extract(ReflectionHelpers.getField<UsbMouse>(activity, "usbMouse"))
        val mouse = ShadowInputDevice.makeInputDeviceNamed("Test mouse")
        ReflectionHelpers.setField(mouse, "mId", 72)
        ReflectionHelpers.setField(mouse, "mSources", InputDevice.SOURCE_MOUSE)
        shadowOf(activity.getSystemService(Context.INPUT_SERVICE) as InputManager).addInputDevice(mouse)
        SessionState.mode = SessionService.MODE_DESKTOP
        enabled.value = false
        SessionInputPointerTest.CompositorShadow.keys.clear()
        SessionInputPointerTest.CompositorShadow.events.clear()
    }

    @After fun tearDown() {
        if (::activity.isInitialized)
            ReflectionHelpers.getField<Handler>(activity, "uiHandler").removeCallbacksAndMessages(null)
        enabled.value = previousEnabled
        SessionState.mode = previousMode
    }

    @Test fun singleDesktopRetainsAutomaticMouseCapture() {
        update()
        assertEquals(1, capture.requests)
        assertEquals(0, capture.releases)
        assertTrue(ReflectionHelpers.callInstanceMethod(activity, "desktopMouseGrabAllowed"))
    }

    @Test fun enablingLinuxMultiwindowReleasesCaptureAndDesktopGrabEvenWhileLocked() {
        capture.captured = true
        ReflectionHelpers.setField(activity, "pointerLocked", true)
        enabled.value = true
        update()
        assertEquals(1, capture.releases)
        assertEquals(0, capture.requests)
        assertFalse(capture.captured)
        assertFalse(ReflectionHelpers.callInstanceMethod(activity, "desktopMouseGrabAllowed"))
        assertEquals(listOf(97 to 1), SessionInputPointerTest.CompositorShadow.keys)
        shadowOf(Looper.getMainLooper()).idleFor(250, TimeUnit.MILLISECONDS)
        assertEquals(listOf(97 to 1, 97 to 0), SessionInputPointerTest.CompositorShadow.keys)
    }

    @Test fun pendingCaptureLossRetryRespectsLinuxMultiwindow() {
        val handler = ReflectionHelpers.getField<Handler>(activity, "uiHandler")
        handler.postDelayed({ update() }, 250)
        enabled.value = true
        update()
        shadowOf(Looper.getMainLooper()).idleFor(250, TimeUnit.MILLISECONDS)
        assertEquals(0, capture.requests)
        assertEquals(0, usb.grabs)
    }

    @Test fun savedMultiwindowPolicySurvivesMenusAndFocusChangesWithoutAnyChildWindows() {
        enabled.value = true
        assertTrue(LinuxWindows.windows.isEmpty())
        for (focused in listOf(false, true)) {
            capture.focused = focused
            for (menu in listOf(true, false)) {
                ReflectionHelpers.getField<MutableState<Boolean>>(activity, "drawerOpenState\$delegate").value = menu
                update()
            }
        }
        assertEquals(0, capture.requests)
        assertEquals(0, usb.grabs)
    }

    @Test fun enablingMultiwindowReleasesUsbMouseAndItsHeldButton() {
        usb.grabbed = true
        ReflectionHelpers.getField<HeldInput>(activity, "heldButtons").set(8, 272, true)
        enabled.value = true
        update()
        assertFalse(usb.grabbed)
        assertEquals(1, usb.releases)
        assertEquals(listOf(Triple(3, 272, 1), Triple(3, 272, 0)),
            SessionInputPointerTest.CompositorShadow.events)
        assertEquals(0, capture.requests)
    }

    @Test fun pendingUsbFallbackIsCancelledAndCannotGrabAfterPolicyChanges() {
        update()
        enabled.value = true
        update()
        shadowOf(Looper.getMainLooper()).idleFor(1000, TimeUnit.MILLISECONDS)
        assertEquals(0, usb.grabs)
        fallback().run()
        assertEquals(0, usb.grabs)
    }

    @Test fun usbFallbackStillWorksForAnEligibleSingleDesktopOnAnotherDisplay() {
        fallback().run()
        assertEquals(1, usb.grabs)
    }

    @Test fun disablingLinuxMultiwindowRestoresSingleDesktopCapture() {
        enabled.value = true
        update()
        enabled.value = false
        update()
        assertEquals(1, capture.requests)
        assertTrue(ReflectionHelpers.callInstanceMethod(activity, "desktopMouseGrabAllowed"))
    }

    @Test fun gamePointerLockStillCapturesEvenIfDesktopMultiwindowWasEnabled() {
        enabled.value = true
        SessionState.mode = SessionService.MODE_STEAM
        ReflectionHelpers.setField(activity, "pointerLocked", true)
        update()
        assertEquals(1, capture.requests)
    }

    @Test fun linuxMultiwindowCapturePolicyLeavesMouseAndTouchPreferencesIntact() {
        SessionPrefs.setEvdevMouse(activity, true)
        SessionPrefs.setTouchMode(activity, SessionPrefs.TOUCH_DIRECT)
        val preferences = SessionPrefs.sessionPrefs(activity).all.toMap()
        enabled.value = true
        update()
        enabled.value = false
        update()
        assertEquals(preferences, SessionPrefs.sessionPrefs(activity).all)
    }

    private fun update() = ReflectionHelpers.callInstanceMethod<Unit>(activity, "updatePointerCapture")
    private fun fallback(): Runnable = ReflectionHelpers.getField(activity, "usbMouseFallback")

    @Implements(className = "com.android.internal.policy.PhoneWindow", isInAndroidSdk = false)
    class CaptureWindowShadow : ShadowPhoneWindow() {
        val capture by lazy { CaptureView(realWindow.context) }
        @Implementation fun getDecorView(): View = capture
    }

    class CaptureView(context: Context) : View(context) {
        var captured = false
        var focused = true
        var requests = 0
        var releases = 0
        override fun hasWindowFocus() = focused
        override fun hasPointerCapture() = captured
        override fun requestPointerCapture() { requests++ }
        override fun releasePointerCapture() { releases++; captured = false }
        override fun getDisplay(): Display? = null
    }

    @Implements(value = UsbMouse::class, isInAndroidSdk = false)
    class UsbMouseShadow {
        var grabbed = false
        var grabs = 0
        var releases = 0
        @Implementation fun getActive() = grabbed
        @Implementation fun grab(): Boolean { grabs++; grabbed = true; return true }
        @Implementation fun release() { releases++; grabbed = false }
    }
}
