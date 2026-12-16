package com.droiddeck.launcher.session

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.droiddeck.launcher.input.SecondScreenMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SecondScreenPanelMigrationTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val prefs = context.getSharedPreferences("session", Context.MODE_PRIVATE)

    @Test fun choosingDownloadsPreservesOtherGamesSavedTabs() {
        prefs.edit().putString("secondScreenPanel.game", "dashboard").apply()
        changePanelAndCheckMigration(SecondScreenMode.DOWNLOADS)
    }

    @Test fun openingBottomMenuPreservesTabsFromTheOlderGlobalKey() {
        prefs.edit().putString("secondScreenPanel", "dashboard").apply()
        changePanelAndCheckMigration(SecondScreenMode.MENU)
    }

    @Test fun desktopAndNonDashboardWritesDoNotPromoteStaleGameTabs() {
        prefs.edit().putString("secondScreenPanel.game", "dashboard")
            .putString("bottomPage.app.old", "screenshots").apply()
        SessionPrefs.setSecondScreenPanel(context, desktop = true, SecondScreenMode.MENU.id)
        assertNull(SessionPrefs.gameSecondScreenPanel(context, "old"))
        prefs.edit().putString("secondScreenPanel.game", SecondScreenMode.MENU.id).apply()
        SessionPrefs.setSecondScreenPanel(context, desktop = false, SecondScreenMode.DOWNLOADS.id)
        assertNull(SessionPrefs.gameSecondScreenPanel(context, "old"))
    }

    private fun changePanelAndCheckMigration(mode: SecondScreenMode) {
        prefs.edit().putString("bottomPage.app.saved", "screenshots")
            .putString("bottomPage.app.explicit", "downloads")
            .putString("secondScreenPanel.app.explicit", SecondScreenMode.MIRROR.id)
            .putString("bottomPage.app.current", "chat").apply()

        SessionPrefs.setSecondScreenPanel(context, desktop = false, mode.id)
        SessionPrefs.setGameSecondScreenPanel(context, "current", mode.id)

        val global = SessionPrefs.secondScreenPanel(context, desktop = false)
        assertEquals(mode.id, global)
        assertEquals(SecondScreenMode.SCREENSHOTS.id, SessionPrefs.gameSecondScreenPanel(context, "saved", global))
        assertEquals(SecondScreenMode.MIRROR.id, SessionPrefs.gameSecondScreenPanel(context, "explicit", global))
        assertEquals(mode.id, SessionPrefs.gameSecondScreenPanel(context, "current", global))
        assertNull(SessionPrefs.gameSecondScreenPanel(context, "unconfigured", global))
    }
}
