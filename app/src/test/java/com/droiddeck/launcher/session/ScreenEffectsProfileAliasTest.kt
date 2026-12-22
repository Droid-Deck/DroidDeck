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

    @Test fun aKeptSelectionIsShownUnderTheIdTheMenuNowListsTheGameBy() {
        // Picked while the library lacked the game; a scan then put its library id first, and the menu lists it once.
        val afterScan = listOf("auto", "global") +
            SessionPrefs.distinctScreenEffectsGameIds(listOf(steamId, "413150", shortcut)).map { "game:$it" }
        assertFalse("game:$shortcut" in afterScan)
        assertEquals("game:$steamId", SessionPrefs.listedScreenEffectsTarget("game:$shortcut", afterScan))
        // The other way round: listed under the shortcut id, picked under the library id.
        val shortcutFirst = listOf("auto", "global") +
            SessionPrefs.distinctScreenEffectsGameIds(listOf(shortcut, steamId)).map { "game:$it" }
        assertFalse("game:$steamId" in shortcutFirst)
        assertEquals("game:$shortcut", SessionPrefs.listedScreenEffectsTarget("game:$steamId", shortcutFirst))
    }

    @Test fun aListedOrUnrelatedSelectionIsShownAsItIs() {
        val listed = listOf("auto", "global", "game:$steamId", "game:413150")
        assertEquals("game:$steamId", SessionPrefs.listedScreenEffectsTarget("game:$steamId", listed))
        assertEquals("auto", SessionPrefs.listedScreenEffectsTarget("auto", listed))
        assertEquals("global", SessionPrefs.listedScreenEffectsTarget("global", listed))
        assertEquals("game:440", SessionPrefs.listedScreenEffectsTarget("game:440", listed))
        val steamApp = ((413150L shl 32) or 0x02000000L).toULong().toString()
        assertEquals("game:$steamApp", SessionPrefs.listedScreenEffectsTarget("game:$steamApp", listed))
    }

    @Test fun theRunningGamesEntryStandsForTheSessionsOwnProfile() {
        // Without Steam the menu lists the game under its library id; that entry is the session's profile.
        assertEquals("game:$shortcut", SessionPrefs.screenEffectsProfileForEntry("game:$steamId", "game:$shortcut"))
        assertEquals("game:$steamId", SessionPrefs.screenEffectsProfileForEntry("game:$shortcut", "game:$steamId"))
        assertEquals("game:$steamId", SessionPrefs.screenEffectsProfileForEntry("game:$steamId", "game:$steamId"))
    }

    @Test fun otherEntriesStandForTheirOwnProfiles() {
        assertEquals("game:$steamId", SessionPrefs.screenEffectsProfileForEntry("game:$steamId", null))
        assertEquals("game:413150", SessionPrefs.screenEffectsProfileForEntry("game:413150", "game:$shortcut"))
        assertEquals("game:$steamId", SessionPrefs.screenEffectsProfileForEntry("game:$steamId", "game:413150"))
        assertEquals(
            "program:$steamId",
            SessionPrefs.screenEffectsProfileForEntry("program:$steamId", "program:$shortcut"),
        )
    }
}
