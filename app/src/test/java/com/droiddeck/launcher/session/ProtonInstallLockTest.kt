package com.droiddeck.launcher.session

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock

class ProtonInstallLockTest {
    @Test fun stoppingWhilePrefetchOwnsTheLockDoesNotWaitForPrefetch() {
        val lock = ReentrantLock()
        val waiting = CountDownLatch(1)
        val cancelled = AtomicBoolean()
        val startup = FutureTask {
            acquireProtonInstallLock(lock) {
                waiting.countDown()
                cancelled.get()
            }.also { if (it) lock.unlock() }
        }
        lock.lock()
        try {
            Thread(startup).start()
            assertTrue(waiting.await(2, TimeUnit.SECONDS))
            cancelled.set(true)
            assertFalse(startup.get(2, TimeUnit.SECONDS))
            assertTrue(lock.isHeldByCurrentThread)
        } finally {
            lock.unlock()
        }
    }

    @Test fun anUncancelledInstallAcquiresTheLock() {
        val lock = ReentrantLock()
        assertTrue(acquireProtonInstallLock(lock) { false })
        try {
            assertTrue(lock.isHeldByCurrentThread)
        } finally {
            lock.unlock()
        }
    }
}
