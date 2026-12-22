package com.droiddeck.launcher.ui

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AndroidAppsOrderAndRevealTest {
    private lateinit var context: Context

    @Before fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("home_launcher", Context.MODE_PRIVATE).edit().clear().commit()
        AppsView.resetForTest()
    }

    @Test fun customOrderPreservesShortcutKeysContainingNewlinesAndQuotes() {
        val keys = listOf(
            "com.example/MainActivity",
            "shortcut:com.example/line1\nline2\n\"quoted\"",
            "shortcut:com.other/trailing\n",
        )
        AppsView.load(context)
        AppsView.setOrder(context, keys)
        AppsView.resetForTest()
        AppsView.load(context)
        assertEquals(keys, AppsView.order)
    }

    @Test fun customOrderStillReadsLegacyNewlineDelimitedPreferences() {
        context.getSharedPreferences("home_launcher", Context.MODE_PRIVATE)
            .edit()
            .putString("customOrder", "com.a/Main\n\nfolder:123\ncom.b/Main\n")
            .commit()
        AppsView.load(context)
        assertEquals(listOf("com.a/Main", "folder:123", "com.b/Main"), AppsView.order)
    }

    @Test fun revealAlignsOneEdgeAndStopsWhenItemIsTallerThanUsableViewport() {
        val (deltaFromBelow, stopFromBelow) = revealItemDelta(offsetY = 60, height = 150, usableHeight = 100)
        assertEquals(110, deltaFromBelow)
        assertTrue(stopFromBelow)

        val (deltaFromAbove, stopFromAbove) = revealItemDelta(offsetY = -30, height = 150, usableHeight = 100)
        assertEquals(-30, deltaFromAbove)
        assertTrue(stopFromAbove)

        val (deltaCollapsed, stopCollapsed) = revealItemDelta(offsetY = 10, height = 50, usableHeight = 0)
        assertEquals(0, deltaCollapsed)
        assertTrue(stopCollapsed)
    }

    @Test fun revealContinuesNormallyWhenItemFitsInsideUsableViewport() {
        assertEquals(-20 to false, revealItemDelta(offsetY = -20, height = 80, usableHeight = 100))
        assertEquals(40 to false, revealItemDelta(offsetY = 60, height = 80, usableHeight = 100))
        assertEquals(0 to true, revealItemDelta(offsetY = 10, height = 80, usableHeight = 100))
    }
}
