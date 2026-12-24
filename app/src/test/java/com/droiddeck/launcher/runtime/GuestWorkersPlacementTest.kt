package com.droiddeck.launcher.runtime

import android.content.Intent
import android.os.Binder
import android.os.DeadObjectException
import android.os.Parcel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class GuestWorkersPlacementTest {
    private fun cgroup(cpuset: String, cpu: String, controller: String = "cpu") =
        "4:memory:/\n3:cpuset:$cpuset\n2:$controller:$cpu\n1:blkio:/\n0::/uid_10114/pid_14908\n"

    private fun answering(value: Int?) = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != GuestWorker.PLACED || value == null) return false
            reply?.writeInt(value)
            return true
        }
    }

    @Test
    fun onlyTheTopAppsCoresWithTheForegroundsShareAreMisplaced() {
        assertTrue(GuestWorker.misplaced(cgroup("/top-app", "/foreground")))
        assertTrue(GuestWorker.misplaced(cgroup("/top-app", "/foreground", "cpu,cpuacct")))
        assertTrue(GuestWorker.misplaced(cgroup("/top-app", "/foreground", "schedtune")))
        assertFalse(GuestWorker.misplaced(cgroup("/top-app", "/top-app")))
        assertFalse(GuestWorker.misplaced(cgroup("/top-app", "/")))
    }

    @Test
    fun anAppInTheBackgroundOrAnotherLayoutIsLeftAlone() {
        assertFalse(GuestWorker.misplaced(cgroup("/foreground", "/foreground")))
        assertFalse(GuestWorker.misplaced(cgroup("/background", "/background")))
        assertFalse(GuestWorker.misplaced("0::/uid_10114/pid_14908\n"))
        assertFalse(GuestWorker.misplaced(""))
    }

    @Test
    fun aWorkerSaysWhereItIsAndOneThatCannotIsUsed() {
        val dead = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean = throw DeadObjectException()
        }
        assertTrue(GuestWorkers.placed(answering(1)))
        assertFalse(GuestWorkers.placed(answering(0)))
        assertTrue(GuestWorkers.placed(answering(null)))
        assertTrue(GuestWorkers.placed(dead))
        assertTrue(GuestWorkers.placed(null))
    }

    @Test
    fun theWorkerItselfAnswers() {
        val worker = Robolectric.buildService(GuestWorker0::class.java).create().get().onBind(Intent())
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            assertTrue(worker.transact(GuestWorker.PLACED, data, reply, 0))
            reply.setDataPosition(0)
            assertEquals(1, reply.readInt())
        } finally {
            data.recycle()
            reply.recycle()
        }
    }
}
