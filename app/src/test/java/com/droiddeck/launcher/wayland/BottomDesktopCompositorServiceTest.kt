package com.droiddeck.launcher.wayland

import android.os.Message
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class BottomDesktopCompositorServiceTest {
    @Test fun onlyTheCurrentRetryReceivesTheLatestSize() {
        val pending = PendingBottomAttach()
        val first = Message.obtain()
        pending.set(first.data)
        pending.resize(800, 600)
        pending.resize(600, 800)
        pending.clear()
        pending.resize(1920, 1080)
        val next = Message.obtain()
        pending.set(next.data)
        pending.resize(1280, 720)
        assertEquals(600, first.data.getInt(BottomDesktopCompositorService.KEY_WIDTH))
        assertEquals(800, first.data.getInt(BottomDesktopCompositorService.KEY_HEIGHT))
        assertEquals(1280, next.data.getInt(BottomDesktopCompositorService.KEY_WIDTH))
        assertEquals(720, next.data.getInt(BottomDesktopCompositorService.KEY_HEIGHT))
        first.recycle()
        next.recycle()
    }
}
