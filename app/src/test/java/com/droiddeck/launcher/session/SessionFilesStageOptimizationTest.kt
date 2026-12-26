package com.droiddeck.launcher.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SessionFilesStageOptimizationTest {
    @Test
    fun writeTextIfChangedSkipsRewriteWhenContentMatches() {
        val dir = Files.createTempDirectory("session-files-opt").toFile()
        try {
            val target = File(dir, "etc/ld.so.preload")
            assertTrue(SessionFiles.writeTextIfChanged(target, "/usr/local/lib/libddsession.so\n"))
            val fixedTime = 1_700_000_000_000L
            assertTrue(target.setLastModified(fixedTime))

            assertTrue(SessionFiles.writeTextIfChanged(target, "/usr/local/lib/libddsession.so\n"))
            assertEquals(fixedTime, target.lastModified())

            assertTrue(SessionFiles.writeTextIfChanged(target, "/usr/local/lib/libddsession.so\n/usr/local/lib/libfakeinput.so\n"))
            assertNotEquals(fixedTime, target.lastModified())
            assertEquals("/usr/local/lib/libddsession.so\n/usr/local/lib/libfakeinput.so\n", target.readText())
        } finally {
            dir.deleteRecursively()
        }
    }
}
