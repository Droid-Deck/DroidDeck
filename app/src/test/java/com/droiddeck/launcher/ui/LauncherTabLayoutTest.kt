package com.droiddeck.launcher.ui

import android.content.res.Configuration.ORIENTATION_LANDSCAPE
import android.content.res.Configuration.ORIENTATION_PORTRAIT
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LauncherTabLayoutTest {
    @Test fun automaticKeepsTheCallersExistingRules() {
        val mode = LauncherTabLayout.fromId(null)
        assertEquals(LauncherTabLayout.AUTO, LauncherTabLayout.fromId("unknown"))
        assertTrue(mode.usesDropdown(5, ORIENTATION_PORTRAIT, automatic = true))
        assertFalse(mode.usesDropdown(5, ORIENTATION_PORTRAIT, automatic = false))
        assertTrue(mode.usesDropdown(5, ORIENTATION_LANDSCAPE, automatic = true))
    }

    @Test fun orientationOverridesTakePrecedenceOverWidth() {
        assertTrue(LauncherTabLayout.PORTRAIT.usesDropdown(4, ORIENTATION_PORTRAIT, automatic = false))
        assertFalse(LauncherTabLayout.PORTRAIT.usesDropdown(4, ORIENTATION_LANDSCAPE, automatic = true))
        assertTrue(LauncherTabLayout.LANDSCAPE.usesDropdown(4, ORIENTATION_LANDSCAPE, automatic = false))
        assertFalse(LauncherTabLayout.LANDSCAPE.usesDropdown(4, ORIENTATION_PORTRAIT, automatic = true))
    }

    @Test fun forcedLayoutStillDoesNotCreateAUselessSingleItemDropdown() {
        assertTrue(LauncherTabLayout.DROPDOWN.usesDropdown(2, ORIENTATION_LANDSCAPE, automatic = false))
        assertFalse(LauncherTabLayout.DROPDOWN.usesDropdown(1, ORIENTATION_LANDSCAPE, automatic = true))
        assertFalse(LauncherTabLayout.TABS.usesDropdown(6, ORIENTATION_PORTRAIT, automatic = true))
        for (mode in LauncherTabLayout.entries) assertEquals(mode, LauncherTabLayout.fromId(mode.id))
    }
}
