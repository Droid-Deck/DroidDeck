package com.droiddeck.launcher.gameport.core.model

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/model/GameSettings.kt

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * How strongly the image of a game is sharpened. Where the device's compositor sharpens well (a Quest), there is only off or on, and [MEDIUM] stands for on. On a Pico, whose compositor's
 * sharpening cannot be seen, GamePort sharpens the centre of the view itself and the three strengths differ ([percent] is what the layer is given).
 */
enum class Sharpness(val percent: Int) { OFF(0), LOW(40), MEDIUM(70), HIGH(100) }

/** How the sharpening is asked of a device, and the number the layer reads for it. */
object Sharpening {
    /** The "normal sharpening" of `XrCompositionLayerSettingsFB`: on a Quest, a contrast adaptive sharpening done by the compositor. */
    const val COMPOSITOR = 0x4

    /** Bits 8 to 14 of the number carry the strength of GamePort's own sharpening, as a percentage. */
    const val OWN_SHIFT = 8

    /** Added to GamePort's own sharpening when the player keeps it even in a game it slows down: the layer then does not stop it. */
    const val OWN_FORCED = 0x8000

    /** Bits 16 to 22: the width and height of the part GamePort sharpens at the centre of the view, as a percentage of the view; 0 leaves [AREA_DEFAULT]. */
    const val AREA_SHIFT = 16
    const val AREA_DEFAULT = 50
    const val AREA_STEP = 5
    val AREA_RANGE = 20..100

    /** The nearest step of the area within its range. */
    fun area(percent: Int): Int = (((percent + AREA_STEP / 2) / AREA_STEP) * AREA_STEP).coerceIn(AREA_RANGE)

    /** Whether GamePort sharpens the image itself on a device of this family. */
    fun byGamePort(platformId: String?): Boolean = platformId == com.droiddeck.launcher.gameport.core.model.vr.PicoPlatform.id

    /** Nothing is offered where neither way is known to work. */
    fun offeredOn(platformId: String?): Boolean = byGamePort(platformId) || platformId == com.droiddeck.launcher.gameport.core.model.vr.MetaQuestPlatform.id

    fun offered(platformId: String?): List<Sharpness> = if (byGamePort(platformId)) Sharpness.entries else listOf(Sharpness.OFF, Sharpness.MEDIUM)

    /** The level among those [offered] that stands for [level] on this family. */
    fun shown(level: Sharpness, platformId: String?): Sharpness = if (level == Sharpness.OFF || byGamePort(platformId)) level else Sharpness.MEDIUM

    /**
     * The word reports and figures give for a game: "off", "on" where there is no strength to choose, else "low", "medium" or "high"; "stopped" when GamePort's own sharpening turned
     * itself off in this game. Empty where nothing is offered.
     */
    fun reported(level: Sharpness, platformId: String?, stopped: Boolean = false): String = when {
        !offeredOn(platformId) -> ""
        level == Sharpness.OFF -> "off"
        !byGamePort(platformId) -> "on"
        stopped -> "stopped"
        else -> level.name.lowercase()
    }

    fun flags(level: Sharpness, platformId: String?, forced: Boolean = false, area: Int = AREA_DEFAULT): Int = when {
        level == Sharpness.OFF || !offeredOn(platformId) -> 0
        byGamePort(platformId) -> (level.percent shl OWN_SHIFT) or (if (forced) OWN_FORCED else 0) or (area(area).takeIf { it != AREA_DEFAULT }?.shl(AREA_SHIFT) ?: 0)
        else -> COMPOSITOR
    }
}

/** Settings shared by every game unless a game has its own. */
data class PlayerDefaults(
    val heightCm: Int = DEFAULT_HEIGHT_CM,
    /** The sharpening every game gets unless it has its own choice. Off: the image is left as the game drew it. */
    val sharpening: Sharpness = Sharpness.OFF,
    /** The part of the view GamePort's own sharpening covers, unless a game has its own ([Sharpening.AREA_RANGE]). */
    val sharpenArea: Int = Sharpening.AREA_DEFAULT,
) {
    companion object {
        const val DEFAULT_HEIGHT_CM = 170
        val HEIGHT_RANGE_CM = 120..220
    }
}

/** Whether a game gets the play space that the headset's recentering moves: by itself where the headset has no play area, always, or never. */
enum class RecenterMode { AUTO, ON, OFF }

/**
 * Whether a game keeps the foveation that follows the eyes (the extension `XR_META_foveation_eye_tracked`): automatic keeps it where the device has eye tracking and
 * leaves it out where it has none, on keeps it always, off leaves it out always. Some runtimes crash when a game uses it on a device without eye tracking.
 */
enum class EyeFoveationMode { AUTO, ON, OFF }

