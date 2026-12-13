package com.droiddeck.launcher.gameport.core.model

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/model/RunStats.kt

import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * What the last run of a game measured, as the hook of GamePort counted it: the size of the image the game draws for one eye, the frame rate the runtime printed, the memory, how long the start
 * took, and how long the run had lasted when the hook last handed anything over. It stays on the device: it is shown on the game's page and nothing in it says who played, or what.
 * A number the run could not measure is 0 (or -1 for a memory and a start time, where 0 is a value).
 */
data class RunStats(
    /** The image the runtime recommends for an eye, before the game or the player's scale touch it. */
    val recommendedWidth: Int,
    val recommendedHeight: Int,
    /** The image the game really uses for an eye. */
    val imageWidth: Int,
    val imageHeight: Int,
    val fpsMedian: Int,
    /** The frame rate the slowest tenth of the seconds stayed under. */
    val fpsLowTenth: Int,
    /** How many seconds of the runtime's frame rate line were seen. */
    val fpsSamples: Int,
    /** The frame rate the screen asked for. */
    val fpsTarget: Int,
    /** The longest run of seconds in a row under half of the frames asked for. */
    val slowestStretch: Int,
    /** The most the game held at once, in megabytes. */
    val peakMemoryMb: Int,
    /** The least memory the device had free during the run, in megabytes. */
    val minFreeMb: Int,
    /** Seconds from the first line of the log to the first frame handed to the runtime. */
    val startupSeconds: Int,
    /** How long the run had lasted, in seconds, when the hook last handed something over. */
    val handedOverSeconds: Int,
    /**
     * The image GamePort's layer gave the game for an eye because the player chose a size: 0 when nothing was chosen, [UNKNOWN] when the run was counted by a hook from before this
     * was handed over (whether a size was chosen is then not known).
     */
    val givenWidth: Int = UNKNOWN,
    val givenHeight: Int = UNKNOWN,
) {
    /** The image the game really drew for an eye, as the layer measured it on a frame; null when no frame was measured. Never the runtime's recommendation in its place. */
    val shownImage: Pair<Int, Int>?
        get() = if (imageWidth > 0 && imageHeight > 0) imageWidth to imageHeight else null

    /** The size GamePort gave the game for the player's choice, or null when nothing was chosen or it is not known. */
    val givenImage: Pair<Int, Int>?
        get() = if (givenWidth > 0 && givenHeight > 0) givenWidth to givenHeight else null

    /** The image the game drew by itself, with nothing chosen ("Default"): measured, and in a run where GamePort is known to have asked for no size. Null otherwise. */
    val ownImage: Pair<Int, Int>?
        get() = shownImage?.takeIf { givenWidth == 0 && givenHeight == 0 }

    /** Whether the run printed enough of the frame rate to say anything of it. */
    val hasFrameRate: Boolean get() = fpsSamples >= MIN_FPS_SAMPLES && fpsTarget > 0

    /** The numbers, as the hook hands them over and in this order (the format of [parse] and [write], with its version in front). */
    fun write(): String = (listOf(VERSION) + values()).joinToString(" ")

    private fun values() = listOf(
        recommendedWidth, recommendedHeight, imageWidth, imageHeight, fpsMedian, fpsLowTenth, fpsSamples, fpsTarget, slowestStretch,
        peakMemoryMb, minFreeMb, startupSeconds, handedOverSeconds, givenWidth, givenHeight,
    )

    companion object {
        /** Written in front of the numbers, so a later change of what is kept does not read an old record as a new one. */
        private const val VERSION = 2

        /** The version of the records written before the given size was kept: [OLD_FIELDS] numbers, read with the given size [UNKNOWN]. */
        private const val OLD_VERSION = 1

        /** How many numbers the hook hands over. */
        const val FIELDS = 15

        /** How many a hook from before the given size hands over (and the records of that time hold). */
        const val OLD_FIELDS = 13

        /** A given size that is not known: the run was counted by an older hook. */
        const val UNKNOWN = -1

        /** Under this many seconds of the frame rate line, a median says too little. */
        const val MIN_FPS_SAMPLES = 5

        /** What the hook handed over, or null when it is neither [FIELDS] nor [OLD_FIELDS] numbers. */
        fun fromHandOver(values: IntArray?): RunStats? = values?.takeIf { it.size == FIELDS || it.size == OLD_FIELDS }?.let { of(it.toList()) }

        /** What [write] made (or an older version wrote), or null when the text is of no known version or does not hold the numbers of its version. */
        fun parse(text: String?): RunStats? {
            val parts = text?.trim()?.split(' ')?.map { it.toIntOrNull() ?: return null } ?: return null
            return when {
                parts.size == FIELDS + 1 && parts[0] == VERSION -> of(parts.drop(1))
                parts.size == OLD_FIELDS + 1 && parts[0] == OLD_VERSION -> of(parts.drop(1))
                else -> null
            }
        }

        private fun of(v: List<Int>) = RunStats(
            v[0], v[1], v[2], v[3], v[4], v[5], v[6], v[7], v[8], v[9], v[10], v[11], v[12],
            givenWidth = v.getOrElse(13) { UNKNOWN }, givenHeight = v.getOrElse(14) { UNKNOWN },
        )
    }
}

