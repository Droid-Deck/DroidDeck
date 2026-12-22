package com.droiddeck.launcher.input

import android.content.Context
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.view.Display
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDisplayManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class DesktopControlsPolicyTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val displays = context.getSystemService(DisplayManager::class.java)

    @Test fun defaultTouchscreenPhoneKeepsControls() {
        assertFalse(DesktopControlsPolicy.shouldAutoHide(context, displays, Display.DEFAULT_DISPLAY, pointerAttached = false))
        assertFalse(DesktopControlsPolicy.shouldAutoHide(context, displays, Display.DEFAULT_DISPLAY, pointerAttached = true))
    }

    @Test fun activityOnExternalMonitorAutoHidesControls() {
        val externalId = ShadowDisplayManager.addDisplay("w1920dp-h1080dp", EXTERNAL)
        try {
            assertTrue(DesktopControlsPolicy.shouldAutoHide(context, displays, externalId, pointerAttached = false))
            // Activity staying on the phone's own screen (e.g. AR glasses presentation) keeps controls.
            assertFalse(DesktopControlsPolicy.shouldAutoHide(context, displays, Display.DEFAULT_DISPLAY, pointerAttached = false))
        } finally {
            ShadowDisplayManager.removeDisplay(externalId)
        }
    }

    @Test fun activityOnBuiltInSecondPanelKeepsControls() {
        val internalId = ShadowDisplayManager.addDisplay("w1280dp-h720dp", INTERNAL)
        try {
            assertFalse(DesktopControlsPolicy.shouldAutoHide(context, displays, internalId, pointerAttached = false))
        } finally {
            ShadowDisplayManager.removeDisplay(internalId)
        }
    }

    @Test fun pcOrChromeOsFeatureAutoHidesControls() {
        shadowOf(context.packageManager).setSystemFeature("android.hardware.type.pc", true)
        try {
            assertTrue(DesktopControlsPolicy.shouldAutoHide(context, displays, Display.DEFAULT_DISPLAY, pointerAttached = false))
        } finally {
            shadowOf(context.packageManager).setSystemFeature("android.hardware.type.pc", false)
        }

        shadowOf(context.packageManager).setSystemFeature("org.chromium.arc", true)
        try {
            assertTrue(DesktopControlsPolicy.shouldAutoHide(context, displays, Display.DEFAULT_DISPLAY, pointerAttached = false))
        } finally {
            shadowOf(context.packageManager).setSystemFeature("org.chromium.arc", false)
        }
    }

    @Test fun nonTouchscreenAutoHidesControls() {
        val config = context.resources.configuration
        val previous = config.touchscreen
        config.touchscreen = Configuration.TOUCHSCREEN_NOTOUCH
        try {
            assertTrue(DesktopControlsPolicy.shouldAutoHide(context, displays, Display.DEFAULT_DISPLAY, pointerAttached = false))
        } finally {
            config.touchscreen = previous
        }
    }

    @Test fun deskUiModeAutoHidesOnlyWhenPointerIsAttached() {
        val config = context.resources.configuration
        val previous = config.uiMode
        config.uiMode = (previous and Configuration.UI_MODE_TYPE_MASK.inv()) or Configuration.UI_MODE_TYPE_DESK
        try {
            assertFalse(DesktopControlsPolicy.shouldAutoHide(context, displays, Display.DEFAULT_DISPLAY, pointerAttached = false))
            assertTrue(DesktopControlsPolicy.shouldAutoHide(context, displays, Display.DEFAULT_DISPLAY, pointerAttached = true))
        } finally {
            config.uiMode = previous
        }
    }

    @Test fun samsungDesktopModeAutoHidesControls() {
        assertTrue(
            DesktopControlsPolicy.shouldAutoHide(
                externalActivityDisplay = false,
                samsungDesktopMode = true,
                pcDesktopOs = false,
                noTouchscreen = false,
                deskUiMode = false,
                pointerAttached = false,
            ),
        )
    }

    companion object {
        private const val INTERNAL = 1
        private const val EXTERNAL = 2
    }
}
