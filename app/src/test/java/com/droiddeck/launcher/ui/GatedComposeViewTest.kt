package com.droiddeck.launcher.ui

import android.content.ComponentName
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.ComposeView
import kotlinx.coroutines.delay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class GatedComposeViewTest {
    private var seen = 0

    private fun pump(ms: Long) {
        val end = System.nanoTime() + ms * 1_000_000L
        while (System.nanoTime() < end) {
            resumeDroppedUiDispatch()
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
    }

    private fun pumpUntil(what: () -> Boolean) {
        val end = System.nanoTime() + 5_000_000_000L
        while (!what() && System.nanoTime() < end) pump(20)
        assertTrue(what())
    }

    @Test fun aCoveredComposeViewStopsItsEffectsAndKeepsWhatItRemembered() {
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        val view = ComposeView(activity)
        val gate = view.gateComposition(activity.lifecycle, covered = false)
        view.setContent {
            val count = remember { mutableIntStateOf(0) }
            LaunchedEffect(Unit) {
                while (true) {
                    count.intValue++
                    seen = count.intValue
                    delay(10)
                }
            }
        }
        activity.setContentView(view)
        pumpUntil { seen >= 3 }
        gate.covered = true
        pump(100)
        val held = seen
        pump(200)
        assertEquals(held, seen)
        gate.covered = false
        pumpUntil { seen >= held + 3 }
    }

    @Test fun closingAGatedComposeViewShutsItsRecomposerDown() {
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        val view = ComposeView(activity)
        val gate = view.gateComposition(activity.lifecycle, covered = true)
        view.setContent { LaunchedEffect(Unit) { while (true) delay(10) } }
        activity.setContentView(view)
        pump(50)
        view.closeGated(gate)
        pumpUntil { gate.recomposer?.currentState?.value == Recomposer.State.ShutDown }
        assertTrue(activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }
}