/** What the measures of a run say of the way it went, and when to advise the player to lower the resolution. */
object RunRules {
    /** A run shorter than this says too little to be judged: a loading looks the same as a game that cannot keep up. */
    const val MIN_RUN_SECONDS = 20

    /** This many seconds in a row under half of the frames asked for is a game that cannot keep up, not a loading. */
    const val SLOW_STRETCH_SECONDS = 8

    /** The hook says nothing for this long while the run goes on: the game stopped answering. */
    const val SILENT_SECONDS = 15

    /** The image holds this many times more pixels than the usual one of the device: the resolution is high for it. */
    const val HIGH_PIXEL_RATIO = 1.5

    /** A resolution the player already put at or under this is not advised to go lower. */
    const val ALREADY_LOWERED_PERCENT = 80

    /** How far, as a share of a side, the image drawn may be from the size chosen before it is told as another size: Unreal's rounding to 4 pixels stays under it. */
    const val DRAWN_TOLERANCE = 0.01

    /**
     * The image a device usually gives a game for one eye, as the runtime recommends it by default, or null when it was not measured: the advice is never given for a device that is not here.
     * The Quest 3 and the Quest 3S are 1680 by 1760 (what the runtime recommended in the logs of the layer on a Quest 3, not half of its screen); the Pico 4 Ultra is what its runtime recommended in the same logs.
     */
    fun usualImage(model: String?): Pair<Int, Int>? = when (model?.trim()?.replace('_', ' ')?.lowercase()) {
        "quest 3", "quest 3s" -> 1680 to 1760
        "a9210", "a92y0" -> 1920 to 1920
        else -> null
    }

    /** How many times more pixels the image the game really drew holds than the usual one of the device, or null when either is unknown (no frame measured, a device not measured). */
    fun pixelRatio(stats: RunStats, model: String?): Double? {
        val usual = usualImage(model) ?: return null
        val image = stats.shownImage ?: return null
        return (image.first.toLong() * image.second).toDouble() / (usual.first.toLong() * usual.second)
    }

    /** The size of the image against the usual one, as the resolution slider counts it (a scale of the width and of the height, not of the pixels), rounded, or null when unknown. */
    fun scalePercent(stats: RunStats, model: String?): Int? = pixelRatio(stats, model)?.let { (sqrt(it) * 100).roundToInt() }

    /** A width as a share of the screen's, in percent and rounded: what the resolution slider counts (100 is the screen of the device for one eye). Null when either is unknown. */
    fun screenPercent(width: Int, screenWidth: Int?): Int? =
        if (width > 0 && screenWidth != null && screenWidth > 0) (width * 100.0 / screenWidth).roundToInt() else null

    /** Whether a side drawn is further than [DRAWN_TOLERANCE] from the one chosen. */
    private fun away(drawn: Int, chosen: Int): Boolean = abs(drawn - chosen) > chosen * DRAWN_TOLERANCE

