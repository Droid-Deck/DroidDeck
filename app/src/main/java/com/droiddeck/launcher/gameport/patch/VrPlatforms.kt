// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/model/src/main/kotlin/app/gameport/core/model/vr/VrPlatform.kt (the parts the patches use)
// and core/model/.../GameSettings.kt (RenamedPackages).
package com.droiddeck.launcher.gameport.patch

/** The headset families the patches know, by the id a device profile reports. */
object VrPlatforms {
    const val META = "meta"
    const val PICO = "pico"
    const val OPENXR = "openxr"

    /** Vendors first, so a Quest is reported as a Quest and not as a generic OpenXR device. */
    val ids: List<String> = listOf(META, PICO, OPENXR)

    private val categories = mapOf(
        META to listOf("com.oculus.intent.category.VR"),
        PICO to listOf("com.yvr.intent.category.VR"),
        OPENXR to listOf("org.khronos.openxr.intent.category.IMMERSIVE_HMD"),
    )

    /** Categories a patched game gets so it starts as a VR app on any supported headset, not only the one it was patched on. */
    val allImmersiveLauncherCategories: List<String> = ids.flatMap { categories.getValue(it) }.distinct()

    /** True when [platformId]'s system keeps its own store's package names tied to the signature it signed them with and refuses a re-signed game. */
    fun refusesReSignedGames(platformId: String?): Boolean = platformId == PICO

    /**
     * True when, on the version [osVersion] of the system of [platformId] (Horizon OS's `ro.hzos.build.display_name` on a Quest), a game can be given GamePort's name and logo so
     * that the system no longer takes it for a game of its store and blocks it.
     */
    fun storeDisguise(platformId: String?, osVersion: String?): Boolean = when (platformId) {
        PICO -> true
        META -> {
            val parts = osVersion?.trim()?.split('.')
            val major = parts?.getOrNull(0)?.toIntOrNull()
            val minor = parts?.getOrNull(1)?.toIntOrNull()
            major != null && minor != null && (major > 2 || (major == 2 && minor >= 10))
        }
        else -> false
    }
}

/** The name a game takes when it is installed under one of GamePort's own instead of the one its APK declares: unique, stable, and never one a store could know. */
object RenamedPackages {
    fun nameFor(appId: Int): String = "$PREFIX$appId"

    // A part of a package name cannot begin with a digit, so the app id follows a letter.
    private const val PREFIX = "com.gameport.g"
}
