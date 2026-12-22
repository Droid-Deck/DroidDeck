package com.droiddeck.launcher.session

import android.app.ActivityManager
import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class SessionScalingPrefsTest {
    @Test fun legacyAutomaticResolutionsRemainRotatablePresets() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("session", Context.MODE_PRIVATE)
        prefs.edit().putString("shape", SessionPrefs.SHAPE_AUTO).putInt("resolutionCap.steam", 900).commit()
        assertEquals("900p", SessionPrefs.resolutionChoice(context, "steam", 1920 to 1080))
        val desktop = SessionPrefs.resolutionChoice(context, "lxqt", 1920 to 1080)
        assertEquals("720p", desktop)
        assertEquals(720 to 1280, SessionDisplay.resolveChoice(1920 to 1080, desktop, portrait = true))
    }

    @Before fun clearSettings() {
        RuntimeEnvironment.getApplication().getSharedPreferences("session", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test fun explicitLegacyAspectAndCapKeepTheirSizeUntilAResolutionIsPicked() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("session", Context.MODE_PRIVATE)
        prefs.edit().putString("shape", SessionPrefs.SHAPE_EXACT).putInt("resolutionCap.steam", 900).commit()
        assertEquals("1200x900", SessionPrefs.resolutionChoice(context, "steam", 1440 to 1080))
        SessionPrefs.setResolutionChoice(context, "steam", "1600x900")
        prefs.edit().putString("shape", SessionPrefs.SHAPE_WIDE).commit()
        assertEquals("1600x900", SessionPrefs.resolutionChoice(context, "steam", 1440 to 1080))
        assertTrue(SessionPrefs.resolutionChosen(context, "steam"))
    }

    @Test fun matchScreenOverridesLegacyCustomAndAspectWithoutAffectingTheOtherMode() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("session", Context.MODE_PRIVATE)
        prefs.edit().putString("shape", SessionPrefs.SHAPE_WIDE).putString("customRes.steam", "1024x768")
            .putString("customRes.lxqt", "800x600").commit()
        assertEquals("1024x768", SessionPrefs.resolutionChoice(context, "steam", 1440 to 1080))
        SessionPrefs.setResolutionChoice(context, "steam", SessionDisplay.MATCH_SCREEN)
        val choice = SessionPrefs.resolutionChoice(context, "steam", 1440 to 1080)
        assertEquals(1440 to 1080, SessionDisplay.resolveChoice(1440 to 1080, choice))
        assertEquals("800x600", SessionPrefs.resolutionChoice(context, "lxqt", 1440 to 1080))
    }

    @Test fun userAppsTakeTheDesktopResolutionOnceItIsChosen() {
        val context = RuntimeEnvironment.getApplication()
        val script = com.droiddeck.launcher.runtime.UserApps.SCRIPT_LAUNCHER
        val defaultMode = SessionPrefs.displayMode(context, "run", script)
        assertEquals("steam", defaultMode)
        assertEquals("720p", SessionPrefs.resolutionChoice(context, defaultMode, 1920 to 1080, nativeSteamDefault = false))
        SessionPrefs.setResolutionChoice(context, "lxqt", SessionDisplay.MATCH_SCREEN)
        assertEquals("lxqt", SessionPrefs.displayMode(context, "run", script))
        assertEquals("lxqt", SessionPrefs.displayMode(context, "run", com.droiddeck.launcher.runtime.AppImageManager.LAUNCHER))
        val choice = SessionPrefs.resolutionChoice(context, SessionPrefs.displayMode(context, "run", script), 1240 to 1080)
        assertEquals(1240 to 1080, SessionDisplay.resolveChoice(1240 to 1080, choice))
        assertEquals("steam", SessionPrefs.displayMode(context, "run", "/usr/bin/retroarch"))
        assertEquals("steam", SessionPrefs.displayMode(context, "steam", script))
    }

    @Test fun freshSteamUsesThePanelAndCustomSizesAreNormalized() {
        val context = RuntimeEnvironment.getApplication()
        val panel = 2400 to 1080
        val choice = SessionPrefs.resolutionChoice(context, "steam", panel)
        assertEquals(SessionDisplay.MATCH_SCREEN, choice)
        assertEquals(panel, SessionDisplay.resolveChoice(panel, choice))
        SessionPrefs.setResolutionChoice(context, "steam", "900p")
        assertEquals("900p", SessionPrefs.resolutionChoice(context, "steam", 2400 to 1080))
        SessionPrefs.setResolutionChoice(context, "steam", "1025×769")
        assertEquals("1024x768", SessionPrefs.resolutionChoice(context, "steam", 2400 to 1080))
    }

    @Test fun picturePositionDefaultsToTopInPortraitAndCenterInLandscape() {
        val ctx = RuntimeEnvironment.getApplication()
        assertEquals("top", SessionPrefs.picturePosition(ctx, portrait = true))
        assertEquals("center", SessionPrefs.picturePosition(ctx, portrait = false))
    }

    @Test fun eachOrientationKeepsItsOwnPicturePosition() {
        val ctx = RuntimeEnvironment.getApplication()
        SessionPrefs.setPicturePosition(ctx, portrait = true, position = "bottom")
        assertEquals("center", SessionPrefs.picturePosition(ctx, portrait = false))
        SessionPrefs.setPicturePosition(ctx, portrait = false, position = "right")
        assertEquals("bottom", SessionPrefs.picturePosition(ctx, portrait = true))
        assertEquals("right", SessionPrefs.picturePosition(ctx, portrait = false))
    }

    @Test fun legacyPicturePositionIsPreservedUntilEachOrientationIsChanged() {
        val ctx = RuntimeEnvironment.getApplication()
        ctx.getSharedPreferences("session", Context.MODE_PRIVATE).edit().putString("picturePosition", "left").commit()
        assertEquals("left", SessionPrefs.picturePosition(ctx, portrait = true))
        assertEquals("left", SessionPrefs.picturePosition(ctx, portrait = false))
        SessionPrefs.setPicturePosition(ctx, portrait = true, position = "top")
        assertEquals("top", SessionPrefs.picturePosition(ctx, portrait = true))
        assertEquals("left", SessionPrefs.picturePosition(ctx, portrait = false))
        assertTrue(SettingsReset.isSessionSetting("picturePosition.portrait"))
        assertTrue(SettingsReset.isSessionSetting("picturePosition.landscape"))
    }

    @Test fun legacySavedFiltersStillResolveToAVisibleEquivalentChoice() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("session", Context.MODE_PRIVATE)
        prefs.edit().putInt("upscaler", 1).putInt("upscaleSharpness", 65).commit()
        assertEquals(0, SessionPrefs.upscaler(context))
        prefs.edit().putInt("upscaler", 5).commit()
        assertEquals(4, SessionPrefs.upscaler(context))
        assertEquals(65, SessionPrefs.upscaleSharpness(context))
        SessionPrefs.setUpscaler(context, 5)
        assertEquals(4, prefs.getInt("upscaler", -1))
        SessionPrefs.setUpscaler(context, 1)
        assertEquals(0, prefs.getInt("upscaler", -1))
    }

    @Test fun upscaleFrameGenOrderPersistsClampsAndResets() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("session", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        assertEquals(SessionPrefs.UPSCALE_ORDER_AUTO, SessionPrefs.upscaleFrameGenOrder(context))
        SessionPrefs.setUpscaleFrameGenOrder(context, SessionPrefs.UPSCALE_ORDER_BEFORE_FRAMEGEN)
        assertEquals(SessionPrefs.UPSCALE_ORDER_BEFORE_FRAMEGEN, SessionPrefs.upscaleFrameGenOrder(context))
        SessionPrefs.setUpscaleFrameGenOrder(context, SessionPrefs.UPSCALE_ORDER_AFTER_FRAMEGEN)
        assertEquals(SessionPrefs.UPSCALE_ORDER_AFTER_FRAMEGEN, SessionPrefs.upscaleFrameGenOrder(context))
        SessionPrefs.setUpscaleFrameGenOrder(context, 99)
        assertEquals(SessionPrefs.UPSCALE_ORDER_AFTER_FRAMEGEN, SessionPrefs.upscaleFrameGenOrder(context))
        SessionPrefs.setUpscaleFrameGenOrder(context, -5)
        assertEquals(SessionPrefs.UPSCALE_ORDER_AUTO, SessionPrefs.upscaleFrameGenOrder(context))
        assertTrue(SettingsReset.isSessionSetting("upscaleFrameGenOrder"))
    }

    private fun fpsContext(): Context = RuntimeEnvironment.getApplication().also {
        it.getSharedPreferences("session", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test fun aFrameLimitStaysWithTheGameOrDesktopItWasSetIn() {
        val ctx = fpsContext()
        val game = SessionPrefs.fpsLimitKey(SessionService.MODE_RUN, "123")
        val desktop = SessionPrefs.fpsLimitKey(SessionService.MODE_DESKTOP, null)
        SessionPrefs.saveFpsLimit(ctx, game, 45)
        SessionPrefs.saveFpsLimit(ctx, desktop, 30)
        assertEquals(45, SessionPrefs.savedFpsLimit(ctx, game))
        assertEquals(30, SessionPrefs.savedFpsLimit(ctx, desktop))
        assertEquals(0, SessionPrefs.savedFpsLimit(ctx, SessionPrefs.fpsLimitKey(SessionService.MODE_RUN, "456")))
        assertEquals(null, SessionPrefs.fpsLimitKey(SessionService.MODE_STEAM, "123"))
        assertEquals(null, SessionPrefs.fpsLimitKey(SessionService.MODE_RUN, "not-a-game"))
        SessionPrefs.saveFpsLimit(ctx, game, 0)
        assertEquals(0, SessionPrefs.savedFpsLimit(ctx, game))
    }

    @Test fun steamDefaultResolutionAdaptsToLiveAvailableMemoryAndCapsAbove1080p() {
        val fhdPanel = 2340 to 1080
        val qhdPanel = 3120 to 1440

        assertEquals(SessionDisplay.DEFAULT_RESOLUTION, SessionPrefs.steamDefaultResolution(fhdPanel, 3L shl 30))
        assertEquals(SessionDisplay.DEFAULT_RESOLUTION, SessionPrefs.steamDefaultResolution(qhdPanel, SessionPrefs.LOW_AVAIL_RAM_BYTES))
        assertEquals(SessionDisplay.MATCH_SCREEN, SessionPrefs.steamDefaultResolution(fhdPanel, SessionPrefs.LOW_AVAIL_RAM_BYTES + 1L))
        assertEquals("1080p", SessionPrefs.steamDefaultResolution(qhdPanel, 6L shl 30))
        assertEquals("1080p", SessionPrefs.steamDefaultResolution(qhdPanel, 0L))
        assertEquals(SessionDisplay.MATCH_SCREEN, SessionPrefs.steamDefaultResolution(fhdPanel, 0L))

        val context = RuntimeEnvironment.getApplication()
        val am = context.getSystemService(ActivityManager::class.java)!!
        SessionState.running = false
        SessionState.launchAvailRamBytes = 0L
        try {
            Shadows.shadowOf(am).setMemoryInfo(ActivityManager.MemoryInfo().apply { availMem = 3L shl 30; totalMem = 12_000L shl 20 })
            assertEquals(SessionDisplay.DEFAULT_RESOLUTION, SessionPrefs.resolutionChoice(context, "steam", qhdPanel))
            assertEquals(SessionDisplay.DEFAULT_RESOLUTION, SessionPrefs.resolutionChoice(context, "steam", qhdPanel, portrait = true))

            SessionPrefs.setResolutionChoice(context, "steam", SessionDisplay.MATCH_SCREEN)
            assertEquals(SessionDisplay.MATCH_SCREEN, SessionPrefs.resolutionChoice(context, "steam", qhdPanel))

            context.getSharedPreferences("session", Context.MODE_PRIVATE).edit().clear().commit()
            Shadows.shadowOf(am).setMemoryInfo(ActivityManager.MemoryInfo().apply { availMem = 6L shl 30; totalMem = 12_000L shl 20 })
            assertEquals("1080p", SessionPrefs.resolutionChoice(context, "steam", qhdPanel))
            assertEquals("1080p", SessionPrefs.resolutionChoice(context, "steam", qhdPanel, portrait = true))
            assertEquals(SessionDisplay.MATCH_SCREEN, SessionPrefs.resolutionChoice(context, "steam", fhdPanel))

            SessionState.launchAvailRamBytes = 6L shl 30
            SessionState.running = false
            Shadows.shadowOf(am).setMemoryInfo(ActivityManager.MemoryInfo().apply { availMem = 1L shl 30; totalMem = 12_000L shl 20 })
            assertEquals("1080p", SessionPrefs.resolutionChoice(context, "steam", qhdPanel))
            assertEquals(SessionDisplay.MATCH_SCREEN, SessionPrefs.resolutionChoice(context, "steam", fhdPanel))

            SessionState.running = true
            assertEquals("1080p", SessionPrefs.resolutionChoice(context, "steam", qhdPanel))
            assertEquals(SessionDisplay.MATCH_SCREEN, SessionPrefs.resolutionChoice(context, "steam", fhdPanel))

            SessionState.running = false
            SessionState.launchAvailRamBytes = 0L
            assertEquals(SessionDisplay.DEFAULT_RESOLUTION, SessionPrefs.resolutionChoice(context, "steam", qhdPanel))
        } finally {
            SessionState.running = false
            SessionState.launchAvailRamBytes = 0L
        }
    }
}
