package com.droiddeck.launcher.glasses

internal enum class TrackingRecovery {
    DISCONNECTED, LOST, RECENTER, STABILIZING;

    companion object {
        fun forSession(active: Boolean, glasses: GlassesState, status: SpatialTrackingStatus): TrackingRecovery? = when {
            !active -> null
            !glasses.present -> DISCONNECTED
            !glasses.canControl -> LOST
            status.trackingValid -> null
            !status.headFresh -> LOST
            status.recenterPending -> STABILIZING
            status.needsRecenter -> RECENTER
            else -> LOST
        }
    }
}
