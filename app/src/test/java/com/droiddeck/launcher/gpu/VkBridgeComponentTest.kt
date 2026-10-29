package com.droiddeck.launcher.gpu

import com.droiddeck.launcher.core.SessionPart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CyclicBarrier
import kotlin.concurrent.thread

class VkBridgeComponentTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun anEarlierSessionsBridgeStoppingLateKeepsTheNewSessionsSocket() {
        val socket = tmp.newFile("server.sock")
        val old = VkBridgeComponent(socket, tmp.newFile("old.log"))
        val new = VkBridgeComponent(socket, tmp.newFile("new.log"))
        old.claim()
        new.claim()
        old.stop()
        assertTrue(socket.exists())
        new.stop()
        assertFalse(socket.exists())
    }

    @Test
    fun anEarlierSessionsBridgeStoppingWhileTheNextOneStartsNeverRemovesTheNewSocket() {
        val socket = File(tmp.root, "server.sock")
        repeat(2000) { round ->
            val old = VkBridgeComponent(socket, File(tmp.root, "old.log"))
            val new = VkBridgeComponent(socket, File(tmp.root, "new.log"))
            old.claimSocket()
            socket.createNewFile()
            val barrier = CyclicBarrier(2)
            val stopping = thread {
                barrier.await()
                old.stop()
            }
            barrier.await()
            new.claimSocket()
            socket.createNewFile()
            stopping.join()
            assertTrue("round $round", socket.exists())
            new.stop()
        }
    }

    @Test
    fun aBridgeStoppedWithNoNewerOneRemovesItsSocket() {
        val socket = tmp.newFile("server.sock")
        val bridge = VkBridgeComponent(socket, tmp.newFile("bridge.log"))
        bridge.claim()
        bridge.stop()
        assertFalse(socket.exists())
        socket.createNewFile()
        bridge.stop()
        assertTrue(socket.exists())
    }

    @Test
    fun theBridgeStopsAfterEveryOtherPartInReverseStartOrder() {
        class Part : SessionPart() {
            override fun start() {}
            override fun stop() {}
        }
        val bridge = VkBridgeComponent(tmp.newFile("server.sock"), tmp.newFile("bridge.log"))
        val clocks = Part()
        val audio = Part()
        val (first, last) = VkBridgeComponent.stopOrder(listOf(bridge, clocks, audio))
        assertEquals(listOf(audio, clocks), first)
        assertEquals(listOf(bridge), last)
        assertEquals(Pair(listOf(audio), emptyList<SessionPart>()), VkBridgeComponent.stopOrder(listOf(audio)))
    }
}
