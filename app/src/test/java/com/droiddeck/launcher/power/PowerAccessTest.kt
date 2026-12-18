package com.droiddeck.launcher.power

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PowerAccessTest {
    private class Recorder(private val answer: (String) -> String?) : PowerWriter {
        override val access = PowerAccess.SERVICE
        val commands = ArrayList<String>()
        override fun exec(command: String): String? { commands += command; return answer(command) }
    }

    @Test fun aScriptIsPackedIntoCommandsThatFit() {
        val writer = Recorder { "" }
        val lines = (1..20).map { "echo $it > /sys/devices/system/cpu/cpufreq/policy0/scaling_max_freq" }
        assertTrue(writer.run(lines.joinToString("\n")))
        assertTrue(writer.commands.size in 2..20)
        assertTrue(writer.commands.all { it.length <= PowerWriter.MAX_COMMAND })
        assertEquals(lines, writer.commands.flatMap { it.split("; ") })
    }

    @Test fun aRunFailsWhenAnyCommandCouldNotRun() {
        val writer = Recorder { if (it.contains("bad")) null else "" }
        assertTrue(!writer.run("echo a\necho bad"))
    }

    @Test fun manyFilesAreReadInBatchesAndSplitBack() {
        val files = (0..9).associate { "/sys/devices/system/cpu/cpufreq/policy$it/scaling_max_freq" to "${it}00" }
        val writer = Recorder { command ->
            Regex("""\$\(cat (\S+) 2>/dev/null\)""").findAll(command).joinToString("|") { files[it.groupValues[1]] ?: "" }
        }
        val out = writer.readMany(files.keys.toList() + "/missing")
        assertEquals(files, out.filterKeys { it != "/missing" })
        assertNull(out["/missing"])
        assertTrue(writer.commands.size > 1)
        assertTrue(writer.commands.all { it.length <= PowerWriter.MAX_COMMAND })
    }

    @Test fun aWriterThatCannotRunReadsNothing() {
        val out = Recorder { null }.readMany(listOf("/a", "/b"))
        assertEquals(mapOf("/a" to null, "/b" to null), out)
    }
}
