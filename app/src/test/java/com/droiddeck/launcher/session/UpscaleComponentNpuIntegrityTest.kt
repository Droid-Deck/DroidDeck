package com.droiddeck.launcher.session

import com.droiddeck.launcher.files.FileStamp
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UpscaleComponentNpuIntegrityTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun sameSizeCorruptNpuRuntimeIsNotReady() {
        val file = tmp.newFile("libQnnHtp.so")
        val trusted = "trusted qnn library"
        file.writeText(trusted)
        val expected = MessageDigest.getInstance("SHA-256")
            .digest(trusted.toByteArray()).joinToString("") { "%02x".format(it) }
        val data = UpscaleComponent.DataFile(
            UpscaleComponent.Group.NPU, file.name, "", expected, trusted.length.toLong()
        )

        assertTrue(UpscaleComponent.dataFileReady(file, data))
        file.writeText("trusteD qnn library")
        assertEquals(trusted.length.toLong(), file.length())
        assertFalse(UpscaleComponent.dataFileReady(file, data))
    }

    @Test fun aVerifiedFileIsReadAgainOnlyOnceItHasChanged() {
        val file = tmp.newFile("libQnnHtp.so").apply { writeText("1234") }
        val data = UpscaleComponent.DataFile(UpscaleComponent.Group.NPU, file.name, "", "right", 4)
        var stamp = FileStamp(1, 4, 1_000_000_001L, isFile = true, isDirectory = false)
        var contents = "right"
        var now = 1_000L
        var reads = 0
        fun ready() = UpscaleComponent.dataFileReady(file, data, { stamp }, { now }) { reads++; contents }

        repeat(3) { assertTrue(ready()) }
        assertEquals("written just now: it may change again under the same time", 3, reads)
        now += 60_000
        repeat(3) { assertTrue(ready()) }
        assertEquals(4, reads)
        stamp = stamp.copy(modifiedNs = 2_000_000_001L)
        contents = "wrong"
        repeat(2) { assertFalse(ready()) }
        assertEquals(6, reads)
        contents = "right"
        assertTrue(ready())
    }

    @Test fun filesAreCheckedOffTheCallersThreadAndDoNotWaitForADownload() {
        val npu = setOf(UpscaleComponent.Group.NPU)
        val core = setOf(UpscaleComponent.Group.CORE)
        val checks = FetchQueue<Set<UpscaleComponent.Group>>("test-check")
        val fetches = FetchQueue<Set<UpscaleComponent.Group>>("test-fetch")
        val before = listOf(npu, core).map { UpscaleComponent.stateOf(it).value }
        val downloaded = CountDownLatch(1)
        val gameDone = CountDownLatch(1)
        val filterDone = CountDownLatch(1)
        val checkedOn = AtomicReference<Thread>()
        try {
            UpscaleComponent.ensure(core, checks, fetches, { gameDone.countDown() }, check = { false }) {
                downloaded.await(10, TimeUnit.SECONDS)
            }
            UpscaleComponent.ensure(npu, checks, fetches, { if (it) filterDone.countDown() },
                check = { checkedOn.set(Thread.currentThread()); true }) { error("nothing to fetch") }
            assertTrue(filterDone.await(5, TimeUnit.SECONDS))
            assertEquals(1, gameDone.count)
            assertNotSame(Thread.currentThread(), checkedOn.get())
            assertEquals(UpscaleComponent.State.Ready, UpscaleComponent.stateOf(npu).value)
            downloaded.countDown()
            assertTrue(gameDone.await(5, TimeUnit.SECONDS))
        } finally {
            downloaded.countDown()
            listOf(npu, core).forEachIndexed { i, groups -> UpscaleComponent.stateOf(groups).value = before[i] }
        }
    }
}
