package com.droiddeck.launcher.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class LogoFramesTest {
    @Test fun theLoopRestsOnTheSamePictureAtBothEnds() {
        assertEquals(0, LogoFrames.pictureAt(0f))
        assertEquals(0, LogoFrames.pictureAt(0.10f))
        assertEquals(1, LogoFrames.pictureAt(12.5f / LogoFrames.PER_LOOP))
        assertEquals(LogoFrames.COUNT - 1, LogoFrames.pictureAt(102.5f / LogoFrames.PER_LOOP))
        assertEquals(0, LogoFrames.pictureAt(0.91f))
        assertEquals(0, LogoFrames.pictureAt(1f))
    }

    @Test fun everyPictureIsBundled() {
        val dir = listOf("src/main/assets", "app/src/main/assets").map(::File).first { it.isDirectory }
        repeat(LogoFrames.COUNT) { assertTrue("$it", File(dir, LogoFrames.asset(it)).length() > 0) }
    }

    @Test fun picturesAreNeverDecodedSmallerThanTheyAreDrawn() {
        for (width in 100..LogoFrames.PIXELS_WIDE) {
            val decoded = LogoFrames.PIXELS_WIDE / LogoFrames.sampleFor(width)
            assertTrue("$width", decoded >= width && decoded / 2 < width)
        }
        assertEquals(1, LogoFrames.sampleFor(1200))
    }

    @Test fun recolouringKeepsWhiteWhite() {
        for (degrees in listOf(-207f, -90f, 45f, 120f)) {
            val m = LogoFrames.hue(degrees).values
            for (row in 0..2) assertEquals(1f, m[row * 5] + m[row * 5 + 1] + m[row * 5 + 2], 0.001f)
        }
    }
}
