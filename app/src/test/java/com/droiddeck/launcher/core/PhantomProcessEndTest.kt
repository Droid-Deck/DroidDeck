package com.droiddeck.launcher.core

import android.content.Context
import android.provider.Settings
import com.droiddeck.launcher.runtime.GuestWorkers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PhantomProcessEndTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @After
    fun tearDown() {
        GuestWorkers.sessionRootUncounted = null
    }

    private fun limit(on: Boolean) {
        Settings.Global.putString(context.contentResolver, "settings_enable_monitor_phantom_procs", on.toString())
    }

    @Test
    fun aSessionTheLimitEndedIsNoLongerReportedAsHandled() {
        limit(true)
        GuestWorkers.sessionRootUncounted = true
        assertEquals(PhantomProcessStatus.UNCOUNTED, PhantomProcessLimit.read(context, 34))
        assertFalse(PhantomProcessLimit.noteSessionEnd(context, 1, 34))
        assertFalse(PhantomProcessLimit.endedASession(context))
        assertTrue(PhantomProcessLimit.noteSessionEnd(context, 137, 34))
        assertTrue(PhantomProcessLimit.endedASession(context))
        assertEquals(PhantomProcessStatus.ENABLED, PhantomProcessLimit.read(context, 34))
        limit(false)
        assertEquals(PhantomProcessStatus.DISABLED, PhantomProcessLimit.read(context, 34))
    }

    @Test
    fun onlyAKillUnderTheLimitCounts() {
        assertTrue(PhantomProcessLimit.endedByLimit(137, PhantomProcessStatus.UNSET, inWorkers = true, lowMemory = false))
        assertFalse(PhantomProcessLimit.endedByLimit(137, PhantomProcessStatus.DISABLED, inWorkers = true, lowMemory = false))
        assertFalse(PhantomProcessLimit.endedByLimit(137, PhantomProcessStatus.ENABLED, inWorkers = false, lowMemory = false))
        assertFalse(PhantomProcessLimit.endedByLimit(137, PhantomProcessStatus.ENABLED, inWorkers = true, lowMemory = true))
        assertFalse(PhantomProcessLimit.endedByLimit(0, PhantomProcessStatus.ENABLED, inWorkers = true, lowMemory = false))
    }
}
