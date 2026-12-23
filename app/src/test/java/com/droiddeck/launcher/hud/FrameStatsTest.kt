package com.droiddeck.launcher.hud

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random
import kotlin.math.roundToInt

class FrameStatsTest {
    private class Mango {
        val frametimeData = ArrayList<Float>(List(200) { 0f })
        var lastPresentTime = 0L
        var lastFpsUpdate = 0L
        var framesSinceUpdate = 0L
        var fps = 0.0

        fun update(frametimeNs: Long, now: Long) {
            val elapsed = now - lastFpsUpdate
            if (lastPresentTime != 0L) {
                frametimeData.add(frametimeNs / 1000000f)
                frametimeData.removeAt(0)
            }
            if (elapsed >= 500000000L) {
                fps = 1000000000.0 * framesSinceUpdate / elapsed
                framesSinceUpdate = 0
                lastFpsUpdate = now
            }
            lastPresentTime = now
            framesSinceUpdate++
        }
    }

    @Test fun readingsMatchMangoHudFrameByFrame() {
        val random = Random(7)
        val stats = FrameStats()
        val mango = Mango()
        var now = 5_000_000_000L
        val graph = FloatArray(FrameStats.GRAPH_FRAMES)
        repeat(20_000) { i ->
            val frametime = when {
                i % 977 == 0 -> 100_000_000L
                i % 131 == 0 -> 33_000_000L
                else -> 2_700_000L + random.nextLong(-400_000L, 400_000L)
            }
            now += frametime
            stats.add(frametime, now)
            mango.update(frametime, now)
            assertEquals("fps at frame $i", mango.fps.toFloat(), stats.fps, 0.0001f)
            assertEquals(1000f / maxOf(mango.fps.toFloat(), 1f), stats.frametimeMs(), 0.0001f)
            if (i % 499 == 0 || i < 210) {
                stats.graph(graph)
                assertArrayEquals("graph at frame $i", mango.frametimeData.toFloatArray(), graph, 0f)
                assertEquals(mango.frametimeData.min(), stats.graphMinMs(), 0f)
                assertEquals(mango.frametimeData.max(), stats.graphMaxMs(), 0f)
            }
        }
    }

    @Test fun compositorFramesWakeTheHudWhenGamescopeSharesNone() {
        val feed = GameFrameFeed(java.io.File("/nonexistent/droiddeck-hud/frames"))
        var now = 1_000_000_000L
        assertFalse(feed.poll(now))
        feed.onCompositorFrame(now)
        now += 16_666_667L
        feed.onCompositorFrame(now)
        assertTrue(feed.poll(now))
        assertFalse(feed.poll(now + 1))
    }

    @Test fun slowFramesCountOnlyFramesOver33MsInTheWindow() {
        val stats = FrameStats()
        var now = 1_000_000_000L
        for (ft in listOf(16_666_667L, 40_000_000L, 16_666_667L, 50_000_000L, 2_000_000_000L, 16_666_667L)) {
            now += ft
            stats.add(ft, now)
        }
        assertEquals(2, stats.slowFrames(now, 60_000_000_000L))
        assertEquals(0, stats.slowFrames(now + 120_000_000_000L, 60_000_000_000L))
        stats.reset()
        assertEquals(0, stats.slowFrames(now, 60_000_000_000L))
    }

    @Test fun guestFrameTimesMoveByThePausedSessionsClockShift() {
        val control = java.io.File.createTempFile("dd-clock", null)
        try {
            control.writeBytes(java.nio.ByteBuffer.allocate(8).order(java.nio.ByteOrder.LITTLE_ENDIAN).putLong(62_283_930_706L).array())
            val feed = GameFrameFeed(java.io.File("/nonexistent/droiddeck-hud/frames"), clockControl = control)
            assertEquals(62_283_930_706L, feed.guestClockShift(1_000_000_000L, 1_000_000_000L))
            control.writeBytes(java.nio.ByteBuffer.allocate(8).order(java.nio.ByteOrder.LITTLE_ENDIAN).putLong(70_000_000_000L).array())
            assertEquals(62_283_930_706L, feed.guestClockShift(1_050_000_000L, 1_000_000_000L))
            assertEquals(70_000_000_000L, feed.guestClockShift(1_200_000_000L, 100_000_000L))
            assertEquals(0L, GameFrameFeed(java.io.File("/nonexistent/droiddeck-hud/frames")).guestClockShift(0L, 0L))
        } finally {
            control.delete()
        }
    }

    @Test fun compositorFramesDoNotCountAsLiveGamescopeFrames() {
        val feed = GameFrameFeed(java.io.File("/nonexistent/droiddeck-hud/frames"))
        var now = 1_000_000_000L
        assertFalse(feed.live)
        feed.onCompositorFrame(now)
        now += 16_666_667L
        feed.onCompositorFrame(now)
        feed.poll(now)
        assertFalse(feed.live)
    }

    @Test fun aCompletedPeriodIsCountedWhenMangoHudWouldRedraw() {
        val stats = FrameStats()
        var now = 1_000_000_000L
        stats.add(10_000_000L, now)
        assertEquals(1L, stats.fpsUpdates)
        repeat(49) { now += 10_000_000L; stats.add(10_000_000L, now) }
        assertEquals(1L, stats.fpsUpdates)
        now += 10_000_000L; stats.add(10_000_000L, now)
        assertEquals(2L, stats.fpsUpdates)
        assertEquals(100f, stats.fps, 0.01f)
    }

