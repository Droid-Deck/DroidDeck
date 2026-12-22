package com.droiddeck.launcher.runtime

import android.content.Intent
import android.os.Binder
import android.os.DeadObjectException
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowProcess

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class GuestWorkersQuitTest {
    @Test
    fun aWorkerWithNoProgramEndsItsProcessWhenAsked() {
        val worker = Robolectric.buildService(GuestWorker0::class.java).create().get().onBind(Intent())
        assertFalse(ShadowProcess.wasKilled(Process.myPid()))

        assertTrue(GuestWorkers.quit(worker))

        assertTrue(ShadowProcess.wasKilled(Process.myPid()))
    }

    @Test
    fun aWorkerThatCannotBeAskedIsLeftToTheCaller() {
        val dead = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean = throw DeadObjectException()
        }

        assertFalse(GuestWorkers.quit(null))
        assertFalse(GuestWorkers.quit(dead))
        assertFalse(ShadowProcess.wasKilled(Process.myPid()))
    }

    @Test
    fun theQuitCodeIsNotTheRunCode() {
        assertFalse(GuestWorker.QUIT == GuestWorker.RUN)
        assertTrue(GuestWorker.QUIT <= IBinder.LAST_CALL_TRANSACTION)
    }

    @Test
    fun launchWorkersScaleWithLiveAvailableMemoryAndShedOnLowMemory() {
        val threshold = 256L shl 20
        assertEquals(2, GuestWorkers.launchWorkersForHeadroom(GuestWorkers.MemoryHeadroom(1L shl 30, threshold, false)))
        assertEquals(4, GuestWorkers.launchWorkersForHeadroom(GuestWorkers.MemoryHeadroom(2L shl 30, threshold, false)))
        assertEquals(10, GuestWorkers.launchWorkersForHeadroom(GuestWorkers.MemoryHeadroom(4L shl 30, threshold, false)))
        assertEquals(16, GuestWorkers.launchWorkersForHeadroom(GuestWorkers.MemoryHeadroom(8L shl 30, threshold, false)))
        assertEquals(2, GuestWorkers.launchWorkersForHeadroom(GuestWorkers.MemoryHeadroom(4L shl 30, threshold, true)))
        assertEquals(16, GuestWorkers.launchWorkersForHeadroom(null))

        assertEquals(0, GuestWorkers.warmCapForHeadroom(GuestWorkers.MemoryHeadroom(2L shl 30, threshold, true), 16))
        assertEquals(4, GuestWorkers.warmCapForHeadroom(GuestWorkers.MemoryHeadroom(2L shl 30, threshold, false), 16))
        assertEquals(2, GuestWorkers.warmCapForHeadroom(GuestWorkers.MemoryHeadroom(2L shl 30, threshold, false), 2))
        assertEquals(0, GuestWorkers.warmCapForHeadroom(GuestWorkers.MemoryHeadroom(8L shl 30, threshold, false), 0))
        assertEquals(16, GuestWorkers.warmCapForHeadroom(null, 16))
    }
}
