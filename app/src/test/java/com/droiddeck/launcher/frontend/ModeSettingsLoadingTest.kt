package com.droiddeck.launcher.frontend

import android.os.Looper
import com.droiddeck.launcher.FrontEndActivity
import com.droiddeck.launcher.input.UnfoldedLayout
import com.droiddeck.launcher.runtime.LinuxRuntime
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.session.SessionService
import com.droiddeck.launcher.session.SessionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
@LooperMode(LooperMode.Mode.PAUSED)
class ModeSettingsLoadingTest {
    @Test fun steamPublishesItsShaderChoiceThroughTheMainQueue() {
        val activity = Robolectric.buildActivity(FrontEndActivity::class.java).get()
        SessionPrefs.setShaderPrecache(activity, false)
        load(activity, SessionService.MODE_STEAM)
        awaitRead()
        assertNull(value(activity))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(false, value(activity))
    }

    @Test fun desktopDoesNotConsumeSteamsAppliedShaderChoice() {
        val activity = Robolectric.buildActivity(FrontEndActivity::class.java).get()
        SessionPrefs.setShaderPrecache(activity, false)
        val applied = File(LinuxRuntime.rootDir(activity), "root/.dd-shader-precache-applied")
        applied.parentFile!!.mkdirs()
        applied.writeText("0")
        load(activity, SessionService.MODE_DESKTOP)
        awaitRead()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(applied.isFile)
        assertNull(value(activity))
    }

    @Test fun switchingToDesktopDiscardsAQueuedSteamResult() {
        val activity = Robolectric.buildActivity(FrontEndActivity::class.java).get()
        load(activity, SessionService.MODE_STEAM)
        awaitRead()
        load(activity, SessionService.MODE_DESKTOP)
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(value(activity))
    }

    @Test fun resumingWithSettingsOpenReloadsTheDockPreferences() {
        val controller = Robolectric.buildActivity(FrontEndActivity::class.java)
        val activity = controller.get()
        val wasRunning = SessionState.running
        SessionState.running = true
        try {
            controller.create().start().resume()
            ReflectionHelpers.callInstanceMethod<Unit>(activity, "loadModeSettings",
                ReflectionHelpers.ClassParameter.from(String::class.java, SessionService.MODE_STEAM))
            controller.pause()
            SessionPrefs.setUnfoldedControls(activity, true)
            SessionPrefs.setUnfoldedControlsPercent(activity, 40)
            SessionPrefs.setUnfoldedControlsWithController(activity, true)
            SessionPrefs.setUnfoldedControlsSecondScreen(activity, true)
            SessionPrefs.setUnfoldedLayout(activity, UnfoldedLayout.GRIPS)
            controller.resume()

            assertTrue(ReflectionHelpers.callInstanceMethod<Boolean>(activity, "getUnfoldedControlsSecondScreen"))
            assertEquals(UnfoldedLayout.GRIPS, ReflectionHelpers.callInstanceMethod<UnfoldedLayout>(activity, "getUnfoldedLayout"))
            assertTrue(ReflectionHelpers.callInstanceMethod<Boolean>(activity, "getUnfoldedControls"))
            assertEquals(40, ReflectionHelpers.callInstanceMethod<Int>(activity, "getUnfoldedControlsPercent"))
            assertTrue(ReflectionHelpers.callInstanceMethod<Boolean>(activity, "getUnfoldedControlsWithController"))
        } finally {
            controller.pause().stop().destroy()
            SessionState.running = wasRunning
        }
    }

    private fun load(activity: FrontEndActivity, mode: String) {
        FrontEndActivity::class.java.getDeclaredMethod("loadShaderPrecache", String::class.java)
            .apply { isAccessible = true }.invoke(activity, mode)
    }

    private fun value(activity: FrontEndActivity): Boolean? =
        FrontEndActivity::class.java.getDeclaredMethod("getShaderPrecache")
            .apply { isAccessible = true }.invoke(activity) as Boolean?

    private fun awaitRead() {
        Thread.getAllStackTraces().keys.filter { it.name == "shader-precache" }.forEach {
            it.join(5_000)
            assertFalse("Shader settings read did not finish", it.isAlive)
        }
    }
}
