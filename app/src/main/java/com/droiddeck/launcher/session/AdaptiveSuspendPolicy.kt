package com.droiddeck.launcher.session

import android.content.ComponentCallbacks2

internal data class AdaptiveSuspendPolicy(
    val delaySeconds: Int,
    val lowMemory: Boolean,
    val running: Boolean,
    val closing: Boolean,
    val stopRequested: Boolean,
    val steam: Boolean,
    val snapshotsOn: Boolean,
    val suspended: Boolean,
    val suspending: Boolean,
    val resuming: Boolean,
    val resumeFailed: Boolean,
    val saving: Boolean,
    val saved: Boolean,
    val blocked: Boolean,
    val downloadsBlocking: Boolean,
    val signInHold: Boolean,
    val signInNeedsSession: Boolean,
    val browserActive: Boolean,
    val activityVisible: Boolean,
    val xrVisible: Boolean,
    val screenOn: Boolean,
) {
    val eligible get() = delaySeconds > 0 && running && !closing && !stopRequested && steam && snapshotsOn &&
        suspended && !suspending && !resuming && !resumeFailed && !saving && !saved && !blocked &&
        !downloadsBlocking && !signInHold && !signInNeedsSession && !browserActive &&
        !activityVisible && !xrVisible && screenOn

    enum class Action { CANCEL, ARM, KEEP, SAVE }

    fun action(armed: Boolean, expired: Boolean = false, trim: Int? = null): Action = when {
        !eligible -> Action.CANCEL
        expired && armed -> Action.SAVE
        lowMemory && trim != null && trim >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL &&
            trim != ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> Action.SAVE
        armed -> Action.KEEP
        else -> Action.ARM
    }
}
