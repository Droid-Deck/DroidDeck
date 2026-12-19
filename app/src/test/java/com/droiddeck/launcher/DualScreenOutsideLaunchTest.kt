package com.droiddeck.launcher

import android.app.ActivityOptions
import android.content.Intent
import android.view.Display
import com.droiddeck.launcher.ui.DualScreenPanel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class DualScreenOutsideLaunchTest {
    private lateinit var activity: FrontEndActivity

    @Before
    fun setUp() {
        activity = Robolectric.buildActivity(FrontEndActivity::class.java).get()
    }

    @After fun clear() = DualScreenPanel.hide()

    @Test
    fun anotherAppsScreenOpensOnTheLaunchersDisplayWhileThePanelHoldsTheOtherOne() {
        showPanel(4)

        activity.startActivity(installPrompt())

        assertEquals(Display.DEFAULT_DISPLAY, launchDisplay(shadowOf(activity).nextStartedActivityForResult.options))
    }

    @Test
    fun withoutAPanelTheSystemStillPicksTheDisplay() {
        activity.startActivity(installPrompt())

        assertNull(shadowOf(activity).nextStartedActivityForResult.options)
    }

    @Test
    fun droidDecksOwnScreensKeepTheirDefaultPlacement() {
        showPanel(4)

        activity.startActivity(Intent(activity, FrontEndActivity::class.java))

        assertNull(shadowOf(activity).nextStartedActivityForResult.options)
    }

    @Test
    fun aScreenTheCallerPlacedKeepsItsDisplay() {
        showPanel(4)

        activity.startActivity(installPrompt(), ActivityOptions.makeBasic().setLaunchDisplayId(4).toBundle())

        assertEquals(4, launchDisplay(shadowOf(activity).nextStartedActivityForResult.options))
    }

    @Test
    fun aPanelOnTheLaunchersOwnDisplayLeavesPlacementToTheSystem() {
        assertNull(DualScreenPanel.outsideLaunchDisplay(Display.DEFAULT_DISPLAY))
        DualScreenPanel.show(RuntimeEnvironment.getApplication(), Display.DEFAULT_DISPLAY, activity.taskId)
        assertNull(DualScreenPanel.outsideLaunchDisplay(Display.DEFAULT_DISPLAY))
        DualScreenPanel.hide()
        DualScreenPanel.show(RuntimeEnvironment.getApplication(), 4, activity.taskId)
        assertEquals(Display.DEFAULT_DISPLAY, DualScreenPanel.outsideLaunchDisplay(Display.DEFAULT_DISPLAY))
    }

    private fun showPanel(display: Int) {
        DualScreenPanel.show(RuntimeEnvironment.getApplication(), display, activity.taskId)
        while (shadowOf(activity).nextStartedActivityForResult != null) Unit
    }

    private fun installPrompt() = Intent("android.content.pm.action.CONFIRM_INSTALL")
        .setPackage("com.android.packageinstaller")
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    private fun launchDisplay(options: android.os.Bundle?): Int =
        options?.getInt("android.activity.launchDisplayId", Display.INVALID_DISPLAY) ?: Display.INVALID_DISPLAY
}
