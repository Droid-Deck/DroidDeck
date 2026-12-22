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
        "v1", "proton.tar.xz", "", null, 1, "b".repeat(64), source.id, source.repository, source.repositoryId ?: 0L,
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
            .put("repositoryId", asset.repositoryId).put("tag", asset.tag).put("name", asset.name)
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
            assertTrue(ProtonExtras.registrationPending(published))
            assertFalse(ProtonExtras.ownProtonInstalled(context))
            assertTrue(ProtonExtras.commitRegistration(context, tool, published, false, generation, expected, asset) { false })
            assertTrue(ProtonExtras.publishAndRecord(context, tool, published.name, asset, generation, expected, null) { true })
            assertEquals(listOf(published.name), ProtonExtras.installedAll(context, tool))
            assertTrue(published.deleteRecursively())
        }
    }

    @Test fun builtInStartupAndUpscalerToolsRegisterWithTheVerifiedSource() {
        val generation = ProtonExtras.sourceGeneration(context)
        for (id in listOf(ProtonExtras.OWN, ProtonExtras.BIONIC)) {
            val bare = ProtonExtras.tools.single { it.id == id }
            assertTrue(bare.sourceId.isEmpty())
            val selected = ProtonExtras.selectedTool(bare, asset)
            assertEquals(source.id, selected.sourceId)
            assertTrue(RepositorySources.isCurrent(
                context, ProtonExtras.SOURCE_SCOPE, ProtonExtras.sourceBuiltIns(), selected.sourceId, generation,
            ))
        }
    }

    @Test fun cancellingAPendingPublicationPreservesTheInstalledBuildAndSteamConfig() {
        val generation = ProtonExtras.sourceGeneration(context)
        RepositorySources.bind(context, ProtonExtras.SOURCE_SCOPE, ProtonExtras.sourceBuiltIns(), source, 42, generation)
        val placement = pendingTool()
        val config = File(tools.parentFile, "config/config.vdf").apply {
            parentFile!!.mkdirs()
            writeText("\"InstallConfigStore\" {")
        }
        val older = File(tools, "${tool.prefix}-v0").apply {
            mkdirs()
            resolve("proton").apply { writeText("#!/bin/sh"); check(setExecutable(true)) }
            resolve("toolmanifest.vdf").writeText(""""manifest" { "commandline" "/proton %verb%" }""")
            resolve("compatibilitytool.vdf").writeText(""""from_oslist" "windows"""")
        }
        val backup = File(tools, ".droiddeck-repair/${placement.name}/user_settings.py").apply {
            parentFile!!.mkdirs()
            writeText("my settings")
        }
        ProtonExtras.settleLatest(context, tool, asset.tag)
        assertTrue(ProtonExtras.commitRegistration(context, tool, placement, true, generation, null, asset) { false })
        val pending = File(tools, placement.name)
        assertFalse(ProtonExtras.cancelPending(context, tool, older.name))
        assertFalse(ProtonExtras.cancelPending(context, tool, "../" + placement.name))
        SessionState.running = true
        try {
            assertFalse(ProtonExtras.cancelPending(context, tool, placement.name))
        } finally {
            SessionState.running = false
        }
        assertTrue(pending.isDirectory)
        val queue = File(LinuxRuntime.rootDir(context), "root/.dd-proton-extra")
        assertTrue(queue.mkdir())
        assertFalse(ProtonExtras.cancelPending(context, tool, pending.name))
        assertTrue(pending.resolve(ProtonExtras.PUBLICATION_PENDING).isFile)
        assertEquals(pending.name, ProtonExtras.pendingPlacement(context, tool)?.directory)
        assertTrue(queue.delete())
        queue.writeText("${tool.id} --tag v1\ncachyos\n${tool.id}\t--tag v1\n")
        assertTrue(ProtonExtras.cancelPending(context, tool, pending.name))
        assertEquals("cachyos\n", queue.readText())
        assertFalse(pending.exists())
        assertEquals(null, ProtonExtras.pendingPlacement(context, tool))
        assertEquals(listOf(older.name), ProtonExtras.installedAll(context, tool))
        assertEquals(asset.tag, ProtonExtras.update(context, tool))
        assertEquals(null, ProtonExtras.automaticOffer(context, tool))
        assertEquals("\"InstallConfigStore\" {", config.readText())
        assertEquals("my settings", backup.readText())
    }

    @Test fun aStaleCancellationCannotRemoveANowCommittedBuild() {
        val generation = ProtonExtras.sourceGeneration(context)
        RepositorySources.bind(context, ProtonExtras.SOURCE_SCOPE, ProtonExtras.sourceBuiltIns(), source, 42, generation)
        val placement = pendingTool()
        assertTrue(ProtonExtras.commitRegistration(context, tool, placement, true, generation, null, asset) { false })
        assertTrue(ProtonExtras.publishAndRecord(context, tool, placement.name, asset, generation, null, null) { true })
        assertFalse(ProtonExtras.cancelPending(context, tool, placement.name))
        assertEquals(listOf(placement.name), ProtonExtras.installedAll(context, tool))
    }

    @Test fun failedPublicationSurvivesRediscoveryAndTidyUntilTheReceiptIsRecorded() {
        val generation = ProtonExtras.sourceGeneration(context)
        RepositorySources.bind(context, ProtonExtras.SOURCE_SCOPE, ProtonExtras.sourceBuiltIns(), source, 42, generation)
        val placement = pendingTool()
        val backup = File(tools, ".droiddeck-repair/${placement.name}").apply { mkdirs() }
        placement.resolve(".droiddeck-source.json").copyTo(backup.resolve(".droiddeck-source.json"))
        val published = File(tools, placement.name)
        val marker = published.resolve(ProtonExtras.PUBLICATION_PENDING)
        assertFalse(ProtonExtras.commitRegistration(context, tool, placement, true, generation, null, asset) {
            placement.resolve(ProtonExtras.PUBLICATION_PENDING).exists()
        })
        assertTrue(placement.resolve(ProtonExtras.PUBLICATION_PENDING).isFile)
        assertFalse(published.exists())
        assertTrue(ProtonExtras.commitRegistration(context, tool, placement, true, generation, null, asset) { false })
        assertTrue(marker.isFile)
        assertFalse(ProtonExtras.ownProtonInstalled(context))
        val older = File(tools, "${tool.prefix}-v0").apply {
            mkdirs()
            resolve("proton").apply { writeText("#!/bin/sh"); check(setExecutable(true)) }
            resolve("toolmanifest.vdf").writeText(""""manifest" { "commandline" "/proton %verb%" }""")
            resolve("compatibilitytool.vdf").writeText(""""from_oslist" "windows"""")
        }
        File(context.filesDir, "proton-extras.json").writeText(org.json.JSONObject().put(older.name, "v0").toString())
        var attempts = 0
        assertFalse(ProtonExtras.publishAndRecord(context, tool, published.name, asset, generation, null, null) {
            attempts++
            false
        })
        assertEquals(2, attempts)
        assertTrue(ProtonExtras.untidy(context).isEmpty())
        ProtonExtras.tidy(context)
        assertTrue(older.isDirectory)
        assertEquals(listOf(older.name), ProtonExtras.installedAll(context, tool))

        // Rediscover using only the on-disk receipt, as a new process would.
        val retry = requireNotNull(ProtonExtras.pendingPlacement(context, tool.copy(sourceId = "")))
        assertEquals(published.name, retry.directory)
        assertEquals(source.id, retry.selected.sourceId)
        assertTrue(ProtonExtras.commitRegistration(
            context, retry.selected, published, false, retry.sourceGeneration, retry.source, retry.asset,
        ) { false })
        var stopped = false
        assertFalse(ProtonExtras.publishAndRecord(
            context, retry.selected, retry.directory, retry.asset, retry.sourceGeneration, retry.source, { stopped },
        ) { stopped = true; true })
        assertTrue(marker.isFile)
        assertFalse(ProtonExtras.publishAndRecord(
            context, retry.selected, retry.directory, retry.asset.copy(sha256 = "c".repeat(64)),
            retry.sourceGeneration, retry.source, null,
        ) { true })
        assertTrue(marker.isFile)
        assertTrue(backup.isDirectory)
        assertEquals(listOf(older.name), ProtonExtras.installedAll(context, tool))
        attempts = 0
        assertTrue(ProtonExtras.publishAndRecord(
            context, retry.selected, retry.directory, retry.asset, retry.sourceGeneration, retry.source, null,
        ) { ++attempts == 2 })
        assertFalse(marker.exists())
        assertFalse(backup.exists())
        assertTrue(org.json.JSONObject(published.resolve(".droiddeck-source.json").readText()).getBoolean("tagRecorded"))
        assertEquals(null, ProtonExtras.pendingPlacement(context, tool))
        assertEquals(listOf(older.name, published.name), ProtonExtras.installedAll(context, tool))
        assertEquals(setOf(older.name), ProtonExtras.untidy(context))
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

    @Test fun aLocalRetryWakesQueuedMovesOnlyWithSuccessfullyInstalledBionic() {
        val bionic = ProtonExtras.tools.single { it.id == ProtonExtras.BIONIC }
        val directory = File(tools, bionic.prefix + "-12").apply { mkdirs() }
        directory.resolve("proton").apply { writeText("#!/bin/sh"); check(setExecutable(true)) }
        directory.resolve("toolmanifest.vdf").writeText(""""manifest" { "commandline" "/proton %verb%" }""")
        directory.resolve("compatibilitytool.vdf").writeText(""""from_oslist" "windows"""")
        val marker = directory.resolve(ProtonExtras.PUBLICATION_PENDING).apply { createNewFile() }
        val original = UpscaleRunner.retryPending
        var notifications = 0
        try {
            UpscaleRunner.addPending(context, "42")
            UpscaleRunner.retryPending = { notifications++ }
            ProtonExtras.resumeUpscalerMoves(context, bionic, directory.name, true)
            assertTrue(marker.delete())
            ProtonExtras.resumeUpscalerMoves(context, bionic, directory.name, false)
            ProtonExtras.resumeUpscalerMoves(context, tool, directory.name, true)
            assertEquals(0, notifications)
            ProtonExtras.resumeUpscalerMoves(context, bionic, directory.name, true)
            assertEquals(1, notifications)
        } finally {
            UpscaleRunner.retryPending = original
        }
    }

    @Test fun aFailedPostRegistrationQueueRewriteKeepsBothRequestsForRetry() {
        val queue = File(context.filesDir, ".dd-proton-extra")
        val original = "ge --tag v2\ncachyos\n"
        queue.writeText(original)
        var attempted = false
        assertFalse(ProtonExtras.removeQueuedRequest(queue, "ge") { _, _ ->
            attempted = true
            throw IOException("queue unavailable")
        })
        assertTrue(attempted)
        assertEquals(original, queue.readText())
        assertFalse(ProtonExtras.removeQueuedRequest(queue, "ge") { _, _ -> })
        assertTrue(ProtonExtras.removeQueuedRequest(queue, "ge"))
        assertEquals("cachyos\n", queue.readText())
        assertTrue(ProtonExtras.removeQueuedRequest(queue, "cachyos"))
        assertFalse(queue.exists())
        assertTrue(ProtonExtras.removeQueuedRequest(queue, "cachyos"))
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
