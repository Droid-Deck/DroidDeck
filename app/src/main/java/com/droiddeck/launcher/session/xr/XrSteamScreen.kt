package com.droiddeck.launcher.session.xr

/** Whether the guest's focus report shows Steam's own screen, with no game holding a window. */
internal object XrSteamScreen {
    /** Steam's own UI and SteamVR, which have windows of their own but are not games. */
    private val STEAM_APPS = setOf(769L, 250820L)

    /** A report with neither field, as the guest writes when it could not collect focus, says nothing. */
    fun shown(focusedApp: Long?, focusableApps: List<Long>?): Boolean {
        if (focusedApp == null && focusableApps == null) return false
        return (listOfNotNull(focusedApp) + focusableApps.orEmpty()).all { it <= 0 || it in STEAM_APPS }
    }
}