/** The strengths offered for the controllers' vibration in a game, as a percentage of what the game asks for. The first is the game's own. */
object HapticsStrength {
    const val NORMAL = 100
    val CHOICES = listOf(NORMAL, 50, 150, 0)

    /** A stored value that is not one of the choices means no choice was made. */
    fun normalize(value: Int): Int = if (value in CHOICES) value else NORMAL
}

/**
 * A rotation added to the hands of a game that follows the palm (its palm pose), in degrees about the axes of the controller's own frame: [pitch] about the side-to-side axis (the hand
 * tips up or down), [yaw] about the vertical one (it turns left or right), [roll] about the one through the hand (it rolls). None is the default and changes nothing.
 */
data class HandTilt(val pitch: Int = 0, val yaw: Int = 0, val roll: Int = 0) {
    val isNone: Boolean get() = pitch == 0 && yaw == 0 && roll == 0

    /** What the layer reads (GAMEPORT_XR_HAND_TILT): "pitch,yaw,roll". */
    val layerText: String get() = "${clamp(pitch)},${clamp(yaw)},${clamp(roll)}"

    companion object {
        const val LIMIT = 90
        const val STEP = 1
        val NONE = HandTilt()

        fun clamp(value: Int): Int = value.coerceIn(-LIMIT, LIMIT)

        /** What was stored ("pitch,yaw,roll"): anything that cannot be read, or lies beyond the limits, is no tilt. */
        fun parse(text: String?): HandTilt {
            val parts = text?.split(',')?.map { it.trim().toIntOrNull() } ?: return NONE
            if (parts.size != 3 || parts.any { it == null || it < -LIMIT || it > LIMIT }) return NONE
            return HandTilt(parts[0]!!, parts[1]!!, parts[2]!!)
        }
    }
}

/**
 * What the player can choose to ask of a device's graphics for one game, on the devices that let GamePort set it: the size of the image the game draws for one eye as a percentage of the
 * device's screen for one eye (100 is the screen's own, 2160 by 2160 on a Pico 4 Ultra), the frame rate, and how much the processor and the graphics chip are allowed to work. The first
 * choice of each is "leave it as it is": for the image size, the default asks for nothing and the game draws what it draws. A size chosen is the size the game draws (GamePort's layer
 * holds the game's own scale to it).
 */
object PerformanceTuning {
    /** Nothing chosen: GamePort asks for no size, and the game draws what it draws by itself. */
    const val DEFAULT_RESOLUTION = 0

    /** The most a side of the image may be: what a game can be asked for without asking for the impossible. */
    const val MAX_SIDE = 4416

    /**
     * The image size is chosen as a percentage of the device's screen for one eye (100 is the screen's own), from [MIN_RESOLUTION] by [RESOLUTION_STEP], up to [MAX_RESOLUTION] or less
     * on a screen where a side would pass [MAX_SIDE] (see [maxPercent]).
     */
    const val MIN_RESOLUTION = 50
    const val MAX_RESOLUTION = 200
    const val RESOLUTION_STEP = 5

    /** Where the slider starts when the player leaves the default: the screen's own resolution. */
    const val CUSTOM_START = 100

    /**
     * The width and height, in pixels, the game is asked for (and draws) with a choice of [percent] of a screen of [screenWidth] by [screenHeight] for one eye: both multiples of 4 (the
     * size Unreal draws to the pixel), between 64 and [MAX_SIDE], and kept in proportion when the largest would pass it.
     */
    fun scaledSizes(screenWidth: Int, screenHeight: Int, percent: Int): Pair<Int, Int> {
        val factor = percent / 100.0
        val limit = minOf(1.0, MAX_SIDE / (maxOf(screenWidth, screenHeight) * factor))
        fun side(screen: Int): Int = (((screen * factor * limit) / 4.0).roundToInt() * 4).coerceIn(64, MAX_SIDE)
        return side(screenWidth) to side(screenHeight)
    }

    /** The largest choice the slider offers on a screen of [screen] pixels for one eye: the largest step whose sides fit in [MAX_SIDE], never past [MAX_RESOLUTION]. */
    fun maxPercent(screen: Pair<Int, Int>?): Int {
        val side = screen?.let { maxOf(it.first, it.second) }?.takeIf { it > 0 } ?: return MAX_RESOLUTION
        val fits = MAX_SIDE * 100 / side
        val stepped = MIN_RESOLUTION + (maxOf(fits - MIN_RESOLUTION, 0) / RESOLUTION_STEP) * RESOLUTION_STEP
        return stepped.coerceIn(MIN_RESOLUTION, MAX_RESOLUTION)
    }

    /** What a position [value] of the slider (from [MIN_RESOLUTION] to [max]) chooses: the nearest step of [RESOLUTION_STEP]. The default is not on the slider: it is a mode of its own. */
    fun sliderChoice(value: Float, max: Int): Int =
        (MIN_RESOLUTION + ((value - MIN_RESOLUTION) / RESOLUTION_STEP).roundToInt() * RESOLUTION_STEP).coerceIn(MIN_RESOLUTION, max)

