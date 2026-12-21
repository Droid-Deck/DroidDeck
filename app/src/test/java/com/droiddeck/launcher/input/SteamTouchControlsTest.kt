package com.droiddeck.launcher.input

import android.app.Activity
import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.FrameLayout
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSensor
import org.robolectric.shadows.ShadowSensorManager
import java.io.File
import java.nio.file.Files
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SteamTouchControlsTest {
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("steam-touch-controls-test").toFile()
    }

    @After
    fun tearDown() {
        SteamTouchDevice.release()
        tempDir.deleteRecursively()
    }

    private fun mount(shakeToHide: Boolean = true, initialVisibility: Int = View.VISIBLE): Triple<SteamTouchControls, ShadowSensorManager, Sensor> {
        val controller = Robolectric.buildActivity(Activity::class.java).create()
        val activity = controller.get()
        activity.getSharedPreferences("steam_touch", Context.MODE_PRIVATE).edit().putBoolean("shake", shakeToHide).commit()
        val sensorManager = activity.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val shadowSensors = shadowOf(sensorManager)
        val accel = ShadowSensor.newInstance(Sensor.TYPE_ACCELEROMETER)
        shadowSensors.addSensor(accel)

        SteamTouchDevice.prepare(tempDir)
        val device = SteamTouchDevice.current!!
        val view = SteamTouchControls(activity, device, onMenu = {}, onKeyboard = {})
        view.visibility = initialVisibility
        val root = FrameLayout(activity)
        activity.setContentView(root)
        root.addView(view, FrameLayout.LayoutParams(1280, 720))
        controller.start().resume().visible()
        root.dispatchWindowVisibilityChanged(View.VISIBLE)
        root.measure(
            View.MeasureSpec.makeMeasureSpec(1280, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY),
        )
        root.layout(0, 0, 1280, 720)
        // Drive initial config load and layout rebuild.
        shadowOf(Looper.getMainLooper()).idle()
        Thread.sleep(50)
        shadowOf(Looper.getMainLooper()).idle()
        return Triple(view, shadowSensors, accel)
    }

    private fun listenerOf(view: SteamTouchControls): SensorEventListener =
        SteamTouchControls::class.java.getDeclaredField("shakeListener").apply { isAccessible = true }.get(view) as SensorEventListener

    private fun shake(view: SteamTouchControls, sensor: Sensor) {
        val listener = listenerOf(view)
        val constructor = android.hardware.SensorEvent::class.java.getDeclaredConstructor(Int::class.javaPrimitiveType).apply { isAccessible = true }
        val event = constructor.newInstance(3)
        android.hardware.SensorEvent::class.java.getField("sensor").set(event, sensor)
        event.values[0] = 30f
        event.values[1] = 0f
        event.values[2] = 0f
        SystemClock.setCurrentTimeMillis(SystemClock.uptimeMillis() + 2000)
        repeat(3) {
            listener.onSensorChanged(event)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
        }
    }

    private fun hitsThumb(view: SteamTouchControls): Boolean = view.takesTouchAt(75f, 75f)

    @Test
    fun hiddenViewDoesNotRegisterShakeListenerUntilShown() {
        val (view, shadowSensors, _) = mount(shakeToHide = true, initialVisibility = View.GONE)
        val listener = listenerOf(view)
        assertFalse(shadowSensors.hasListener(listener))

        view.visibility = View.VISIBLE
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(shadowSensors.hasListener(listener))
    }

    @Test
    fun windowStopUnregistersShakeListenerAndCancelsQueuedToggle() {
        val (view, shadowSensors, accel) = mount(shakeToHide = true)
        val listener = listenerOf(view)
        assertTrue(shadowSensors.hasListener(listener))
        assertTrue(hitsThumb(view))

        // Queue a shake toggle right before the window stops, then stop before the main looper runs it.
        val constructor = android.hardware.SensorEvent::class.java.getDeclaredConstructor(Int::class.javaPrimitiveType).apply { isAccessible = true }
        val event = constructor.newInstance(3)
        android.hardware.SensorEvent::class.java.getField("sensor").set(event, accel)
        event.values[0] = 30f
        SystemClock.setCurrentTimeMillis(SystemClock.uptimeMillis() + 2000)
        repeat(3) { listener.onSensorChanged(event) }

        view.dispatchWindowVisibilityChanged(View.GONE)
        assertFalse(shadowSensors.hasListener(listener))

        shadowOf(Looper.getMainLooper()).idle()

        view.dispatchWindowVisibilityChanged(View.VISIBLE)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(shadowSensors.hasListener(listener))
        assertTrue(hitsThumb(view))
    }

    @Test
    fun hidingAndReshowingOrStoppingEditRestoresShakenControls() {
        val (view, _, accel) = mount(shakeToHide = true)
        assertTrue(hitsThumb(view))

        shake(view, accel)
        assertFalse(hitsThumb(view))

        // Toggling view visibility off and back on restores controls.
        view.visibility = View.GONE
        view.visibility = View.VISIBLE
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(hitsThumb(view))

        // Shaking again, then entering and leaving edit mode restores controls.
        shake(view, accel)
        assertFalse(hitsThumb(view))
        view.startEditing()
        view.cancelEditing()
        assertTrue(hitsThumb(view))

        // Shaking again, then suspending/resuming the window restores controls.
        shake(view, accel)
        assertFalse(hitsThumb(view))
        view.dispatchWindowVisibilityChanged(View.GONE)
        view.dispatchWindowVisibilityChanged(View.VISIBLE)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(hitsThumb(view))
    }

    private fun drainLoader(view: SteamTouchControls) {
        val loader = SteamTouchControls::class.java.getDeclaredField("loader").apply { isAccessible = true }
            .get(view) as java.util.concurrent.ExecutorService
        loader.submit {}.get(2, java.util.concurrent.TimeUnit.SECONDS)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun reactivationRevalidatesCachedConfigWhenOpenCountAndAppIdAreUnchanged() {
        val (view, _, _) = mount(shakeToHide = false)
        drainLoader(view)
        val bufferField = SteamTouchDevice::class.java.getDeclaredField("buffer").apply { isAccessible = true }
        val buffer = bufferField.get(view.device) as java.nio.ByteBuffer
        val offOpened = SteamTouchDevice::class.java.getDeclaredField("OFF_OPENED").apply { isAccessible = true }.getInt(null)
        val offAppId = SteamTouchDevice::class.java.getDeclaredField("OFF_APPID").apply { isAccessible = true }.getInt(null)
        val offStateSeq = SteamTouchDevice::class.java.getDeclaredField("OFF_STATE_SEQ").apply { isAccessible = true }.getInt(null)
        buffer.putInt(offOpened, 1)
        buffer.putInt(offAppId, 440)
        buffer.putLong(offStateSeq, 2L)

        // Advance one poll and wait deterministically for the initial app-440 load + UI callback to finish.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(600))
        drainLoader(view)

        val configField = SteamTouchControls::class.java.getDeclaredField("config").apply { isAccessible = true }
        val configAppField = SteamTouchControls::class.java.getDeclaredField("configApp").apply { isAccessible = true }
        val openedField = SteamTouchControls::class.java.getDeclaredField("opened").apply { isAccessible = true }
        val fingersField = SteamTouchControls::class.java.getDeclaredField("fingers").apply { isAccessible = true }
        val loader = SteamTouchControls::class.java.getDeclaredField("loader").apply { isAccessible = true }
            .get(view) as java.util.concurrent.ExecutorService
        org.junit.Assert.assertEquals(440, configAppField.getInt(view))
        org.junit.Assert.assertEquals(1, openedField.getInt(view))

        // Install a sentinel cached config after the initial load settled, then suspend and reactivate with the same opened=1 and appId=440.
        configField.set(view, SteamTouchConfig.Config(null, "stale", null, emptyMap()))
        view.visibility = View.GONE
        val gate = java.util.concurrent.CountDownLatch(1)
        loader.execute { gate.await(2, java.util.concurrent.TimeUnit.SECONDS) }
        try {
            view.visibility = View.VISIBLE
            shadowOf(Looper.getMainLooper()).idle()

            // Press a control while the resume-time revalidation load is still pending on loader.
            val elementsField = SteamTouchControls::class.java.getDeclaredField("elements").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val target = (elementsField.get(view) as List<SteamTouchConfig.Element>).first { it.type == SteamTouchConfig.A }
            val now = SystemClock.uptimeMillis()
            val down = android.view.MotionEvent.obtain(
                now, now, android.view.MotionEvent.ACTION_DOWN, target.x * view.width, target.y * view.height, 0,
            )
            try {
                assertTrue(view.onTouchEvent(down))
            } finally {
                down.recycle()
            }
            assertFalse((fingersField.get(view) as Map<*, *>).isEmpty())
        } finally {
            gate.countDown()
        }

        drainLoader(view)
        assertFalse((configField.get(view) as SteamTouchConfig.Config).text == "stale")
        org.junit.Assert.assertEquals(440, configAppField.getInt(view))
        assertFalse("same-app resume revalidation must preserve newly held fingers", (fingersField.get(view) as Map<*, *>).isEmpty())
    }
}
