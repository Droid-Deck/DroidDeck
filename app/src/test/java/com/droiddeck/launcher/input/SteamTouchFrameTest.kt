package com.droiddeck.launcher.input

import org.junit.Assert.assertEquals
import org.junit.Test

class SteamTouchFrameTest {
    private val letterboxed = SteamTouchFrame.resolve(0f, 270f, 1920f, 810f, 1920f, 1080f)

    @Test
    fun letterboxedFrameRoundTrips() {
        val x = SteamTouchFrame.toX(letterboxed, 0.25f)
        val y = SteamTouchFrame.toY(letterboxed, 0.75f)
        assertEquals(0.25f, SteamTouchFrame.normalizeX(letterboxed, x), 1e-6f)
        assertEquals(0.75f, SteamTouchFrame.normalizeY(letterboxed, y), 1e-6f)
    }

    @Test
    fun savedCoordinatesArePictureRelative() {
        assertEquals(0f, SteamTouchFrame.normalizeY(letterboxed, 270f), 1e-6f)
        assertEquals(1f, SteamTouchFrame.normalizeY(letterboxed, 810f), 1e-6f)
        assertEquals(0.5f, SteamTouchFrame.normalizeY(letterboxed, 540f), 1e-6f)
    }

    @Test
    fun missingFrameUsesView() {
        val b = SteamTouchFrame.resolve(null, null, null, null, 1920f, 1080f)
        assertEquals(0.5f, SteamTouchFrame.normalizeX(b, 960f), 1e-6f)
        assertEquals(0.5f, SteamTouchFrame.normalizeY(b, 540f), 1e-6f)
    }

    @Test
    fun emptyFrameUsesView() {
        val b = SteamTouchFrame.resolve(10f, 10f, 10f, 10f, 1920f, 1080f)
        assertEquals(1920f, b.width, 0f)
        assertEquals(1080f, b.height, 0f)
    }

    @Test
    fun zoomedFrameBeyondViewUsesView() {
        val b = SteamTouchFrame.resolve(-960f, -540f, 2880f, 1620f, 1920f, 1080f)
        assertEquals(0f, b.left, 0f)
        assertEquals(1920f, b.width, 0f)
    }
}
