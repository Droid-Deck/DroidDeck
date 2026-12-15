package com.droiddeck.launcher.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AdbPublicKeyTest {
    private fun resource(name: String): ByteArray = javaClass.classLoader!!.getResourceAsStream("adb/$name")!!.readBytes()

    @Test fun matchesTheKeyAdbWritesForTheSamePrivateKey() {
        val expected = String(resource("test-adbkey.pub")).trim().substringBefore(' ')
        val line = AdbPublicKey.line(resource("test-adbkey"), "DroidDeck")
        assertEquals(expected, line.substringBefore(' '))
        assertTrue(line.endsWith(" DroidDeck"))
    }
}
