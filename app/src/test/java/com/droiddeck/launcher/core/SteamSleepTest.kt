package com.droiddeck.launcher.core

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SteamSleepTest {
    @get:Rule val folder = TemporaryFolder()

    @After fun forget() {
        SteamSleep.control = null
    }

    private fun file(suffix: String) = File(folder.root, ".dd-zram.$suffix")

    private fun session() {
        SteamSleep.control = File(folder.root, ".dd-zram")
    }

    @Test fun `nothing changes while no helper is held`() {
        session()
        assertFalse(SteamSleep.wake())
        assertFalse(file("resume").exists())
    }

    @Test fun `held helpers count once all of them have written their memory`() {
        session()
        file("asleep").writeText("12 13")
        for (pid in 12..13) file("hold.s$pid").writeText("4 0")
        file("ack.s12").writeText("4096")
        file("ack.s13").writeText("")
        assertFalse(SteamSleep.holds())
        file("ack.s13").writeText("4096")
        assertTrue(SteamSleep.holds())
        file("asleep").delete()
        assertFalse(SteamSleep.holds())
    }

    @Test fun `showing Steam beside the game wakes it and marks it wanted until released`() {
        session()
        file("asleep").writeText("12")
        SteamSleep.keepAwake(true)
        assertTrue(file("awake").isFile)
        assertFalse(file("asleep").exists())
        SteamSleep.keepAwake(true, by = "save")
        SteamSleep.keepAwake(false)
        assertTrue(file("awake").isFile)
        SteamSleep.keepAwake(false, by = "save")
        assertFalse(file("awake").exists())
    }

    @Test fun `a wake moves the resume count on once`() {
        session()
        file("resume").writeText("4\n")
        file("asleep").writeText("12 13\n")
        assertTrue(SteamSleep.wake())
        assertEquals("5", file("resume").readText())
        assertFalse(file("asleep").exists())
        assertFalse(SteamSleep.wake())
        assertEquals("5", file("resume").readText())
    }

    @Test fun `a waiting wake returns once every helper has its memory back`() {
        session()
        file("asleep").writeText("12")
        file("hold.s12").writeText("4 0")
        file("ack.s12").writeText("4096")
        file("restored.s12").writeText("0")
        val start = System.nanoTime()
        assertTrue(SteamSleep.wake(5_000))
        assertTrue((System.nanoTime() - start) / 1_000_000 < 4_000)
    }

    @Test fun `a wait also covers a wake that did not wait, and says when it ran out`() {
        session()
        file("asleep").writeText("12")
        file("hold.s12").writeText("4 0")
        file("ack.s12").writeText("4096")
        assertTrue(SteamSleep.wake())
        assertFalse(SteamSleep.wake(60))
        file("restored.s12").writeText("0")
        assertFalse(SteamSleep.wake(60))
        assertTrue(SteamSleep.awake(60))
    }

    @Test fun `a wait also covers a wake by the session, but not a suspend's own requests`() {
        session()
        file("hold.s12").writeText("4 0\n")
        file("hold.13").writeText("3 900\n")
        file("ack.s12").writeText("4096")
        file("ack.13").writeText("4096")
        assertFalse(SteamSleep.awake(60))
        file("restored.s12").writeText("0")
        assertTrue(SteamSleep.awake(60))
    }

    @Test fun `a helper that is still writing is held`() {
        session()
        file("asleep").writeText("12")
        file("hold.s12").writeText("4 0")
        file("ack.s12").writeText("")
        assertFalse(SteamSleep.awake(60))
        file("ack.s12").writeText("-2")
        assertTrue(SteamSleep.awake(60))
        assertTrue(SteamSleep.awake(60))
    }
}
