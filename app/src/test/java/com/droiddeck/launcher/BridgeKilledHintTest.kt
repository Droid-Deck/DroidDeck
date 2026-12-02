package com.droiddeck.launcher

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The bridge-killed end-screen hint names the log button by the label that button shows in each locale. */
class BridgeKilledHintTest {
    private fun repoFile(rel: String): File {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, rel).isFile) dir = dir.parentFile
        return File(dir!!, rel)
    }

    @Test fun everyLocaleTakesTheButtonsOwnLabel() {
        val res = repoFile("app/src/main/res/values/strings.xml").parentFile.parentFile
        val hints = res.listFiles()!!.filter { it.name.startsWith("values") }.mapNotNull { dir ->
            val xml = File(dir, "strings.xml").takeIf { it.isFile }?.readText() ?: return@mapNotNull null
            Regex("""<string name="session_end_bridge_killed">([^<]*)</string>""").find(xml)?.let { dir.name to it.groupValues[1] }
        }
        assertTrue("fewer locales than expected: $hints", hints.size >= 4)
        hints.forEach { (dir, text) ->
            assertTrue("$dir does not take the button's label: $text", text.contains("%1\$s"))
            assertTrue("$dir names a label of its own: $text", listOf("Send logs", "MaliBridge」", "MaliBridge”").none { text.contains(it) })
        }
    }

    @Test fun theHintIsFilledWithTheButtonsLabel() {
        val src = repoFile("app/src/main/java/com/droiddeck/launcher/SessionActivity.kt").readText()
        val hint = src.substringAfter("private fun bridgeKilledHint(").substringBefore("\n    private fun ")
        assertTrue("the hint is not filled with R.string.report_problem", hint.contains("getString(R.string.report_problem)"))
    }
}
