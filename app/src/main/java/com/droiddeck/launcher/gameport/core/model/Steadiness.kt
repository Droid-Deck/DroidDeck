package com.droiddeck.launcher.gameport.core.model

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/model/Steadiness.kt

import kotlinx.serialization.Serializable

/**
 * How steadily a run of a game went, as the hook of GamePort counted it: the seconds that count (the session in focus, after its first minute), how many of them held the frame rate the screen
 * asked for, and that frame rate. It goes to the project with the answer only when the player agrees, after seeing it; nothing in it says who played, or what.
 */
@Serializable
data class Steadiness(val seconds: Int, val held: Int, val target: Int, val figures: RunFigures? = null) {
    /** The share of the counted seconds that held the frame rate, from 0 to 100. */
    val percent: Int get() = if (seconds > 0) held * 100 / seconds else 0

    /** What the relay takes: enough play to say, and numbers that fit together. */
    val usable: Boolean get() = seconds >= MIN_SECONDS && held in 0..seconds && target in MIN_TARGET..MAX_TARGET

    /** Written as three numbers separated by spaces, to be kept between two runs of GamePort (the [figures] are taken when the player answers, not kept here). */
    fun write(): String = "$seconds $held $target"

    companion object {
        /** Under this much play the figure says too little (the relay asks for the same). */
        const val MIN_SECONDS = 180
        private const val MIN_TARGET = 24
        private const val MAX_TARGET = 240

        /** What [write] made, or null when the text is not three numbers. */
        fun parse(text: String?): Steadiness? {
            val parts = text?.trim()?.split(' ')?.mapNotNull { it.toIntOrNull() } ?: return null
            return if (parts.size == 3) Steadiness(parts[0], parts[1], parts[2]) else null
        }
    }
}

/**
 * What the run measured, sent next to [Steadiness] under the same agreement of the player: the image the game drew and the one GamePort asked for, the frame rate, the memory, how long the
 * start took, and the kind of device it ran on (chip, memory, system build). It tells the project what a resolution or a device does to a game; nothing in it says who played, or what.
 * A number that is not known is 0 or negative and is left out of the message.
 */
@Serializable
data class RunFigures(
    val soc: String = "",
    val ramMb: Int = 0,
    val osBuild: String = "",
    /** "default" (GamePort asked for no size) or "custom" (the player chose one). */
    val sizeMode: String = "default",
    val sizePercent: Int = 0,
    val drawnWidth: Int = 0,
    val drawnHeight: Int = 0,
    val givenWidth: Int = 0,
    val givenHeight: Int = 0,
    val recommendedWidth: Int = 0,
    val recommendedHeight: Int = 0,
    val fpsMedian: Int = 0,
    val fpsLow: Int = 0,
    val fpsTarget: Int = 0,
    val fpsSamples: Int = 0,
    val slowestStretch: Int = 0,
    val peakMb: Int = 0,
    val minFreeMb: Int = 0,
    val startupSeconds: Int = -1,
    val runSeconds: Int = 0,
    /** The sharpening chosen for the game ([Sharpening.reported]), empty where none is offered. */
    val sharpening: String = "",
    /** The part of the view GamePort's own sharpening covered, as a percentage; 0 where it did not sharpen. */
    val sharpenArea: Int = 0,
) {
    companion object {
        /** The figures of a run, with what the device and the player's choice add to it. [chosenPercent] is 0 for the default. [optimized]: a tool of the device forced the image, so the choice did not apply. */
        fun of(stats: RunStats, chosenPercent: Int, soc: String, ramMb: Long, osBuild: String, runSeconds: Int, optimized: Boolean = false, sharpening: String = "", sharpenArea: Int = 0) = RunFigures(
            soc = soc, ramMb = ramMb.coerceIn(0, Int.MAX_VALUE.toLong()).toInt(), osBuild = osBuild,
            sizeMode = if (optimized) "optimizer" else if (chosenPercent > 0) "custom" else "default", sizePercent = if (optimized) 0 else chosenPercent,
            drawnWidth = stats.imageWidth, drawnHeight = stats.imageHeight,
            givenWidth = stats.givenWidth.coerceAtLeast(0), givenHeight = stats.givenHeight.coerceAtLeast(0),
            recommendedWidth = stats.recommendedWidth, recommendedHeight = stats.recommendedHeight,
            fpsMedian = stats.fpsMedian, fpsLow = stats.fpsLowTenth, fpsTarget = stats.fpsTarget, fpsSamples = stats.fpsSamples,
            slowestStretch = stats.slowestStretch, peakMb = stats.peakMemoryMb, minFreeMb = stats.minFreeMb,
            startupSeconds = stats.startupSeconds, runSeconds = runSeconds, sharpening = sharpening, sharpenArea = sharpenArea,
        )
    }
}
