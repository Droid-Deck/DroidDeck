package com.droiddeck.launcher.wayland

import android.graphics.SurfaceTexture
import android.os.Looper
import android.view.Surface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class CompositorHostResizeTest {
    @Test fun rollbackReissuesExactlyOnceWhetherOrNotTheTimerFiredDuringXr() {
        for (timerFired in listOf(false, true)) {
            val callbacks = mutableListOf<Runnable>()
            val rearm = FrameGenRearm(Any()) { callbacks.add(it) }
            var calls = 0
            rearm.schedule { calls++ }
            val restore = checkNotNull(rearm.take())
            if (timerFired) callbacks.first().run()
            assertEquals(0, calls)
            rearm.schedule(restore)
            if (!timerFired) callbacks.first().run()
            assertEquals(0, calls)
            callbacks.last().run()
            assertEquals(1, calls)
            assertNull(rearm.take())
        }
    }

    @Test fun supersededRequestsCannotRearmTheNextOwnerEvenWithTheSameCallback() {
        val callbacks = mutableListOf<Runnable>()
        val rearm = FrameGenRearm(Any()) { callbacks.add(it) }
        var calls = 0
        val action: () -> Unit = { calls++ }
        rearm.schedule(action)
        rearm.take()
        rearm.schedule(action)
        rearm.schedule(action)
        callbacks.take(2).forEach { it.run() }
        assertEquals(0, calls)
        callbacks.last().run()
        assertEquals(1, calls)
    }

    @Test fun staleHolderCannotRestartTheFlatClockOrReplaceAnotherSurface() {
        val host = CompositorHost::class.java
        val texture = SurfaceTexture(0)
        val outgoing = Surface(texture)
        val replacement = Surface(texture)
        var rearmed = false
        try {
            ReflectionHelpers.setStaticField(host, "started", true)
            for (owner in listOf(null, replacement)) {
                ReflectionHelpers.setStaticField(host, "attached", owner)
                CompositorHost.resize(outgoing) { rearmed = true }
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
                assertSame(owner, ReflectionHelpers.getStaticField<Surface?>(host, "attached"))
                assertFalse(ReflectionHelpers.getStaticField<Boolean>(host, "vsyncRunning"))
                assertFalse(rearmed)
            }
        } finally {
            ReflectionHelpers.setStaticField(host, "started", false)
            ReflectionHelpers.setStaticField(host, "attached", null as Surface?)
            outgoing.release()
            replacement.release()
            texture.release()
        }
    }
}
