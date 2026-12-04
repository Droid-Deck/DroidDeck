package com.droiddeck.launcher.session.xr

/** Whether the guest's focus report shows Steam's own screen, with no game holding a window. */
internal object XrSteamScreen {
    /** Steam's own UI and SteamVR, which have windows of their own but are not games. */
    private val STEAM_APPS = setOf(769L, 250820L)

    /**
     * Gamescope lists Steam itself while its screen is up, so a report naming no app at all, as the guest
     * writes when it could not collect focus or gamescope has not published it, says nothing.
     */
    fun shown(focusedApp: Long?, focusableApps: List<Long>?): Boolean {
        val apps = (listOfNotNull(focusedApp) + focusableApps.orEmpty()).filter { it > 0 }
        return apps.isNotEmpty() && apps.all { it in STEAM_APPS }
    }
}
