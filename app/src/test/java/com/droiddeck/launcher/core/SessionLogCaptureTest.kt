package com.droiddeck.launcher.core

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class SessionLogCaptureTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun captureStartsFromTheSessionFolderTime() {
        assertEquals(
            "/system/bin/logcat -v threadtime -T 1731100000.007 --pid=42",
            SessionLogCapture.command(42, 1_731_100_000_007L),
        )
    }

    @Test fun withoutAStartTimeOnlyNewLinesAreCaptured() {
        assertEquals("/system/bin/logcat -v threadtime -T 1 --pid=42", SessionLogCapture.command(42, 0L))
    }

    @Test fun onlyLogsThatChangedSinceTheLastRoundAreSynced() {
        val session = File(folder.root, "session.log").apply { writeText("a") }
        val app = File(folder.root, "app.log").apply { writeText("b") }
        val changed = SessionLogCapture.ChangedFiles()
        fun round() = ArrayList<String>().also { names -> changed.forEach(folder.root) { names += it.name } }.sorted()

        assertEquals(listOf("app.log", "session.log"), round())
        assertEquals(emptyList<String>(), round())
        session.appendText("more")
        assertEquals(listOf("session.log"), round())
        app.setLastModified(app.lastModified() + 5000)
        File(folder.root, "new.log").writeText("c")
        assertEquals(listOf("app.log", "new.log"), round())
    }

    @Test fun aLogThatCouldNotBeSyncedIsTriedAgain() {
        File(folder.root, "session.log").writeText("a")
        val changed = SessionLogCapture.ChangedFiles()
        var tries = 0
        changed.forEach(folder.root) { tries++; throw IOException("busy") }
        changed.forEach(folder.root) { tries++ }
        changed.forEach(folder.root) { tries++ }
        assertEquals(2, tries)
    }
}
