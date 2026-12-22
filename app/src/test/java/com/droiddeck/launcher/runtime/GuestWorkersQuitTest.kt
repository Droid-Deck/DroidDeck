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
    fun launchWorkersScaleDownOnEightGbAndSmallerDevices() {
        assertEquals(4, GuestWorkers.launchWorkersForRamBytes(4096L shl 20))
        assertEquals(4, GuestWorkers.launchWorkersForRamBytes(7500L shl 20))
        assertEquals(4, GuestWorkers.launchWorkersForRamBytes(GuestWorkers.LOW_RAM_THRESHOLD_BYTES))
        assertEquals(16, GuestWorkers.launchWorkersForRamBytes(GuestWorkers.LOW_RAM_THRESHOLD_BYTES + 1L))
        assertEquals(16, GuestWorkers.launchWorkersForRamBytes(12_000L shl 20))
        assertEquals(16, GuestWorkers.launchWorkersForRamBytes(0L))
    }
}
