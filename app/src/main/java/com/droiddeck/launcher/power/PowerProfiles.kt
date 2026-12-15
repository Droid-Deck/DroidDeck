package com.droiddeck.launcher.power

/** What Power is managing for this second of the session. */
internal enum class PowerScene { GAME, MENUS, SLEEP, NONE }

/**
 * Picks the profile for the moment. Sleep wins while the screen is off, since nothing is being played; otherwise a game
 * with Power on gets its own settings, and the Steam menus between games get a large underclock when asked for.
 */
internal object PowerProfiles {
    private const val MENUS_BUDGET = 55

    val MENUS = PowerConfig(enabled = true, mode = PowerMode.CUSTOM, budget = MENUS_BUDGET)

    /**
     * The lowest step everywhere. The fan is not part of it: AYN and Retroid firmware stops the fan shortly after the
     * screen goes off, and any fan write starts it again (thanks to PULSE's author for pointing this out).
     */
    val SLEEP = PowerConfig(enabled = true, mode = PowerMode.CUSTOM, budget = 0)

    fun scene(screenOn: Boolean, sleepOn: Boolean, game: String?, steamSession: Boolean, menusOn: Boolean, gameConfig: PowerConfig): PowerScene =
        when {
            !screenOn && sleepOn -> PowerScene.SLEEP
            game != null && gameConfig.enabled -> PowerScene.GAME
            game == null && steamSession && menusOn -> PowerScene.MENUS
            else -> PowerScene.NONE
        }
}