    /**
     * The largest image size, as a percentage of the screen's (a multiple of [RESOLUTION_STEP] within the bounds), that a screen mode of [mode] pixels for one eye can show:
     * a bigger image is drawn for nothing. Null when the mode or the screen is not known.
     */
    fun capForMode(mode: Pair<Int, Int>?, screen: Pair<Int, Int>?): Int? {
        if (mode == null || screen == null || screen.first <= 0 || screen.second <= 0) return null
        val percent = minOf(mode.first * 100 / screen.first, mode.second * 100 / screen.second)
        val stepped = MIN_RESOLUTION + (maxOf(percent - MIN_RESOLUTION, 0) / RESOLUTION_STEP) * RESOLUTION_STEP
        return stepped.coerceIn(MIN_RESOLUTION, MAX_RESOLUTION)
    }

    /**
     * A size chosen with a version from before the fix, put right by what the game really did: a Unity game then drew more than the size chosen, and the choice only kept what
     * worked because of that. Given the [percent] chosen, the [screen] and the measures of the last run (counted before the given size was kept), the choice that draws the image
     * the game drew, or null when nothing is to change: the run drew what was chosen, nothing was measured (an image equal to the system's recommendation is not told apart from
     * a measure that failed), or the run was counted by a hook that already knows the given size.
     */
    fun carriedOver(percent: Int, screen: Pair<Int, Int>?, stats: RunStats?): Int? {
        if (percent == DEFAULT_RESOLUTION || screen == null || stats == null || stats.givenWidth != RunStats.UNKNOWN) return null
        val drawn = stats.shownImage ?: return null
        if (drawn.first == stats.recommendedWidth && drawn.second == stats.recommendedHeight) return null
        val chosen = scaledSizes(screen.first, screen.second, percent)
        if (abs(drawn.first - chosen.first) <= chosen.first * RunRules.DRAWN_TOLERANCE) return null
        val step = MIN_RESOLUTION + ((drawn.first * 100.0 / screen.first - MIN_RESOLUTION) / RESOLUTION_STEP).roundToInt() * RESOLUTION_STEP
        val carried = step.coerceIn(MIN_RESOLUTION, maxPercent(screen))
        return carried.takeIf { it != percent }
    }

    /** The bounds of a frame rate that can be kept; anything else is no choice. */
    const val MIN_REFRESH = 30
    const val MAX_REFRESH = 480

    /** The frame rates offered, up to 144: the round ones a VR device runs at. 0 is the game's own. */
    val COMMON_RATES = listOf(60, 72, 80, 90, 100, 120, 144)

    /** The rates to offer: those of [COMMON_RATES] that the device exposes, or [fallback] when it exposes none of them. */
    fun offeredRates(exposed: Collection<Int>, fallback: List<Int>): List<Int> =
        COMMON_RATES.filter { it in exposed }.ifEmpty { fallback }

    /** The levels of OpenXR's performance settings: -1 leaves them to the system, 0 saves power, 25 holds a low pace, 50 a high one, 75 is a boost that may heat the device. */
    val LEVELS = listOf(-1, 0, 25, 50, 75)

    fun resolution(value: Int): Int =
        if (value in MIN_RESOLUTION..MAX_RESOLUTION && (value - MIN_RESOLUTION) % RESOLUTION_STEP == 0) value else DEFAULT_RESOLUTION
    fun refreshRate(value: Int): Int = if (value == 0 || value in MIN_REFRESH..MAX_REFRESH) value else 0
    fun level(value: Int): Int = if (value in LEVELS) value else LEVELS.first()
}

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
 * here as [told]). The games below are the ones the app has always known, kept for when the relay cannot be read.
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

