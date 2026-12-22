package com.droiddeck.launcher.ui

import android.content.Context
import android.hardware.display.DisplayManager
import android.view.ContextThemeWrapper
import android.view.Display
import android.view.SurfaceHolder
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import androidx.activity.ComponentActivity
import androidx.compose.ui.platform.ComposeView
import com.droiddeck.launcher.R
import com.droiddeck.launcher.SessionActivity
import com.droiddeck.launcher.glasses.GlassesScreen
import com.droiddeck.launcher.input.SecondScreenMode
import com.droiddeck.launcher.session.SessionService
import com.droiddeck.launcher.session.SessionState
import com.droiddeck.launcher.stores.StoreLoginActivity
import com.droiddeck.launcher.stores.xbox.XboxLoginActivity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowDisplayManager
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w800dp-h600dp")
@LooperMode(LooperMode.Mode.PAUSED)
class DefaultFocusHighlightTest {
    private val appContext get() = RuntimeEnvironment.getApplication()
    private var previousMode = ""

    @Before fun setUp() {
        previousMode = SessionState.mode
        SessionState.mode = SessionService.MODE_STEAM
    }

    @After fun tearDown() {
        SessionState.mode = previousMode
    }

    private fun presentationDisplay(context: Context): Display {
        val id = ShadowDisplayManager.addDisplay("w1920dp-h1080dp")
        val display = context.getSystemService(DisplayManager::class.java).getDisplay(id)
        shadowOf(display).setFlags(Display.FLAG_PRESENTATION)
        return display
    }

    private val noopHolderCallback = object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) = Unit
        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
        override fun surfaceDestroyed(holder: SurfaceHolder) = Unit
    }

    @Test fun appAndSessionThemesDisableDefaultFocusHighlight() {
        for (themeRes in listOf(R.style.AppTheme, R.style.SessionTheme)) {
            val themed = ContextThemeWrapper(appContext, themeRes)
            val attrs = themed.obtainStyledAttributes(intArrayOf(android.R.attr.defaultFocusHighlightEnabled))
            try {
                assertFalse("theme $themeRes should disable defaultFocusHighlightEnabled", attrs.getBoolean(0, true))
            } finally {
                attrs.recycle()
            }
            assertFalse(ComposeView(themed).defaultFocusHighlightEnabled)
        }
    }

    @Test fun secondScreenPresentationDisablesDefaultFocusHighlightOnContainersAndPanels() {
        val activity = Robolectric.buildActivity(SessionActivity::class.java).get()
        val display = presentationDisplay(activity)
        val panel = SecondScreenPresentation(
            activity,
            display,
            onSteamMenu = {},
            onQam = {},
            onClose = {},
            onMenu = {},
            menu = {},
            panel = { { } },
        )
        try {
            panel.show()
            panel.showMode(SecondScreenMode.IN_GAME_STATS)
            assertFalse(panel.window!!.decorView.defaultFocusHighlightEnabled)
            assertFalse(ReflectionHelpers.getField<View>(panel, "frame").defaultFocusHighlightEnabled)
            assertFalse(ReflectionHelpers.getField<View>(panel, "root").defaultFocusHighlightEnabled)
            assertFalse(ReflectionHelpers.getField<View>(panel, "sleepView").defaultFocusHighlightEnabled)
            val root: ViewGroup = ReflectionHelpers.getField(panel, "root")
            for (i in 0 until root.childCount) {
                assertFalse("root child $i should disable defaultFocusHighlightEnabled", root.getChildAt(i).defaultFocusHighlightEnabled)
            }
            panel.showMenu(true)
            assertFalse(ReflectionHelpers.getField<View>(panel, "menuView").defaultFocusHighlightEnabled)
        } finally {
            panel.closeControls()
        }
    }

    @Test fun bottomDesktopPanelDisablesDefaultFocusHighlight() {
        val desktop = BottomDesktopPanel(appContext, onClose = null, onMenu = null, steamButtons = null)
        assertFalse(desktop.defaultFocusHighlightEnabled)
        assertFalse(ReflectionHelpers.getField<View>(desktop, "area").defaultFocusHighlightEnabled)
        assertFalse(ReflectionHelpers.getField<View>(desktop, "surfaceView").defaultFocusHighlightEnabled)
        assertFalse(ReflectionHelpers.getField<View>(desktop, "status").defaultFocusHighlightEnabled)
    }

    @Test fun bottomGameScreenDisablesDefaultFocusHighlight() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        val screen = BottomGameScreen(activity, presentationDisplay(activity), noopHolderCallback, { false }, { false }, { false })
        try {
            screen.create()
            assertFalse(screen.window!!.decorView.defaultFocusHighlightEnabled)
            assertFalse(screen.surfaceView.defaultFocusHighlightEnabled)
            assertFalse((screen.surfaceView.parent as View).defaultFocusHighlightEnabled)
        } finally {
            screen.dismiss()
        }
    }

    @Test fun dualScreenPresentationDisablesDefaultFocusHighlight() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        val presentation = DualScreenPresentation(activity, presentationDisplay(activity))
        try {
            presentation.create()
            assertFalse(presentation.window!!.decorView.defaultFocusHighlightEnabled)
            assertFalse(ReflectionHelpers.getField<View>(presentation, "content").defaultFocusHighlightEnabled)
        } finally {
            presentation.dismiss()
            controller.pause().stop().destroy()
        }
    }

    @Test fun glassesScreenDisablesDefaultFocusHighlight() {
        val screen = GlassesScreen(appContext, presentationDisplay(appContext), 60, noopHolderCallback)
        try {
            screen.create()
            assertFalse(screen.window!!.decorView.defaultFocusHighlightEnabled)
            assertFalse(screen.surfaceView.defaultFocusHighlightEnabled)
            assertFalse(screen.trackingRecovery.defaultFocusHighlightEnabled)
            assertFalse((screen.surfaceView.parent as View).defaultFocusHighlightEnabled)
        } finally {
            screen.dismiss()
        }
    }

    @Test fun signInImageButtonsKeepDefaultFocusHighlight() {
        fun imageButtons(view: View): List<ImageButton> = when (view) {
            is ImageButton -> listOf(view)
            is ViewGroup -> (0 until view.childCount).flatMap { imageButtons(view.getChildAt(it)) }
            else -> emptyList()
        }
        for ((type, count) in listOf(StoreLoginActivity::class.java to 2, XboxLoginActivity::class.java to 1)) {
            val activity = Robolectric.buildActivity(type).get()
            val buttons = imageButtons(ReflectionHelpers.callInstanceMethod<View>(activity, "buildChrome"))
            assertEquals(type.simpleName, count, buttons.size)
            for (button in buttons) assertTrue(type.simpleName, button.defaultFocusHighlightEnabled)
        }
    }

    @Test fun sessionTerminalPanelDisablesDefaultFocusHighlight() {
        val terminal = SessionTerminalPanel(appContext)
        try {
            assertFalse(terminal.defaultFocusHighlightEnabled)
            assertFalse(ReflectionHelpers.getField<View>(terminal, "terminalView").defaultFocusHighlightEnabled)
        } finally {
            terminal.close()
        }
    }
}
