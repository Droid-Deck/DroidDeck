package com.droiddeck.launcher.session

import com.droiddeck.launcher.assumeFilePermissionsEnforced
import com.droiddeck.launcher.core.LogRedactor
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.After
import org.junit.Before
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipFile

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class SessionLogShareTest {
    @get:Rule val tmp = TemporaryFolder()

    @Before fun installSecureSourceOpener() = installJvmSecureSourceOpener()

    @After fun resetSourceOpener() = resetSecureSourceOpener()

    private val secret = "GET /x?sessionid=abcdef123456 200"
    private val leaked = "abcdef123456"

    @Test fun clearStandalonePreservesAnActivelyRecordingBenchmark() {
        val context = RuntimeEnvironment.getApplication()
        val originalConsent = SessionPrefs.performanceBenchmarkLogs(context)
        val folder = File(com.droiddeck.launcher.runtime.LinuxRuntime.logDir(context),
            "9999-12-31-03-active-benchmark-clear").apply { mkdirs() }
        SessionPrefs.setPerformanceBenchmarkLogs(context, true)
        var active: File? = null
        try {
            SessionPerformanceLog.start(context, folder)
            val token = SessionPerformanceLog.clearToken(context)
            active = token.output
            assertTrue(active != null && active.isFile)
            SessionPerformanceLog.clearStandalone(context, token)
            assertTrue("Clear Logs must not stop or delete an opted-in active recording", active!!.isFile)
            assertTrue(active!!.readText().startsWith("elapsed_ms,interval_seconds"))
        } finally {
            SessionPerformanceLog.stop(context, preserveCsvOnly = false)
            active?.let { file ->
                file.delete()
                File(file.parentFile, file.name + ".recorder").delete()
                File(file.parentFile, file.name + ".opted-out").delete()
            }
            folder.deleteRecursively()
            SessionPrefs.setPerformanceBenchmarkLogs(context, originalConsent)
        }
    }

    @Test fun finishAbandonedDoesNotRepopulateADirectoryMarkedCleared() {
        val context = RuntimeEnvironment.getApplication()
        val folder = File(com.droiddeck.launcher.runtime.LinuxRuntime.logDir(context),
            "9999-12-31-04-cleared-before-collector").apply { mkdirs() }
        val marker = File(folder, ".diagnostics-cleared").apply { writeText("ordinary diagnostics intentionally cleared\\n") }
        val previousRunning = SessionState.running
        try {
            SessionState.running = false
            SessionArtifacts.finishAbandoned(context)
            assertTrue(marker.isFile)
            assertFalse(File(folder, "crash.log").exists())
            assertFalse(File(folder, "memory-pressure.log").exists())
            assertFalse(File(folder, SessionArtifacts.COMPLETE_MARKER).exists())
        } finally {
            SessionState.running = previousRunning
            folder.deleteRecursively()
        }
    }

    private fun zip(folder: File): Map<String, String> =
        ZipFile(SessionLogShare.zipFolder(RuntimeEnvironment.getApplication(), folder)!!).use { z ->
            z.entries().toList().associate { it.name.substringAfter('/') to z.getInputStream(it).bufferedReader().readText() }
        }

    private fun record(folder: File, vararg files: String, rules: Int = LogRedactor.RULES_VERSION) {
        File(folder, SessionArtifacts.SCRUBBED_TREE_MARKER).writeText(
            "rules $rules\n" + files.joinToString("") { val f = File(folder, it); "${f.length()}\t${f.lastModified()}\t$it\n" })
    }

    @Test fun staleClearTokenDoesNotDeleteReplacementAtRetainedPath() {
        val context = RuntimeEnvironment.getApplication()
        val session = File(SessionFiles.logDirectory(context), "2026-12-23-01-same-label").apply { mkdirs() }
        val replacement = File(session, SessionPerformanceLog.FILE).apply { writeText("replacement") }
        try {
            SessionPerformanceLog.clearStandalone(
                context,
                SessionPerformanceLog.ClearToken(-1L, replacement, emptySet()),
            )
            assertTrue(replacement.exists())
            assertEquals("replacement", replacement.readText())
        } finally {
            session.deleteRecursively()
        }
    }

    @Test fun clearStandaloneRemovesDetachedRetainedOutputWithMatchingFileIdentity() {
        val context = RuntimeEnvironment.getApplication()
        val session = File(SessionFiles.logDirectory(context), "2026-12-23-02-retained-benchmark").apply { mkdirs() }
        val retained = File(session, SessionPerformanceLog.FILE).apply {
            writeText("elapsed_ms,interval_seconds,fps_current\n1000,1,60\n")
        }
        val fileKey = java.nio.file.Files.readAttributes(
            retained.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java,
        ).fileKey()
        try {
            assertTrue(fileKey != null)
            SessionPerformanceLog.clearStandalone(
                context,
                SessionPerformanceLog.ClearToken(-1L, retained, emptySet(), fileKey),
            )
            assertFalse(retained.exists())
        } finally {
            session.deleteRecursively()
        }
    }

    @Test fun clearTokenCapturesRetainedSessionsAndTheirBenchmarkIdentityAtOneCutoff() {
        val context = RuntimeEnvironment.getApplication()
        val session = File(SessionFiles.logDirectory(context), "2026-12-23-03-clear-cutoff").apply { mkdirs() }
        val csv = File(session, SessionPerformanceLog.FILE).apply {
            writeText("elapsed_ms,interval_seconds,fps_current\n1000,1,60\n")
        }
        try {
            val token = SessionPerformanceLog.clearToken(context)
            assertTrue(session in token.sessionFolders)
            assertTrue(token.retainedBenchmarkFiles.any { it.file == csv && SessionPerformanceLog.isSameCapturedFile(it) })
            assertTrue(token.capturedAt > 0L)
        } finally {
            session.deleteRecursively()
        }
    }

    @Test fun capturedIdentitySurvivesShareRepairMutatingTheSameCsv() {
        val context = RuntimeEnvironment.getApplication()
        val session = File(SessionFiles.logDirectory(context), "2026-12-23-05-share-repair").apply { mkdirs() }
        val csv = File(session, SessionPerformanceLog.FILE).apply {
            writeText("elapsed_ms,interval_seconds,fps_current\n1000,1,60\n")
        }
        try {
            val token = SessionPerformanceLog.clearToken(context)
            val captured = token.retainedBenchmarkFiles.single { it.file == csv }
            csv.appendText("2000,1,60\n")
            assertTrue(SessionPerformanceLog.isSameCapturedFile(captured))
        } finally {
            session.deleteRecursively()
        }
    }

    @Test fun retirementPendingDoesNotPoisonAReplacementAtTheSamePath() {
        val context = RuntimeEnvironment.getApplication()
        val directory = File(SessionFiles.logDirectory(context), "2026-12-23-07-reused-benchmark").apply { mkdirs() }
        val csv = File(directory, SessionPerformanceLog.FILE).apply { writeText("old recording") }
        val moved = File(directory, "old-recording.csv")
        try {
            SessionPerformanceLog.markRetirementPending(csv)
            assertFalse(SessionPerformanceLog.isEligibleForSharing(csv))
            assertTrue(csv.renameTo(moved))
            csv.writeText("new independently consented recording")
            assertTrue(SessionPerformanceLog.isEligibleForSharing(csv))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun partialBenchmarkRetirementLeavesDurableMarkerThatRecoveryCanRecognize() {
        val context = RuntimeEnvironment.getApplication()
        val directory = File(SessionFiles.logDirectory(context), "2026-12-23-08-cleared-benchmark").apply { mkdirs() }
        val csv = File(directory, SessionPerformanceLog.FILE).apply { writeText("benchmark") }
        val ordinary = File(directory, "app.log").apply { writeText("ordinary log") }
        try {
            assertTrue(SessionArtifacts.clearOrdinaryLogsPreservingBenchmark(directory, csv))
            assertTrue(File(directory, ".diagnostics-cleared").isFile)
            assertFalse(ordinary.exists())
            assertTrue(csv.isFile)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun unprovenancedCsvIsNotExportedAsRecorderOutput() {
        val context = RuntimeEnvironment.getApplication()
        val originalConsent = SessionPrefs.performanceBenchmarkLogs(context)
        SessionPrefs.setPerformanceBenchmarkLogs(context, true)
        val session = File(SessionFiles.logDirectory(context), "2026-12-23-06-untrusted-benchmark").apply { mkdirs() }
        val csv = File(session, SessionPerformanceLog.FILE).apply {
            writeText("elapsed_ms,interval_seconds,fps_current\n1000,1,60\n")
        }
        File(session, SessionPerformanceLog.FILE + ".recorder").writeText("forged marker")
        try {
            assertNull(SessionLogShare.performanceCsv(context))
            assertTrue(csv.isFile)
        } finally {
            session.deleteRecursively()
            SessionPrefs.setPerformanceBenchmarkLogs(context, originalConsent)
        }
    }

    @Test fun capturedRetainedBenchmarkCanBeMarkedIneligibleWhenFolderDeletionIsDeferred() {
        val session = tmp.newFolder("2026-12-23-04-deferred-clear")
        val csv = File(session, SessionPerformanceLog.FILE).apply {
            writeText("elapsed_ms,interval_seconds,fps_current\n1000,1,60\n")
        }
        try {
            assertTrue(SessionPerformanceLog.markIneligibleForSharing(csv))
            assertFalse(SessionPerformanceLog.isEligibleForSharing(csv))
        } finally {
            session.deleteRecursively()
        }
    }

    @Test fun clearTokenRemovesPublicationFromCapturedInterruptedRecording() {
        val context = RuntimeEnvironment.getApplication()
        val originalConsent = SessionPrefs.performanceBenchmarkLogs(context)
        SessionPrefs.setPerformanceBenchmarkLogs(context, true)
        val directory = File(SessionFiles.logDirectory(context), SessionPerformanceLog.BENCHMARKS_DIR).apply { mkdirs() }
        val base = "clear-captured-${java.util.UUID.randomUUID()}"
        val source = File(directory, ".${base}.recording")
        source.writeText("elapsed_ms,interval_seconds,fps_current\n1000,1,60\n")
        SessionPerformanceLog.writeRecorderMarker(context, source)
        try {
            val token = SessionPerformanceLog.clearToken(context)
            SessionPerformanceLog.recoverInterrupted(context)
            assertFalse(source.exists())
            assertTrue(directory.listFiles { file -> file.name.startsWith("${base}-") && file.extension == "csv" }?.isNotEmpty() == true)

            SessionPerformanceLog.clearStandalone(context, token)

            assertTrue(directory.listFiles { file -> file.name.startsWith("${base}-") && file.extension == "csv" }?.isEmpty() != false)
            assertTrue(directory.listFiles { file -> file.name.startsWith("${base}-") && file.name.endsWith(".recorder") }?.isEmpty() != false)
        } finally {
            source.delete()
            directory.listFiles { file -> file.name.startsWith("${base}-") }?.forEach { it.delete() }
            SessionPrefs.setPerformanceBenchmarkLogs(context, originalConsent)
        }
    }

    @Test fun clearLogsRemovesOrdinaryFilesWhenBenchmarkRetirementFails() {
        val context = RuntimeEnvironment.getApplication()
        val session = File(SessionFiles.logDirectory(context), "2099-12-31-99-clear-benchmark-fallback").apply { mkdirs() }
        val csv = File(session, SessionPerformanceLog.FILE).apply {
            writeText("elapsed_ms,interval_seconds,fps_current\n1000,1,60\n")
        }
        val ordinaryLog = File(session, "app.log").apply { writeText("ordinary session log") }
        val nestedLog = File(session, "nested/wayland.log").apply {
            parentFile?.mkdirs()
            writeText("ordinary nested log")
        }
        val recorder = File(session, csv.name + ".recorder")
        val optOut = File(session, csv.name + ".opted-out").apply { mkdir() }
        try {
            SessionPerformanceLog.writeRecorderMarker(context, csv)
            val result = SessionArtifacts.clearAll(context)
            assertEquals(1, result.sessionFolders)
            assertTrue(csv.isFile)
            assertTrue(recorder.isFile)
            assertTrue(optOut.isDirectory)
            assertFalse(ordinaryLog.exists())
            assertFalse(nestedLog.exists())
        } finally {
            session.deleteRecursively()
        }
    }

    @Test fun nestedBenchmarkCsvIsExcludedFromOrdinaryDiagnostics() {
        val folder = tmp.newFolder("2026-10-18-01-nested-benchmark")
        File(folder, "nested/archive").mkdirs()
        File(folder, "nested/archive/${SessionPerformanceLog.FILE}").writeText("private benchmark data")
        File(folder, "session.log").writeText("ordinary session log\n")

        val output = zip(folder)

        assertTrue(output.containsKey("session.log"))
        assertTrue(
            output.keys.none { it.endsWith(".csv") } ||
                output.values.none { it.contains("private benchmark data") },
        )
    }

    @Test fun interruptedBenchmarkOnlyRecordingIsRecoveredForSharing() {
        val context = RuntimeEnvironment.getApplication()
        val originalConsent = SessionPrefs.performanceBenchmarkLogs(context)
        SessionPrefs.setPerformanceBenchmarkLogs(context, true)
        val directory = File(SessionFiles.logDirectory(context), SessionPerformanceLog.BENCHMARKS_DIR).apply { mkdirs() }
        val base = "interrupted-test-${java.util.UUID.randomUUID()}"
        val source = File(directory, ".$base.recording")
        source.writeText("elapsed_ms,interval_seconds,fps_current\n1000,1,60\n")
        SessionPerformanceLog.writeRecorderMarker(context, source)
        val recordingModified = 1_600_000_000_000L
        source.setLastModified(recordingModified)
        try {
            SessionPerformanceLog.recoverInterrupted(context)
            assertFalse(source.exists())
            val recovered = directory.listFiles { file -> file.name.startsWith("$base-") && file.extension == "csv" }?.singleOrNull()
            assertTrue(recovered != null)
            assertEquals(recordingModified, recovered!!.lastModified())
        } finally {
            source.delete()
            directory.listFiles { file -> file.name.startsWith("$base-") && file.extension == "csv" }?.forEach { it.delete() }
            SessionPrefs.setPerformanceBenchmarkLogs(context, originalConsent)
        }
    }

    @Test fun recoveryDoesNotDiscardSourceForAnUnprovenancedFinalCsv() {
        val context = RuntimeEnvironment.getApplication()
        val originalConsent = SessionPrefs.performanceBenchmarkLogs(context)
        SessionPrefs.setPerformanceBenchmarkLogs(context, true)
        val directory = File(SessionFiles.logDirectory(context), SessionPerformanceLog.BENCHMARKS_DIR).apply { mkdirs() }
        val base = "recover-unmarked-${java.util.UUID.randomUUID()}"
        val source = File(directory, ".$base.recording")
        val unmarkedFinal = File(directory, "$base-old.csv")
        val oldestValid = File(directory, "retention-oldest-${java.util.UUID.randomUUID()}.csv")
        val newerValidOne = File(directory, "retention-newer-one-${java.util.UUID.randomUUID()}.csv")
        val newerValidTwo = File(directory, "retention-newer-two-${java.util.UUID.randomUUID()}.csv")
        source.writeText("elapsed_ms,interval_seconds,fps_current\n1000,1,60\n")
        SessionPerformanceLog.writeRecorderMarker(context, source)
        source.setLastModified(1_600_000_000_000L)
        unmarkedFinal.writeText("elapsed_ms,interval_seconds,fps_current\n2000,1,30\n")
        unmarkedFinal.setLastModified(1_900_000_000_000L)
        listOf(oldestValid, newerValidOne, newerValidTwo).forEachIndexed { index, file ->
            file.writeText("elapsed_ms,interval_seconds,fps_current\n1000,1,60\n")
            SessionPerformanceLog.writeRecorderMarker(context, file)
            file.setLastModified(
                when (index) {
                    0 -> 1_500_000_000_000L
                    1 -> 1_650_000_000_000L
                    else -> 1_700_000_000_000L
                },
            )
        }
        try {
            SessionPerformanceLog.recoverInterrupted(context)
            assertFalse(source.exists())
            assertTrue(unmarkedFinal.exists())
            assertFalse("the oldest authenticated CSV should be evicted", oldestValid.exists())
            assertTrue(newerValidOne.exists())
            assertTrue(newerValidTwo.exists())
            val recovered = directory.listFiles { file ->
                file.isFile && file.extension == "csv" && file.name.startsWith("$base-") &&
                    file != unmarkedFinal && SessionPerformanceLog.hasRecorderProvenance(context, file)
            }?.singleOrNull()
            assertTrue("recovery should publish the authenticated source", recovered != null)
            assertTrue("retention must preserve the recovered recording", recovered!!.exists())
        } finally {
            source.delete()
            File(directory, source.name + ".recorder").delete()
            directory.listFiles { file -> file.name.startsWith("$base-") }?.forEach {
                it.delete()
                File(it.parentFile, it.name + ".recorder").delete()
            }
            listOf(oldestValid, newerValidOne, newerValidTwo).forEach {
                it.delete()
                File(it.parentFile, it.name + ".recorder").delete()
            }
            SessionPrefs.setPerformanceBenchmarkLogs(context, originalConsent)
        }
    }

    @Test fun clearRemovesCapturedOrphanMarkerButKeepsReplacementRecorderMarker() {
        val context = RuntimeEnvironment.getApplication()
        val originalConsent = SessionPrefs.performanceBenchmarkLogs(context)
        SessionPrefs.setPerformanceBenchmarkLogs(context, true)
        val directory = File(SessionFiles.logDirectory(context), SessionPerformanceLog.BENCHMARKS_DIR).apply { mkdirs() }
        val orphanCsv = File(directory, "orphan.csv")
        val orphanMarker = File(directory, orphanCsv.name + ".recorder").apply { writeText("orphan marker") }
        val replacementCsv = File(directory, "replacement.csv")
        val replacementMarker = File(directory, replacementCsv.name + ".recorder").apply { writeText("captured old marker") }
        try {
            val token = SessionPerformanceLog.clearToken(context)
            replacementCsv.writeText("elapsed_ms,interval_seconds,fps_current\n1000,1,60\n")
            SessionPerformanceLog.writeRecorderMarker(context, replacementCsv)

            SessionPerformanceLog.clearStandalone(context, token)

            assertFalse(orphanMarker.exists())
            assertTrue(replacementMarker.exists())
            assertTrue(SessionPerformanceLog.hasRecorderProvenance(context, replacementCsv))
        } finally {
            orphanCsv.delete()
            orphanMarker.delete()
            replacementCsv.delete()
            replacementMarker.delete()
            SessionPrefs.setPerformanceBenchmarkLogs(context, originalConsent)
        }
    }

    @Test fun malformedRetainedBenchmarkCsvIsRemovedBeforeSharing() {
        val context = RuntimeEnvironment.getApplication()
        val originalConsent = SessionPrefs.performanceBenchmarkLogs(context)
        SessionPrefs.setPerformanceBenchmarkLogs(context, true)
        val session = File(SessionFiles.logDirectory(context), "2026-12-21-99-malformed-benchmark").apply { mkdirs() }
        val csv = File(session, SessionPerformanceLog.FILE)
        csv.writeText("elapsed_ms,interval_seconds,fps_current\n1000,1,60\n")
        try {
            SessionPerformanceLog.writeRecorderMarker(context, csv)
            assertTrue(SessionPerformanceLog.hasRecorderProvenance(context, csv))
            csv.writeText("elapsed_ms,interval_seconds,fps_current\n1000,1\n")
            assertTrue(SessionPerformanceLog.hasRecorderProvenance(context, csv))
            val shared = SessionLogShare.performanceCsv(context)
            assertNull(shared)
            assertFalse(csv.exists())
        } finally {
            session.deleteRecursively()
            SessionPrefs.setPerformanceBenchmarkLogs(context, originalConsent)
        }
    }

    @Test fun aLogPastTheInMemoryCapIsStillScrubbedIntoTheZip() {
        val folder = tmp.newFolder("2026-10-18-01-steam")
        val line = ("x".repeat(1023) + "\n").toByteArray()
        File(folder, "session.log").outputStream().buffered().use { out ->
            out.write("$secret\n".toByteArray())
            repeat(65 * 1024) { out.write(line) }
        }
        assertTrue(File(folder, "session.log").length() >= LogRedactor.IN_MEMORY_SCRUB_MAX)
        val out = zip(folder)
        assertTrue(out.containsKey("session.log"))
        assertFalse(out.getValue("session.log").contains(leaked))
    }

    @Test fun aLogWithANulByteIsScrubbedNotCopiedRaw() {
        val folder = tmp.newFolder("2026-10-18-02-steam")
        File(folder, "crash.log").writeBytes(byteArrayOf(0) + "$secret\n".toByteArray())
        val out = zip(folder)
        assertTrue(out.containsKey("crash.log"))
        assertFalse(out.getValue("crash.log").contains(leaked))
    }

    @Test fun utf16SecretsDoNotEscapeInTheSharedZip() {
        val folder = tmp.newFolder("2026-10-18-03-steam")
        File(folder, "crash.log").writeBytes("sessionid=$leaked".toByteArray(Charsets.UTF_16LE))
        val output = zip(folder).getValue("crash.log")
        assertFalse(output.replace("\u0000", "").contains(leaked))
        assertTrue(output.contains("withheld"))
    }

    @Test fun aRecordedUnchangedFileIsScrubbedAgainOnTheWayIntoTheZip() {
        val folder = tmp.newFolder("2026-10-06-01-steam")
        File(folder, "session.log").writeText("$secret\n")
        record(folder, "session.log")
        assertFalse(zip(folder).getValue("session.log").contains(leaked))
    }

    @Test fun anythingTheRecordDoesNotVouchForIsScrubbed() {
        val folder = tmp.newFolder("2026-10-06-02-steam")
        File(folder, "app.log").writeText("ok\n")
        File(folder, "session.log").writeText("ok\n")
        File(folder, "steam/deep").mkdirs()
        File(folder, "steam/deep/nested.txt").writeText("$secret\n")
        File(folder, ".hidden.txt").writeText("$secret\n")
        record(folder, "app.log", "session.log")
        File(folder, "app.log").appendText("$secret\n")
        File(folder, "session.log").apply { writeText("$secret\n".padEnd(3, ' ')); setLastModified(1_000L) }
        File(folder, "events.jsonl").writeText("$secret\n")

        val out = zip(folder)
        for (name in listOf("app.log", "session.log", "events.jsonl"))
            assertFalse(name, out.getValue(name).contains(leaked))
        assertTrue(out.values.none { it.contains(leaked) })
    }

    @Test fun aRecordUnderOtherRedactorRulesVouchesForNothing() {
        val folder = tmp.newFolder("2026-10-06-03-steam")
        File(folder, "session.log").writeText("$secret\n")
        record(folder, "session.log", rules = LogRedactor.RULES_VERSION - 1)
        assertFalse(zip(folder).getValue("session.log").contains(leaked))
    }

    @Test fun olderRuleRecordReScrubsDeviceIdentifiers() {
        val folder = tmp.newFolder("2026-10-07-01-steam")
        File(folder, "network.txt").writeText("mac 02:ab:cd:ef:12:34\n")
        File(folder, "steam").mkdirs()
        File(folder, "steam/controller_support.txt").writeText("Serial number: controller-123456\n")
        record(folder, "network.txt", "steam/controller_support.txt", rules = 1)

        val out = zip(folder)
        assertEquals("mac <redacted:mac>\n", out.getValue("network.txt"))
        assertEquals("Serial number: <redacted:serial>\n", out.getValue("steam/controller_support.txt"))
    }

    @Test fun withoutARecordEveryFileIsScrubbed() {
        val folder = tmp.newFolder("2026-10-06-04-steam")
        File(folder, "session.log").writeText("$secret\n")
        File(folder, "steam").mkdirs()
        File(folder, "steam/console_log.txt").writeText("$secret\n")
        val out = zip(folder)
        assertFalse(out.getValue("session.log").contains(leaked))
        assertFalse(out.getValue("steam/console_log.txt").contains(leaked))
    }

    @Test fun theEndingScrubsEveryFolderAndRecordsWhatItScrubbed() {
        val folder = tmp.newFolder("2026-10-06-05-steam")
        File(folder, "session.log").writeText("$secret\n")
        File(folder, "droiddeck-esync").mkdirs()
        File(folder, "droiddeck-esync/launches.log").writeText("$secret\n")
        File(folder, "steam/deep").mkdirs()
        File(folder, "steam/deep/nested.txt").writeText("$secret\n")

        SessionArtifacts.scrubAndMark(folder)

        for (name in listOf("session.log", "droiddeck-esync/launches.log", "steam/deep/nested.txt"))
            assertFalse(name, File(folder, name).readText().contains(leaked))
        assertEquals(setOf("session.log", "droiddeck-esync/launches.log", "steam/deep/nested.txt"),
            SessionArtifacts.scrubbedFiles(folder))
        assertTrue(zip(folder).values.none { it.contains(leaked) })
    }

    @Test fun aFileThatCouldNotBeScrubbedLeavesTheFolderUnrecorded() {
        val folder = tmp.newFolder("2026-10-06-06-steam")
        File(folder, "session.log").writeText("$secret\n")
        org.junit.Assume.assumeFalse(System.getProperty("os.name").startsWith("Windows"))
        assumeFilePermissionsEnforced()
        folder.setWritable(false)
        try {
            SessionArtifacts.scrubAndMark(folder)
        } finally {
            folder.setWritable(true)
        }
        assertTrue(File(folder, "session.log").readText().contains(leaked))
        assertFalse(File(folder, SessionArtifacts.SCRUBBED_TREE_MARKER).exists())
        assertTrue(SessionArtifacts.scrubbedFiles(folder).isEmpty())
        assertTrue(zip(folder).values.none { it.contains(leaked) })
    }

    @Test fun aDirectoryListingFailureLeavesTheTreeUnrecordedButDoesNotStopSiblingScrubbing() {
        val folder = tmp.newFolder("2026-10-06-06-listing")
        val unavailable = File(folder, "unavailable").apply { mkdirs() }
        val unavailableLog = File(unavailable, "session.log").apply { writeText("$secret\n") }
        val availableLog = File(folder, "available/session.log").apply {
            parentFile!!.mkdirs()
            writeText("$secret\n")
        }

        assertFalse(SessionArtifacts.scrubAndMark(folder, listFiles = {
            if (it == unavailable) null else it.listFiles()
        }))

        assertTrue(unavailableLog.readText().contains(leaked))
        assertFalse(availableLog.readText().contains(leaked))
        assertFalse(File(folder, ".scrubbed-r${LogRedactor.RULES_VERSION}").exists())
        assertFalse(File(folder, SessionArtifacts.SCRUBBED_TREE_MARKER).exists())
    }

    @Test fun aFailedScrubStillRecordsTheCollectionEventWithoutCompletingTheFolder() {
        val context: android.content.Context = RuntimeEnvironment.getApplication()
        val folder = tmp.newFolder("2026-10-06-06-collect")
        File(folder, "wayland.log").writeText("test compositor log\n")
        File(folder, SessionArtifacts.SCRUBBED_TREE_MARKER).apply {
            mkdirs()
            resolve("blocker").writeText("force marker write failure\n")
        }

        SessionArtifacts.collect(context, folder, "test")

        assertTrue(File(folder, "events.jsonl").readText().contains("session.artifacts_collected"))
        assertFalse(File(folder, SessionArtifacts.COMPLETE_MARKER).exists())
        assertFalse(File(folder, ".scrubbed-r${LogRedactor.RULES_VERSION}").exists())
    }

    @Test fun steamLogsPastTheSizeLimitAreBoundedAndDeclared() {
        val folder = tmp.newFolder("2026-10-06-07-steam")
        File(folder, "session.log").writeText("ok\n")
        File(folder, "steam").mkdirs()
        File(folder, "steam/console_log.txt").writeText("ok\n")
        File(folder, "steam/cef_log.previous.txt").outputStream().use { out ->
            val line = ByteArray(1024) { 'x'.code.toByte() }.also { it[it.size - 1] = '\n'.code.toByte() }
            repeat(9 * 1024) { out.write(line) }
        }
        val output = zip(folder)
        assertTrue("steam/console_log.txt" in output)
        assertTrue("steam/cef_log.previous.txt" in output)
        assertTrue(output.getValue("steam/cef_log.previous.txt").contains("diagnostic file truncated"))
        assertTrue(output.getValue("diagnostics-manifest.json").contains("\"status\": \"truncated\""))
    }

    @Test fun streamingComparisonPreservesUnchangedFileAndReplacesChangedFile() {
        val folder = tmp.newFolder("2026-10-06-08-steam")
        val unchanged = File(folder, "unchanged.log")
        unchanged.bufferedWriter().use { out -> repeat(5000) { out.write("safe diagnostic $it\n") } }
        val originalModified = 1_600_000_000_000L
        assertTrue(unchanged.setLastModified(originalModified))
        val changed = File(folder, "changed.log")
        changed.bufferedWriter().use { out ->
            repeat(5000) { out.write("safe diagnostic $it\n") }
            out.write("$secret\n")
        }

        assertTrue(SessionArtifacts.scrubAndMark(folder))

        assertEquals(originalModified, unchanged.lastModified())
        assertFalse(changed.readText().contains(leaked))
        assertTrue(changed.readText().contains("sessionid=<redacted:token>"))
    }

    @Test fun historicalScrubDefersWithoutLeavingMarkersAndResumes() {
        val folder = tmp.newFolder("2026-10-06-09-steam")
        val log = File(folder, "session.log").apply { writeText("$secret\n") }
        val rulesMarker = File(folder, ".scrubbed-r${LogRedactor.RULES_VERSION}").apply { writeText("stale\n") }
        val treeMarker = File(folder, SessionArtifacts.SCRUBBED_TREE_MARKER).apply { writeText("rules ${LogRedactor.RULES_VERSION}\n") }

        SessionState.running = true
        try {
            assertFalse(SessionArtifacts.scrubAndMark(folder, stopWhenSessionStarts = true))
        } finally {
            SessionState.running = false
        }
        assertFalse(rulesMarker.exists())
        assertFalse(treeMarker.exists())
        assertTrue(log.readText().contains(leaked))

        assertTrue(SessionArtifacts.scrubAndMark(folder, stopWhenSessionStarts = true))
        assertFalse(log.readText().contains(leaked))
        assertTrue(File(folder, ".scrubbed-r${LogRedactor.RULES_VERSION}").isFile)
    }

    @Test fun historicalScrubCancellationDuringStreamingPreservesTheOriginal() {
        val folder = tmp.newFolder("2026-10-06-10-steam")
        val original = "first safe line\n" + "x".repeat(20_000) + " $secret\n"
        val log = File(folder, "session.log").apply { writeText(original) }
        var checks = 0

        assertFalse(SessionArtifacts.scrubAndMark(folder, stopWhenSessionStarts = true) { ++checks >= 4 })

        assertEquals(original, log.readText())
        assertFalse(File(folder, ".session.log.scrub").exists())
        assertFalse(File(folder, SessionArtifacts.SCRUBBED_TREE_MARKER).exists())
    }

    @Test fun historicalScrubCancellationBeforeComparisonPreservesTheOriginal() {
        val folder = tmp.newFolder("2026-10-06-11-steam")
        val original = "safe diagnostic\n"
        val log = File(folder, "session.log").apply { writeText(original) }
        val temporary = File(folder, ".session.log.scrub")

        assertFalse(SessionArtifacts.scrubAndMark(folder, stopWhenSessionStarts = true) { temporary.length() > 0 })

        assertEquals(original, log.readText())
        assertFalse(temporary.exists())
        assertFalse(File(folder, SessionArtifacts.SCRUBBED_TREE_MARKER).exists())
    }

    @Test fun historicalScrubDoesNotReplaceALogThatChangedBeforeCommit() {
        val folder = tmp.newFolder("2026-10-06-12-steam")
        val original = "sessionid=$leaked\n"
        val appended = "writer finished after collection started\n"
        val log = File(folder, "session.log").apply { writeText(original) }

        assertFalse(SessionArtifacts.scrubAndMark(folder, beforeReplace = { it.appendText(appended) }))

        assertEquals(original + appended, log.readText())
        assertFalse(File(folder, ".session.log.scrub").exists())
        assertFalse(File(folder, ".scrubbed-r${LogRedactor.RULES_VERSION}").exists())
        assertFalse(File(folder, SessionArtifacts.SCRUBBED_TREE_MARKER).exists())
    }

    @Test fun comparisonCancellationWinsOverAnImmediateLengthMismatch() {
        val left = tmp.newFile("left.log").apply { writeText("short\n") }
        val right = tmp.newFile("right.log").apply { writeText("a different length\n") }

        assertNull(SessionArtifacts.sameContents(left, right) { true })
    }

    @Test fun recoveryRetryKeepsItsSteamLogsWhenALaterSessionLeftNoFolder() {
        val context: android.content.Context = RuntimeEnvironment.getApplication()
        val folder = File(com.droiddeck.launcher.runtime.LinuxRuntime.logDir(context), "2026-10-08-01-steam").apply { mkdirs() }
        val saved = File(folder, "steam/console_log.txt").apply {
            parentFile!!.mkdirs()
            writeText("session A\n")
        }
        File(folder, "ended-without-teardown.txt").writeText("recovery attempted before session B\n")
        val runtime = File(com.droiddeck.launcher.runtime.LinuxRuntime.rootDir(context), "root/.local/share/Steam/logs/console_log.txt").apply {
            parentFile!!.mkdirs()
            writeText("session B\n")
        }

        SessionArtifacts.finishAbandoned(context)

        assertEquals("session A\n", saved.readText())
        assertEquals("session B\n", runtime.readText())
        assertTrue(File(folder, "ended-without-teardown.txt").readText().contains("runtime capture did not finish"))
        assertTrue(File(folder, SessionArtifacts.COMPLETE_MARKER).isFile)
    }

    @Test fun abandonedRecoveryDoesNotCopyLogsFromANewerCompletedSession() {
        val context: android.content.Context = RuntimeEnvironment.getApplication()
        val logs = com.droiddeck.launcher.runtime.LinuxRuntime.logDir(context)
        val folder = File(logs, "2026-10-08-02-steam").apply { mkdirs() }
        val saved = File(folder, "steam/console_log.txt").apply {
            parentFile!!.mkdirs()
            writeText("session A\n")
        }
        File(logs, "2026-10-08-03-steam").apply { mkdirs() }
            .resolve(SessionArtifacts.COMPLETE_MARKER).writeText("finished session B\n")
        File(com.droiddeck.launcher.runtime.LinuxRuntime.rootDir(context), "root/.local/share/Steam/logs/console_log.txt").apply {
            parentFile!!.mkdirs()
            writeText("session B\n")
        }

        SessionArtifacts.finishAbandoned(context)

        assertEquals("session A\n", saved.readText())
        assertTrue(File(folder, SessionArtifacts.COMPLETE_MARKER).isFile)
    }

    @Test fun startupRecoveryRunsBeforeVacMarkerArmWhileOrdinaryCleanupDefers() {
        val context: android.content.Context = RuntimeEnvironment.getApplication()
        val root = com.droiddeck.launcher.runtime.LinuxRuntime.rootDir(context)
        val folder = File(com.droiddeck.launcher.runtime.LinuxRuntime.logDir(context), "2999-12-31-99-startup-recovery")
        val marker = File(root, "root/.droiddeck-vac-diagnostics")
        val launches = File(root, "root/.droiddeck-vac-launches")
        val runtimeSteamLog = File(SessionPrefs.steamRoot(context, "arm64"), "logs/startup-recovery-vac.log")
        val sessionLog = File(folder, "session.log")
        val crashLog = File(folder, "crash.log")
        val previousRunning = SessionState.running
        val previousPhase = SessionState.phase
        try {
            folder.deleteRecursively()
            folder.mkdirs()
            SessionArtifacts.recordClient(folder, "arm64")
            sessionLog.writeText("$secret\n")
            marker.apply { parentFile!!.mkdirs(); writeText("0\narm64\n") }
            launches.writeText("startup VAC evidence\n")
            runtimeSteamLog.apply { parentFile!!.mkdirs(); writeText("startup VAC evidence\n") }
            SessionState.running = true
            SessionState.phase = SessionPhase.STARTING_GUEST

            SessionArtifacts.finishAbandoned(context)

            assertFalse(File(folder, "ended-without-teardown.txt").exists())
            assertFalse(File(folder, SessionArtifacts.COMPLETE_MARKER).exists())

            SessionArtifacts.finishAbandoned(context, beforeGuestStart = true)

            assertEquals("startup VAC evidence\n", File(folder, "steam/startup-recovery-vac.log").readText())
            assertTrue(File(folder, "vac.txt").readText().contains("startup VAC evidence"))
            assertTrue(File(folder, ".recovery-runtime-captured").isFile)
            assertTrue(crashLog.isFile && crashLog.length() > 0L)
            assertTrue(sessionLog.readText().contains(leaked))
            assertFalse(File(folder, SessionArtifacts.COMPLETE_MARKER).exists())

            SessionState.running = false
            SessionArtifacts.finishAbandoned(context)

            assertFalse(sessionLog.readText().contains(leaked))
            assertTrue(File(folder, SessionArtifacts.COMPLETE_MARKER).isFile)
        } finally {
            SessionState.running = previousRunning
            SessionState.phase = previousPhase
            folder.deleteRecursively()
            runtimeSteamLog.delete()
            marker.delete()
            launches.delete()
        }
    }

    @Test fun startupRecoveryExcludesCurrentFolderAndCapturesDeferredRuntime() {
        val context: android.content.Context = RuntimeEnvironment.getApplication()
        val root = com.droiddeck.launcher.runtime.LinuxRuntime.rootDir(context)
        val logs = com.droiddeck.launcher.runtime.LinuxRuntime.logDir(context)
        val day = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val olderFolder = File(logs, "$day-8999-older-recovery")
        val folder = File(logs, "$day-9000-deferred-recovery")
        val marker = File(root, "root/.droiddeck-vac-diagnostics")
        val launches = File(root, "root/.droiddeck-vac-launches")
        val runtimeSteamLog = File(SessionPrefs.steamRoot(context, "arm64"), "logs/deferred-recovery-vac.log")
        val previousRunning = SessionState.running
        val previousPhase = SessionState.phase
        val previousLogsEnabled = SessionPrefs.logsEnabled(context)
        var currentFolder: File? = null
        try {
            olderFolder.deleteRecursively()
            olderFolder.mkdirs()
            folder.deleteRecursively()
            folder.mkdirs()
            SessionArtifacts.recordClient(folder, "arm64")
            File(folder, "ended-without-teardown.txt").writeText("recovery began before session start\n")
            marker.apply { parentFile!!.mkdirs(); writeText("0\narm64\n") }
            launches.writeText("deferred VAC evidence\n")
            runtimeSteamLog.apply { parentFile!!.mkdirs(); writeText("deferred VAC evidence\n") }
            SessionState.running = true
            SessionState.phase = SessionPhase.STARTING_GUEST
            SessionPrefs.setLogsEnabled(context, true)
            currentFolder = SessionPaths.beginOrCurrent(context, "current-session")

            SessionArtifacts.finishAbandoned(context, beforeGuestStart = true)

            assertEquals("deferred VAC evidence\n", File(folder, "steam/deferred-recovery-vac.log").readText())
            assertTrue(File(folder, "vac.txt").readText().contains("deferred VAC evidence"))
            assertTrue(File(folder, ".recovery-runtime-captured").isFile)
            assertFalse(File(folder, SessionArtifacts.COMPLETE_MARKER).exists())
            assertFalse(File(olderFolder, "ended-without-teardown.txt").exists())
            assertFalse(File(olderFolder, SessionArtifacts.COMPLETE_MARKER).exists())
            assertFalse(File(currentFolder, "ended-without-teardown.txt").exists())
            assertFalse(File(currentFolder, SessionArtifacts.COMPLETE_MARKER).exists())

            SessionState.running = false
            SessionArtifacts.finishAbandoned(context)

            assertTrue(File(folder, SessionArtifacts.COMPLETE_MARKER).isFile)
            assertTrue(File(olderFolder, SessionArtifacts.COMPLETE_MARKER).isFile)
            assertFalse(File(currentFolder, SessionArtifacts.COMPLETE_MARKER).exists())
        } finally {
            SessionState.running = previousRunning
            SessionState.phase = previousPhase
            SessionPaths.take()?.let { SessionPaths.release(context, it) }
            currentFolder?.deleteRecursively()
            SessionPrefs.setLogsEnabled(context, previousLogsEnabled)
            olderFolder.deleteRecursively()
            folder.deleteRecursively()
            runtimeSteamLog.delete()
            marker.delete()
            launches.delete()
        }
    }

    @Test fun failedPreGuestRuntimeCaptureWritesNeitherCaptureNorCompleteMarker() {
        val context: android.content.Context = RuntimeEnvironment.getApplication()
        val root = com.droiddeck.launcher.runtime.LinuxRuntime.rootDir(context)
        val folder = File(com.droiddeck.launcher.runtime.LinuxRuntime.logDir(context), "9999-12-31-01-vac-failure")
        val marker = File(root, "root/.droiddeck-vac-diagnostics")
        val launches = File(root, "root/.droiddeck-vac-launches")
        val runtimeSteamLog = File(SessionPrefs.steamRoot(context, "arm64"), "logs/expired-recovery.log")
        val crashLog = File(folder, "crash.log")
        val previousRunning = SessionState.running
        try {
            folder.deleteRecursively()
            folder.mkdirs()
            SessionArtifacts.recordClient(folder, "arm64")
            File(folder, "ended-without-teardown.txt").writeText("recovery began before session start\n")
            val firstCrashSnapshot = "first crash snapshot\n".toByteArray()
            crashLog.writeBytes(firstCrashSnapshot)
            File(folder, "vac.txt").mkdirs()
            marker.apply { parentFile!!.mkdirs(); writeText("0\narm64\n") }
            launches.writeText("VAC evidence that cannot be reported\n")
            runtimeSteamLog.apply { parentFile!!.mkdirs(); writeText("session A\n") }
            SessionState.running = true

            SessionArtifacts.finishAbandoned(context, beforeGuestStart = true)

            assertFalse(File(folder, ".recovery-runtime-captured").exists())
            assertTrue(File(folder, ".recovery-runtime-expired").isFile)
            assertFalse(File(folder, SessionArtifacts.COMPLETE_MARKER).exists())
            assertArrayEquals(firstCrashSnapshot, crashLog.readBytes())

            File(folder, "vac.txt").deleteRecursively()
            runtimeSteamLog.writeText("session B\n")
            SessionArtifacts.finishAbandoned(context, beforeGuestStart = true)

            assertEquals("session A\n", File(folder, "steam/expired-recovery.log").readText())
            assertArrayEquals(firstCrashSnapshot, crashLog.readBytes())
            assertTrue(File(folder, "ended-without-teardown.txt").readText().contains("runtime capture did not finish"))
            assertFalse(File(folder, SessionArtifacts.COMPLETE_MARKER).exists())

            SessionState.running = false
            SessionArtifacts.finishAbandoned(context)

            assertArrayEquals(firstCrashSnapshot, crashLog.readBytes())
            assertTrue(File(folder, SessionArtifacts.COMPLETE_MARKER).isFile)
        } finally {
            SessionState.running = previousRunning
            folder.deleteRecursively()
            runtimeSteamLog.delete()
            marker.delete()
            launches.delete()
        }
    }

    @Test fun emptyCrashSnapshotIsPreservedAcrossRecovery() {
        val context: android.content.Context = RuntimeEnvironment.getApplication()
        val folder = File(com.droiddeck.launcher.runtime.LinuxRuntime.logDir(context), "9999-12-31-02-empty-crash")
        val crashLog = File(folder, "crash.log")
        val previousRunning = SessionState.running
        try {
            folder.deleteRecursively()
            folder.mkdirs()
            crashLog.writeBytes(ByteArray(0))
            SessionState.running = true

            SessionArtifacts.finishAbandoned(context, beforeGuestStart = true)
            assertTrue(crashLog.isFile)
            assertEquals(0L, crashLog.length())

            SessionState.running = false
            SessionArtifacts.finishAbandoned(context)
            assertTrue(crashLog.isFile)
            assertEquals(0L, crashLog.length())
            assertTrue(File(folder, SessionArtifacts.COMPLETE_MARKER).isFile)
        } finally {
            SessionState.running = previousRunning
            folder.deleteRecursively()
        }
    }
}
