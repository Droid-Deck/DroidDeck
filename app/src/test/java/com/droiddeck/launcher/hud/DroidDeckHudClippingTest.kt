package com.droiddeck.launcher.hud

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DroidDeckHudClippingTest {
    @Test fun aLargerLayoutDrawsItsWholePanelAfterBeingMovedBackOnScreen() {
        val app = RuntimeEnvironment.getApplication()
        val root = FrameLayout(app)
        val hud = DroidDeckHudView(app)
        root.addView(hud, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        val config = DroidDeckHudConfig.DEFAULTS + ("hudScale" to "200")
        fun select(size: String) {
            hud.applyConfig(DroidDeckHudConfig.encode(config + ("hudSize" to size)))
            hud.showForTest(DroidDeckHudPanelTest.SNAPSHOT, "DXVK", 0L)
        }
        fun layout(w: Int, h: Int) {
            root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, w, h)
        }
        fun frame() = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
            .also { root.draw(Canvas(it)) }

        select("tiles")
        layout(3000, 2000)
        val naturalWidth = hud.width
        val naturalHeight = hud.height
        val viewportWidth = naturalWidth + 30
        val viewportHeight = naturalHeight / 2

        select("pill")
        layout(viewportWidth, viewportHeight)
        hud.y = viewportHeight - 10f
        select("tiles")
        layout(viewportWidth, viewportHeight)
        hud.x = 10f
        hud.y = 0f

        val afterMove = frame()
        val middle = hud.x.toInt() + hud.width / 2
        assertTrue("the HUD is drawn", Color.alpha(afterMove.getPixel(middle, hud.height / 2)) > 0)
        val lastDrawnRow = (hud.height - 1 downTo 0).first { Color.alpha(afterMove.getPixel(middle, it)) > 0 }
        assertTrue("the bottom edge and its outer inset are visible after the move; cutoff row $lastDrawnRow",
            lastDrawnRow < hud.height - 1)
        assertTrue("vertical fitting preserves the panel aspect instead of clipping it", hud.width < naturalWidth)

        layout(3000, 2000)
        assertEquals(naturalWidth, hud.width)
        assertEquals(naturalHeight, hud.height)
    }

    @Test fun aNarrowViewportFitsBothDimensionsAndKeepsThePanelAspect() {
        val hud = DroidDeckHudView(RuntimeEnvironment.getApplication())
        hud.applyConfig(DroidDeckHudConfig.encode(DroidDeckHudConfig.DEFAULTS + ("hudSize" to "tiles")))
        hud.showForTest(DroidDeckHudPanelTest.SNAPSHOT, "DXVK", 0L)
        val unlimited = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        hud.measure(unlimited, unlimited)
        val naturalWidth = hud.measuredWidth
        val naturalHeight = hud.measuredHeight
        val narrow = View.MeasureSpec.makeMeasureSpec(naturalWidth / 2, View.MeasureSpec.AT_MOST)
        hud.measure(narrow, unlimited)
        assertEquals(naturalWidth / 2, hud.measuredWidth)
        assertEquals(naturalHeight / 2f, hud.measuredHeight.toFloat(), 2f)
    }
}
