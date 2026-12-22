package com.droiddeck.launcher.runtime

import android.os.Parcel
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class GuestWorkersSchedulingTest {
    @Test
    fun runSchedulingRoundTripsNullAndPinnedAffinityMasks() {
        val mask = byteArrayOf(0x38, 0, 0, 0, 0, 0, 0, 0)
        val parcel = Parcel.obtain()
        try {
            GuestWorker.writeRunScheduling(parcel, -2, null)
            GuestWorker.writeRunScheduling(parcel, 10, mask)
            parcel.setDataPosition(0)

            val first = GuestWorker.readRunScheduling(parcel)
            assertEquals(-2, first.first)
            assertNull(first.second)

            val second = GuestWorker.readRunScheduling(parcel)
            assertEquals(10, second.first)
            assertArrayEquals(mask, second.second)
            assertEquals(0, parcel.dataAvail())
        } finally {
            parcel.recycle()
        }
    }

    @Test
    fun runSchedulingLeavesTrailingFrameAcquireReceiptTagIntact() {
        val mask = byteArrayOf(0xc0.toByte(), 0, 0, 0, 0, 0, 0, 0)
        for (affinity in listOf(null, mask)) {
            val parcel = Parcel.obtain()
            try {
                GuestWorker.writeRunScheduling(parcel, 0, affinity)
                parcel.writeInt(FrameAcquireWorkerProbe.RECEIPT_TAG)
                parcel.setDataPosition(0)

                val (nice, readAffinity) = GuestWorker.readRunScheduling(parcel)
                assertEquals(0, nice)
                if (affinity == null) assertNull(readAffinity) else assertArrayEquals(affinity, readAffinity)
                assertEquals(Int.SIZE_BYTES, parcel.dataAvail())
                assertEquals(FrameAcquireWorkerProbe.RECEIPT_TAG, parcel.readInt())
                assertEquals(0, parcel.dataAvail())
            } finally {
                parcel.recycle()
            }
        }
    }
}
