package com.droiddeck.launcher.ui

import androidx.compose.ui.focus.FocusRequester
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class FrontFocusRailEntryTest {
    @Test
    fun railEntryReturnsRequesterOnlyWhenAttached() {
        val focus = FrontFocus()

        assertSame(FocusRequester.Default, focus.railEntry("library"))

        focus.railAttached["library"] = 1
        val attached = focus.railEntry("library")

        assertSame(attached, focus.railFor("library"))
        assertNotSame(FocusRequester.Default, attached)

        focus.railAttached["library"] = 0
        assertSame(FocusRequester.Default, focus.railEntry("library"))
    }
}
