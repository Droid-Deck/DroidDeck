package com.droiddeck.launcher.session

import android.app.Application
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.droiddeck.launcher.runtime.SessionMounts
import java.io.File
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
            val startedAt = System.currentTimeMillis()
            assertTrue(SessionMounts.remember(context, slot, startedAt, token))
            SessionSnapshots.place(base, stage, slot, startedAt, 1, null, null, File(base, "$slot.input"))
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

    @Test fun aDisabledRefreezeKeepsTheProcessTokenWithoutGrantingMounts() {
        val shared = listOf("/proc")
        val identity = listOf("/host/model:/proc/device-tree/model")
        val disabled = SessionMounts(shared, emptyList(), original)
        assertNull(disabled.steamEnvironment)
        try {
            SessionMounts.current = disabled
            assertEquals(shared, SessionMounts.select(context, original.toString()))
            SessionMounts.remember(context, slot, 2L, disabled.deckSession)
            val restored = SessionMounts.restore(context, slot, 2L)
            assertEquals(original, restored)
            SessionMounts.current = SessionMounts(shared + identity, identity, restored)
            assertEquals(shared + identity, SessionMounts.select(context, original.toString()))
        } finally {
            SessionMounts.current = null
        }
    }

    @Test fun failedTokenWriteRefusesTheSaveWhileTheGameIsStillRunning() {
        val failing = object : ContextWrapper(context) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                val prefs = super.getSharedPreferences(name, mode)
                return object : SharedPreferences by prefs {
                    override fun edit() = object : SharedPreferences.Editor by prefs.edit() {
                        override fun putString(key: String?, value: String?) = this
                        override fun commit() = false
                    }
                }
            }
        }
        val failure = requireNotNull(SessionSnapshots.save(failing, slot, 1, 1, null, null, null, deckSession = original))
        assertTrue(failure.why, failure.untouched && failure.final)
        assertTrue(failure.why.contains("Deck"))
        assertFalse(File(base, "$slot.new/meta.json").exists())
        assertNull(SessionSnapshots.saved(context, slot))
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
