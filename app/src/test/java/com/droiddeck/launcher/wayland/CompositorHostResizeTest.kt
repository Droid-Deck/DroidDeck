package com.droiddeck.launcher.wayland

import android.graphics.SurfaceTexture
import android.os.Looper
import android.view.Surface
import org.junit.Assert.assertFalse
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
