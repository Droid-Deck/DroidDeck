package com.droiddeck.launcher.glasses

import org.junit.Assert.*
import org.junit.Test

class TrackingRecoveryTest {
    private val connected = GlassesState(present = true, connected = true, controllable = true)

    @Test fun failedReadsOfferRetryOnlyWhileTheGlassesArePresent() {
        val failed = connected.copy(connected = false, poseReadFailed = true)
        val status = SpatialTrackingStatus(headFresh = true, trackingValid = true)
        assertEquals(TrackingRecovery.READ_ERROR, TrackingRecovery.forSession(true, failed, status))
        assertEquals(TrackingRecovery.READ_ERROR, TrackingRecovery.forSession(true, connected.copy(poseReadFailed = true), status))
        val waiting = connected.copy(poseReadFailed = true, poseRetryPending = true)
        assertEquals(TrackingRecovery.RETRYING, TrackingRecovery.forSession(true, waiting, status))
        assertEquals(TrackingRecovery.DISCONNECTED, TrackingRecovery.forSession(true, waiting.copy(present = false), status))
        assertEquals(TrackingRecovery.DISCONNECTED, TrackingRecovery.forSession(true, failed.copy(present = false), status))
        assertNull(TrackingRecovery.forSession(false, failed, status))
        assertNull(TrackingRecovery.forSession(true, connected, status))
    }

    @Test fun restartingTheControlLinkWithGlassesPresentIsNotAnUnplug() {
        val restarting = connected.copy(connected = false)
        val previous = SpatialTrackingStatus(trackingValid = true, headFresh = true)
        assertEquals(TrackingRecovery.LOST, TrackingRecovery.forSession(true, restarting, previous))
        assertNull(TrackingRecovery.forSession(true, connected, previous))
    }

    @Test fun periodicStatusRefreshDetectsExpiryWithoutAnotherPoseCallback() {
        val time=1_000_000_000L
        val session=SpatialTracking.session
        try {
            session.reset(91,1.6f)
            session.accept(SpatialSample(SpatialPose(),time,91,true))
            SpatialTracking.refreshStatus(time)
            assertTrue(SpatialTracking.status.value.headFresh)
            assertNull(TrackingRecovery.forSession(true, connected, SpatialTracking.status.value))
            SpatialTracking.refreshStatus(time+100_000_001)
            assertFalse(SpatialTracking.status.value.headFresh)
            assertEquals(TrackingRecovery.LOST, TrackingRecovery.forSession(true, connected, SpatialTracking.status.value))
            session.accept(SpatialSample(SpatialPose(),time+110_000_000,91,true))
            SpatialTracking.refreshStatus(time+110_000_000)
            assertNull(TrackingRecovery.forSession(true, connected, SpatialTracking.status.value))
        } finally {
            session.reset(92,1.6f)
            SpatialTracking.refreshStatus(time+200_000_000)
        }
    }

    @Test fun healthyAndNonSpatialSessionsNeverShowRecovery() {
        assertNull(TrackingRecovery.forSession(true, connected, SpatialTrackingStatus(trackingValid=true,headFresh=true)))
        assertNull(TrackingRecovery.forSession(false, GlassesState(), SpatialTrackingStatus()))
        assertEquals(TrackingRecovery.DISCONNECTED, TrackingRecovery.forSession(true, GlassesState(), SpatialTrackingStatus(trackingValid=true)))
    }

    @Test fun pendingRecenterStillRequiresLookingAroundUntilHeadTrackingReturns() {
        val pending=SpatialTrackingStatus(recenterPending=true,needsRecenter=true)
        assertEquals(TrackingRecovery.LOST, TrackingRecovery.forSession(true, connected, pending))
        assertEquals(TrackingRecovery.STABILIZING, TrackingRecovery.forSession(true, connected, pending.copy(headFresh=true)))
        assertNull(TrackingRecovery.forSession(true, connected, pending.copy(headFresh=true,trackingValid=true,recenterPending=false,needsRecenter=false)))
    }

    @Test fun newTrackingFrameExplainsTheRequiredRecenter() {
        val changed=SpatialTrackingStatus(needsRecenter=true,headFresh=true)
        assertEquals(TrackingRecovery.RECENTER, TrackingRecovery.forSession(true, connected, changed))
        assertEquals(TrackingRecovery.LOST, TrackingRecovery.forSession(true, connected, changed.copy(headFresh=false)))
    }
}
