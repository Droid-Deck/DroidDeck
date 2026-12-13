package com.droiddeck.launcher.storage

import android.app.Application
import android.os.Looper
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class StorageStateTest {
    private val app get() = RuntimeEnvironment.getApplication()

    private fun sampleReport(at: Long = System.currentTimeMillis()) = StorageReport(
        at = at,
        total = 64L shl 30,
        free = 32L shl 30,
        buckets = Bucket.entries.associateWith { 0L },
        prefixes = 0L,
        shaders = 0L,
        workshop = 0L,
        flatpak = 0L,
        games = emptyList(),
        tools = emptyList(),
        leftovers = emptyList(),
        logs = emptyList(),
        logBytes = 0L,
        components = emptyList(),
        flatpakApps = emptyList(),
        flatpakRuntimes = 0L,
        kept = emptyList(),
        leftoversChecked = true,
    )

    private fun awaitMain(predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (predicate()) return
            Thread.sleep(10)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("Timed out waiting for StorageState condition", predicate())
    }

    @Before fun resetBefore() {
        StorageState.resetForTest()
        StorageSummary.file(app.filesDir).delete()
    }

    @After fun resetAfter() {
        StorageState.resetForTest()
        StorageSummary.file(app.filesDir).delete()
    }

    @Test fun refreshRecordsScanErrorAndClearsScanningThenRecoversOnRetry() {
        val attempts = AtomicInteger(0)
        StorageState.scanner = {
            if (attempts.incrementAndGet() == 1) throw IllegalStateException("broken scan")
            sampleReport()
        }

        StorageState.refresh(app)
        awaitMain { !StorageState.scanning }

        assertNull(StorageState.report)
        assertEquals("broken scan", StorageState.scanError)

        StorageState.refresh(app, force = true)
        awaitMain { !StorageState.scanning && StorageState.report != null }

        assertNotNull(StorageState.report)
        assertNull(StorageState.scanError)
    }

    @Test fun cleanClearsCleaningAndReportsErrorWhenPreScanThrows() {
        val report = sampleReport()
        StorageState.setTestSnapshot(report = report, saved = StorageSummary.of(report))
        StorageState.scanner = { throw IllegalStateException("scan exploded") }

        val doneCalled = AtomicBoolean(false)
        var freedResult: Long? = -1L
        StorageState.clean(app, setOf(CleanItem.LOGS)) { freed ->
            freedResult = freed
            doneCalled.set(true)
        }
        awaitMain { doneCalled.get() && !StorageState.cleaning }

        assertFalse(StorageState.cleaning)
        assertFalse(StorageState.busy)
        assertNull(freedResult)
        assertEquals("scan exploded", StorageState.lastError)
    }

    @Test fun cleanClearsCleaningAndInvokesCallbackWhenPostScanThrows() {
        val report = sampleReport()
        StorageState.setTestSnapshot(report = report, saved = StorageSummary.of(report))
        val calls = AtomicInteger(0)
        StorageState.scanner = {
            if (calls.incrementAndGet() == 1) report else throw RuntimeException("rescan failed")
        }

        val doneCalled = AtomicBoolean(false)
        var freedResult: Long? = null
        StorageState.clean(app, setOf(CleanItem.LOGS)) { freed ->
            freedResult = freed
            doneCalled.set(true)
        }
        awaitMain { doneCalled.get() && !StorageState.cleaning }

        assertFalse(StorageState.cleaning)
        assertFalse(StorageState.busy)
        assertTrue(doneCalled.get())
        assertEquals(0L, freedResult)
        assertEquals(0L, StorageState.lastFreed)
        assertEquals(report, StorageState.report)
        assertEquals("rescan failed", StorageState.scanError)
    }
}
