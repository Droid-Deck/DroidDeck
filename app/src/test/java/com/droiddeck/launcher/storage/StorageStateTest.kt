package com.droiddeck.launcher.storage

import android.app.Application
import android.os.Looper
import com.droiddeck.launcher.runtime.LinuxRuntime
import org.json.JSONObject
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
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class StorageStateTest {
    private val app get() = RuntimeEnvironment.getApplication()

    private fun sampleReport(
        at: Long = System.currentTimeMillis(), tools: List<ToolUsage> = emptyList(), games: List<GameUsage> = emptyList(),
        leftovers: List<Leftover> = emptyList(), logs: List<File> = emptyList(),
    ) = StorageReport(
        at = at,
        total = 64L shl 30,
        free = 32L shl 30,
        buckets = Bucket.entries.associateWith { 0L },
        prefixes = 0L,
        shaders = 0L,
        workshop = 0L,
        flatpak = 0L,
        games = games,
        tools = tools,
        leftovers = leftovers,
        logs = logs,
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

    @Test fun removingUnusedBuildsForgetsTheirInstallRecords() {
        val steam = File(LinuxRuntime.rootDir(app), "root/.local/share/Steam")
        val build = File(steam, "compatibilitytools.d/DroidDeck-Proton 11-11.4")
        val records = File(app.filesDir, "proton-extras.json")
        for ((item, reason) in listOf(CleanItem.OLD_TOOLS to ToolReason.OLD_RUNTIME, CleanItem.UNUSED_CUSTOM to ToolReason.CUSTOM)) {
            build.mkdirs()
            records.writeText(JSONObject().put(build.name, "DroidDeck-Proton-11-11.4").toString())
            val report = sampleReport(tools = listOf(ToolUsage(build.name, build.name, 1L, ToolState.UNUSED, reason, 0, false, emptyList(), listOf(build))))
            StorageState.setTestSnapshot(report = report, saved = StorageSummary.of(report))
            StorageState.scanner = { report }
            val done = AtomicBoolean(false)
            StorageState.clean(app, setOf(item)) { done.set(true) }
            awaitMain { done.get() && !StorageState.cleaning }
            assertFalse(build.exists())
            assertFalse(JSONObject(records.readText()).has(build.name))
        }
        records.delete()
    }

    @Test fun keptGameFilesSurviveCleanupUntilTheToggleIsOff() {
        StorageState.setKeepGameFiles(app, true)
        val root = File(app.filesDir, "game-files")
        val prefix = File(root, "compatdata/10")
        val unsure = File(root, "compatdata/20")
        val shaders = File(root, "shadercache/30")
        val log = File(root, "log")
        fun make() = listOf(prefix, unsure, shaders, log).forEach { it.mkdirs(); File(it, "data").writeText("x") }
        val report = sampleReport(
            games = listOf(GameUsage(30, "Game", null, "Internal", true, 0L, 1L, 0L, 4L, 0L, listOf(shaders))),
            leftovers = listOf(Leftover(10L, prefix, null, 1L, safe = true), Leftover(20L, unsure, null, 2L, safe = false)),
            logs = listOf(log),
        )
        StorageState.scanner = { report }
        val items = setOf(CleanItem.LEFTOVERS, CleanItem.LEFTOVERS_UNSURE, CleanItem.SHADERS, CleanItem.LOGS)
        fun clean() {
            val done = AtomicBoolean(false)
            StorageState.clean(app, items) { done.set(true) }
            awaitMain { done.get() && !StorageState.cleaning }
        }

        make()
        clean()
        assertTrue(prefix.exists() && unsure.exists() && shaders.exists())
        assertFalse(log.exists())
        assertEquals(0L, StorageState.safeBytes(report))

        StorageState.setKeepGameFiles(app, false)
        make()
        assertEquals(1L, StorageState.safeBytes(report))
        clean()
        assertFalse(prefix.exists() || unsure.exists() || shaders.exists())
        root.deleteRecursively()
        StorageState.setKeepGameFiles(app, true)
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
