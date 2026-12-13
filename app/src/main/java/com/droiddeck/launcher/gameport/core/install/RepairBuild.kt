package com.droiddeck.launcher.gameport.core.install

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/install/RepairBuild.kt

/**
 * Whether the build a repair downloaded is the one already installed. A repair keeps the APK on the device and only places the expansion files again, which is only
 * right for the same build: the depot may have moved on since, and files of a newer build under an older APK leave the game waiting for files it does not find.
 * The version name is what tells builds apart (the patch raises the version code, never the name, and keeps a code no lower than the installed one, so the codes
 * of two builds can be equal). When either name cannot be read, the repair goes on as before.
 */
internal object RepairBuild {
    fun isSame(installedName: String?, downloadedName: String?): Boolean =
        installedName.isNullOrBlank() || downloadedName.isNullOrBlank() || installedName == downloadedName
}
