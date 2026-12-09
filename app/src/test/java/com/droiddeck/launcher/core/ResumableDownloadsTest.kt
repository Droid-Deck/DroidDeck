package com.droiddeck.launcher.core

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ResumableDownloadsTest {
    @get:Rule val temp = TemporaryFolder()

    private fun key(c: Char) = c.toString().repeat(64)
    private fun validator(part: File) = File(part.path + ".resume.properties")

    @Test fun lastActivityComesFromThePartialBeforeItsValidator() {
        val dir = temp.root
        val now = System.currentTimeMillis()
        val cutoff = now - ResumableDownloads.LIFETIME_MS
        val old = cutoff - 86_400_000
        val fresh = File(dir, "${key('a')}.part").apply { writeText("retry") }
        val freshValidator = validator(fresh).apply { writeText("ETag"); assertTrue(setLastModified(old)) }
        val stale = File(dir, "${key('b')}.part").apply { writeText("stale"); assertTrue(setLastModified(old)) }
        val staleValidator = validator(stale).apply { writeText("ETag") }
        val orphan = File(dir, "${key('c')}.part.resume.properties").apply { writeText("ETag"); assertTrue(setLastModified(old)) }
        val recentOrphan = File(dir, "${key('d')}.part.resume.properties").apply { writeText("ETag") }

        ResumableDownloads.expire(dir, cutoff)

        assertTrue(fresh.exists())
        assertTrue(freshValidator.exists())
        assertFalse(stale.exists())
        assertFalse(staleValidator.exists())
        assertFalse(orphan.exists())
        assertTrue(recentOrphan.exists())
    }

    @Test fun cleanupSkipsAnOwnedPartial() {
        val dir = temp.root
        val ready = CountDownLatch(1)
        val release = CountDownLatch(1)
        val key = key('e')
        val part = File(dir, "$key.part")
        val worker = thread {
            ResumableDownloads.withPartial(dir, key) {
                it.writeText("active")
                it.setLastModified(1000L)
                ready.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
        }
        try {
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            ResumableDownloads.expire(dir, System.currentTimeMillis())
            assertTrue(part.exists())
        } finally {
            release.countDown()
            worker.join()
        }
        ResumableDownloads.expire(dir, System.currentTimeMillis())
        assertFalse(part.exists())
    }
}