    /**
     * The image the game drew and the size GamePort gave it, when they differ by more than [DRAWN_TOLERANCE] on a side: the game set a size of its own over the player's choice.
     * Null when nothing was chosen, when the run measured no frame, or when the game drew the chosen size.
     */
    fun drewOtherThanChosen(stats: RunStats): Pair<Pair<Int, Int>, Pair<Int, Int>>? {
        val drawn = stats.shownImage ?: return null
        val given = stats.givenImage ?: return null
        return if (away(drawn.first, given.first) || away(drawn.second, given.second)) drawn to given else null
    }

    /** Whether the resolution is high for the device: [HIGH_PIXEL_RATIO] or more times the usual pixels. */
    fun highResolution(stats: RunStats, model: String?): Boolean = (pixelRatio(stats, model) ?: 0.0) >= HIGH_PIXEL_RATIO

    /** Whether the game handed over fewer than half of the frames asked for for [SLOW_STRETCH_SECONDS] in a row, or for most of the seconds that were seen. */
    fun slow(stats: RunStats): Boolean =
        stats.slowestStretch >= SLOW_STRETCH_SECONDS || (stats.hasFrameRate && stats.fpsMedian * 2 < stats.fpsTarget)

    /** Whether the hook went quiet while the run went on ([runSeconds] is how long it lasted): the game stopped answering. */
    fun stoppedAnswering(stats: RunStats, runSeconds: Int): Boolean =
        runSeconds >= MIN_RUN_SECONDS && stats.handedOverSeconds > 0 && runSeconds - stats.handedOverSeconds >= SILENT_SECONDS

    /** Whether the run could not keep up: slow while it printed, or silent after a slow start. A silent run that was never slow is not one (killed, or put down). */
    fun couldNotKeepUp(stats: RunStats, runSeconds: Int): Boolean =
        runSeconds >= MIN_RUN_SECONDS && stats.fpsSamples > 0 && (slow(stats) || (stoppedAnswering(stats, runSeconds) && stats.fpsMedian * 2 < stats.fpsTarget))

    /**
     * Whether to tell the player that a lower resolution would help. Every one of these must hold: the run lasted long enough to be judged, it could not keep up, the image the game
     * really drew is high for the device, nothing else explains it (no crash), and the player has not already lowered it ([chosenPercent] is the resolution of the Performance page, 0 for
     * the game's own).
     */
    fun adviseLowerResolution(stats: RunStats, runSeconds: Int, model: String?, chosenPercent: Int, crashed: Boolean): Boolean =
        !crashed && couldNotKeepUp(stats, runSeconds) && highResolution(stats, model) && (chosenPercent == 0 || chosenPercent > ALREADY_LOWERED_PERCENT)

    /** A run with fewer seconds of the frame rate line than this says too little of how steady a game is. */
    const val STEADY_MIN_SAMPLES = 180

    /** A median at or over this share of the frames asked for is a game that keeps its rate: drops now and then do not move it. */
    const val HELD_SHARE = 0.95

    /** A lower rate is one the game is said to hold when its median reaches this share of it. */
    const val REACHED_SHARE = 0.97

    /** What would make a game steadier: [rate] is the highest rate of the screen the game already reaches, or null when only a smaller image could help. */
    data class SteadierAdvice(val median: Int, val target: Int, val rate: Int?)

    /**
     * Advice for a run that stayed under the frame rate asked for most of the time (its median says so: drops now and then leave the median at the target, and nothing is said).
     * Whatever the rates, it is worked out from what was measured: among the [rates] the screen offers, the highest one under the target that the median already reaches.
     * Nothing for a short run or a crash.
     */
    fun adviseSteadier(stats: RunStats, rates: Collection<Int>, crashed: Boolean): SteadierAdvice? {
        if (crashed || !stats.hasFrameRate || stats.fpsSamples < STEADY_MIN_SAMPLES) return null
        if (stats.fpsMedian >= stats.fpsTarget * HELD_SHARE) return null
        val rate = rates.filter { it < stats.fpsTarget && stats.fpsMedian >= it * REACHED_SHARE }.maxOrNull()
        return SteadierAdvice(stats.fpsMedian, stats.fpsTarget, rate)
    }
}
