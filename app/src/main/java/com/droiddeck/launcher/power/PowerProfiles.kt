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

    /** The lowest step everywhere, and the device's own quiet fan profile where there is a fan. */
    fun sleep(fan: Boolean) = PowerConfig(
        enabled = true, mode = PowerMode.CUSTOM, budget = 0, fan = if (fan) FanMode.QUIET else FanMode.STOCK,
    )

    fun scene(screenOn: Boolean, sleepOn: Boolean, game: String?, steamSession: Boolean, menusOn: Boolean, gameConfig: PowerConfig): PowerScene =
        when {
            !screenOn && sleepOn -> PowerScene.SLEEP
            game != null && gameConfig.enabled -> PowerScene.GAME
            game == null && steamSession && menusOn -> PowerScene.MENUS
            else -> PowerScene.NONE
        }
}
