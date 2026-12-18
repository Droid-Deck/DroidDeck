package com.droiddeck.launcher.session

internal object SessionVisibilityPolicy {
    fun shouldCloseSecondScreenOnStop(
        screenOff: Boolean,
        dockedDrawerOpen: Boolean,
        drawerPickerOpen: Boolean,
    ): Boolean = !screenOff && !(dockedDrawerOpen && drawerPickerOpen)

    fun isHidden(
        activityStarted: Boolean,
        defaultDisplayOn: Boolean,
        activityOnDefaultDisplay: Boolean,
        activityDisplayOn: Boolean,
        xrActivityVisible: Boolean = false,
    ): Boolean = !sessionHasVisibleSurface(
        panelVisible = activityStarted,
        screenOn = if (activityOnDefaultDisplay) defaultDisplayOn else activityDisplayOn,
        xrVisible = xrActivityVisible,
    )
}