    @Test fun aSteadyRateReadsExactlyWithoutMillisecondRounding() {
        val stats = FrameStats()
        var now = 1_000_000_000L
        val frametime = 16_666_667L
        repeat(600) { now += frametime; stats.add(frametime, now) }
        assertEquals(60f, stats.fps, 0.01f)
        val lows = stats.lows(now)
        assertEquals(60f, lows.low1Fps, 0.01f)
        assertEquals(60f, lows.low01Fps, 0.01f)
        assertEquals(60f, stats.averageFps(), 0.01f)
    }

    @Test fun stuttersShowInTheGraphAndTheLows() {
        val stats = FrameStats()
        var now = 1_000_000_000L
        repeat(1000) { i ->
            val frametime = if (i % 100 == 50) 100_000_000L else 2_700_000L
            now += frametime
            stats.add(frametime, now)
        }
        assertEquals(100f, stats.graphMaxMs(), 0.001f)
        assertEquals(2.7f, stats.graphMinMs(), 0.001f)
        assertEquals(10f, stats.lows(now).low01Fps, 0.01f)
        assertEquals(370.37f, stats.lows(now).low1Fps, 0.01f)
    }

    @Test fun pausesStayOutOfTheAverageAndLowsButNotTheGraph() {
        val stats = FrameStats()
        var now = 1_000_000_000L
        repeat(300) { now += 10_000_000L; stats.add(10_000_000L, now) }
        now += 3_000_000_000L
        stats.add(3_000_000_000L, now)
        assertEquals(100f, stats.lows(now).low01Fps, 0.01f)
        assertEquals(3000f, stats.graphMaxMs(), 0.01f)
    }

    @Test fun lowsUseOnlyTheLastWindowAfterWrapAndReset() {
        val stats = FrameStats()
        val random = Random(29)
        var now = 1_000_000_000L
        for (count in listOf(FrameStats.LOWS_FRAMES + 137, 321)) {
            stats.reset()
            val samples = List(count) { random.nextLong(1_000_000, 80_000_000) }
            for (time in samples) {
                now += time
                stats.add(time, now)
            }
            val sorted = samples.takeLast(FrameStats.LOWS_FRAMES).sorted()
            fun fps(p: Double) = (1e9 / sorted[(sorted.lastIndex * p).roundToInt()]).toFloat()
            val lows = stats.lows(now)
            assertEquals(fps(0.99), lows.low1Fps, 0f)
            assertEquals(fps(0.999), lows.low01Fps, 0f)
            assertEquals(fps(0.9999), lows.low001Fps, 0f)
        }
    }

    @Test fun resetStartsOver() {
        val stats = FrameStats()
        var now = 1_000_000_000L
        repeat(300) { now += 10_000_000L; stats.add(10_000_000L, now) }
        stats.reset()
        assertEquals(0f, stats.fps, 0f)
        assertEquals(0f, stats.graphMaxMs(), 0f)
        assertEquals(FrameStats.Lows.EMPTY, stats.lows(now))
    }

    @Test fun minHeapLowsMatchFullSortAcrossEdgeSizesAndDistributions() {
        val stats = FrameStats()
        val random = Random(99)
        var now = 1_000_000_000L
        val cases = listOf(
            listOf(10_000_000L, 20_000_000L),
            listOf(30_000_000L, 10_000_000L, 20_000_000L),
            List(100) { (it + 1) * 1_000_000L },
            List(101) { (101 - it) * 1_000_000L },
            List(FrameStats.LOWS_FRAMES) { 16_666_667L },
            List(FrameStats.LOWS_FRAMES) { random.nextLong(1_000_000L, 120_000_000L) },
            List(FrameStats.LOWS_FRAMES + 2500) { random.nextLong(2_000_000L, 90_000_000L) },
        )
        for (samples in cases) {
            stats.reset()
            for (ft in samples) {
                now += ft
                stats.add(ft, now)
            }
            val sorted = samples.takeLast(FrameStats.LOWS_FRAMES).sorted()
            fun fps(p: Double) = (1e9 / sorted[(sorted.lastIndex * p).roundToInt()]).toFloat()
            val lows = stats.lows(now)
            assertEquals(fps(0.99), lows.low1Fps, 0f)
            assertEquals(fps(0.999), lows.low01Fps, 0f)
            assertEquals(fps(0.9999), lows.low001Fps, 0f)
            assertTrue(stats.lows(now + 10_000_000_000L) === lows)

            val extra = 250_000_000L
            now += 1_000_000_000L
            stats.add(extra, now)
            val updated = stats.lows(now)
            assertTrue(updated !== lows)
            val updatedSorted = (samples + extra).takeLast(FrameStats.LOWS_FRAMES).sorted()
            fun updatedFps(p: Double) = (1e9 / updatedSorted[(updatedSorted.lastIndex * p).roundToInt()]).toFloat()
            assertEquals(updatedFps(0.99), updated.low1Fps, 0f)
            assertEquals(updatedFps(0.999), updated.low01Fps, 0f)
            assertEquals(updatedFps(0.9999), updated.low001Fps, 0f)
        }
    }

    @Test fun engineNamesFollowMangoHud() {
        assertEquals("DXVK", GameFrameFeed.engineLabel("DXVK"))
        assertEquals("VKD3D", GameFrameFeed.engineLabel("vkd3d"))
        assertEquals("ZINK", GameFrameFeed.engineLabel("mesa zink"))
        assertEquals("METAL", GameFrameFeed.engineLabel("Machlator"))
        assertEquals("GAMESCOPE", GameFrameFeed.engineLabel("gamescope"))
        assertEquals("GAMESCOPE", GameFrameFeed.engineLabel(""))
        assertEquals("VULKAN", GameFrameFeed.engineLabel("UnityEngine"))
    }
}
