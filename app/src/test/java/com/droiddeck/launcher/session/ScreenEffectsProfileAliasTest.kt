package com.droiddeck.launcher.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** How the overlay tells an added game's two profile ids apart from two games. */
class ScreenEffectsProfileAliasTest {
    private val shortcut = "3005150240"
    private val steamId = ((3005150240L shl 32) or 0x02000000L).toULong().toString()

    @Test fun anAddedGamesTwoProfilesAreOne() {
        assertEquals("game:$steamId", SessionPrefs.screenEffectsProfileAlias("game:$shortcut"))
        assertEquals("game:$shortcut", SessionPrefs.screenEffectsProfileAlias("game:$steamId"))
        assertTrue(SessionPrefs.sameScreenEffectsProfile("game:$shortcut", "game:$steamId"))
        assertTrue(SessionPrefs.sameScreenEffectsProfile("game:$steamId", "game:$shortcut"))
    }

    @Test fun noOtherProfilesAreTakenForOneAnother() {
        assertTrue(SessionPrefs.sameScreenEffectsProfile(null, null))
        assertTrue(SessionPrefs.sameScreenEffectsProfile("desktop", "desktop"))
        assertFalse(SessionPrefs.sameScreenEffectsProfile("game:440", null))
        assertFalse(SessionPrefs.sameScreenEffectsProfile(null, "game:440"))
        assertFalse(SessionPrefs.sameScreenEffectsProfile("game:$shortcut", null))
        assertFalse(SessionPrefs.sameScreenEffectsProfile("game:413150", "game:${(413150L shl 32) or 0x02000000L}"))
        assertFalse(SessionPrefs.sameScreenEffectsProfile("program:$shortcut", "program:$steamId"))
        assertNull(SessionPrefs.screenEffectsProfileAlias("program:$shortcut"))
        assertNull(SessionPrefs.screenEffectsProfileAlias("desktop"))
        assertNull(SessionPrefs.screenEffectsProfileAlias(null))
    }

    @Test fun theOverlayListsAnAddedGameOnceUnderTheFirstIdItMeets() {
        val steamApp = ((413150L shl 32) or 0x02000000L).toString()
        assertEquals(
            listOf(steamId, "413150", steamApp),
            SessionPrefs.distinctScreenEffectsGameIds(listOf(steamId, "413150", shortcut, steamApp)),
        )
        assertEquals(listOf(shortcut), SessionPrefs.distinctScreenEffectsGameIds(listOf(shortcut, steamId)))
    }
}
