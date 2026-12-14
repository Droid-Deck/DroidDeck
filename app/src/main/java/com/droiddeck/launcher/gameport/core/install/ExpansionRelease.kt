package com.droiddeck.launcher.gameport.core.install

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/install/ExpansionRelease.kt

/**
 * The build an Unreal game's expansion files belong to. A build of such a game ships a `ReleaseInfo.txt` beside its expansion files, with the version of the project
 * (`{"project_version": "1.0.3.164050", ...}`): the same text the APK of that build gives as its version name. When it differs from the version name of the installed APK, the files and the APK are
 * of two builds (see [RepairBuild]), and the game waits for files it does not find.
 */
internal object ExpansionRelease {
    private val PROJECT_VERSION = Regex("\"project_version\"\\s*:\\s*\"([^\"]+)\"")

    /** The version the file names, or null when it names none. */
    fun projectVersion(releaseInfo: String): String? = PROJECT_VERSION.find(releaseInfo)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }

    /** Whether the installed APK is of another build than its files: both names are known and they differ. */
    fun apkBehindFiles(installedName: String?, releaseInfo: String?): Boolean {
        val files = releaseInfo?.let(::projectVersion) ?: return false
        return !RepairBuild.isSame(installedName, files)
    }
}
