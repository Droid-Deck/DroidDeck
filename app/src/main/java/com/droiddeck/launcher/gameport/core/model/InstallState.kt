package com.droiddeck.launcher.gameport.core.model

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/model/InstallState.kt

sealed interface InstallState {
    data object NotInstalled : InstallState

    /** Waiting for a free download slot behind other games. */
    data object Queued : InstallState

    /**
     * [progress] is 0..1 of the download. [verifying] is true while it moves on by checking files already on disk
     * (a resumed download) rather than by fetching anything. [etaSeconds] is the time left worked out from how the download is moving, or null
     * when it cannot be told yet (the first moments, a check of files, a download that does not move).
     */
    data class Downloading(val progress: Float, val bytesPerSecond: Long = 0L, val verifying: Boolean = false, val etaSeconds: Long? = null) : InstallState

    /** A download was started earlier and left files behind; it can be resumed or discarded. */
    data object Interrupted : InstallState

    /** The download holds several builds of the game and none fits this device clearly: the player picks one. */
    data class ChoosingVersion(val options: List<VersionOption>) : InstallState

    /**
     * A copy of the game that GamePort did not install (the Meta store's, for instance) is already on the device. It is signed with another
     * key, so the two cannot be installed together: the player chooses between keeping it and replacing it with this one.
     */
    /** [otherGamePort] is the package name of another GamePort that patched the copy on the device, or null when it comes from elsewhere. */
    data class ChoosingDuplicate(val packageName: String, val otherGamePort: String? = null) : InstallState

    /** The downloaded APK is being prepared: Steam shim, VR entry, signature. */
    data object Patching : InstallState

    /**
     * The APK is handed to Android; a confirmation may be asked on screen. [step] says where this is, [progress] is 0..1 of the copy while [step] is [InstallStep.COPYING].
     * The default is the step of the system working, which is also what a state without more to say stands for.
     */
    data class Installing(val step: InstallStep = InstallStep.WORKING, val progress: Float = 0f) : InstallState

    /** Android installed the game; GamePort now puts its expansion files in place and registers it. The game is not ready to play yet. */
    data object Finishing : InstallState

    /**
     * The game is installed and its extra content chosen with it is being fetched, one after the other: [name] is the one being fetched, [index] of [total] (from 1), and
     * [progress] its download, 0..1. The game is not ready to play yet.
     */
    data class ExtraContent(val name: String, val index: Int, val total: Int, val progress: Float) : InstallState

    /** [otherGamePort]: the package name of another GamePort on the device that patched the game, which then is the one that starts and updates it. */
    data class Installed(val packageName: String, val otherGamePort: String? = null) : InstallState

    data class Failed(val error: InstallError) : InstallState
}

/**
 * Where the install step is. Installs go one after the other, since Android shows one confirmation at a time and loses the others: [WAITING_TURN] is the wait behind another
 * install, [COPYING] the handing of the files to Android, [AWAITING_CONFIRMATION] the confirmation Android asks for on screen, [WORKING] Android installing.
 */
enum class InstallStep { WAITING_TURN, COPYING, AWAITING_CONFIRMATION, WORKING }

/** Why an install stopped; the UI turns these into messages in the user's language. */
sealed interface InstallError {
    data class NotEnoughSpace(val neededBytes: Long, val freeBytes: Long) : InstallError

    data object NotSignedIn : InstallError

    /** Offline mode, or Steam cannot be reached: nothing can be downloaded. */
    data object Offline : InstallError

    /** GamePort is replacing itself: nothing else is started until it is done. */
    data object AppUpdating : InstallError

    /** Steam's Android build held no APK, so nothing could be installed. */
    data object NoApk : InstallError

    data object UnreadableApk : InstallError

    /** Another version of the game, signed differently, is already installed. */
    data object VersionConflict : InstallError

    /** The player has to give GamePort access to all files before it can place a game's expansion files. */
    data object ExpansionStoragePermission : InstallError

    /** Android accepted the APK, but GamePort could not place the expansion files: the game is incomplete, and its download is kept. */
    data object ExpansionFiles : InstallError

    data class Other(val message: String?) : InstallError
}

/** One build of a game found in its download. [id] is the file name. */
data class VersionOption(val id: String, val versionName: String?, val versionCode: Long, val forHeadset: Boolean)

/**
 * Whether a failed install is worth a problem report. Not for what the player can put right at once: not enough
 * space (the message says how much), no Steam sign-in, no connection, or GamePort updating itself.
 */
val InstallError.reportable: Boolean
    get() = this !is InstallError.NotEnoughSpace && this !is InstallError.NotSignedIn && this !is InstallError.Offline &&
        this !is InstallError.AppUpdating && this !is InstallError.ExpansionStoragePermission

/**
 * True while a game is on its way to being installed: waiting its turn, downloading, patching, installing, or waiting for the player's
 * choice. Not for an install that was cut short, that failed, or that is done.
 */
val InstallState.inProgress: Boolean
    get() = this is InstallState.Queued || this is InstallState.Downloading || this is InstallState.Patching || this is InstallState.Installing || this is InstallState.Finishing ||
        this is InstallState.ChoosingVersion || this is InstallState.ChoosingDuplicate

/** Where "patch all" stands: [done] of [total] games handled, [current] being patched, and the games that could not be patched. */
data class PatchAllState(
    val total: Int,
    val done: Int,
    val current: Int?,
    val failed: List<Int>,
    val finished: Boolean,
    /** Every game of the run, in the order they are patched. */
    val ids: List<Int> = emptyList(),
)

/** How many installed games were patched by an older patcher, and where "patch all" stands, for the buttons that start it. */
data class PatchAllInfo(val behind: Int, val progress: PatchAllState?) {
    val running: Boolean get() = progress != null && !progress.finished
}

/** The steps a game goes through to be installed, in order; the same on the game's page and on the downloads page. */
enum class InstallStage { DOWNLOAD, PATCH, INSTALL, FINISH }

/** The step this state is in, or null when it is not one of them (waiting for a choice, interrupted, failed, installed). */
val InstallState.stage: InstallStage?
    get() = when (this) {
        InstallState.Queued, is InstallState.Downloading -> InstallStage.DOWNLOAD
        InstallState.Patching -> InstallStage.PATCH
        is InstallState.Installing -> InstallStage.INSTALL
        InstallState.Finishing, is InstallState.ExtraContent -> InstallStage.FINISH
        else -> null
    }
