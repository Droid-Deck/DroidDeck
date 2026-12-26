package com.droiddeck.launcher.input

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ControllerAfterAppSwitchTest {
    private val code = File("src/main/java/com/droiddeck/launcher/SessionActivity.kt").readText()

    private fun body(signature: String): String {
        val start = code.indexOf(signature)
        assertTrue(signature, start >= 0)
        return code.substring(start, code.indexOf("\n    }", start))
    }

    @Test
    fun `returning to the session turns the controller back on without waiting for compose`() {
        assertTrue(body("private fun departureCleanup() {").contains("padBridge?.setInputEnabled(false)"))
        val resume = body("override fun onResume() {")
        val visible = resume.indexOf("resumed = true")
        assertTrue(visible >= 0)
        assertTrue(resume.indexOf("refreshControllerInput()", visible) > visible)
        val refresh = body("private fun refreshControllerInput() {")
        assertTrue(refresh.contains("refreshAirTriggers()"))
        assertTrue(refresh.contains("setInputEnabled(resumed && !menuOwnsController"))
    }
}
