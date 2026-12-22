package com.droiddeck.launcher.frontend

import android.content.Intent
import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class UserAppShortcutsTest {
    @Test fun appKeysSurviveTheLink() {
        for (key in listOf("script:my-emu", "appimage:RPCS3 x86", "flatpak:org.libretro.RetroArch", "script:a/b?c#d")) {
            assertEquals(key, UserAppShortcuts.parse(UserAppShortcuts.uri(key)))
        }
    }

    @Test fun otherLinksAreNotAppLinks() {
        assertNull(UserAppShortcuts.parse(Uri.parse("droiddeck://game/123")))
        assertNull(UserAppShortcuts.parse(Uri.parse("https://app/script:x")))
        assertNull(UserAppShortcuts.parse(Uri.parse("droiddeck://app/")))
        assertNull(UserAppShortcuts.parse(Uri.parse("droiddeck://app/a/b")))
        assertNull(UserAppShortcuts.parse(null))
    }

    @Test fun onlyASuccessfulRemovalDisablesTheShortcut() {
        var disabled = 0
        assertEquals("busy", UserAppShortcuts.afterRemoval("busy") { disabled++ })
        assertEquals(0, disabled)
        assertNull(UserAppShortcuts.afterRemoval(null) { disabled++ })
        assertEquals(1, disabled)
    }

    @Test fun onlyViewIntentsAreRead() {
        val uri = UserAppShortcuts.uri("script:emu")
        assertEquals("script:emu", UserAppShortcuts.read(Intent(Intent.ACTION_VIEW, uri)))
        assertNull(UserAppShortcuts.read(Intent(Intent.ACTION_MAIN, uri)))
    }
}
