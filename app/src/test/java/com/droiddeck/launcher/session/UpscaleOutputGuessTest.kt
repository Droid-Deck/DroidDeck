package com.droiddeck.launcher.session

import com.droiddeck.launcher.core.GameEnvironment
import com.droiddeck.launcher.core.GameResolution
import org.junit.Assert.assertEquals
import org.junit.Test

class UpscaleOutputGuessTest {
    private val followed = SessionDisplay.resolveOutput(2184 to 1968, "follow/2")

    private fun config(noSteam: Boolean, choice: GameResolution.Choice?, scope: String = "570"): GameEnvironment.Config {
        val withNoSteam = GameEnvironment.withGameNoSteam(GameEnvironment.Config(), scope, noSteam)
        return GameEnvironment.withGameResolution(withNoSteam, scope, choice)
    }

    @Test fun battleNetGuessesTheSizeItLaunchesAtWithoutTheNoSteamSwitch() {
        val scope = com.droiddeck.launcher.runtime.BattleNet.APP_ID.toString()
        val fixed = SessionDisplay.resolveOutput(1920 to 1080, "1280x720")
        assertEquals(640 to 360, UpscaleComponent.gameOutputGuess(config(false, GameResolution.Scaled(2f), scope), scope, fixed))
        assertEquals(1280 to 720, UpscaleComponent.gameOutputGuess(config(false, null, scope), scope, fixed))
    }

    @Test fun aScaledNoSteamGameGuessesTheSizeItLaunchesAt() {
        assertEquals(1092 to 984, followed.size)
        assertEquals(1092 to 984, UpscaleComponent.gameOutputGuess(config(true, GameResolution.Scaled(2f)), "570", followed))
        val window = SessionDisplay.followOutput(2048, 1440, scale = 3f)!!
        assertEquals(1024 to 720, UpscaleComponent.gameOutputGuess(config(true, GameResolution.Scaled(2f)), "570", window))
    }

    @Test fun otherGamesKeepTheSessionOutput() {
        assertEquals(1092 to 984, UpscaleComponent.gameOutputGuess(config(false, GameResolution.Scaled(2f)), "570", followed))
        assertEquals(1092 to 984, UpscaleComponent.gameOutputGuess(config(true, null), "570", followed))
        assertEquals(1092 to 984, UpscaleComponent.gameOutputGuess(null, "570", followed))
        assertEquals(1092 to 984, UpscaleComponent.gameOutputGuess(config(true, GameResolution.Scaled(2f)), "440", followed))
        assertEquals(1280 to 720, UpscaleComponent.gameOutputGuess(config(true, GameResolution.Fixed(1280, 720)), "570", followed))
    }
}
