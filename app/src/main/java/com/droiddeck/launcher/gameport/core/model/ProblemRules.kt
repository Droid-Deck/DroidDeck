package com.droiddeck.launcher.gameport.core.model

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/model/ProblemRules.kt

/** What a run of a game, once it is over, says of the problem noted for the game before it. */
object ProblemRules {
    /** A run shorter than this closed too fast: a sign of trouble. */
    const val SHORT_SESSION_MS = 30_000L

    /**
     * A run at least this long shows the game works: the problem noted before it is cleared. It is the same bound as the short session's: a run is either too short or long enough,
     * so a crash of an earlier run does not stay on the page beside a later run that went well.
     */
    const val WORKED_MS = SHORT_SESSION_MS

    /** A run still going shows the game works once it has drawn frames (an image was measured) for [WORKED_MS]: the last run decides, so a problem noted before it is cleared then. */
    fun runShowsItWorks(imageMeasured: Boolean, handedOverSeconds: Int): Boolean = imageMeasured && handedOverSeconds * 1000L >= WORKED_MS

    enum class AfterRun { NOTE_SHORT_SESSION, CLEAR, NOTHING }

    /** [lastedMs] is how long the run lasted, [problemNoted] whether a problem is noted for the game. A crash of this run is noted at the next start, and comes back then. */
    fun afterRun(lastedMs: Long, problemNoted: Boolean): AfterRun = when {
        lastedMs < SHORT_SESSION_MS -> AfterRun.NOTE_SHORT_SESSION
        lastedMs >= WORKED_MS && problemNoted -> AfterRun.CLEAR
        else -> AfterRun.NOTHING
    }
}
