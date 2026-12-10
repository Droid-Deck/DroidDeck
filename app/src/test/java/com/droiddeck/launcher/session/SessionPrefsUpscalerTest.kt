package com.droiddeck.launcher.session

import android.content.Context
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
}