/** What the player chose for one game. */
data class GameSettings(
    /** Play seated while the game believes the player stands. */
    val seated: Boolean = false,
    /** This game's own height; null means the game follows [PlayerDefaults]. */
    val heightCm: Int? = null,
    /** The game follows the headset's recentering: it gets the play space that recentering moves, in place of a fixed one. */
    val recenter: RecenterMode = RecenterMode.AUTO,
    /** The foveation that follows the eyes: kept where the device can do it (automatic), always, or never. */
    val eyeFoveation: EyeFoveationMode = EyeFoveationMode.AUTO,
    /** How strongly the controllers vibrate in this game, as a percentage of what the game asks for ([HapticsStrength]); 100 leaves it as it is. */
    val hapticsPercent: Int = HapticsStrength.NORMAL,
    /** The rotation added to the hands of a game that follows the palm; none by default (see [HandTilt]). */
    val handTilt: HandTilt = HandTilt.NONE,
    /** The sharpening of this game; null follows [PlayerDefaults.sharpening]. */
    val sharpening: Sharpness? = null,
    /** GamePort's own sharpening stays on even if it slows this game down. */
    val sharpeningForced: Boolean = false,
    /** The part of the view GamePort's own sharpening covers in this game; null follows [PlayerDefaults.sharpenArea]. */
    val sharpenArea: Int? = null,
    /** The size of the image the game draws, as a percentage of the screen's resolution ([PerformanceTuning]); 0 leaves it as it is. */
    val resolutionPercent: Int = PerformanceTuning.DEFAULT_RESOLUTION,
    /** The frame rate asked for ([PerformanceTuning]); 0 leaves it to the game. */
    val refreshRate: Int = 0,
    /** How much the processor and the graphics chip may work ([PerformanceTuning.LEVELS]); -1 leaves it to the system. */
    val cpuLevel: Int = -1,
    val gpuLevel: Int = -1,
    /** When one of the four performance choices last changed, in milliseconds (0 when none ever did): a problem older than that cannot be put down to them. Kept by the store. */
    val performanceChangedAt: Long = 0,
    /** The arguments the player picked to start the game with; null means none was picked and the ones meant for VR are used (see [LaunchOptions.chosen]). */
    val launchArguments: Set<String>? = null,
    /**
     * Some games start with a first screen that then opens the game itself, in a flat window. On (automatic), the patch makes the game itself open in VR too;
     * off keeps it from doing so, for a game that does not get along with it. A change needs the game to be patched again.
     */
    val openInVr: Boolean = true,
    /**
     * A game that carries Meta's mixed reality scripts without the native library they call stutters, as it raises an exception at every update: on (automatic), the patch
     * gives it a stand-in that answers "not initialized"; off keeps it from doing so. A change needs the game to be patched again.
     */
    val ovrPluginStandIn: Boolean = true,
    /**
     * A game built with Valve's Unreal plugin for the Steam Frame hides the Frame's d-pad unless the runtime offers the plugin's extensions: on (automatic), a Pico is made to offer them,
     * so that the table the game exposes has the d-pad; off leaves the game as it was. A change needs the game to be patched again. Only means something for a game that carries the plugin.
     */
    val steamFramePlugin: Boolean = true,
    /** The workarounds the player switched on or off by hand ([Workarounds]); one that is not there is automatic. Applies at the next start of the game. */
    val workarounds: Map<String, WorkaroundMode> = emptyMap(),
    /** The language the game is told to speak, as Steam names it (see [SteamLanguage]); empty (automatic) for the device's own. Applies at the next start. */
    val language: String = "",
    /** The game declares that it uses the headset's passthrough, so the headset lets it show the real world behind it. A change needs the game to be patched again. */
    val passthrough: PassthroughMode = PassthroughMode.AUTO,
    /**
     * The game is installed under a package name of GamePort's own ([RenamedPackages]) instead of the one its APK declares, which is what gets a game past a
     * headset that refuses a re-signed one. A change needs the game to be installed again, under the other name.
     */
    val packageName: PackageNameMode = PackageNameMode.AUTO,
    /**
     * On a Pico, the game carries GamePort in its name and its logo in its icon, so that the store's own recognition of the games it sells does not take it for one of them
     * and close it. Off unless the player turns it on, or the game was refused at its start. A change needs the game to be patched again.
     */
    val picoDisguise: Boolean = false,
    /**
     * The game may ask for access to all the files of the device (for the content it keeps in shared storage). Off unless the player turns it on: the permission is then added
     * to the game's manifest. A change needs the game to be patched again.
     */
    val allFilesAccess: Boolean = false,
    /** The channel (branch) of Steam this game is installed and updated from; null is the normal one ([UpdateChannels.NORMAL]). Its Android build is what an install or an update fetches. */
    val channel: String? = null,
) {
    /** The channel to fetch from: the one picked, or the normal one. */
    val channelName: String get() = channel ?: UpdateChannels.NORMAL

    val followsDefaults: Boolean get() = heightCm == null

    fun effectiveHeightCm(defaults: PlayerDefaults): Int = heightCm ?: defaults.heightCm

    /** The number the layer reads for the sharpening of this game ([Sharpening.flags]): its own choice, else the default. */
    fun sharpeningFlags(defaults: PlayerDefaults, platformId: String?): Int = Sharpening.flags(sharpening ?: defaults.sharpening, platformId, sharpeningForced, sharpenArea ?: defaults.sharpenArea)

    /** Standing eye height: the eyes sit about 12 cm below the top of the head. */
    fun eyeHeightCm(defaults: PlayerDefaults): Int = effectiveHeightCm(defaults) - EYE_BELOW_TOP_OF_HEAD_CM

    private companion object {
        const val EYE_BELOW_TOP_OF_HEAD_CM = 12
    }
}
