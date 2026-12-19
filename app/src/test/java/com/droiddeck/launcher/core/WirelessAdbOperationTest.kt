package com.droiddeck.launcher.core

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class WirelessAdbOperationTest {
    @Test
    fun cancellationBeforeCommitPreservesTheRecoveryMarkerAndSnapshot() {
        val operation = WirelessAdbFix.Operation()
        var publications = 0
        operation.cancel()

        assertThrows(IllegalStateException::class.java) { operation.commit { publications++ } }
        assertEquals(0, publications)
        assertFalse(operation.isCurrent())
    }

    @Test
    fun cancellationDefersIdleUntilTheAdmittedCommandReturnsAndRejectsAnotherWrite() {
        val operation = WirelessAdbFix.Operation()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val idle = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val command = executor.submit {
                operation.command {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    WirelessAdbFix.ShellResult(0, "")
                }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            operation.cancel { idle.countDown() }
            assertFalse(operation.isCurrent())
            assertEquals(1L, idle.count)
            release.countDown()
            command.get(5, TimeUnit.SECONDS)
            assertEquals(0L, idle.count)
            assertThrows(IllegalStateException::class.java) {
                operation.command { throw AssertionError("Command started after cancellation") }
            }
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun failedCommandReleasesPendingCancellation() {
        val operation = WirelessAdbFix.Operation()
        var idle = false
        assertThrows(java.io.IOException::class.java) {
            operation.command {
                operation.cancel { idle = true }
                assertFalse(idle)
                throw java.io.IOException("connection closed")
            }
        }
        assertTrue(idle)
    }

    @Test
    fun cancellationCannotFinishInTheMiddleOfResultPublication() {
        val operation = WirelessAdbFix.Operation()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val cancelEntered = CountDownLatch(1)
        val publications = AtomicInteger()
        val executor = Executors.newFixedThreadPool(2)
        try {
            val commit = executor.submit {
                operation.commit {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    publications.incrementAndGet()
                }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val cancel = executor.submit {
                cancelEntered.countDown()
                operation.cancel()
            }
            assertTrue(cancelEntered.await(5, TimeUnit.SECONDS))
            assertThrows(TimeoutException::class.java) { cancel.get(100, TimeUnit.MILLISECONDS) }
            release.countDown()
            commit.get(5, TimeUnit.SECONDS)
            cancel.get(5, TimeUnit.SECONDS)

            assertEquals(1, publications.get())
            assertFalse(operation.isCurrent())
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }
}
