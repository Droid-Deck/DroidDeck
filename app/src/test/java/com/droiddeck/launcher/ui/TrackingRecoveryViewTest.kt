package com.droiddeck.launcher.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.KeyEvent
import android.view.View
import android.widget.Button
import androidx.compose.ui.graphics.toArgb
import com.droiddeck.launcher.glasses.TrackingRecovery
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TrackingRecoveryViewTest {
    private fun view()=TrackingRecoveryView(RuntimeEnvironment.getApplication(), onSettings = {})
    private fun render(view: View, width: Int=1920, height: Int=1200): Bitmap {
        view.measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(height,View.MeasureSpec.EXACTLY))
        view.layout(0,0,width,height)
        return Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }
    }
    private fun save(bitmap: Bitmap, name: String) {
        val file=File("build/reports/tracking-recovery/$name.png");file.parentFile!!.mkdirs()
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG,100,it) }
    }

    @Test fun recoveredTrackingRemovesTheScreenAndItsTouchTarget() {
        val view=view()
        assertEquals(View.GONE,view.visibility)
        view.update(TrackingRecovery.LOST,false)
        assertEquals(View.VISIBLE,view.visibility)
        assertTrue(view.contentDescription.contains("Look around slowly"))
        assertTrue(view.isClickable)
        view.update(null,false)
        assertEquals(View.GONE,view.visibility)
        assertNull(view.contentDescription)
    }

    @Test fun everyRecoveryStateHasItsOwnActionAndFitsThePhone() {
        val view=view()
        for((state,instruction) in listOf(TrackingRecovery.LOST to "Look around slowly",TrackingRecovery.RECENTER to "tap Recenter",
            TrackingRecovery.STABILIZING to "Keep the glasses steady",TrackingRecovery.DISCONNECTED to "USB-access prompt")) {
            view.update(state,false,Themes.byId(Themes.ELECTRIC))
            assertTrue(view.contentDescription.contains(instruction))
            render(view,1080,600).also { save(it,"phone-${state.name.lowercase()}");it.recycle() }
        }
    }

    @Test fun paletteChangesKeepPressedActionsAttached() {
        for (state in listOf(TrackingRecovery.RECENTER, TrackingRecovery.READ_ERROR)) {
            var taps = 0
            val view = TrackingRecoveryView(RuntimeEnvironment.getApplication(),
                onSettings = { taps++ }, onRetry = { taps++ }, onRecenter = { taps++ })
            view.update(state, true, Themes.byId(Themes.ELECTRIC))
            val actions = List(view.childCount) { view.getChildAt(it) }
            actions.forEach { it.isPressed = true }
            view.update(state, true, Themes.byId(Themes.PAPER))
            actions.forEachIndexed { index, action ->
                assertSame(action, view.getChildAt(index))
                assertTrue(action.isPressed)
                assertTrue(action.performClick())
            }
            assertEquals(actions.size, taps)
        }
    }

    @Test fun aPendingPoseRetryKeepsTheOverlayWithoutOfferingDuplicateRetries() {
        val view = view()
        view.update(TrackingRecovery.READ_ERROR, false)
        assertEquals(2, view.childCount)
        view.update(TrackingRecovery.RETRYING, false)
        assertEquals(View.VISIBLE, view.visibility)
        assertTrue(view.contentDescription.contains("Checking"))
        assertEquals(0, view.childCount)
        view.update(TrackingRecovery.READ_ERROR, false)
        assertEquals(2, view.childCount)
    }

    @Test fun failedReadsOfferRetryAndSettingsWithoutRecentering() {
        var retries = 0
        var settings = 0
        val view = TrackingRecoveryView(RuntimeEnvironment.getApplication(),
            onSettings = { settings++ }, onRetry = { retries++ }, onRecenter = { fail() })
        for (stereo in listOf(false, true)) {
            view.update(TrackingRecovery.READ_ERROR, stereo, Themes.byId(Themes.ELECTRIC))
            val width = if (stereo) 3840 else 1080
            val bitmap = render(view, width, if (stereo) 1080 else 600)
            save(bitmap, if (stereo) "read-error-stereo" else "read-error-phone")
            bitmap.recycle()
            assertTrue(view.contentDescription.contains("read tracking data"))
            val eyes = if (stereo) 2 else 1
            assertEquals(2 * eyes, view.childCount)
            for (eye in 0 until eyes) {
                val retry = view.getChildAt(2 * eye) as Button
                val options = view.getChildAt(2 * eye + 1) as Button
                assertEquals("Try again", retry.text.toString())
                assertEquals("Settings", options.text.toString())
                assertTrue(retry.left >= eye * width / eyes && retry.right < options.left)
                assertTrue(options.right <= (eye + 1) * width / eyes && options.bottom <= view.height)
                retry.performClick()
                options.performClick()
            }
            val stale = view.getChildAt(0)
            view.update(TrackingRecovery.DISCONNECTED, stereo)
            assertEquals(0, view.childCount)
            stale.performClick()
        }
        assertEquals(3, retries)
        assertEquals(3, settings)
    }

    @Test fun activationNeedsAMatchingPressOnTheCurrentCardAndFiresOnceInStereo() {
        val actions = mutableListOf<String>()
        val view = TrackingRecoveryView(RuntimeEnvironment.getApplication(), onSettings = { actions += "settings" },
            onRetry = { actions += "retry" }, onRecenter = { actions += "recenter" })
        val down = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BUTTON_A)
        val up = KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BUTTON_A)
        view.update(TrackingRecovery.READ_ERROR, true)
        view.navigate(up)
        view.navigate(down)
        view.navigate(KeyEvent.changeFlags(up, KeyEvent.FLAG_CANCELED))
        view.navigate(down)
        view.update(TrackingRecovery.RECENTER, true)
        view.navigate(up)
        assertTrue(actions.isEmpty())
        view.navigate(down)
        view.navigate(up)
        assertEquals(listOf("recenter"), actions)
    }

    @Test fun recenterIsAvailableInBothEyesOnlyWhenTrackingRequiresIt() {
        var taps = 0
        val view = TrackingRecoveryView(RuntimeEnvironment.getApplication(), onSettings = {}) { taps++ }
        for (stereo in listOf(false, true)) {
            view.update(TrackingRecovery.RECENTER, stereo)
            val width = if (stereo) 3840 else 2520
            val bitmap = render(view, width, 1080)
            save(bitmap, if (stereo) "recenter-stereo" else "recenter-phone")
            bitmap.recycle()
            val eyes = if (stereo) 2 else 1
            assertEquals(eyes, view.childCount)
            for (eye in 0 until eyes) {
                val button = view.getChildAt(eye) as Button
                assertEquals("Recenter", button.text.toString())
                assertTrue(button.left >= eye * width / eyes && button.right <= (eye + 1) * width / eyes)
                assertTrue(button.height >= 48 && button.bottom <= view.height)
                assertTrue(button.performClick())
            }
            val stale = view.getChildAt(0)
            for (state in listOf(TrackingRecovery.STABILIZING, TrackingRecovery.LOST, TrackingRecovery.DISCONNECTED, null)) {
                view.update(state, stereo)
                assertEquals(0, view.childCount)
                stale.performClick()
            }
        }
        assertEquals(3, taps)
    }

    @Test fun stereoDuplicatesTheWholeMessageForEachEyeAndMatchesMono() {
        val view=view();view.update(TrackingRecovery.LOST,false)
        val mono=render(view)
        try {
            view.update(TrackingRecovery.LOST,true)
            val stereo=render(view,3840,1200)
            try {
                save(mono,"glasses-mono");save(stereo,"glasses-stereo")
                val expected=IntArray(mono.width)
                val eye=IntArray(mono.width)
                val pixels=mono.width*mono.height
                for(x in listOf(0,mono.width)) {
                    var changed=0
                    var difference=0L
                    for(y in 0 until mono.height) {
                        mono.getPixels(expected,0,mono.width,0,y,mono.width,1)
                        stereo.getPixels(eye,0,mono.width,x,y,mono.width,1)
                        for(i in eye.indices) {
                            val actual=eye[i]
                            val reference=expected[i]
                            if(actual!=reference) changed++
                            difference+=abs((actual and 255)-(reference and 255))
                            difference+=abs(((actual ushr 8) and 255)-((reference ushr 8) and 255))
                            difference+=abs(((actual ushr 16) and 255)-((reference ushr 16) and 255))
                        }
                    }
                    assertTrue("Eye at x=$x changed $changed pixels",changed<pixels/1000)
                    assertTrue("Eye at x=$x has different content",difference.toDouble()/(pixels*3)<0.1)
                }
            } finally {
                stereo.recycle()
            }
        } finally {
            mono.recycle()
        }
    }

    @Test fun activePaletteChangesTheBackgroundAndMessageColors() {
        val view=view()
        for(theme in listOf(Themes.GRAPHITE,Themes.ELECTRIC,Themes.PAPER)) {
            val palette=Themes.byId(theme)
            view.update(TrackingRecovery.LOST,false,palette)
            val bitmap=render(view)
            try {
                assertEquals(palette.background.toArgb(),bitmap.getPixel(0,0))
                val row=IntArray(bitmap.width)
                val textColor=palette.onBackground.toArgb()
                var foundTextColor=false
                for(y in 0 until bitmap.height) {
                    bitmap.getPixels(row,0,bitmap.width,0,y,bitmap.width,1)
                    if(row.any { it==textColor }) {
                        foundTextColor=true
                        break
                    }
                }
                assertTrue("Missing message color for theme $theme",foundTextColor)
                save(bitmap,"theme-$theme")
            } finally {
                bitmap.recycle()
            }
        }
    }
}
