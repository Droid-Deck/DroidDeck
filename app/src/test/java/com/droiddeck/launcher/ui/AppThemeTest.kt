package com.droiddeck.launcher.ui

import android.graphics.Color
import android.view.ContextThemeWrapper
import com.droiddeck.launcher.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppThemeTest {
    @Test fun theNavigationBarIsOpaqueAndDarkSoNothingLightShowsThroughIt() {
        assertNavigationBarOpaqueAndDark()
    }

    @Test fun theStatusBarIsOpaqueAndDarkSoNothingLightShowsThroughIt() {
        assertStatusBarOpaqueAndDark()
    }

    @Test
    @Config(sdk = [34], qualifiers = "notnight")
    fun lightModeKeepsSystemBarsDarkAndDisablesForceDark() {
        assertAppThemeApi29DarkSystemBars()
    }

    @Test
    @Config(sdk = [34], qualifiers = "night")
    fun darkModeKeepsSystemBarsDarkAndDisablesForceDark() {
        assertAppThemeApi29DarkSystemBars()
    }

    @Test
    @Config(sdk = [26])
    fun api26ResolvesDarkNavigationAndStatusBars() {
        assertNavigationBarOpaqueAndDark()
        assertStatusBarOpaqueAndDark()
    }

    @Test
    @Config(sdk = [28])
    fun api28LoadsV27OverlayAndPinsNavigationBarIconsLightOnDarkBackground() {
        assertNavigationBarOpaqueAndDark()
        assertStatusBarOpaqueAndDark()
        val themed = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.AppTheme)
        val attrs = themed.obtainStyledAttributes(intArrayOf(android.R.attr.windowLightNavigationBar))
        val lightNavBar = attrs.getBoolean(0, true)
        attrs.recycle()
        assertFalse(lightNavBar)
    }

    @Test
    @Config(sdk = [29], qualifiers = "night")
    fun api29DisablesForceDarkAndContrastScrimsInDarkMode() {
        assertAppThemeApi29DarkSystemBars()
    }

    @Test
    @Config(sdk = [34], qualifiers = "night")
    fun sessionThemeDisablesForceDark() {
        val themed = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.SessionTheme)
        val attrs = themed.obtainStyledAttributes(intArrayOf(android.R.attr.forceDarkAllowed))
        val forceDarkAllowed = attrs.getBoolean(0, true)
        attrs.recycle()
        assertFalse(forceDarkAllowed)
    }

    private fun assertNavigationBarOpaqueAndDark() {
        val themed = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.AppTheme)
        val attrs = themed.obtainStyledAttributes(intArrayOf(android.R.attr.navigationBarColor))
        val color = attrs.getColor(0, Color.TRANSPARENT)
        attrs.recycle()
        assertEquals(0xFF, Color.alpha(color))
        assertTrue(Color.luminance(color) < 0.1f)
    }

    private fun assertStatusBarOpaqueAndDark() {
        val themed = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.AppTheme)
        val attrs = themed.obtainStyledAttributes(
            intArrayOf(android.R.attr.statusBarColor, android.R.attr.windowLightStatusBar),
        )
        val color = attrs.getColor(0, Color.TRANSPARENT)
        val lightIcons = attrs.getBoolean(1, true)
        attrs.recycle()
        assertEquals(0xFF, Color.alpha(color))
        assertTrue(Color.luminance(color) < 0.1f)
        assertFalse(lightIcons)
    }

    private fun assertAppThemeApi29DarkSystemBars() {
        assertNavigationBarOpaqueAndDark()
        assertStatusBarOpaqueAndDark()
        val themed = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.AppTheme)
        val attrs = themed.obtainStyledAttributes(
            intArrayOf(
                android.R.attr.windowLightNavigationBar,
                android.R.attr.forceDarkAllowed,
                android.R.attr.enforceNavigationBarContrast,
                android.R.attr.enforceStatusBarContrast,
                android.R.attr.isLightTheme,
            ),
        )
        val lightNavBar = attrs.getBoolean(0, true)
        val forceDarkAllowed = attrs.getBoolean(1, true)
        val enforceNavContrast = attrs.getBoolean(2, true)
        val enforceStatusContrast = attrs.getBoolean(3, true)
        val isLightTheme = attrs.getBoolean(4, true)
        attrs.recycle()
        assertFalse(lightNavBar)
        assertFalse(forceDarkAllowed)
        assertFalse(enforceNavContrast)
        assertFalse(enforceStatusContrast)
        assertFalse(isLightTheme)
    }
}
