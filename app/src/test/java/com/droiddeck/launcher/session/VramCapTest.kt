package com.droiddeck.launcher.session

import androidx.test.core.app.ApplicationProvider
import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class VramCapTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun offAddsNothingToTheSession() {
        assertEquals(emptyList<String>(), VramCap.guestEnv(VramCap.OFF))
    }

    @Test
    fun aLimitTurnsOnTheLayerWithItsSize() {
        assertEquals(listOf("DROIDDECK_VRAM_CAP=1", "DROIDDECK_VRAM_CAP_MB=4096"), VramCap.guestEnv(4096))
    }

    @Test
    fun choicesStayBelowTheDeviceRam() {
        assertEquals(listOf(0, 2048, 3072, 4096, 6144), VramCap.choices(11_600))
        assertEquals(listOf(0, 2048, 3072), VramCap.choices(4_096))
    }

    @Test
    fun preferenceDefaultsOffAndKeepsOnlyKnownValues() {
        assertEquals(VramCap.OFF, SessionPrefs.graphicsMemoryLimitMb(context))
        SessionPrefs.setGraphicsMemoryLimitMb(context, 3072)
        assertEquals(3072, SessionPrefs.graphicsMemoryLimitMb(context))
        context.getSharedPreferences("session", Context.MODE_PRIVATE).edit().putInt("graphicsMemoryLimitMb", 1234).commit()
        assertEquals(VramCap.OFF, SessionPrefs.graphicsMemoryLimitMb(context))
        assertThrows(IllegalArgumentException::class.java) { SessionPrefs.setGraphicsMemoryLimitMb(context, 1234) }
    }
}
