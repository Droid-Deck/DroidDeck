package com.droiddeck.launcher.agent

import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class AgentGuestFocusCacheTest {
    @get:Rule val tmp = TemporaryFolder()

    @After fun clearCache() {
        AgentGuest.clearFocusCache()
    }

    @Test fun unchangedStableFocusFileReturnsCachedSnapshot() {
        val file = File(tmp.root, "focus.json").apply {
            writeText("""{"focusedApp":1086940,"seq":1}""")
            setLastModified(1_000_000L)
        }
        val first = AgentGuest.readFocus(file, nowMs = 1_005_000L)
        val second = AgentGuest.readFocus(file, nowMs = 1_006_000L)

        assertNotNull(first)
        assertEquals(1086940L, first!!.optLong("focusedApp"))
        assertSame(first, second)
    }

    @Test fun modifiedFocusFileInvalidatesCache() {
        val file = File(tmp.root, "focus.json").apply {
            writeText("""{"focusedApp":1086940,"seq":1}""")
            setLastModified(1_000_000L)
        }
        val first = AgentGuest.readFocus(file, nowMs = 1_005_000L)

        val staged = File(tmp.root, "focus.json.tmp").apply {
            writeText("""{"focusedApp":2086940,"seq":2}""")
            setLastModified(1_000_000L)
        }
        staged.renameTo(file)

        val second = AgentGuest.readFocus(file, nowMs = 1_006_000L)
        assertNotNull(second)
        assertNotSame(first, second)
        assertEquals(2086940L, second!!.optLong("focusedApp"))
    }

    @Test fun recentlyModifiedFocusFileBypassesCacheUntilStable() {
        val file = File(tmp.root, "focus.json").apply {
            writeText("""{"focusedApp":100,"seq":1}""")
            setLastModified(2_000_000L)
        }
        val first = AgentGuest.readFocus(file, nowMs = 2_000_010L)
        file.writeText("""{"focusedApp":200,"seq":2}""")
        file.setLastModified(2_000_000L)

        val second = AgentGuest.readFocus(file, nowMs = 2_000_020L)
        assertNotNull(second)
        assertNotSame(first, second)
        assertEquals(200L, second!!.optLong("focusedApp"))

        file.writeText("""{"focusedApp":300,"seq":3}""")
        file.setLastModified(2_000_000L)

        val third = AgentGuest.readFocus(file, nowMs = 2_000_060L)
        assertNotNull(third)
        assertNotSame(second, third)
        assertEquals(300L, third!!.optLong("focusedApp"))

        val fourth = AgentGuest.readFocus(file, nowMs = 2_000_070L)
        assertSame(third, fourth)
    }

    @Test fun observerReadCrossingStabilityWindowDoesNotCacheStaleSnapshot() {
        val file = File(tmp.root, "focus.json").apply {
            writeText("""{"focusedApp":100,"seq":1}""")
            setLastModified(2_000_000L)
        }
        var now = 2_000_010L
        val observed = AgentGuest.readFocusFresh(
            file = file,
            nowMs = { now },
            read = { target ->
                val json = org.json.JSONObject(target.readText())
                target.writeText("""{"focusedApp":200,"seq":2}""")
                target.setLastModified(2_000_000L)
                now = 2_000_060L
                json
            },
        )
        assertNotNull(observed)
        assertEquals(100L, observed!!.optLong("focusedApp"))

        val polled = AgentGuest.readFocus(file, nowMs = 2_000_070L)
        assertNotNull(polled)
        assertNotSame(observed, polled)
        assertEquals(200L, polled!!.optLong("focusedApp"))
    }

    @Test fun deletedFocusFileClearsCacheAndReturnsNull() {
        val file = File(tmp.root, "focus.json").apply {
            writeText("""{"focusedApp":42,"seq":1}""")
            setLastModified(1_000_000L)
        }
        assertNotNull(AgentGuest.readFocus(file, nowMs = 1_005_000L))
        file.delete()
        assertNull(AgentGuest.readFocus(file, nowMs = 1_006_000L))
    }
}
