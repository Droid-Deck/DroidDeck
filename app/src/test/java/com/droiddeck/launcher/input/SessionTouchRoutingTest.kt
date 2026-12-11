package com.droiddeck.launcher.input

import android.view.SurfaceView
import android.view.View
import android.widget.FrameLayout
import androidx.compose.runtime.MutableState
import com.droiddeck.launcher.SessionActivity
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.session.SessionService
import com.droiddeck.launcher.session.SessionState
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class SessionTouchRoutingTest {
    private lateinit var activity: SessionActivity
    private lateinit var steam: SteamTouchControls
    private lateinit var touchpad: TouchpadGestures
    private val directory = Files.createTempDirectory("touch-routing").toFile()

    @Before fun setUp() {
        activity = Robolectric.buildActivity(SessionActivity::class.java).get()
        activity.getSharedPreferences("session", 0).edit().clear().commit()
        SessionState.mode = SessionService.MODE_STEAM
        SteamTouchDevice.prepare(directory)
        steam = SteamTouchControls(activity, SteamTouchDevice.current!!, {}, {})
        steam.visibility = View.VISIBLE
        touchpad = TouchpadGestures(8f, object : PointerGestures.Listener {
            override fun onMove(x: Float, y: Float) {}
            override fun onButton(button: Int, pressed: Boolean, x: Float, y: Float) {}
            override fun onWheel(steps: Int) {}
            override fun onLongPress() {}
        })
        field("onScreenControls", OnScreenControls(activity, null).apply { visibility = View.GONE })
        field("steamTouchControls", steam)
        field("steamTouchOptions", SteamTouchConfig.Options(inputMode = SteamTouchConfig.INPUT_MOUSE, mouseMode = SteamTouchConfig.MOUSE_ABSOLUTE, trackpadSensitivity = 2f))
        field("touchpad", touchpad)
        field("routedTouchMode", SessionPrefs.TOUCH_DIRECT)
    }

    @After fun tearDown() {
        SteamTouchDevice.release()
        directory.deleteRecursively()
        SessionState.mode = SessionService.MODE_STEAM
    }

    @Test fun disablingSteamTouchRestoresEverySavedModeEvenWhenRegularControlsAreAlreadyHidden() {
        for (mode in listOf(SessionPrefs.TOUCH_PAD, SessionPrefs.TOUCH_DIRECT, SessionPrefs.TOUCH_AUTO, SessionPrefs.TOUCH_OFF)) {
            SessionPrefs.setTouchMode(activity, mode)
            SessionPrefs.setOscMode(activity, SessionPrefs.OSC_NEVER)
            steam.visibility = View.VISIBLE
            invoke("readPrefs")
            assertEquals(SessionPrefs.TOUCH_DIRECT, ReflectionHelpers.getField<String>(activity, "routedTouchMode"))
            invoke("updateOnScreenControls")
            assertEquals(View.GONE, steam.visibility)
            assertEquals(mode, ReflectionHelpers.getField<String>(activity, "routedTouchMode"))
            assertEquals(1.15f, touchpad.sensitivity, 0f)
        }
    }

    @Test fun pinnedKeysStayVisibleWhenSwitchingToASeparateDockPreset() {
        val controls: OnScreenControls = ReflectionHelpers.getField(activity, "onScreenControls")
        val key = InputSurfaceElement(InputControl.A, .45f, .1f, .1f, .1f, "imported:0", alwaysShown = true)
        val layout = SavedInputLayout("pinned", "Pinned", listOf(key))
        field("primaryInputLayout", layout)
        controls.updateLayout(layout)
        val surface = SurfaceView(activity)
        field("surfaceView", surface)
        field("sessionRoot", FrameLayout(activity).apply {
            addView(surface, FrameLayout.LayoutParams(-1, -1))
            addView(controls)
            layout(0, 0, 800, 1200)
        })
        SessionPrefs.setUnfoldedControls(activity, true)
        SessionPrefs.setUnfoldedControlsWithController(activity, true)
        val deck: MutableState<Boolean> = ReflectionHelpers.getField(activity, "unfoldedDeckAvailable\$delegate")
        deck.value = true
        val followScreen = SessionState.followScreen
        SessionState.followScreen = true
        try {
            invoke("applyUnfoldedControls")
            val dockState: MutableState<OnScreenControls?> = ReflectionHelpers.getField(activity, "unfoldedPanel\$delegate")
            val dock = checkNotNull(dockState.value)
            assertEquals(listOf(key.id), dock.inputSurface.shownElements.map { it.id })
            assertEquals(View.GONE, controls.visibility)

            fun choose(layout: UnfoldedLayout) = ReflectionHelpers.callInstanceMethod<Unit>(activity, "chooseUnfoldedLayout",
                ReflectionHelpers.ClassParameter.from(UnfoldedLayout::class.java, layout))
            for (preset in UnfoldedLayout.entries.filter { it.deck != null }) {
                choose(preset)
                assertEquals(preset.name, View.GONE, dock.visibility)
                assertEquals(preset.name, View.VISIBLE, controls.visibility)
                assertTrue(controls.isPinnedOnly)
                assertEquals(listOf(key.id), controls.inputSurface.shownElements.map { it.id })
            }
            choose(UnfoldedLayout.GAMEPAD)
            assertEquals(View.VISIBLE, dock.visibility)
            assertEquals(View.GONE, controls.visibility)
        } finally {
            SessionState.followScreen = followScreen
        }
    }

    private fun field(name: String, value: Any) = ReflectionHelpers.setField(activity, name, value)
    private fun invoke(name: String) = ReflectionHelpers.callInstanceMethod<Any?>(activity, name)
}
