package com.droiddeck.launcher.hud

import org.junit.Assert.assertEquals
import org.junit.Test

class HudDisplayServerTest {
    @Test fun everySizeDefaultsToHiddenAndKeepsCustomOrder() {
        val config = DroidDeckHudConfig.DEFAULTS + ("hudOrder" to "showDisplay|showFPS")
        assertEquals("0", config["showDisplayServer"])
        for (size in DroidDeckHudSize.values()) {
            val rows = DroidDeckHudSize.rowsFor(size, config)
            if ("showDisplayServer" in size.rows) {
                assertEquals("showDisplayServer", rows.first())
                assertEquals(1, rows.count { it == "showDisplayServer" })
            }
        }
    }

    @Test fun usesPresentingClientRatherThanTitle() {
        assertEquals("Wayland", hudDisplayServer(null))
        assertEquals("Wayland", hudDisplayServer("Xwayland (wine)"))
        assertEquals("Xwayland", hudDisplayServer("the desktop (Xwayland)"))
    }
}
