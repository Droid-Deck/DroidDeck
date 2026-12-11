package com.droiddeck.launcher.session

import android.content.Context
import com.droiddeck.launcher.frontend.Library
import com.droiddeck.launcher.gpu.ScreenEffects
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Per-game screen effects for a game added to the library, which a session reaches by either of its two ids. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class SessionPrefsGameScreenEffectsTest {
    private lateinit var context: Context

    // An added game as AddedGames builds it: shortcut app id 3005150240, Steam's id (3005150240 shl 32) or 0x02000000.
    private val addedGame = Library.SteamGame(
        (3005150240L).toInt(), "0 A.D.", null, Library.ADDED, gameId = (3005150240L shl 32) or 0x02000000L,
    )
    private val noSteamProfile get() =
        SessionPrefs.screenEffectsProfileId(SessionService.MODE_RUN, NoSteamLaunch.scope(addedGame), NoSteamLaunch.PROTON_RUN)!!
    private val steamProfile get() =
        SessionPrefs.screenEffectsProfileId(SessionService.MODE_STEAM, addedGame.gameIdString, null)!!

    private val sharpened = ScreenEffects(cas = true, casLevel = 80)
    private val saturated = ScreenEffects(saturation = 150)

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("session", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun storeProfiles(json: JSONObject) {
        context.getSharedPreferences("session", Context.MODE_PRIVATE).edit()
            .putString("screenEffects.profiles", json.toString()).commit()
    }

    @Test fun aSessionWithoutSteamAppliesTheEffectsSavedUnderTheGamesSteamId() {
        assertEquals("game:3005150240", noSteamProfile)
        assertEquals("game:12907022000400105472", steamProfile)
        SessionPrefs.setScreenEffects(context, steamProfile, sharpened)

        assertEquals(sharpened, SessionPrefs.screenEffects(context, noSteamProfile))
        assertTrue(SessionPrefs.hasScreenEffectsOverride(context, noSteamProfile))
    }

    @Test fun aSteamSessionAppliesTheEffectsSavedWithoutSteam() {
        SessionPrefs.setScreenEffects(context, noSteamProfile, sharpened)

        assertEquals(sharpened, SessionPrefs.screenEffects(context, steamProfile))
        assertTrue(SessionPrefs.hasScreenEffectsOverride(context, steamProfile))
    }

    @Test fun aChangeUnderEitherIdReplacesTheOther() {
        SessionPrefs.setScreenEffects(context, steamProfile, sharpened)
        SessionPrefs.setScreenEffects(context, noSteamProfile, saturated)

        assertEquals(saturated, SessionPrefs.screenEffects(context, steamProfile))
        assertEquals(saturated, SessionPrefs.screenEffects(context, noSteamProfile))
        assertEquals(setOf(noSteamProfile), SessionPrefs.screenEffectsProfileIds(context))
    }

    @Test fun resetAndDeleteUnderEitherIdClearBoth() {
        SessionPrefs.setScreenEffects(context, ScreenEffects(saturation = 120))
        SessionPrefs.setScreenEffects(context, steamProfile, sharpened)

        SessionPrefs.resetScreenEffectsProfile(context, noSteamProfile)
        assertEquals(ScreenEffects.OFF, SessionPrefs.screenEffects(context, steamProfile))
        assertEquals(ScreenEffects.OFF, SessionPrefs.screenEffects(context, noSteamProfile))

        SessionPrefs.setScreenEffects(context, steamProfile, sharpened)
        SessionPrefs.deleteScreenEffectsProfile(context, noSteamProfile)
        assertFalse(SessionPrefs.hasScreenEffectsOverride(context, steamProfile))
        assertFalse(SessionPrefs.hasScreenEffectsOverride(context, noSteamProfile))
        assertEquals(emptySet<String>(), SessionPrefs.screenEffectsProfileIds(context))
        assertEquals(ScreenEffects(saturation = 120), SessionPrefs.screenEffects(context, steamProfile))
    }

    @Test fun anEffectsChangeKeepsALegacyFilterSavedUnderTheOtherId() {
        SessionPrefs.setUpscaler(context, 3)
        storeProfiles(JSONObject().put(steamProfile, sharpened.encode().put("upscaler", 6)))

        SessionPrefs.setScreenEffects(context, noSteamProfile, saturated)

        assertEquals(saturated, SessionPrefs.screenEffects(context, steamProfile))
        assertEquals(6, SessionPrefs.screenEffectsUpscaler(context, noSteamProfile))
        assertEquals(6, SessionPrefs.screenEffectsUpscaler(context, steamProfile))
    }

    @Test fun twoEntriesSavedBeforeThePairingKeepTheSessionsOwnUntilTheMenuSavesOne() {
        // Saved in both kinds of session before the two ids were paired: each id still reads its own entry first.
        storeProfiles(JSONObject().put(noSteamProfile, saturated.encode()).put(steamProfile, sharpened.encode()))
        assertEquals(saturated, SessionPrefs.screenEffects(context, noSteamProfile))
        assertEquals(sharpened, SessionPrefs.screenEffects(context, steamProfile))

        // Without Steam the menu lists the game under its library id, and that entry stands for the session's profile:
        // selecting it shows what the session runs.
        val entryProfile = SessionPrefs.screenEffectsProfileForEntry(steamProfile, noSteamProfile)
        assertEquals(noSteamProfile, entryProfile)
        assertEquals(saturated, SessionPrefs.screenEffects(context, entryProfile))

        val edited = ScreenEffects(cas = true, casLevel = 40, saturation = 150)
        SessionPrefs.setScreenEffects(context, entryProfile, edited)
        assertEquals(setOf(noSteamProfile), SessionPrefs.screenEffectsProfileIds(context))
        assertEquals(edited, SessionPrefs.screenEffects(context, steamProfile))
    }

    @Test fun onlyAShortcutsTwoIdsShareEffects() {
        val steamApp = "game:413150"
        val steamAppShortcutShape = "game:${(413150L shl 32) or 0x02000000L}"
        SessionPrefs.setScreenEffects(context, steamApp, sharpened)
        SessionPrefs.setScreenEffects(context, "program:3005150240", saturated)

        assertEquals(ScreenEffects.OFF, SessionPrefs.screenEffects(context, steamAppShortcutShape))
        assertFalse(SessionPrefs.hasScreenEffectsOverride(context, steamAppShortcutShape))
        assertEquals(ScreenEffects.OFF, SessionPrefs.screenEffects(context, "program:12907022000400105472"))

        SessionPrefs.setScreenEffects(context, steamAppShortcutShape, saturated)
        SessionPrefs.deleteScreenEffectsProfile(context, steamAppShortcutShape)
        assertEquals(sharpened, SessionPrefs.screenEffects(context, steamApp))
        assertEquals(setOf(steamApp, "program:3005150240"), SessionPrefs.screenEffectsProfileIds(context))
    }
}
