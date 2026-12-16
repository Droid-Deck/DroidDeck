package com.droiddeck.launcher.session

import android.content.Context
import com.droiddeck.launcher.artifact.RepositorySources
import com.droiddeck.launcher.core.Hashes
import com.droiddeck.launcher.runtime.LinuxRuntime
import com.github.luben.zstd.ZstdOutputStream
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class ComponentsArchiveTest {
    private lateinit var context: Context
    private val dll = "files/lib/wine/dxvk/aarch64-windows/d3d11.dll"
    private val payload = "downloaded DXVK"

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        File(context.filesDir, "components").deleteRecursively()
        LinuxRuntime.rootDir(context).deleteRecursively()
    }

    @Test
    fun storedPackagesWithTarRootAndDirectoryEntriesRemainVisible() {
        val stored = File(context.filesDir, "components/packages/dxvk.wcp")
        writeWcp(stored)

        val pkg = ComponentsManager.packages(context).single()

        assertEquals("dxvk.wcp", pkg.file)
        assertEquals("dxvk", pkg.comp)
        assertEquals("1.10.3", pkg.version)
    }

    @Test
    fun repeatedTarRootDirectoriesAreAccepted() {
        val stored = File(context.filesDir, "components/packages/repeated-root.wcp")
        writeWcp(stored, repeatRoot = true)

        assertEquals("repeated-root.wcp", ComponentsManager.packages(context).single().file)
    }

    @Test
    fun repeatedNonRootDirectoriesRemainRejectedDuringApply() {
        val source = File(context.cacheDir, "duplicate-directory.wcp")
        writeWcp(source, repeatDirectory = true)
        proton()
        val imported = ComponentsManager.importPackage(context, source, source.name)

        assertThrows(IllegalArgumentException::class.java) {
            ComponentsManager.swap(context, "proton-exp", imported.file)
        }
    }

    @Test
    fun importedDirectoryArchiveCanBeAppliedAndStagedForLaunch() {
        val source = File(context.cacheDir, "dxvk.wcp")
        writeWcp(source, repeatRoot = true)
        val proton = proton()

        val imported = ComponentsManager.importPackage(context, source, "dxvk.wcp")
        ComponentsManager.swap(context, "proton-exp", imported.file)

        assertEquals(payload, File(proton, dll).readText())
        assertEquals(imported, ComponentsManager.packages(context).single())
        val row = launchState().readLines().map { it.split('\t') }.single { it[4] == dll }
        val staged = File(LinuxRuntime.rootDir(context), row[6].removePrefix("/"))
        assertEquals(payload, staged.readText())
        assertEquals(Hashes.sha256(staged), row[5])
    }

    @Test
    fun perGameSelectionStagesDirectoryArchivesWithoutChangingBundledFiles() {
        val source = File(context.cacheDir, "game-dxvk.wcp")
        writeWcp(source, repeatRoot = true)
        val proton = proton()
        val imported = ComponentsManager.importPackage(context, source, "game-dxvk.wcp")

        ComponentsManager.setGameComponent(context, "42", "dxvk", imported.file)

        assertEquals("bundled DXVK", File(proton, dll).readText())
        val row = launchState().readLines().map { it.split('\t') }.single { it[0] == "42" && it[4] == dll }
        assertEquals(payload, File(LinuxRuntime.rootDir(context), row[6].removePrefix("/")).readText())
    }

    @Test
    fun pendingRegistrationKeepsQueuedPackageUntilItCanBeApplied() {
        val tool = proton("root/.local/share/Steam/compatibilitytools.d/Proton Extra")
        val id = ComponentsManager.safeName(tool.name)
        val marker = File(tool, ".droiddeck-registration-pending").apply { createNewFile() }
        val source = File(context.cacheDir, "chosen.wcp").also { writeWcp(it) }
        val installed = ComponentsManager.importPackage(context, source, source.name)
        val choice = JSONObject().put("kind", "package").put("file", installed.file).put("label", "chosen")
        val byComponent = JSONObject().put("dxvk", choice)
        val state = File(context.filesDir, "components/state.json")
        state.writeText(JSONObject().put("queued", JSONObject().put(id, byComponent).put("removed", byComponent)).toString())

        assertTrue(ComponentsManager.protons(context).isEmpty())
        assertTrue(ComponentsManager.applyQueued(context) { false }.isEmpty())
        val deferred = JSONObject(state.readText()).getJSONObject("queued")
        assertFalse(deferred.has("removed"))
        assertEquals(installed.file, deferred.getJSONObject(id).getJSONObject("dxvk").getString("file"))
        assertEquals("bundled DXVK", File(tool, dll).readText())

        assertTrue(marker.delete())
        assertEquals(1, ComponentsManager.applyQueued(context) { false }.size)
        assertEquals(payload, File(tool, dll).readText())
        assertFalse(JSONObject(state.readText()).getJSONObject("queued").has(id))
    }

    @Test
    fun privatePlacementWithoutAMarkerOwnsItsChoicesAndOriginalUntilPublication() {
        val tool = proton("root/.local/share/Steam/compatibilitytools.d/Repairing Extra")
        val id = ComponentsManager.safeName(tool.name)
        val active = File(context.cacheDir, "active.wcp").also { writeWcp(it) }
        val queued = File(context.cacheDir, "queued.wcp").also { writeWcp(it) }
        ComponentsManager.importPackage(context, active, active.name)
        ComponentsManager.importPackage(context, queued, queued.name)
        ComponentsManager.swap(context, id, active.name)
        val original = ComponentsManager.stored(context).originals.single { it.comp == "dxvk" }
        val state = File(context.filesDir, "components/state.json")
        val data = JSONObject(state.readText())
        val choice = JSONObject().put("kind", "package").put("file", queued.name).put("label", "queued")
        data.getJSONObject("queued").put(id, JSONObject().put("dxvk", choice))
        state.writeText(data.toString())

        val staging = File(tool.parentFile, ProtonExtras.PENDING_DIR).apply { mkdirs() }
        val staged = File(staging, tool.name)
        assertTrue(tool.renameTo(staged))
        val alias = File(tool.parentFile, "alias")
        Files.createSymbolicLink(alias.toPath(), staged.toPath())
        assertTrue(ComponentsManager.protons(context).isEmpty())
        assertTrue(ComponentsManager.applyQueued(context) { false }.isEmpty())
        assertEquals(setOf(active.name, queued.name), ComponentsManager.selectedPackages(context))
        assertFalse(ComponentsManager.deleteUnusedOriginal(context, id, "dxvk", original.protonVersion))
        assertTrue(ComponentsManager.stored(context).originals.single { it.comp == "dxvk" }.kept)
        assertFalse(ComponentsManager.deleteUnused(context, queued.name))
        assertTrue(alias.delete())

        assertTrue(staged.renameTo(tool))
        assertEquals(id, ComponentsManager.protons(context).single().id)
        assertEquals(1, ComponentsManager.applyQueued(context) { false }.size)
        assertEquals(queued.name, ComponentsManager.activeChoices(context).getValue(id).getValue("dxvk").file)
        assertFalse(JSONObject(state.readText()).getJSONObject("queued").has(id))
    }

    @Test
    fun ownerSurvivesMovesInEitherDirectionWhileDirectoriesAreBeingListed() {
        val tool = proton("root/.local/share/Steam/compatibilitytools.d/Repairing Extra")
        val staging = File(tool.parentFile, ProtonExtras.PENDING_DIR).apply { mkdirs() }
        val staged = File(staging, tool.name)
        val marker = ".droiddeck-registration-pending"
        assertTrue(File(tool, marker).createNewFile())

        val pending = mutableSetOf<String>()
        val migrating = ComponentsManager.discoverProtons(context, pending) { dir ->
            val entries = dir.listFiles()
            if (dir == staging) {
                assertTrue(tool.renameTo(staged))
                assertTrue(File(staged, marker).delete())
            }
            entries
        }
        assertTrue(migrating.isEmpty())
        assertEquals(setOf(tool.name), pending)

        pending.clear()
        val publishing = ComponentsManager.discoverProtons(context, pending) { dir ->
            val entries = dir.listFiles()
            if (dir == staging) assertTrue(staged.renameTo(tool))
            entries
        }
        assertTrue(pending.isEmpty())
        assertEquals(tool, publishing.single().dir)
    }

    @Test
    fun symlinkedStagingRootOrChildCannotClaimPackageOwnership() {
        val external = proton("external/Private Extra")
        val id = ComponentsManager.safeName(external.name)
        val staging = File(LinuxRuntime.rootDir(context), "root/.local/share/Steam/compatibilitytools.d/${ProtonExtras.PENDING_DIR}")
        staging.parentFile!!.mkdirs()
        val file = File(context.filesDir, "components/packages/choice.wcp").also { writeWcp(it) }
        val choice = JSONObject().put("kind", "package").put("file", file.name)
        File(context.filesDir, "components/state.json").writeText(JSONObject().put("queued",
            JSONObject().put(id, JSONObject().put("dxvk", choice))).toString())

        Files.createSymbolicLink(staging.toPath(), external.parentFile!!.toPath())
        assertTrue(ComponentsManager.protons(context).isEmpty())
        assertTrue(ComponentsManager.selectedPackages(context).isEmpty())
        assertTrue(staging.delete())
        assertTrue(staging.mkdir())
        Files.createSymbolicLink(File(staging, external.name).toPath(), external.toPath())
        assertTrue(ComponentsManager.protons(context).isEmpty())
        assertTrue(ComponentsManager.selectedPackages(context).isEmpty())
    }

    @Test
    fun pendingQueueProtectsItsArchiveFromDeletionAndReplacementUntilTheOwnerIsRemoved() {
        val tool = proton("root/.local/share/Steam/compatibilitytools.d/Pending Extra")
        val id = ComponentsManager.safeName(tool.name)
        File(tool, ".droiddeck-registration-pending").createNewFile()
        val archive = File(context.cacheDir, "pending-dxvk.wcp").also { writeWcp(it) }
        val installed = ComponentsManager.importPackage(context, archive, archive.name)
        val unrelated = ComponentsManager.importPackage(context, archive, "removed-dxvk.wcp")
        fun queued(file: String) = JSONObject().put("dxvk", JSONObject().put("kind", "package").put("file", file))
        val state = File(context.filesDir, "components/state.json")
        state.writeText(JSONObject().put("queued", JSONObject()
            .put(id, queued(installed.file)).put("removed", queued(unrelated.file))).toString())

        assertTrue(ComponentsManager.protons(context).isEmpty())
        val packages = ComponentsManager.stored(context).packages.associate { it.pkg.file to it.inUse }
        assertEquals(mapOf(installed.file to true, unrelated.file to false), packages)
        assertEquals(setOf(installed.file), ComponentsManager.selectedPackages(context))
        assertTrue(ComponentsManager.deleteUnused(context, unrelated.file))
        assertFalse(ComponentsManager.isStored(context, unrelated.file))
        assertFalse(ComponentsManager.deleteUnused(context, installed.file))
        assertThrows(IllegalStateException::class.java) { ComponentsManager.deletePackage(context, installed.file) }
        val replacement = File(context.cacheDir, "new.wcp").also { writeWcp(it, repeatRoot = true) }
        assertThrows(IllegalStateException::class.java) { ComponentsManager.importPackage(context, replacement, installed.file) }
        assertEquals(Hashes.sha256(archive), Hashes.sha256(File(state.parentFile, "packages/${installed.file}")))
        assertEquals(installed.file, JSONObject(state.readText()).getJSONObject("queued")
            .getJSONObject(id).getJSONObject("dxvk").getString("file"))

        assertTrue(tool.deleteRecursively())
        assertTrue(ComponentsManager.deleteUnused(context, installed.file))
        assertFalse(ComponentsManager.isStored(context, installed.file))
        assertFalse(JSONObject(state.readText()).getJSONObject("queued").has(id))
    }

    @Test
    fun registrationProtectsOriginalBundlesUntilTheirOwnerIsGone() {
        val tool = proton("root/.local/share/Steam/compatibilitytools.d/Repairing Extra")
        val id = ComponentsManager.safeName(tool.name)
        val source = File(context.cacheDir, "original-dxvk.wcp").also { writeWcp(it) }
        val archive = ComponentsManager.importPackage(context, source, source.name).file
        ComponentsManager.swap(context, id, archive)
        val original = ComponentsManager.stored(context).originals.single { it.comp == "dxvk" }
        val marker = File(tool, ".droiddeck-registration-pending").apply { createNewFile() }
        assertTrue(ComponentsManager.stored(context).originals.single { it.comp == "dxvk" }.kept)
        assertFalse(ComponentsManager.deleteUnusedOriginal(context, id, "dxvk", original.protonVersion))
        assertTrue(marker.delete())
        assertTrue(ComponentsManager.stored(context).originals.single { it.comp == "dxvk" }.kept)
        assertTrue(tool.deleteRecursively())
        assertTrue(ComponentsManager.deleteUnusedOriginal(context, id, "dxvk", original.protonVersion))
    }

    @Test
    fun pendingRegistrationProtectsAnActivePackageUntilTheOwnerIsRemoved() {
        val tool = proton("root/.local/share/Steam/compatibilitytools.d/Repairing Extra")
        val id = ComponentsManager.safeName(tool.name)
        val source = File(context.cacheDir, "active-dxvk.wcp").also { writeWcp(it) }
        val archive = ComponentsManager.importPackage(context, source, source.name).file
        ComponentsManager.swap(context, id, archive)
        val choices = ComponentsManager.activeChoices(context)
        assertEquals(archive, choices.getValue(id).getValue("dxvk").file)

        val marker = File(tool, ".droiddeck-registration-pending").apply { createNewFile() }
        assertTrue(ComponentsManager.protons(context).isEmpty())
        assertTrue(ComponentsManager.stored(context).packages.single().inUse)
        assertFalse(ComponentsManager.deleteUnused(context, archive))
        assertThrows(IllegalStateException::class.java) { ComponentsManager.deletePackage(context, archive) }
        val replacement = File(context.cacheDir, "replacement.wcp").also { writeWcp(it, repeatRoot = true) }
        assertThrows(IllegalStateException::class.java) { ComponentsManager.importPackage(context, replacement, archive) }
        assertEquals(choices, ComponentsManager.activeChoices(context))

        assertTrue(marker.delete())
        assertEquals(id, ComponentsManager.protons(context).single().id)
        assertEquals(choices, ComponentsManager.activeChoices(context))
        assertEquals(setOf(archive), ComponentsManager.selectedPackages(context))
        assertTrue(marker.createNewFile())
        assertTrue(tool.deleteRecursively())
        assertTrue(ComponentsManager.deleteUnused(context, archive))
        assertFalse(ComponentsManager.activeChoices(context).containsKey(id))
    }

    @Test
    fun pendingLinuxProtonProtectsTheStoredTwinOfAGameFexChoice() {
        val steam = "root/.local/share/Steam/compatibilitytools.d"
        val bionicTool = proton("$steam/DroidDeck-Bionic")
        val linuxTool = proton("$steam/Repairing Extra")
        val marker = File(linuxTool, ".droiddeck-registration-pending").apply { createNewFile() }
        val bionic = "FEXCore-2611.1-bionic.wcp"
        val linux = "FEXCore-2611.1-linux.wcp"
        val packages = File(context.filesDir, "components/packages")
        writeWcp(File(packages, bionic), type = "FEXCore-Bionic")
        writeWcp(File(packages, linux), type = "FEXCore-Linux")
        File(packages.parentFile, "state.json").writeText(JSONObject()
            .put("profiles", JSONObject().put("42", JSONObject().put("fex", bionic))).toString())

        assertEquals(bionicTool.name, ComponentsManager.protons(context).single().dir.name)
        assertEquals(setOf(bionic, linux), ComponentsManager.selectedPackages(context))
        assertTrue(ComponentsManager.stored(context).packages.single { it.pkg.file == linux }.inUse)
        assertFalse(ComponentsManager.deleteUnused(context, linux))
        assertThrows(IllegalStateException::class.java) { ComponentsManager.deletePackage(context, linux) }

        assertTrue(marker.delete())
        assertEquals(linux, ComponentsManager.launchStoredFex(context, linuxTool.name, bionic))
        assertTrue(linuxTool.deleteRecursively())
        assertEquals(setOf(bionic), ComponentsManager.selectedPackages(context))
        assertTrue(ComponentsManager.deleteUnused(context, linux))
        assertEquals(bionic, ComponentsManager.gameComponents(context, "42")["fex"])
    }

    @Test
    fun aGameProfilesQualifiedFexTwinAllowsIdenticalImportsButRejectsReplacements() {
        val tool = proton()
        val bionic = "FEXCore-2611.1-bionic.wcp"
        val linux = "FEXCore-2611.1-linux.wcp"
        val source = RepositorySources.source(ComponentsManager.DD_COMPONENTS)
        val packages = File(context.filesDir, "components/packages")
        writeWcp(File(packages, bionic), type = "FEXCore-Bionic")
        val archive = File(context.cacheDir, linux).also { writeWcp(it, type = "FEXCore-Linux") }
        val stored = File(packages, "${Hashes.sha256(archive)}-${source.id}.wcp")
        archive.copyTo(stored)
        val receipt = File(packages, "${stored.name}.source.json")
        receipt.writeText(JSONObject().put("schema", 1).put("scope", ComponentsManager.sourceScope("fex"))
            .put("repository", source.repository).put("sourceId", source.id).put("tag", "FexCore-Linux")
            .put("name", linux).put("size", stored.length()).toString())
        File(packages.parentFile, "state.json").writeText(JSONObject()
            .put("profiles", JSONObject().put("42", JSONObject().put("fex", bionic))).toString())

        assertEquals(linux, ComponentsManager.importPackage(context, archive, stored.name).releaseName)
        val replacement = File(context.cacheDir, "different.wcp").also {
            writeWcp(it, repeatRoot = true, type = "FEXCore-Linux")
        }
        assertThrows(IllegalStateException::class.java) { ComponentsManager.importPackage(context, replacement, stored.name) }
        assertEquals(Hashes.sha256(archive), Hashes.sha256(stored))
        assertEquals(stored.name, ComponentsManager.launchStoredFex(context, tool.name, bionic))
        assertTrue(tool.deleteRecursively())
        ComponentsManager.importPackage(context, replacement, stored.name)
        assertEquals(Hashes.sha256(replacement), Hashes.sha256(stored))
        assertFalse(receipt.exists())
    }

    @Test
    fun directoryNormalizationKeepsFileAndTraversalChecks() {
        assertEquals("", ComponentsManager.safeArchivePath("./", isDirectory = true))
        assertEquals("", ComponentsManager.safeArchivePath(".", isDirectory = true))
        assertEquals("files/lib", ComponentsManager.safeArchivePath("./files/lib/", isDirectory = true))
        for (path in listOf(".", "./", "files/")) {
            assertThrows(path, IllegalArgumentException::class.java) { ComponentsManager.safeArchivePath(path) }
        }
        for (path in listOf("/", "/files/", "../", "./../", "././", "./files/../", "./files//", "files//lib/", "files\\lib/", "files/\u0000/")) {
            assertThrows(path, IllegalArgumentException::class.java) {
                ComponentsManager.safeArchivePath(path, isDirectory = true)
            }
        }
    }

    @Test
    fun profileReaderRejectsUnsafeDirectoriesAndLinksBeforeTheProfile() {
        for ((index, entry) in unsafeEntries().withIndex()) {
            val source = File(context.cacheDir, "unsafe-$index.wcp")
            writeWcp(source, entry, beforeProfile = true)
            assertThrows(entry.name, IllegalArgumentException::class.java) {
                ComponentsManager.importPackage(context, source, source.name)
            }
        }
        assertTrue(ComponentsManager.packages(context).isEmpty())
    }

    @Test
    fun bothExtractorsRejectUnsafeEntriesAfterTheProfileBeforePublishingFiles() {
        val proton = proton()
        for ((index, entry) in unsafeEntries().withIndex()) {
            val source = File(context.cacheDir, "unsafe-$index.wcp")
            writeWcp(source, entry)
            val imported = ComponentsManager.importPackage(context, source, source.name)

            assertThrows(entry.name, IllegalArgumentException::class.java) {
                ComponentsManager.swap(context, "proton-exp", imported.file)
            }
            assertThrows(entry.name, IllegalArgumentException::class.java) {
                ComponentsManager.setGameComponent(context, "42", "dxvk", imported.file)
            }
            assertEquals("bundled DXVK", File(proton, dll).readText())
            assertFalse(launchState().exists())
        }
    }

    private fun unsafeEntries(): List<TarArchiveEntry> = listOf(
        TarArchiveEntry("../escape/", TarConstants.LF_DIR, true),
        TarArchiveEntry("/files/", TarConstants.LF_DIR, true),
        TarArchiveEntry("./files//", TarConstants.LF_DIR, true),
        TarArchiveEntry("./files/../escape/", TarConstants.LF_DIR, true),
        TarArchiveEntry("./files/alias", TarConstants.LF_SYMLINK).apply { linkName = "../escape" },
        TarArchiveEntry("./files/alias/", TarConstants.LF_SYMLINK).apply { linkName = "../escape" },
        TarArchiveEntry("./files/alias", TarConstants.LF_LINK).apply { linkName = "../escape" },
        TarArchiveEntry("./files/pipe", TarConstants.LF_FIFO),
    )

    private fun writeWcp(
        file: File,
        extra: TarArchiveEntry? = null,
        beforeProfile: Boolean = false,
        repeatRoot: Boolean = false,
        repeatDirectory: Boolean = false,
        type: String = "DXVK-Linux",
    ) {
        file.parentFile!!.mkdirs()
        val profile = JSONObject().put("type", type).put("versionName", "1.10.3")
            .put("description", "Directory archive fixture").toString().toByteArray()
        TarArchiveOutputStream(ZstdOutputStream(file.outputStream())).use { tar ->
            fun entry(header: TarArchiveEntry, bytes: ByteArray = byteArrayOf()) {
                header.size = bytes.size.toLong()
                tar.putArchiveEntry(header)
                if (bytes.isNotEmpty()) tar.write(bytes)
                tar.closeArchiveEntry()
            }
            entry(TarArchiveEntry("./", TarConstants.LF_DIR))
            if (repeatRoot) entry(TarArchiveEntry(".", TarConstants.LF_DIR))
            if (beforeProfile) extra?.let { entry(it) }
            entry(TarArchiveEntry("./profile.json"), profile)
            for (directory in listOf("files", "files/lib", "files/lib/wine", "files/lib/wine/dxvk", "files/lib/wine/dxvk/aarch64-windows")) {
                entry(TarArchiveEntry("./$directory/", TarConstants.LF_DIR))
                if (repeatDirectory && directory == "files/lib") {
                    entry(TarArchiveEntry("./$directory/", TarConstants.LF_DIR))
                }
            }
            entry(TarArchiveEntry("./$dll"), payload.toByteArray())
            if (!beforeProfile) extra?.let { entry(it) }
        }
    }

    private fun proton(path: String = "root/.local/share/Steam/steamapps/common/proton-exp"): File {
        val dir = File(LinuxRuntime.rootDir(context), path)
        File(dir, dll).apply { parentFile!!.mkdirs(); writeText("bundled DXVK") }
        File(dir, "proton").writeText("#!/bin/sh\n")
        File(dir, "version").writeText("1 experimental-11\n")
        return dir
    }

    private fun launchState() = File(LinuxRuntime.rootDir(context), "root/.local/share/droiddeck-components/desired.tsv")
}
