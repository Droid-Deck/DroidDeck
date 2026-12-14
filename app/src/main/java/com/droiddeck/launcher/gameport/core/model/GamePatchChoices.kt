package com.droiddeck.launcher.gameport.core.model

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/model/GameSettings.kt

/** Whether a game declares that it uses the headset's passthrough: by itself for the games known to need it, always, or never. */
enum class PassthroughMode { AUTO, ON, OFF }

/**
 * Whether a game is installed under a package name of GamePort's own instead of the one its APK declares: automatic installs it that way on the headsets whose
 * store refuses a re-signed game ([VrPlatform.refusesReSignedGames]), always does it everywhere, never keeps the game's own name.
 */
enum class PackageNameMode { AUTO, ON, OFF }

/**
 * The name a game takes when it is not installed under the one its APK declares.
 *
 * A headset can keep its own store's package names associated with the signature it signed them with, and refuse a game that carries another one: a Pico asks
 * its servers about every third-party application it sees, with the package name and the signature of the installed APK, and force-stops the ones whose
 * signature is not the one registered for that name. A game sold on the Pico Store and re-signed by GamePort therefore never starts, whatever it does itself.
 * Under a name nobody knows there is nothing to compare, and the check has nothing to say.
 *
 * The name is built from the app id alone, so it is the same at every install and every patch: a game patched again keeps its folder, its expansion files and
 * its saves.
 */
object RenamedPackages {
    /** The name a game is installed under: unique, stable, and never one a store could know. */
    fun nameFor(appId: Int): String = "$PREFIX$appId"

    /** The name [appId] must be installed under, or null to keep the one its APK declares. */
    fun chosen(mode: PackageNameMode, appId: Int, refusesReSigned: Boolean): String? = when (mode) {
        PackageNameMode.ON -> nameFor(appId)
        PackageNameMode.OFF -> null
        PackageNameMode.AUTO -> if (refusesReSigned) nameFor(appId) else null
    }

    /** True for a name GamePort gave a game: an app that knows games by their package name (Quest Games Optimizer) does not know it. */
    fun isOurs(packageName: String): Boolean = packageName.startsWith(PREFIX)

    // A part of a package name cannot begin with a digit, so the app id follows a letter.
    private const val PREFIX = "com.gameport.g"
}

/**
 * The games whose VR build leaves out the declaration that lets the headset show the real world behind them, though they have a setting for it (Cubism, since an
 * update of the game). Steam does not say which games use the passthrough, and nothing the game does at run time tells it apart, so this is a list kept by hand: the
 * developer adds a game to it in the relay's console as players report one whose passthrough does not work, and the app reads it ([GameDefaultsList.passthrough], passed
 * here as [told]). GamePort's relay is not read here: the games below are the ones built in.
 */
object PassthroughGames {
    private val APP_IDS = setOf(804530)

    /**
     * The headsets whose graphics stack does not take the declaration for one game, by game: on a Pico, Cubism (804530) dies in the Adreno Vulkan driver before
     * its first frame once the extension that carries the real world is enabled in its instance, while it uses the passthrough normally on a Quest. The
     * declaration is what lets the game's own passthrough setting work, so it is kept everywhere else.
     */
    private val NOT_ON: Map<Int, Set<String>> = mapOf(804530 to setOf(com.droiddeck.launcher.gameport.core.model.vr.PicoPlatform.id))

    /**
     * [told]: the games the console says declare the passthrough, on top of the ones built in. [deviceFamily]: the headset the game is installed on
     * (`pico`, `meta`, `openxr`), null when it is not known.
     */
    fun wanted(appId: Int, deviceFamily: String? = null, told: Set<Int> = emptySet()): Boolean =
        (appId in APP_IDS || appId in told) && deviceFamily !in NOT_ON[appId].orEmpty()

    /** Whether the declaration is given to [appId]: the player's choice, or the list when they left it automatic. */
    fun declared(mode: PassthroughMode, appId: Int, deviceFamily: String? = null, told: Set<Int> = emptySet()): Boolean = when (mode) {
        PassthroughMode.ON -> true
        PassthroughMode.OFF -> false
        PassthroughMode.AUTO -> wanted(appId, deviceFamily, told)
    }
}
