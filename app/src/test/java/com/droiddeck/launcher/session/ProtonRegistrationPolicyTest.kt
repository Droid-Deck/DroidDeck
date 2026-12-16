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
import java.nio.file.Files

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

    private val tools get() = File(LinuxRuntime.rootDir(context), "root/.local/share/Steam/compatibilitytools.d")
    private val source get() = ProtonExtras.sources(context).single { it.id == ProtonExtras.ownSourceId }
    private val tool get() = ProtonExtras.tools.single { it.id == ProtonExtras.OWN }.copy(sourceId = source.id)
    private val asset get() = ProtonExtras.Asset(
        "v1", "proton.tar.xz", "", null, 1, "b".repeat(64), source.id, source.repository,
    )

    private fun pendingTool(): File {
        val identity = ProtonExtras.placementIdentity(tool, asset)
        val dir = File(tools, "${ProtonExtras.PENDING_DIR}/${tool.prefix}--dd-$identity").apply { mkdirs() }
        dir.resolve("proton").apply { writeText("#!/bin/sh"); check(setExecutable(true)) }
        dir.resolve("droiddeck-proton-wrap").apply { writeText("#!/bin/sh"); check(setExecutable(true)) }
        dir.resolve("toolmanifest.vdf").writeText(""""manifest" { "commandline" "/droiddeck-proton-wrap %verb%" }""")
        dir.resolve("toolmanifest.vdf.droiddeck-orig").writeText(""""manifest" { "commandline" "/proton %verb%" }""")
        dir.resolve("compatibilitytool.vdf").writeText(
            """"compatibilitytools" { "compat_tools" { "Proton--dd-$identity" { "from_oslist" "windows" } } }""")
        dir.resolve(".droiddeck-source.json").writeText(org.json.JSONObject().put("schema", 1)
            .put("sourceId", source.id).put("repository", source.repository).put("sha256", asset.sha256)
            .put("toolId", tool.id).put("baseId", tool.baseId).put("toolPrefix", tool.prefix).toString())
        return dir
    }

    @Test fun approvingAPendingToolRequiresCurrentPolicyAndDoesNotMakeItRunnable() {
        val generation = ProtonExtras.sourceGeneration(context)
        val placement = pendingTool()
        var approvals = 0
        fun approve(stopped: Boolean) = ProtonExtras.whileRegistrationCurrent(
            context, tool, placement, true, generation, null, { stopped },
        ) {
            approvals++
            true
        }
        assertFalse(approve(true))
        assertTrue(approve(false))
        assertFalse(File(tools, placement.name).exists())
        ProtonExtras.saveSources(context, ProtonExtras.sources(context).map { it.copy(hidden = true) })
        assertFalse(approve(false))
        assertFalse(ProtonExtras.commitRegistration(context, tool, placement, true, generation, null, asset) { false })
        assertEquals(1, approvals)
        assertTrue(placement.resolve("compatibilitytool.vdf").isFile)
        assertFalse(File(tools, placement.name).exists())
    }

    @Test fun cancellationAtThePolicyGuardKeepsFreshAndRetryToolsEntirelyPrivate() {
        val generation = ProtonExtras.sourceGeneration(context)
        for (expected in listOf(null, source)) {
            val placement = pendingTool()
            val published = File(tools, placement.name)
            val descriptor = placement.resolve("compatibilitytool.vdf")
            val prepared = descriptor.readText()
            descriptor.writeText("")
            assertFalse(ProtonExtras.commitRegistration(context, tool, placement, true, generation, expected, asset) { false })
            descriptor.writeText(prepared)
            var checkedInGuard = false
            assertFalse(ProtonExtras.commitRegistration(context, tool, placement, true, generation, expected, asset) {
                checkedInGuard = Thread.holdsLock(RepositorySources.lock)
                true
            })
            assertTrue(checkedInGuard)
            assertEquals(prepared, descriptor.readText())
            assertFalse(published.exists())
            assertTrue(ProtonExtras.installedAll(context, tool).isEmpty())
            assertTrue(ProtonExtras.commitRegistration(context, tool, placement, true, generation, expected, asset) { false })
            assertFalse(placement.exists())
            assertEquals(prepared, published.resolve("compatibilitytool.vdf").readText())
            assertTrue(published.resolve(".droiddeck-source.json").isFile)
            assertEquals(listOf(published.name), ProtonExtras.installedAll(context, tool))
            assertTrue(ProtonExtras.commitRegistration(context, tool, published, false, generation, expected, asset) { false })
            assertTrue(published.deleteRecursively())
        }
    }

    @Test fun publicationAndFailedInstallCleanupNeverReplaceOrDeleteAnExistingPublicTool() {
        val placement = pendingTool()
        val published = File(tools, placement.name).apply { mkdirs() }
        val selected = published.resolve("user_settings.py").apply { writeText("user data") }
        val generation = ProtonExtras.sourceGeneration(context)
        assertFalse(ProtonExtras.commitRegistration(context, tool, placement, true, generation, null, asset) { false })
        assertTrue(placement.isDirectory)
        ProtonExtras.discardFreshPlacement(context, placement.name)
        assertFalse(placement.exists())
        assertEquals("user data", selected.readText())
    }

    @Test fun stagingSymlinksAreRejectedForLookupPublicationAndCleanup() {
        val placement = pendingTool()
        val generation = ProtonExtras.sourceGeneration(context)
        val detached = File(context.filesDir, "detached")
        val staging = requireNotNull(placement.parentFile)
        for (entry in listOf(staging, placement)) {
            check(entry.renameTo(detached))
            Files.createSymbolicLink(entry.toPath(), detached.toPath())
            try {
                assertFalse(ProtonExtras.adoptedPlacementMatches(context, placement.name, tool, asset))
                assertFalse(ProtonExtras.commitRegistration(context, tool, placement, true, generation, null, asset) { false })
                ProtonExtras.discardFreshPlacement(context, placement.name)
                assertTrue(placement.resolve("proton").exists())
                assertFalse(File(tools, placement.name).exists())
            } finally {
                Files.delete(entry.toPath())
                check(detached.renameTo(entry))
            }
        }
    }

    @Test fun publishedDirectoryRetriesTheCatalogWriteOnceAndRequiresConfirmation() {
        var attempts = 0
        assertTrue(ProtonExtras.retryPublication {
            if (++attempts == 1) throw IOException("config temporarily unavailable")
            true
        })
        assertEquals(2, attempts)
        attempts = 0
        assertFalse(ProtonExtras.retryPublication { attempts++; false })
        assertEquals(2, attempts)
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
