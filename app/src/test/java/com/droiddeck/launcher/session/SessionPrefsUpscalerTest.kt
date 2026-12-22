package com.droiddeck.launcher.session

import android.content.Context
import com.droiddeck.launcher.frontend.Library
import com.droiddeck.launcher.stores.epic.EpicClient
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class SessionPrefsUpscalerTest {
    private lateinit var context: Context

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("session", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test fun gameOverridesAreIsolatedAndFallBackToTheGlobalFilter() {
        SessionPrefs.setUpscaler(context, 4)
        SessionPrefs.setGameUpscaler(context, "12345", 7)

        assertEquals(4, SessionPrefs.upscaler(context))
        assertEquals(7, SessionPrefs.screenEffectsUpscaler(context, "game:12345"))
        assertEquals(4, SessionPrefs.screenEffectsUpscaler(context, "game:54321"))
        assertTrue(SessionPrefs.hasGameUpscalerOverride(context, "12345"))
        assertFalse(SessionPrefs.hasGameUpscalerOverride(context, "54321"))
        assertFalse(SessionPrefs.hasScreenEffectsOverride(context, "game:12345"))
    }

    @Test fun resettingGameOverrideRestoresTheGlobalFilter() {
        SessionPrefs.setUpscaler(context, 3)
        SessionPrefs.setGameUpscaler(context, "12345", 6)

        SessionPrefs.clearGameUpscaler(context, "12345")

        assertFalse(SessionPrefs.hasGameUpscalerOverride(context, "12345"))
        assertEquals(3, SessionPrefs.screenEffectsUpscaler(context, "game:12345"))
    }

    @Test fun screenEffectsUpscalerApiKeepsGameFiltersSeparateFromScreenEffects() {
        SessionPrefs.setUpscaler(context, 4)
        SessionPrefs.setScreenEffectsUpscaler(context, "game:12345", 8)

        assertEquals(8, SessionPrefs.screenEffectsUpscaler(context, "game:12345"))
        assertFalse(SessionPrefs.hasScreenEffectsOverride(context, "game:12345"))
    }

    @Test fun legacyGameFilterOverridesRemainReadableAndCanBeReset() {
        val profile = JSONObject().put("upscaler", 6)
        val profiles = JSONObject().put("game:12345", profile)
        context.getSharedPreferences("session", Context.MODE_PRIVATE).edit()
            .putString("screenEffects.profiles", profiles.toString()).commit()

        assertTrue(SessionPrefs.hasGameUpscalerOverride(context, "12345"))
        assertEquals(6, SessionPrefs.screenEffectsUpscaler(context, "game:12345"))

        SessionPrefs.clearGameUpscaler(context, "12345")

        assertFalse(SessionPrefs.hasGameUpscalerOverride(context, "12345"))
        assertEquals(2, SessionPrefs.screenEffectsUpscaler(context, "game:12345"))
        assertFalse(SessionPrefs.hasScreenEffectsOverride(context, "game:12345"))
    }

    @Test fun deletingGameScreenEffectsProfileClearsUpscalerOverrideEvenWithoutEffectsProfile() {
        SessionPrefs.setGameUpscaler(context, "12345", 6)

        SessionPrefs.deleteScreenEffectsProfile(context, "game:12345")

        assertFalse(SessionPrefs.hasGameUpscalerOverride(context, "12345"))
        assertEquals(SessionPrefs.upscaler(context), SessionPrefs.screenEffectsUpscaler(context, "game:12345"))
    }

    // An added game as AddedGames builds it: shortcut app id 3005150240, Steam's id (3005150240 shl 32) or 0x02000000.
    private val addedGame = Library.SteamGame(
        (3005150240L).toInt(), "0 A.D.", null, Library.ADDED, gameId = (3005150240L shl 32) or 0x02000000L,
    )
    private val steamId get() = addedGame.gameIdString
    private val noSteamProfile get() =
        SessionPrefs.screenEffectsProfileId(SessionService.MODE_RUN, NoSteamLaunch.scope(addedGame), NoSteamLaunch.PROTON_RUN)
    private val steamProfile get() = SessionPrefs.screenEffectsProfileId(SessionService.MODE_STEAM, steamId, null)

    private fun storeOverrides(json: JSONObject) {
        context.getSharedPreferences("session", Context.MODE_PRIVATE).edit()
            .putString("upscaler.gameOverrides", json.toString()).commit()
    }

    private fun storedOverrides(): JSONObject =
        JSONObject(context.getSharedPreferences("session", Context.MODE_PRIVATE).getString("upscaler.gameOverrides", null) ?: "{}")

    @Test fun aSessionWithoutSteamAppliesTheOverrideSetUnderTheGamesSteamId() {
        assertEquals("12907022000400105472", steamId)
        assertEquals("game:3005150240", noSteamProfile)
        SessionPrefs.setUpscaler(context, 3)
        storeOverrides(JSONObject().put(steamId, 2))

        assertEquals(2, SessionPrefs.screenEffectsUpscaler(context, noSteamProfile))
        assertTrue(SessionPrefs.hasScreenEffectsUpscalerOverride(context, noSteamProfile))
        assertEquals(2, SessionPrefs.screenEffectsUpscaler(context, steamProfile))
    }

    @Test fun aSteamSessionAppliesTheOverrideSetOnTheGamesSettingsPage() {
        SessionPrefs.setUpscaler(context, 3)
        SessionPrefs.setGameUpscaler(context, addedGame.profileKey, 8)

        assertEquals(8, SessionPrefs.screenEffectsUpscaler(context, steamProfile))
        assertTrue(SessionPrefs.hasGameUpscalerOverride(context, steamId))
        assertEquals(8, SessionPrefs.screenEffectsUpscaler(context, noSteamProfile))
    }

    @Test fun aChangeUnderEitherIdReplacesTheOtherAndResetClearsBoth() {
        SessionPrefs.setUpscaler(context, 3)
        storeOverrides(JSONObject().put(steamId, 2))

        SessionPrefs.setScreenEffectsUpscaler(context, noSteamProfile, 6)

        assertEquals(6, SessionPrefs.screenEffectsUpscaler(context, steamProfile))
        assertEquals(6, SessionPrefs.screenEffectsUpscaler(context, noSteamProfile))
        assertEquals(listOf("3005150240"), storedOverrides().keys().asSequence().toList())

        storeOverrides(JSONObject().put(steamId, 2).put("3005150240", 6).put("413150", 7))
        SessionPrefs.clearGameUpscaler(context, steamId)

        assertFalse(SessionPrefs.hasScreenEffectsUpscalerOverride(context, noSteamProfile))
        assertFalse(SessionPrefs.hasScreenEffectsUpscalerOverride(context, steamProfile))
        assertEquals(3, SessionPrefs.screenEffectsUpscaler(context, noSteamProfile))
        assertEquals(7, SessionPrefs.screenEffectsUpscaler(context, "game:413150"))

        storeOverrides(JSONObject().put(steamId, 2))
        SessionPrefs.deleteScreenEffectsProfile(context, noSteamProfile)
        assertEquals(3, SessionPrefs.screenEffectsUpscaler(context, steamProfile))
    }

    @Test fun aLegacyFilterSavedUnderTheSteamIdAppliesWithoutSteamAndResets() {
        val profiles = JSONObject().put("game:$steamId", JSONObject().put("upscaler", 6))
        context.getSharedPreferences("session", Context.MODE_PRIVATE).edit()
            .putString("screenEffects.profiles", profiles.toString()).commit()

        assertEquals(6, SessionPrefs.screenEffectsUpscaler(context, noSteamProfile))

        SessionPrefs.clearGameUpscaler(context, NoSteamLaunch.scope(addedGame)!!)

        assertFalse(SessionPrefs.hasScreenEffectsUpscalerOverride(context, steamProfile))
        assertEquals(SessionPrefs.upscaler(context), SessionPrefs.screenEffectsUpscaler(context, steamProfile))
    }

    @Test fun aFilterSetUnderEitherIdOutranksALegacyFilterUnderTheOther() {
        // A game's legacy per-profile filter predates the per-game overrides, which replaced it for game profiles,
        // so an override under either id is the newer choice.
        SessionPrefs.setUpscaler(context, 3)
        val legacyWithoutSteam = JSONObject().put(noSteamProfile!!, JSONObject().put("upscaler", 6))
        context.getSharedPreferences("session", Context.MODE_PRIVATE).edit()
            .putString("screenEffects.profiles", legacyWithoutSteam.toString()).commit()
        storeOverrides(JSONObject().put(steamId, 2))

        assertEquals(2, SessionPrefs.screenEffectsUpscaler(context, noSteamProfile))
        assertEquals(2, SessionPrefs.screenEffectsUpscaler(context, steamProfile))

        val legacyWithSteam = JSONObject().put(steamProfile!!, JSONObject().put("upscaler", 6))
        context.getSharedPreferences("session", Context.MODE_PRIVATE).edit()
            .putString("screenEffects.profiles", legacyWithSteam.toString()).commit()
        storeOverrides(JSONObject().put(NoSteamLaunch.scope(addedGame)!!, 8))

        assertEquals(8, SessionPrefs.screenEffectsUpscaler(context, noSteamProfile))
        assertEquals(8, SessionPrefs.screenEffectsUpscaler(context, steamProfile))
    }

    @Test fun theEpicLaunchersTwoIdsShareOneOverride() {
        SessionPrefs.setUpscaler(context, 4)
        storeOverrides(JSONObject().put(EpicClient.gameId(EpicClient.shortcutAppId), 7))

        assertEquals(7, SessionPrefs.screenEffectsUpscaler(context, "game:${EpicClient.shortcutAppId}"))
    }

    @Test fun onlyAShortcutsTwoIdsAreTakenForOneAnother() {
        SessionPrefs.setUpscaler(context, 4)
        val unrelated = mapOf(
            "413150" to ((413150L shl 32) or 0x02000000L).toString(),
            ((413150L shl 32) or 0x02000000L).toString() to "413150",
            ((3005150240L shl 32) or 0x02000001L).toULong().toString() to "3005150240",
            "3005150240" to ((3005150240L shl 32) or 0x02000001L).toULong().toString(),
            "03005150240" to steamId,
            "0" to "33554432",
        )
        for ((stored, read) in unrelated) {
            storeOverrides(JSONObject().put(stored, 7))
            assertEquals("$stored must not apply to $read", 4, SessionPrefs.screenEffectsUpscaler(context, "game:$read"))
            assertFalse(SessionPrefs.hasGameUpscalerOverride(context, read))
        }
    }
}
