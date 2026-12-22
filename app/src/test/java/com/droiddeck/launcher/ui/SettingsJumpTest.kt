package com.droiddeck.launcher.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class SettingsJumpTest {
    @Test fun rowInTheMiddleOfThePageIsCentered() = assertEquals(1050f, centeredScroll(1500f, 100f, 1000f, 4000f), 0f)

    @Test fun rowsNearTheEndsStopAtTheEnds() {
        assertEquals(0f, centeredScroll(200f, 100f, 1000f, 4000f), 0f)
        assertEquals(3000f, centeredScroll(3800f, 100f, 1000f, 4000f), 0f)
    }

    @Test fun pageThatFitsDoesNotScroll() = assertEquals(0f, centeredScroll(700f, 100f, 1000f, 800f), 0f)
}
