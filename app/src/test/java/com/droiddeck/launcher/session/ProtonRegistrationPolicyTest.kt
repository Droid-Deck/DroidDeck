package com.droiddeck.launcher.session

import android.content.Context
import com.droiddeck.launcher.artifact.RepositorySources
import com.droiddeck.launcher.runtime.LinuxRuntime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class ProtonRegistrationPolicyTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Test fun hiddenPendingSourceStaysEligibleButRemovalInvalidatesItsCapturedPolicy() {
        val builtIns = ProtonExtras.sourceBuiltIns()
        val original = RepositorySources.list(context, ProtonExtras.SOURCE_SCOPE, builtIns)
        val added = RepositorySources.source("example/pending-proton")
        RepositorySources.save(context, ProtonExtras.SOURCE_SCOPE, builtIns, original + added)
        val generation = RepositorySources.generation(context, ProtonExtras.SOURCE_SCOPE, builtIns)
        RepositorySources.bind(context, ProtonExtras.SOURCE_SCOPE, builtIns, added, 42, generation)

        val bound = RepositorySources.list(context, ProtonExtras.SOURCE_SCOPE, builtIns)
        val hiddenRows = bound.map { if (it.id == added.id) it.copy(hidden = true) else it }
        RepositorySources.save(context, ProtonExtras.SOURCE_SCOPE, builtIns, hiddenRows)
        val (hiddenGeneration, listed) = RepositorySources.listedWithGeneration(
            context, ProtonExtras.SOURCE_SCOPE, builtIns,
        )
        val captured = listed.single { it.id == added.id }
        assertTrue(captured.hidden)
        assertTrue(RepositorySources.isListedCurrent(
            context, ProtonExtras.SOURCE_SCOPE, builtIns, captured, hiddenGeneration,
        ))
        var completed = false
        RepositorySources.whileListedCurrent(
            context, ProtonExtras.SOURCE_SCOPE, builtIns, captured, hiddenGeneration,
        ) { completed = true }
        assertTrue(completed)

        RepositorySources.save(
            context, ProtonExtras.SOURCE_SCOPE, builtIns, listed.filterNot { it.id == added.id },
        )
        assertFalse(RepositorySources.isListedCurrent(
            context, ProtonExtras.SOURCE_SCOPE, builtIns, captured, hiddenGeneration,
        ))
        try {
            RepositorySources.whileListedCurrent(
                context, ProtonExtras.SOURCE_SCOPE, builtIns, captured, hiddenGeneration,
            ) { error("removed source was allowed") }
            error("removed source was allowed")
        } catch (_: IOException) {
        }
    }

    @Test fun approvingAPendingToolRequiresCurrentPolicyAndDoesNotMakeItRunnable() {
        val source = ProtonExtras.sources(context).single { it.id == ProtonExtras.ownSourceId }
        val tool = ProtonExtras.tools.single { it.id == ProtonExtras.OWN }.copy(sourceId = source.id)
        val generation = ProtonExtras.sourceGeneration(context)
        val placement = File(context.filesDir, "approval").apply { mkdirs() }
        val marker = File(placement, ".droiddeck-registration-pending").apply { createNewFile() }
        var approvals = 0
        fun approve(stopped: Boolean) = ProtonExtras.whileRegistrationCurrent(
            context, tool, placement, true, generation, null, { stopped },
        ) {
            approvals++
            true
        }
        assertFalse(approve(true))
        assertTrue(approve(false))
        assertTrue(marker.exists())
        marker.writeText("prepared")
        ProtonExtras.saveSources(context, ProtonExtras.sources(context).map { it.copy(hidden = true) })
        assertFalse(approve(false))
        assertFalse(ProtonExtras.commitRegistration(context, tool, placement, true, generation, null) { false })
        assertEquals(1, approvals)
        assertEquals("prepared", marker.readText())
        assertFalse(placement.resolve("compatibilitytool.vdf").exists())
    }

    @Test fun cancellationAtThePolicyGuardPreservesBothFreshAndRetryMarkers() {
        val source = ProtonExtras.sources(context).single { it.id == ProtonExtras.ownSourceId }
        val tool = ProtonExtras.tools.single { it.id == ProtonExtras.OWN }.copy(sourceId = source.id)
        val generation = ProtonExtras.sourceGeneration(context)
        val placement = File(context.filesDir, "placed").apply { mkdirs() }
        for (expected in listOf(null, source)) {
            val marker = File(placement, ".droiddeck-registration-pending").apply { createNewFile() }
            val descriptor = File(placement, "compatibilitytool.vdf")
            assertFalse(ProtonExtras.commitRegistration(context, tool, placement, true, generation, expected) { false })
            val prepared = "\"compatibilitytools\" { \"compat_tools\" { \"Proton\" { \"from_oslist\" \"windows\" } } }"
            marker.writeText(prepared)
            var checkedInGuard = false
            assertFalse(ProtonExtras.commitRegistration(context, tool, placement, true, generation, expected) {
                checkedInGuard = Thread.holdsLock(RepositorySources.lock)
                true
            })
            assertTrue(checkedInGuard)
            assertEquals(prepared, marker.readText())
            assertFalse(descriptor.exists())
            assertTrue(ProtonExtras.commitRegistration(context, tool, placement, true, generation, expected) { false })
            assertFalse(marker.exists())
            assertEquals(prepared, descriptor.readText())
            assertTrue(descriptor.delete())
        }
    }

    @Test fun aFailedPostRegistrationQueueRewriteKeepsBothRequestsForRetry() {
        val queue = File(context.filesDir, ".dd-proton-extra")
        val original = "ge --tag v2\ncachyos\n"
        queue.writeText(original)
        var attempted = false
        ProtonExtras.removeQueuedRequest(queue, "ge") { _, _ ->
            attempted = true
            throw IOException("queue unavailable")
        }
        assertTrue(attempted)
        assertEquals(original, queue.readText())
        ProtonExtras.removeQueuedRequest(queue, "ge")
        assertEquals("cachyos\n", queue.readText())
    }

    @Test fun detachedCleanupRetriesTheOriginalPathAfterForgetFails() {
        val tools = File(LinuxRuntime.rootDir(context), "root/.local/share/Steam/compatibilitytools.d")
        val trash = File(tools, ProtonExtras.REMOVED).also { it.deleteRecursively() }
        val doomed = File(trash, "Registration-Retry").apply {
            mkdirs()
            resolve("keep").writeText("until forgotten")
        }
        var attempts = 0
        ProtonExtras.cleanRemovedForTest(context) { _, name ->
            assertEquals(doomed.name, name)
            attempts++
            attempts > 1
        }
        assertTrue(doomed.isDirectory)
        assertEquals(1, attempts)

        ProtonExtras.cleanRemovedForTest(context) { _, name ->
            assertEquals(doomed.name, name)
            attempts++
            true
        }
        assertFalse(doomed.exists())
        assertEquals(2, attempts)
    }
}
