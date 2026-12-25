package com.droiddeck.launcher.session

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StartStallWatchTest {
    private val release = CountDownLatch(1)

    private fun blocked() = Thread({ release.await(10, TimeUnit.SECONDS) }, "session-start").apply { start() }

    @Test fun aStartThatDoesNotOpenItsFolderIsRecordedWithItsStack() {
        val records = mutableListOf<Map<String, Any?>>()
        val starting = blocked()

        StartStallWatch.watch(starting, { false }, listOf(20L, 40L), record = { records.add(it) }).join(5_000)
        release.countDown()

        assertEquals(listOf(20L, 40L), records.map { it["ms"] })
        assertTrue(records[0]["starting"].toString().startsWith("session-start "))
        assertTrue(records[0]["starting"].toString().contains("CountDownLatch"))
    }

    @Test fun anOpenedOrFinishedStartIsNotRecorded() {
        val records = mutableListOf<Map<String, Any?>>()
        StartStallWatch.watch(blocked(), { true }, listOf(20L), record = { records.add(it) }).join(5_000)
        release.countDown()
        StartStallWatch.watch(Thread {}.apply { start(); join() }, { false }, listOf(20L), record = { records.add(it) })
            .join(5_000)

        assertTrue(records.isEmpty())
    }
}
