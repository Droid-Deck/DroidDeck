package com.droiddeck.launcher.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryStallTest {
    @Test fun aFullStallWhileTheKillerRunsCounts() {
        assertTrue(MemoryStall.stalling(
            "some avg10=3.86 avg60=1.20 avg300=0.40 total=9123456\nfull avg10=3.51 avg60=1.02 avg300=0.33 total=8123456\n"))
    }

    @Test fun anIdleDeviceDoesNotCount() {
        assertFalse(MemoryStall.stalling(
            "some avg10=0.12 avg60=0.05 avg300=0.01 total=123456\nfull avg10=0.00 avg60=0.00 avg300=0.00 total=23456\n"))
    }

    @Test fun reclaimWithoutAFullStallDoesNotCount() {
        assertFalse(MemoryStall.stalling(
            "some avg10=8.00 avg60=2.00 avg300=0.50 total=623456\nfull avg10=0.20 avg60=0.05 avg300=0.01 total=23456\n"))
    }

    @Test fun aKernelWithoutPressureFilesDoesNotCount() {
        assertFalse(MemoryStall.stalling(""))
        assertFalse(MemoryStall.stalling("some avg10=5.00 avg60=1.00 avg300=0.10 total=1\n"))
    }
}
