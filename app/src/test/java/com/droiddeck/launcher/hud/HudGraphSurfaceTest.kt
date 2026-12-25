package com.droiddeck.launcher.hud

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.FrameLayout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HudGraphSurfaceTest {
    private val activity = Robolectric.buildActivity(android.app.Activity::class.java).setup().visible().get()
    private val root = FrameLayout(activity).also { activity.setContentView(it) }

    private fun lay() {
        val exactly = { s: Int -> View.MeasureSpec.makeMeasureSpec(s, View.MeasureSpec.EXACTLY) }
        root.measure(exactly(2000), exactly(1000))
        root.layout(0, 0, 2000, 1000)
    }

    private fun hud(vararg changes: Pair<String, String>): DroidDeckHudView {
        val hud = DroidDeckHudView(activity)
        root.addView(hud, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        hud.applyConfig(DroidDeckHudConfig.encode(DroidDeckHudConfig.DEFAULTS + changes))
        hud.setFrameStats(FrameStats())
        hud.showForTest(DroidDeckHudPanelTest.SNAPSHOT, "DXVK", 0L)
        hud.requestLayout()
        lay()
        return hud
    }

    @Test fun theSurfaceCoversTheGraphInsideTheHud() {
        for (size in listOf("minimal", "pill", "mega", "strip")) {
            val hud = hud("hudSize" to size)
            hud.x = 100.4f; hud.y = 50.6f
            val area = hud.graphArea()
            assertNotNull(size, area)
            val graph = hud.graphForTest()!!
            assertTrue(size, area!!.left <= 100.4f + graph.left && area.right >= 100.4f + graph.right - 1f)
            assertTrue(size, Rect(100, 50, 101 + hud.width, 51 + hud.height).contains(area))
            val look = hud.graphLook()!!
            assertEquals(size, area.width(), look.background.width)
            assertEquals(size, area.height(), look.background.height)
            assertEquals(size, graph.width(), look.graph.width(), 0.01f)
            root.removeView(hud)
        }
    }

    @Test fun theHudsPanelStaysBehindTheGraph() {
        val hud = hud("hudSize" to "pill", "hudOpacity" to "80")
        val background = hud.graphLook()!!.background
        assertEquals(204f, Color.alpha(background.getPixel(background.width / 2, background.height / 2)).toFloat(), 2f)
    }

    @Test fun aMovingHiddenOrDockedHudDrawsTheGraphItself() {
        val hud = hud("hudSize" to "pill")
        assertNotNull(hud.graphArea())
        hud.scaleX = 0.8f
        assertNull(hud.graphArea())
        hud.scaleX = 1f
        hud.setDockPreview(DroidDeckHudDock.LEFT, 0.5f)
        assertNull(hud.graphArea())
        hud.setDockPreview(DroidDeckHudDock.NONE, 0f)
        hud.visibility = View.GONE
        assertNull(hud.graphArea())
        root.removeView(hud)
        assertNull(hud("showFPSGraph" to "0").graphArea())
        assertNull(hud("hudDock" to "left").graphArea())
    }

    @Test fun theSurfaceWaitsUntilTheHudRests() {
        val hud = hud("hudSize" to "pill")
        val surface = HudGraphSurface(activity)
        root.addView(surface, FrameLayout.LayoutParams(0, 0))
        val here = hud.graphArea()!!
        val there = Rect(here).apply { offset(40, 0) }
        surface.place(here, 1000L, hud::graphLook)
        surface.place(here, 1200L, hud::graphLook)
        assertEquals(View.GONE, surface.visibility)
        surface.place(here, 1300L, hud::graphLook)
        assertEquals(View.VISIBLE, surface.visibility)
        assertEquals(here.width(), surface.layoutParams.width)
        surface.place(there, 1400L, hud::graphLook)
        assertEquals(View.GONE, surface.visibility)
        assertFalse(surface.live)
        surface.place(there, 1700L, hud::graphLook)
        assertEquals(View.VISIBLE, surface.visibility)
        surface.place(null, 1800L, hud::graphLook)
        assertEquals(View.GONE, surface.visibility)
    }

    @Test fun theFirstPictureHasTheFramesSoFar() {
        val hud = hud("hudSize" to "pill")
        val stats = FrameStats()
        for (i in 1..200) stats.add(20_000_000L, i * 20_000_000L)
        hud.setFrameStats(stats)
        val expected = FloatArray(FrameStats.GRAPH_FRAMES).also { stats.graph(it) }
        assertTrue(expected.any { it > 0f })
        assertArrayEquals(expected, hud.graphLook()!!.frametimes, 0f)
    }

    private fun shownSurface(): HudGraphSurface {
        val hud = hud("hudSize" to "pill")
        val surface = HudGraphSurface(activity)
        root.addView(surface, FrameLayout.LayoutParams(0, 0))
        val area = hud.graphArea()!!
        surface.place(area, 1000L, hud::graphLook)
        surface.place(area, 1300L, hud::graphLook)
        assertEquals(View.VISIBLE, surface.visibility)
        return surface
    }

    private fun failDraw(surface: HudGraphSurface, between: () -> Unit) {
        surface.surfaceDestroyed(surface.holder)
        val drawn = CountDownLatch(1)
        surface.surfaceRedrawNeededAsync(surface.holder) { drawn.countDown() }
        assertTrue(drawn.await(5, TimeUnit.SECONDS))
        between()
        repeat(20) { Thread.sleep(10); shadowOf(Looper.getMainLooper()).idle() }
        assertFalse(surface.live)
    }

    @Test fun aFailedPictureLeavesTheGraphToTheWindowAndIsTriedAgain() {
        val surface = shownSurface()
        val area = Rect(0, 0, surface.layoutParams.width, surface.layoutParams.height).apply { offset(surface.x.toInt(), surface.y.toInt()) }
        failDraw(surface) {}
        assertEquals(View.GONE, surface.visibility)
        val now = SystemClock.uptimeMillis()
        surface.place(area, now, { null })
        assertEquals(View.GONE, surface.visibility)
        var asked = false
        surface.place(area, now + 5000L, { asked = true; null })
        assertTrue(asked)
    }

    @Test fun aPictureOfAnEarlierSurfaceDoesNotCount() {
        val surface = shownSurface()
        failDraw(surface) { surface.surfaceDestroyed(surface.holder) }
        assertEquals(View.VISIBLE, surface.visibility)
    }

    @Test fun aLaterPictureThatFailsAlsoLeavesTheGraphToTheWindow() {
        val surface = shownSurface()
        var lost = 0
        surface.onLost = { lost++ }
        surface.surfaceDestroyed(surface.holder)
        surface.redraw()
        repeat(40) { Thread.sleep(10); shadowOf(Looper.getMainLooper()).idle() }
        assertEquals(View.GONE, surface.visibility)
        assertEquals(1, lost)
    }

    @Test fun aRoundControlThatOnlyReachesIntoTheGraphIsFound() {
        val host = DroidDeckHudHost(activity)
        host.attach(root, 0)
        lay()
        host.passesTouchAt = { x, y -> (x - 120.5f) * (x - 120.5f) + (y - 81f) * (y - 81f) < 23f * 23f }
        assertTrue(host.controlUnder(Rect(100, 100, 758, 206), 0L))
    }

    @Test fun aControlUnderTheGraphIsFound() {
        val host = DroidDeckHudHost(activity)
        host.attach(root, 0)
        lay()
        assertFalse(host.controlUnder(Rect(100, 100, 400, 150), 0L))
        host.passesTouchAt = { x, y -> x in 380f..460f && y in 120f..200f }
        assertTrue(host.controlUnder(Rect(100, 100, 400, 150), 0L))
        assertFalse(host.controlUnder(Rect(500, 100, 800, 150), 10L))
        host.passesTouchAt = { _, _ -> true }
        assertFalse(host.controlUnder(Rect(500, 100, 800, 150), 20L))
        assertTrue(host.controlUnder(Rect(500, 100, 800, 150), 600L))
    }

    @Test fun aTurnedPictureComesBackAsItWasDrawn() {
        val undone = mapOf(0 to 0f, 7 to 270f, 3 to 180f, 4 to 90f)
        for (degrees in listOf(0, 90, 180, 270)) {
            val sideways = degrees % 180 != 0
            val buffer = Bitmap.createBitmap(if (sideways) 20 else 30, if (sideways) 30 else 20, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(buffer)
            HudGraphSurface.turnCanvas(canvas, degrees, 30, 20)
            canvas.drawRect(2f, 3f, 5f, 4f, Paint().apply { color = Color.RED })
            val turnBack = Matrix().apply { postRotate(undone.getValue(HudGraphSurface.undo(degrees))) }
            val shown = Bitmap.createBitmap(buffer, 0, 0, buffer.width, buffer.height, turnBack, false)
            assertEquals("$degrees", 30, shown.width)
            assertEquals("$degrees", 20, shown.height)
            for (y in 0 until 20) for (x in 0 until 30) {
                assertEquals("$degrees at $x,$y", if (x in 2..4 && y == 3) Color.RED else 0, shown.getPixel(x, y))
            }
        }
    }
}
