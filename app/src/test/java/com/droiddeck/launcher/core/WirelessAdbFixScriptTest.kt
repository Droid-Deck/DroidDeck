package com.droiddeck.launcher.core

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class WirelessAdbFixScriptTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun run(script: String) {
        val p = ProcessBuilder("sh", "-c", script).redirectErrorStream(true).start()
        p.inputStream.readBytes()
        p.waitFor()
    }

    @Test fun trustsTheKeyOnceAndKeepsALastLineWithoutNewline() {
        val keys = tmp.newFile("adb_keys").apply { writeText("AAAA other@pc") }
        val key = tmp.newFile("agent-adb.pub").apply { writeText("BBBB DroidDeck\n") }
        val script = WirelessAdbFix.openScript(key.path, 5555, keys.path)
        run(script)
        run(script)
        assertEquals(listOf("AAAA other@pc", "BBBB DroidDeck"), keys.readLines())
    }

    @Test fun startsAnAbsentKeyList() {
        val keys = File(tmp.root, "adb_keys")
        val key = tmp.newFile("agent-adb.pub").apply { writeText("BBBB DroidDeck\n") }
        run(WirelessAdbFix.openScript(key.path, 5555, keys.path))
        assertEquals(listOf("BBBB DroidDeck"), keys.readLines())
    }
}
