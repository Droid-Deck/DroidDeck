package com.droiddeck.launcher.input

object PhonePointer {
    fun shown(drawerOpen: Boolean, glassesOutput: Boolean, mouseAttached: Boolean, otherPanelOpen: Boolean): Boolean =
        drawerOpen || otherPanelOpen || (glassesOutput && !mouseAttached)
}
