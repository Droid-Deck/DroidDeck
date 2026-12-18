package com.droiddeck.launcher.glasses

internal enum class TrackingRecovery {
    DISCONNECTED, READ_ERROR, LOST, RECENTER, STABILIZING;

    companion object {
        fun forSession(active: Boolean, glasses: GlassesState, status: SpatialTrackingStatus): TrackingRecovery? = when {
            !active -> null
            !glasses.present || !glasses.controllable -> DISCONNECTED
            glasses.poseReadFailed && !glasses.canControl -> READ_ERROR
            !glasses.canControl -> LOST
            status.trackingValid -> null
            !status.headFresh -> LOST
            status.recenterPending -> STABILIZING
            status.needsRecenter -> RECENTER
            else -> LOST
        }
    }
}
