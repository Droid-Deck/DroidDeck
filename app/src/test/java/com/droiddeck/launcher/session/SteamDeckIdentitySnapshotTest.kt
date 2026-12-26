package com.droiddeck.launcher.session

import android.app.Application
import com.droiddeck.launcher.runtime.SessionMounts
import java.io.File
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE, application = Application::class)
class SteamDeckIdentitySnapshotTest {
    private val context = RuntimeEnvironment.getApplication()
    private val base = SessionSnapshots.hostDir(context).apply { mkdirs() }
    private val slot = "fDeck"
    private val original = UUID.randomUUID()

    @After fun cleanup() {
        SessionSnapshots.rename = { from, to -> from.renameTo(to) }
        SessionSnapshots.purge(context, slot)
    }

    private fun freeze(token: UUID): SessionSnapshots.Failure? {
        val stage = SessionSnapshots.beginSave(base, slot)
        return try {
            val fresh = File(base, "$slot.new").apply { mkdirs() }
            File(fresh, "set").writeText("snapshot")
            SessionSnapshots.place(base, stage, slot, System.currentTimeMillis(), 1, null, null, File(base, "$slot.input")) {
                assertFalse(File(fresh, "meta.json").exists())
                SessionMounts.remember(context, slot, it, token)
            }
        } finally {
            SessionSnapshots.endSave(base, slot)
        }
    }

    @Test fun interruptedPlacementCanRecoverTheTokenWithTheStagedSnapshot() {
        SessionSnapshots.rename = { _, _ -> false }
        assertNotNull(freeze(original))
        SessionSnapshots.rename = { from, to -> from.renameTo(to) }
        SessionSnapshots.sweep(context)
        val saved = requireNotNull(SessionSnapshots.saved(context, slot))
        assertEquals(original, SessionMounts.restore(context, slot, saved.savedAt))
    }

    @Test fun twoGenerationsSurviveUntilTheirSlotIsPurged() {
        val next = UUID.randomUUID()
        SessionMounts.remember(context, slot, 1L, original)
        SessionMounts.remember(context, slot, 2L, next)
        assertEquals(original, SessionMounts.restore(context, slot, 1L))
        assertEquals(next, SessionMounts.restore(context, slot, 2L))
        SessionMounts.forget(context, slot)
        assertNull(SessionMounts.restore(context, slot, 1L))
        assertNull(SessionMounts.restore(context, slot, 2L))
    }

    @Test fun sweepingLeftoversKeepsOnlyThePublishedGeneration() {
        assertNull(freeze(original))
        val saved = requireNotNull(SessionSnapshots.saved(context, slot))
        SessionMounts.remember(context, slot, 1L, UUID.randomUUID())
        File(base, "$slot.old").mkdirs()
        SessionSnapshots.sweep(context)
        assertNull(SessionMounts.restore(context, slot, 1L))
        assertEquals(original, SessionMounts.restore(context, slot, saved.savedAt))
        File(base, "$slot/set").delete()
        SessionSnapshots.sweep(context)
        assertNull(SessionMounts.restore(context, slot, saved.savedAt))
    }
}
