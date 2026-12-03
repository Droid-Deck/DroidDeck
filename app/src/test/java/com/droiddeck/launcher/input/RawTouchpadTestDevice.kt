package com.droiddeck.launcher.input

import android.content.Context
import android.hardware.input.InputManager
import android.view.InputDevice
import android.view.MotionEvent
import org.junit.Assert.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowInputDevice
import org.robolectric.util.ReflectionHelpers

internal fun registerRawTouchpadDevice(context: Context): InputDevice {
    // InputDeviceBuilder requires API 34; ShadowInputDevice has no motion-range setters.
    val device = ShadowInputDevice.makeInputDeviceNamed("Test touchpad")
    ReflectionHelpers.setField(device, "mId", 70)
    ReflectionHelpers.setField(device, "mSources", InputDevice.SOURCE_TOUCHPAD)
    val range = Shadow.newInstanceOf(InputDevice.MotionRange::class.java)
    ReflectionHelpers.setField(range, "mAxis", MotionEvent.AXIS_X)
    ReflectionHelpers.setField(range, "mSource", InputDevice.SOURCE_TOUCHPAD)
    ReflectionHelpers.setField(range, "mMin", 0f)
    ReflectionHelpers.setField(range, "mMax", 2000f)
    ReflectionHelpers.setField(range, "mResolution", 20f)
    ReflectionHelpers.setField(device, "mMotionRanges", arrayListOf(range))
    val manager = context.getSystemService(Context.INPUT_SERVICE) as InputManager
    shadowOf(manager).addInputDevice(device)
    assertEquals(70, device.id)
    assertEquals(InputDevice.SOURCE_TOUCHPAD, device.sources)
    assertSame(device, manager.getInputDevice(70))
    assertSame(device, InputDevice.getDevice(70))
    val registeredRange = requireNotNull(InputDevice.getDevice(70))
        .getMotionRange(MotionEvent.AXIS_X, InputDevice.SOURCE_TOUCHPAD)
    assertNotNull(registeredRange)
    assertEquals(20f, requireNotNull(registeredRange).resolution, 0f)
    assertEquals(2000f, registeredRange.range, 0f)
    return device
}
