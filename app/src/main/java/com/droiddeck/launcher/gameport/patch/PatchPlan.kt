// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/install/.../GameInstallRepository.kt (how the PatchContext of a device is made) and
// core/patch/.../GamePatcher.kt (PatchCatalog.recommended).
package com.droiddeck.launcher.gameport.patch

/**
 * What a device gets patched with. A headset gets every recommended patch (each one still looks at the game and the device family before it acts, as in GamePort);
 * a phone, tablet or handheld gets the recommended patches without the VR ones, and its games are patched as flat ones.
 */
class PatchPlan private constructor(
    val patches: List<ApkPatch>,
    val isVrHeadset: Boolean,
    /** `meta`, `pico` or `openxr` on a headset, null elsewhere. */
    val deviceFamily: String?,
    val deviceSdk: Int?,
    /** The system takes a game that is not from its store for a title of the store and blocks it, unless it is disguised ([PatchRequest.picoDisguise]). */
    val storeDisguiseAvailable: Boolean,
    /** The system refuses a re-signed game of its own store: installing the game under [RenamedPackages.nameFor] is worth doing. */
    val refusesReSignedGames: Boolean,
) {
    companion object {
        /**
         * [isVrHeadset]: the device is a VR headset. [vrPlatformId]: its family (see [VrPlatforms]), read only on a headset. [deviceSdk]: `Build.VERSION.SDK_INT`.
         * [osVersion]: the system version the headset reports ([VrPlatforms.storeDisguise]), null when unknown.
         */
        fun forDevice(isVrHeadset: Boolean, vrPlatformId: String? = null, deviceSdk: Int? = null, osVersion: String? = null): PatchPlan {
            val family = vrPlatformId.takeIf { isVrHeadset }
            val patches = PatchCatalog.recommended.let { all -> if (isVrHeadset) all else all.filterNot { it in PatchCatalog.vrOnly } }
            return PatchPlan(
                patches = patches,
                isVrHeadset = isVrHeadset,
                deviceFamily = family,
                deviceSdk = deviceSdk,
                storeDisguiseAvailable = isVrHeadset && VrPlatforms.storeDisguise(family, osVersion),
                refusesReSignedGames = isVrHeadset && VrPlatforms.refusesReSignedGames(family),
            )
        }

        /** A phone, tablet or handheld. */
        val flat: PatchPlan get() = forDevice(isVrHeadset = false)
    }
}

/** What a patched game is made from: the account and game, the player's choices, and the [PatchPlan] of the device. */
class PatchRequest(
    /** The package name of this DroidDeck build (`context.packageName`): the hook of the game talks to `content://<owner>.cloud`. */
    val owner: String,
    val steamAppId: Int,
    val steamId: Long,
    val personaName: String,
    val plan: PatchPlan,
    val gameName: String? = null,
    /** Whether the game's build is a VR one, null when unknown. Only a headset treats a game as VR. */
    val gameIsVr: Boolean? = null,
    val installedVersionCode: Long? = null,
    val keepVersionCode: Boolean = false,
    val hasExpansionFiles: Boolean = false,
    val vrGameActivity: Boolean = true,
    val ovrPluginStandIn: Boolean = true,
    val allowPassthrough: Boolean = false,
    val metaHighRefresh: Boolean = false,
    /** The player's choice to give the game GamePort's name and logo; takes effect only where [PatchPlan.storeDisguiseAvailable]. */
    val picoDisguise: Boolean = false,
    val allFilesAccess: Boolean = false,
    val achievementDefinitions: String? = null,
    val achievementsEarned: String? = null,
    val ownedDlc: List<Int>? = null,
    val missingDlc: List<Int> = emptyList(),
    val familyShared: Boolean = false,
    val renamedPackage: String? = null,
    val restorePackageName: Boolean = false,
) {
    fun toContext(patchVersion: Int = PatchVersioning.GENERATION * 1_000): PatchContext = PatchContext(
        steamAppId = steamAppId,
        steamId = steamId,
        personaName = personaName,
        // A flat device never runs a game in VR, whatever its build is.
        isVr = if (plan.isVrHeadset) gameIsVr else false,
        gameName = gameName,
        installedVersionCode = installedVersionCode,
        keepVersionCode = keepVersionCode,
        vrGameActivity = vrGameActivity,
        ovrPluginStandIn = ovrPluginStandIn,
        allowPassthrough = allowPassthrough,
        patchVersion = patchVersion,
        achievementDefinitions = achievementDefinitions,
        achievementsEarned = achievementsEarned,
        ownedDlc = ownedDlc,
        missingDlc = missingDlc,
        familyShared = familyShared,
        hasExpansionFiles = hasExpansionFiles,
        deviceFamily = plan.deviceFamily,
        storeDisguise = plan.storeDisguiseAvailable && picoDisguise,
        allFilesAccess = allFilesAccess,
        deviceSdk = plan.deviceSdk,
        renamedPackage = renamedPackage,
        restorePackageName = restorePackageName,
        metaHighRefresh = metaHighRefresh,
        owner = owner,
    )
}
