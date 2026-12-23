package com.droiddeck.launcher.session

import com.droiddeck.launcher.core.GameUpscaler
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class FetchQueueTest {
    @Test fun aRequestGetsItsOwnResultWhateverItWaitedBehind() {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val release = CountDownLatch(1)
        val finished = CountDownLatch(4)
        val queue = FetchQueue<String>("test-fetch")
        fun ask(key: String) = queue.add(key, onWait = { events += "wait $key" }, onDone = { ok ->
            events += "$key $ok"
            finished.countDown()
        }) {
            events += "fetch $key"
            if (key == "first") release.await(10, TimeUnit.SECONDS)
            if (key == "throws") error("no network")
            key == "npu"
        }
        ask("first")
        ask("throws")
        ask("npu")
        ask("npu")
        release.countDown()
        assertTrue(finished.await(10, TimeUnit.SECONDS))
        assertEquals(listOf("wait throws", "wait npu", "wait npu"), events.filter { it.startsWith("wait") })
        assertEquals(
            listOf("fetch first", "first false", "fetch throws", "throws false", "fetch npu", "npu true", "npu true"),
            events.filterNot { it.startsWith("wait") },
        )
    }

    @Test fun itFetchesAgainAfterItRanDry() {
        val queue = FetchQueue<Int>("test-fetch")
        repeat(3) { key ->
            val done = CountDownLatch(1)
            queue.add(key, onDone = { done.countDown() }) { true }
            assertTrue(done.await(10, TimeUnit.SECONDS))
        }
    }

    @Test fun theScalingFiltersFilesHaveAStateOfTheirOwn() {
        assertNotSame(UpscaleComponent.state, UpscaleComponent.filterState)
        assertSame(UpscaleComponent.filterState, UpscaleComponent.stateOf(setOf(UpscaleComponent.Group.NPU)))
        for (engine in GameUpscaler.Engine.entries) {
            assertSame(UpscaleComponent.state, UpscaleComponent.stateOf(UpscaleComponent.groups(engine, npu = true)))
        }
    }

    @Test fun aGamesDownloadEndsTheFiltersEarlierFailure() {
        val filter = UpscaleComponent.stateOf(setOf(UpscaleComponent.Group.NPU))
        val before = filter.value
        try {
            val failed = UpscaleComponent.State.Failed("no network")
            filter.value = failed
            UpscaleComponent.filesArrived(setOf(UpscaleComponent.Group.CORE))
            assertEquals(failed, filter.value)
            UpscaleComponent.filesArrived(setOf(UpscaleComponent.Group.CORE, UpscaleComponent.Group.NPU))
            assertEquals(UpscaleComponent.State.Ready, filter.value)
            val downloading = UpscaleComponent.State.Downloading(0.5f)
            filter.value = downloading
            UpscaleComponent.filesArrived(setOf(UpscaleComponent.Group.CORE, UpscaleComponent.Group.NPU))
            assertEquals(downloading, filter.value)
        } finally {
            filter.value = before
        }
    }
}
