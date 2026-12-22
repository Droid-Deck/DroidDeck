package com.droiddeck.launcher.core

import com.droiddeck.launcher.session.NoSteamLaunch
import com.droiddeck.launcher.session.SessionDisplay
import com.droiddeck.launcher.session.SessionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GameResolutionTest {
    @Test
    fun choicesRoundTripThroughTheStoredValue() {
        for (choice in listOf(GameResolution.Fixed(1280, 720), GameResolution.Scaled(1.5f), GameResolution.Scaled(2f))) {
            assertEquals(choice, GameResolution.parse(GameResolution.format(choice)))
        }
        assertEquals("1280x720", GameResolution.format(GameResolution.Fixed(1280, 720)))
        assertEquals("/1.5", GameResolution.format(GameResolution.Scaled(1.5f)))
    }

    @Test
    fun invalidValuesAreIgnored() {
        for (value in listOf(null, "", "abc", "100x100", "1280", "1280x720x2", "/1", "/0.5", "/9")) {
            assertNull(value, GameResolution.parse(value))
        }
    }

    @Test
    fun aScaleDividesTheOutputToEvenSides() {
        assertEquals(1706 to 1066, GameResolution.resolve(GameResolution.Scaled(1.5f), 2560 to 1600))
        assertEquals(1280 to 800, GameResolution.resolve(GameResolution.Scaled(2f), 2560 to 1600))
        assertEquals(1280 to 720, GameResolution.resolve(GameResolution.Fixed(1280, 720), 2560 to 1600))
    }

    @Test
    fun aScaleBelowTheMinimumGrowsBothSidesAndKeepsTheShape() {
        assertEquals(320 to 426, GameResolution.resolve(GameResolution.Scaled(2f), 480 to 640))
        assertEquals(320 to 568, GameResolution.resolve(GameResolution.Scaled(3f), 540 to 960))
        assertEquals(426 to 240, GameResolution.resolve(GameResolution.Scaled(3f), 960 to 540))
        assertEquals(320 to 240, GameResolution.resolve(GameResolution.Scaled(2f), 640 to 480))
        for (scale in listOf(1.5f, 2f, 3f, 8f)) {
            val (w, h) = GameResolution.resolve(GameResolution.Scaled(scale), 480 to 640)
            assertTrue("$scale gave ${w}x$h", h > w)
            assertTrue("$scale gave ${w}x$h", GameResolution.valid(w, h))
        }
        assertEquals(GameResolution.MIN_WIDTH to GameResolution.MIN_HEIGHT, GameResolution.resolve(GameResolution.Scaled(2f), 0 to 0))
    }

    @Test
    fun aspectRatiosAreNamed() {
        assertEquals("16:9", GameResolution.aspectLabel(1920, 1080))
        assertEquals("16:10", GameResolution.aspectLabel(2560, 1600))
        assertEquals("4:3", GameResolution.aspectLabel(1024, 768))
        assertEquals("21:9", GameResolution.aspectLabel(2560, 1080))
        assertEquals("20:9", GameResolution.aspectLabel(2400, 1080))
    }

    @Test
    fun presetsLargerThanThePanelAreLeftOut() {
        val wide = GameResolution.aspects.first { it.label == "16:9" }
        assertEquals(listOf(960 to 540, 1280 to 720, 1600 to 900, 1920 to 1080),
            GameResolution.sizesFor(wide, 1920 to 1200).map { it.width to it.height })
    }

    @Test
    fun theSessionFindsTheResolutionOfTheGameItStarts() {
        val config = GameEnvironment.withGameResolution(GameEnvironment.Config(), "570", GameResolution.Fixed(1280, 800))
        val scope = NoSteamLaunch.scopeOf(NoSteamLaunch.PROTON_RUN, listOf("--app", "570"))
        assertEquals("570", scope)
        assertEquals(1280 to 800, NoSteamLaunch.resolution(config, scope, 2560 to 1600))
        assertNull(NoSteamLaunch.resolution(config, "440", 2560 to 1600))
        assertEquals("123", NoSteamLaunch.scopeOf(NoSteamLaunch.BATTLENET, listOf("launch", "WTCG")) { if (it == "WTCG") "123" else null })
        assertEquals(com.droiddeck.launcher.runtime.BattleNet.APP_ID.toString(),
            NoSteamLaunch.scopeOf(NoSteamLaunch.BATTLENET, listOf("launch", "Pro")))
        assertNull(GameEnvironment.withGameResolution(config, "570", null).games["570"])
    }

    @Test
    fun aScaledGameDividesTheSizeTheSessionScaledItsOutputFrom() {
        val config = GameEnvironment.withGameResolution(GameEnvironment.Config(), "570", GameResolution.Scaled(2f))
        val fold = SessionDisplay.followOutput(2184, 1968, scale = 2f)!!
        assertEquals(1092 to 984, fold.size)
        assertEquals(1092 to 984, NoSteamLaunch.resolution(config, "570", fold.unscaled))
        assertEquals(984 to 1092, NoSteamLaunch.resolution(config, "570", SessionDisplay.followOutput(1968, 2184, scale = 2f)!!.unscaled))
        assertEquals(1092 to 984, NoSteamLaunch.resolution(config, "570", SessionDisplay.resolveOutput(2184 to 1968, "follow/2").unscaled))
        assertEquals(1092 to 984, NoSteamLaunch.resolution(config, "570", 2184 to 1968))
    }

    @Test
    fun aScaledGameUsesTheExactSizeBeforeARoundedFollowScale() {
        val config = GameEnvironment.withGameResolution(GameEnvironment.Config(), "570", GameResolution.Scaled(2f))
        val window = SessionDisplay.followOutput(2048, 1440, scale = 3f)!!
        assertEquals(682 to 480, window.size)
        assertEquals(1024 to 720, NoSteamLaunch.resolution(config, "570", window.unscaled))
        val screen = SessionDisplay.resolveOutput(1440 to 2048, "follow/3")
        assertEquals(682 to 480, screen.size)
        assertEquals(1024 to 720, NoSteamLaunch.resolution(config, "570", screen.unscaled))
    }

    @Test
    fun aScaledGameKeepsTheShapeOfAnOutputThatDiffersFromThePanel() {
        val config = GameEnvironment.withGameResolution(GameEnvironment.Config(), "570", GameResolution.Scaled(2f))
        assertEquals(960 to 540, NoSteamLaunch.resolution(config, "570", SessionDisplay.resolveOutput(1920 to 1080, "follow/2").unscaled))
        assertEquals(1092 to 614, NoSteamLaunch.resolution(config, "570",
            SessionDisplay.followOutput(2184, 1228, controlsBelow = true, scale = 2f)!!.unscaled))
        assertEquals(640 to 360, NoSteamLaunch.resolution(config, "570", SessionDisplay.resolveOutput(2184 to 1968, "1280x720").unscaled))
    }

    @Test
    fun theSessionOutputKeepsTheSizeItWasScaledFromWhenTheScaleChanges() {
        val config = GameEnvironment.withGameResolution(GameEnvironment.Config(), "570", GameResolution.Scaled(2f))
        val previousOutput = SessionState.output
        val previousScale = SessionState.followScale
        try {
            SessionState.output = SessionDisplay.followOutput(2184, 1968, scale = 2f)!!
            val captured = SessionState.output
            SessionState.followScale = 3f
            assertEquals(1092 to 984, NoSteamLaunch.resolution(config, "570", captured.unscaled))
            SessionState.outputSize = 1280 to 720
            assertEquals(SessionDisplay.Output(1280 to 720, 1280 to 720), SessionState.output)
        } finally {
            SessionState.output = previousOutput
            SessionState.followScale = previousScale
        }
    }

    @Test
    fun fixedGameSizesAndGamesWithoutAChoiceIgnoreTheOutput() {
        val config = GameEnvironment.withGameResolution(GameEnvironment.Config(), "570", GameResolution.Fixed(1280, 720))
        assertEquals(1280 to 720, NoSteamLaunch.resolution(config, "570", 2184 to 1968))
        assertNull(NoSteamLaunch.resolution(config, "440", 2184 to 1968))
    }
}
