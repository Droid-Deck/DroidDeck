package com.droiddeck.launcher.session

import com.droiddeck.launcher.core.FileUtils
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import android.app.Activity
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Before
import org.robolectric.Robolectric
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class ExperimentalProtonsTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var activity: Activity

    @Before
    fun setup() {
        activity = Robolectric.buildActivity(Activity::class.java).setup().get()
    }

    @Test
    fun fileLabelsDropTheWholeArchiveSuffix() {
        assertEquals("Build-12.8-r34", ExperimentalProtons.fileLabel("Build-12.8-r34.tar.xz"))
        assertEquals("Build-12.8-r34", ExperimentalProtons.fileLabel("Build-12.8-r34.tar"))
        assertEquals("Build-12.8-r34", ExperimentalProtons.fileLabel("Build-12.8-r34.7z"))
        assertEquals("Build-12.8-r34", ExperimentalProtons.fileLabel("Build-12.8-r34.tgz"))
        assertEquals("Experimental-Build", ExperimentalProtons.dirName("Build", ExperimentalProtons.fileLabel("Build.tar.gz")))
    }

    @Test
    fun installedReleasesLeaveTheAvailableRows() {
        val rows = listOf("r34", "r35").map { ExperimentalProtons.Release(it, "$it.tar.xz", "https://example.invalid/$it", null, 1L) }
        val installed = listOf(
            ExperimentalProtons.Installed("Experimental-r34", "r34", "release", "r34"),
            ExperimentalProtons.Installed("Experimental-file", "file", "file"),
        )
        assertEquals(listOf("r35"), ExperimentalProtons.available(rows, installed).map { it.tag })
        assertEquals(listOf("r34", "r35"), ExperimentalProtons.available(rows, emptyList()).map { it.tag })
    }

    @Test
    fun releaseRowsOnlyUsePublishedPrereleaseTarAssets() {
        val tool = ProtonExtras.tools.first { it.id == ProtonExtras.OWN }
        val releases = JSONArray("""
            [{"tag_name":"stable","prerelease":false,"published_at":"2026-11-10T00:00:00Z","assets":[{"name":"stable-aarch64.tar.gz","browser_download_url":"https://example/stable"}]},
             {"tag_name":"pre","prerelease":true,"published_at":"2026-11-12T00:00:00Z","assets":[{"name":"pre-aarch64.tar.xz","browser_download_url":"https://example/pre"}]},
             {"tag_name":"superseded","prerelease":true,"published_at":"2026-10-25T00:00:00Z","assets":[{"name":"superseded-aarch64.tar.gz","browser_download_url":"https://example/superseded"}]},
             {"tag_name":"sources","prerelease":true,"published_at":"2026-11-13T00:00:00Z","assets":[{"name":"wine-gecko-x86.tar.xz","browser_download_url":"https://example/sources"}]},
             {"tag_name":"draft","draft":true,"prerelease":true,"published_at":"2026-11-14T00:00:00Z","assets":[{"name":"draft-aarch64.tar.gz","browser_download_url":"https://example/draft"}]},
             {"tag_name":"no-tar","prerelease":true,"published_at":"2026-11-15T00:00:00Z","assets":[{"name":"no-tar.sha512sum","browser_download_url":"https://example/sum"}]}]
        """.trimIndent())
        assertEquals(listOf("pre"), ProtonExtras.assets(tool, releases, true).map { it.tag })
    }

    @Test
    fun bionicBuildsKeepTheirOwnRow() {
        val tool = ProtonExtras.tools.first { it.id == ProtonExtras.OWN }
        val releases = JSONArray("""
            [{"tag_name":"DroidDeck-Proton-11-12.8","prerelease":false,"published_at":"2026-11-14T00:00:00Z","assets":[{"name":"DroidDeck-Proton-11-12.8-aarch64.tar.gz","browser_download_url":"https://example/stable"}]},
             {"tag_name":"DroidDeck-Bionic-12.8-r37","prerelease":true,"published_at":"2026-11-19T00:00:00Z","assets":[{"name":"DroidDeck-Bionic-12.8-r37-aarch64.tar.xz","browser_download_url":"https://example/bionic"}]},
             {"tag_name":"DroidDeck-Proton-11-12.9-test1","prerelease":true,"published_at":"2026-11-19T01:00:00Z","assets":[{"name":"DroidDeck-Proton-11-12.9-test1-aarch64.tar.xz","browser_download_url":"https://example/test"}]}]
        """.trimIndent())
        val assets = ProtonExtras.assets(tool, releases, true)
        assertEquals(listOf("DroidDeck-Bionic-12.8-r37", "DroidDeck-Proton-11-12.9-test1"), assets.map { it.tag })
        assertEquals(listOf("DroidDeck-Proton-11-12.9-test1"), ExperimentalProtons.listed(assets).map { it.tag })
    }

    @Test
    fun markerRoundTripKeepsReleaseTag() {
        val dir = File(com.droiddeck.launcher.runtime.LinuxRuntime.rootDir(activity), "root/.local/share/Steam/compatibilitytools.d/Experimental-pre").apply { mkdirs() }
        File(dir, ".droiddeck-experimental.json").writeText(JSONObject().put("label", "Experimental-pre").put("source", "pre").put("releaseTag", "pre").toString())
        assertEquals("pre", ExperimentalProtons.installed(activity).single().releaseTag)
    }

    @Test
    fun missingReleaseTagsAreAutoRemovedButFileBuildsAreNot() {
        val complete = ProtonExtras.ReleaseFetch(JSONArray().put(JSONObject().put("tag_name", "kept").put("prerelease", true)), true)
        val partial = ProtonExtras.ReleaseFetch(JSONArray().put(JSONObject().put("tag_name", "gone").put("prerelease", true)), false)
        val stable = ProtonExtras.ReleaseFetch(JSONArray().put(JSONObject().put("tag_name", "gone").put("prerelease", false)), false)
        assertTrue(ExperimentalProtons.shouldRemove("gone", complete) { true })
        assertFalse(ExperimentalProtons.shouldRemove("gone", complete) { false })
        assertFalse(ExperimentalProtons.shouldRemove("gone", partial) { true })
        assertTrue(ExperimentalProtons.shouldRemove("gone", stable) { false })
        assertFalse(ExperimentalProtons.shouldRemove(null, complete) { true })
    }

    @Test
    fun archiveTypeUsesMagicBytes() {
        val zip = temp.newFile("wrong-name.bin").apply { writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04)) }
        val seven = temp.newFile("seven.data").apply { writeBytes(byteArrayOf(0x37, 0x7A, 0xBC.toByte(), 0xAF.toByte(), 0x27, 0x1C)) }
        val tar = temp.newFile("tar.data").apply { RandomAccessFile(this, "rw").use { it.seek(257); it.write("ustar".toByteArray()) } }
        assertEquals(ExperimentalProtons.ArchiveType.ZIP, ExperimentalProtons.archiveType(zip))
        assertEquals(ExperimentalProtons.ArchiveType.SEVEN_Z, ExperimentalProtons.archiveType(seven))
        assertEquals(ExperimentalProtons.ArchiveType.TAR, ExperimentalProtons.archiveType(tar))
    }

    @Test
    fun namesNeverCollideWithReleasedBuilds() {
        val name = ExperimentalProtons.dirName("DroidDeck-Proton-11-12.8-aarch64", "pr34-build")
        assertEquals("Experimental-DroidDeck-Proton-11-12.8-aarch64-pr34-build", name)
        assertFalse(name.startsWith("DroidDeck-Proton"))
        assertEquals("Experimental-DroidDeck-Proton-11-12.8-aarch64",
            ExperimentalProtons.dirName("DroidDeck-Proton-11-12.8-aarch64", "DroidDeck-Proton-11-12.8-aarch64"))
    }

    @Test
    fun buildTreeSkipsLinksOutOfTheArchive() {
        val outside = protonTree(temp.newFolder("installed"))
        val unpacked = temp.newFolder("unpacked")
        Files.createSymbolicLink(File(unpacked, "a-link").toPath(), outside.toPath())
        assertNull(ExperimentalProtons.buildTree(unpacked))
        val real = protonTree(File(unpacked, "b-build"))
        assertEquals(real.canonicalFile, ExperimentalProtons.buildTree(unpacked)?.canonicalFile)
    }

    @Test
    fun buildTreeNeedsWhatTheCatalogNeeds() {
        val unpacked = temp.newFolder("unpacked")
        val tree = File(unpacked, "build").apply { mkdirs(); File(this, "toolmanifest.vdf").writeText("x") }
        assertNull(ExperimentalProtons.buildTree(unpacked))
        File(tree, "proton").writeText("x")
        assertNull(ExperimentalProtons.buildTree(unpacked))
        File(tree, "files/lib/wine").mkdirs()
        assertEquals(tree.canonicalFile, ExperimentalProtons.buildTree(unpacked)?.canonicalFile)
    }

    private fun protonTree(dir: File): File = dir.apply {
        File(this, "files/lib/wine").mkdirs()
        File(this, "toolmanifest.vdf").writeText("x")
        File(this, "proton").writeText("x")
    }

    @Test
    fun ownFileReplacesALinkWithoutTouchingItsTarget() {
        val victim = temp.newFile("compatibilitytool.vdf").apply { writeText("released") }
        val tree = temp.newFolder("tree")
        Files.createSymbolicLink(File(tree, "compatibilitytool.vdf").toPath(), victim.toPath())
        ExperimentalProtons.ownFile(tree, "compatibilitytool.vdf").writeText("experimental")
        assertEquals("released", victim.readText())
        assertFalse(Files.isSymbolicLink(File(tree, "compatibilitytool.vdf").toPath()))
    }

    @Test
    fun deleteTreeDoesNotFollowLinks() {
        val kept = temp.newFolder("kept").apply { File(this, "file").writeText("x") }
        val build = temp.newFolder("build")
        Files.createSymbolicLink(File(build, "lib").toPath(), kept.toPath())
        assertTrue(ExperimentalProtons.deleteTree(build))
        assertFalse(build.exists())
        assertTrue(File(kept, "file").isFile)
    }

    @Test
    fun directZipKeepsExecutableModeAndInTreeLinks() {
        val archive = temp.newFile("tree.zip")
        ZipArchiveOutputStream(archive).use { zip ->
            zip.putArchiveEntry(ZipArchiveEntry("build/proton").apply { unixMode = 0x81ED })
            zip.write("binary".toByteArray())
            zip.closeArchiveEntry()
            zip.putArchiveEntry(ZipArchiveEntry("build/link").apply { unixMode = 0xA1FF })
            zip.write("proton".toByteArray())
            zip.closeArchiveEntry()
            zip.putArchiveEntry(ZipArchiveEntry("build/files/lib/up").apply { unixMode = 0xA1FF })
            zip.write("../../proton".toByteArray())
            zip.closeArchiveEntry()
        }
        val unpacked = temp.newFolder("direct")
        ExperimentalProtons.extractDirect(archive, unpacked, ExperimentalProtons.ArchiveType.ZIP)
        assertTrue(File(unpacked, "build/proton").canExecute())
        assertTrue(Files.isSymbolicLink(File(unpacked, "build/link").toPath()))
        assertEquals("proton", Files.readSymbolicLink(File(unpacked, "build/link").toPath()).toString())
        assertEquals("../../proton", Files.readSymbolicLink(File(unpacked, "build/files/lib/up").toPath()).toString())
        assertEquals("binary", File(unpacked, "build/files/lib/up").readText())
    }

    @Test
    fun directArchivesFillReadOnlyDirectoriesBeforeLockingThem() {
        val archive = temp.newFile("locked.zip")
        ZipArchiveOutputStream(archive).use { zip ->
            zip.putArchiveEntry(ZipArchiveEntry("build/files/").apply { unixMode = 0x416D })
            zip.closeArchiveEntry()
            zip.putArchiveEntry(ZipArchiveEntry("build/files/data").apply { unixMode = 0x81A4 })
            zip.write("data".toByteArray())
            zip.closeArchiveEntry()
        }
        val unpacked = temp.newFolder("locked")
        ExperimentalProtons.extractDirect(archive, unpacked, ExperimentalProtons.ArchiveType.ZIP)
        val directory = File(unpacked, "build/files")
        assertEquals("data", File(directory, "data").readText())
        assertFalse(directory.canWrite())
        directory.setWritable(true)
    }

    @Test
    fun directSevenZipKeepsExecutableModeAndInTreeLinks() {
        val archive = temp.newFile("tree.7z")
        SevenZOutputFile(archive).use { seven ->
            fun add(name: String, mode: Int, text: String) {
                val entry = SevenZArchiveEntry().apply {
                    this.name = name
                    hasWindowsAttributes = true
                    windowsAttributes = (mode shl 16) or 0x8000
                }
                seven.putArchiveEntry(entry)
                seven.write(text.toByteArray())
                seven.closeArchiveEntry()
            }
            add("build/proton", 0x81ED, "binary")
            add("build/files/lib/up", 0xA1FF, "../../proton")
            add("build/plain", 0x81A4, "data")
        }
        val unpacked = temp.newFolder("seven")
        ExperimentalProtons.extractDirect(archive, unpacked, ExperimentalProtons.ArchiveType.SEVEN_Z)
        assertTrue(File(unpacked, "build/proton").canExecute())
        assertFalse(File(unpacked, "build/plain").canExecute())
        assertEquals("../../proton", Files.readSymbolicLink(File(unpacked, "build/files/lib/up").toPath()).toString())
    }

    @Test
    fun directArchivesAllowCurrentDirectoryBeforeAClimb() {
        val archive = temp.newFile("dot.zip")
        ZipArchiveOutputStream(archive).use { zip ->
            zip.putArchiveEntry(ZipArchiveEntry("build/lib/wine").apply { unixMode = 0x81ED })
            zip.write("binary".toByteArray())
            zip.closeArchiveEntry()
            zip.putArchiveEntry(ZipArchiveEntry("build/bin/wine").apply { unixMode = 0xA1FF })
            zip.write("./../lib/wine".toByteArray())
            zip.closeArchiveEntry()
        }
        val unpacked = temp.newFolder("dot")
        ExperimentalProtons.extractDirect(archive, unpacked, ExperimentalProtons.ArchiveType.ZIP)
        assertEquals("./../lib/wine", Files.readSymbolicLink(File(unpacked, "build/bin/wine").toPath()).toString())
        assertEquals("binary", File(unpacked, "build/bin/wine").readText())
    }

    @Test
    fun directArchivesRejectLinksThatClimbAfterACurrentDirectoryAndAName() {
        for (link in listOf("./top/../outside", "./../a/./../..", "top/./../outside")) {
            val archive = temp.newFile()
            ZipArchiveOutputStream(archive).use { zip ->
                zip.putArchiveEntry(ZipArchiveEntry("build/a/b/out").apply { unixMode = 0xA1FF })
                zip.write(link.toByteArray())
                zip.closeArchiveEntry()
            }
            val result = runCatching { ExperimentalProtons.extractDirect(archive, temp.newFolder(), ExperimentalProtons.ArchiveType.ZIP) }
            assertTrue(link, result.exceptionOrNull() is ExperimentalProtons.UnsafeArchiveException)
        }
    }

    @Test
    fun reconcileKeepsBuildsWhenASessionStartsDuringTheLookup() {
        val tools = File(com.droiddeck.launcher.runtime.LinuxRuntime.rootDir(activity), "root/.local/share/Steam/compatibilitytools.d")
        val dirs = listOf("Experimental-gone-a", "Experimental-gone-b").map { name ->
            File(tools, name).apply {
                mkdirs()
                File(this, ".droiddeck-experimental.json").writeText(JSONObject().put("label", name).put("source", name).put("releaseTag", name).toString())
            }
        }
        val complete = ProtonExtras.ReleaseFetch(JSONArray(), true)
        var lookups = 0
        try {
            ExperimentalProtons.reconcile(activity, complete) {
                lookups++
                SessionState.running = true
                true
            }
        } finally {
            SessionState.running = false
        }
        assertEquals(1, lookups)
        assertTrue(dirs.all { it.isDirectory })
        ExperimentalProtons.reconcile(activity, complete) { true }
        assertTrue(dirs.none { it.exists() })
    }

    @Test
    fun reconcileKeepsBuildsWhileASessionIsSaved() {
        val tools = File(com.droiddeck.launcher.runtime.LinuxRuntime.rootDir(activity), "root/.local/share/Steam/compatibilitytools.d")
        val dir = File(tools, "Experimental-saved").apply {
            mkdirs()
            File(this, ".droiddeck-experimental.json").writeText(JSONObject().put("label", "saved").put("source", "saved").put("releaseTag", "saved").toString())
        }
        val complete = ProtonExtras.ReleaseFetch(JSONArray(), true)
        val slot = File(SessionSnapshots.hostDir(activity), "fA")
        try {
            ExperimentalProtons.reconcile(activity, complete) {
                slot.mkdirs()
                File(slot, "set").writeText("saved")
                File(slot, "meta.json").writeText(JSONObject().put("build", com.droiddeck.launcher.BuildConfig.SOURCE_COMMIT).put("savedAt", 1L).toString())
                true
            }
            assertTrue(dir.isDirectory)
        } finally {
            slot.deleteRecursively()
        }
        ExperimentalProtons.reconcile(activity, complete) { true }
        assertFalse(dir.exists())
    }

    private fun retiredBuild(name: String) = File(com.droiddeck.launcher.runtime.LinuxRuntime.rootDir(activity), "root/.local/share/Steam/compatibilitytools.d/$name").apply {
        mkdirs()
        File(this, ".droiddeck-experimental.json").writeText(JSONObject().put("label", name).put("source", name).put("releaseTag", name).toString())
    }

    private fun whileTheRemovalWaits(change: () -> Unit) {
        val removal = Thread { ExperimentalProtons.reconcile(activity, ProtonExtras.ReleaseFetch(JSONArray(), true)) { true } }
        synchronized(SessionState.startLock) {
            removal.start()
            val deadline = System.nanoTime() + 10_000_000_000L
            while (removal.state != Thread.State.BLOCKED && System.nanoTime() < deadline) Thread.sleep(5)
            assertEquals(Thread.State.BLOCKED, removal.state)
            change()
        }
        removal.join(10_000)
        assertFalse(removal.isAlive)
    }

    @Test
    fun aSessionSavedWhileTheRemovalWaitsKeepsItsBuild() {
        val dir = retiredBuild("Experimental-saved-late")
        val slot = File(SessionSnapshots.hostDir(activity), "fA")
        try {
            whileTheRemovalWaits {
                slot.mkdirs()
                File(slot, "set").writeText("saved")
                File(slot, "meta.json").writeText(JSONObject().put("build", com.droiddeck.launcher.BuildConfig.SOURCE_COMMIT).put("savedAt", 1L).toString())
            }
            assertTrue(dir.isDirectory)
        } finally {
            slot.deleteRecursively()
        }
        ExperimentalProtons.reconcile(activity, ProtonExtras.ReleaseFetch(JSONArray(), true)) { true }
        assertFalse(dir.exists())
    }

    @Test
    fun aBuildImportedOverARetiredOneIsKept() {
        val dir = retiredBuild("Experimental-replaced")
        try {
            whileTheRemovalWaits {
                File(dir, ".droiddeck-experimental.json").writeText(JSONObject().put("label", dir.name).put("source", "own.zip").toString())
            }
            assertTrue(dir.isDirectory)
        } finally {
            ExperimentalProtons.remove(activity, dir.name)
        }
    }

    @Test
    @Config(sdk = [28])
    fun aRunningInstallIsNotDisturbedByTheCleanup() {
        val root = com.droiddeck.launcher.runtime.LinuxRuntime.rootDir(activity)
        for (path in listOf("usr/bin/gamescope", "usr/local/bin/droiddeck-session", "opt/android-host/proot", "opt/android-host/loader")) {
            File(root, path).apply { parentFile!!.mkdirs(); writeText("") }
        }
        org.robolectric.shadows.ShadowStatFs.registerStats(root, 1 shl 22, 1 shl 22, 1 shl 22)
        val archive = temp.newFile("tree.zip")
        ZipArchiveOutputStream(archive).use { zip ->
            zip.putArchiveEntry(ZipArchiveEntry("build/file"))
            zip.write("binary".toByteArray())
            zip.closeArchiveEntry()
        }
        val dir = retiredBuild("Experimental-installing")
        val unpacking = java.util.concurrent.CountDownLatch(1)
        val proceed = java.util.concurrent.CountDownLatch(1)
        var problem: String? = null
        val install = Thread {
            problem = ExperimentalProtons.installFromFile(activity, archive) { _, _ ->
                unpacking.countDown()
                proceed.await(10, java.util.concurrent.TimeUnit.SECONDS)
            }
        }
        val removal = Thread { ExperimentalProtons.remove(activity, dir.name) }
        try {
            install.start()
            val reached = unpacking.await(10, java.util.concurrent.TimeUnit.SECONDS)
            assertTrue(problem, reached)
            ExperimentalProtons.reconcile(activity, ProtonExtras.ReleaseFetch(JSONArray(), true)) { true }
            assertTrue(dir.isDirectory)
            removal.start()
            val deadline = System.nanoTime() + 10_000_000_000L
            while (!ExperimentalProtons.filesLock.hasQueuedThread(removal) && System.nanoTime() < deadline) Thread.sleep(5)
            assertTrue(ExperimentalProtons.filesLock.hasQueuedThread(removal))
            assertTrue(dir.isDirectory)
        } finally {
            proceed.countDown()
            install.join(10_000)
            removal.join(10_000)
        }
        assertFalse(install.isAlive)
        assertFalse(removal.isAlive)
        assertFalse(dir.exists())
    }

    @Test
    fun anInstallWaitsForARunningCleanup() {
        val dir = retiredBuild("Experimental-retired")
        val install = Thread { ExperimentalProtons.filesLock.lock(); ExperimentalProtons.filesLock.unlock() }
        whileTheRemovalWaits {
            install.start()
            val deadline = System.nanoTime() + 10_000_000_000L
            while (!ExperimentalProtons.filesLock.hasQueuedThread(install) && System.nanoTime() < deadline) Thread.sleep(5)
            assertTrue(ExperimentalProtons.filesLock.hasQueuedThread(install))
        }
        install.join(10_000)
        assertFalse(install.isAlive)
        assertFalse(dir.exists())
    }

    @Test
    fun aRemovalCutShortForgetsTheBuildNextTime() {
        val tools = File(com.droiddeck.launcher.runtime.LinuxRuntime.rootDir(activity), "root/.local/share/Steam/compatibilitytools.d")
        val doomed = File(tools, ".droiddeck-experimental-gone/Experimental-cut").apply { mkdirs(); File(this, "proton").writeText("") }
        val originals = File(activity.filesDir, "components/originals/Experimental-cut/11/dxvk.wcp").apply { parentFile!!.mkdirs(); writeText("x") }
        ExperimentalProtons.reconcile(activity, ProtonExtras.ReleaseFetch(JSONArray(), true)) { true }
        assertFalse(originals.exists())
        assertFalse(doomed.exists())
    }

    @Test
    fun aRemovedBuildIsKeptAsideUntilItsStateIsForgotten() {
        val tools = temp.newFolder("tools")
        val doomed = File(tools, ".droiddeck-experimental-gone/Experimental-A")
        build(doomed, "old")
        ExperimentalProtons.restoreInterrupted(tools) { false }
        assertTrue(doomed.isDirectory)
        ExperimentalProtons.restoreInterrupted(tools) { it == "Experimental-A" }
        assertFalse(doomed.exists())
    }

    @Test
    fun aBuildWhoseStateIsNotForgottenYetIsNotReplaced() {
        val tools = temp.newFolder("tools")
        build(File(tools, ".droiddeck-experimental-gone/Experimental-A"), "old")
        assertFalse(ExperimentalProtons.placeTree(build(File(tools, "staged"), "new"), tools, "Experimental-A") { true })
        assertFalse(File(tools, "Experimental-A").exists())
        ExperimentalProtons.restoreInterrupted(tools) { true }
        assertTrue(ExperimentalProtons.placeTree(File(tools, "staged"), tools, "Experimental-A") { true })
        assertEquals("new", File(tools, "Experimental-A/marker").readText())
    }

    @Test
    fun aFailedCleanupHoldsUpOnlyItsOwnBuild() {
        val tools = temp.newFolder("tools")
        build(File(tools, ".droiddeck-experimental-gone/Experimental-A"), "old")
        build(File(tools, ".droiddeck-experimental-gone/Experimental-B"), "old")
        build(File(tools, ".droiddeck-experimental-old/Experimental-C"), "old")
        build(File(tools, ".droiddeck-experimental-new/Experimental-C"), "new")
        ExperimentalProtons.restoreInterrupted(tools) { if (it == "Experimental-B") true else error("unreadable") }
        assertTrue(File(tools, ".droiddeck-experimental-gone/Experimental-A").isDirectory)
        assertFalse(File(tools, ".droiddeck-experimental-gone/Experimental-B").exists())
        assertEquals("old", File(tools, "Experimental-C/marker").readText())
        assertTrue(ExperimentalProtons.placeTree(build(File(tools, "staged"), "new"), tools, "Experimental-D") { true })
    }

    @Test
    fun aRemovedBuildLeavesNoOlderCopyThatCouldComeBack() {
        val dir = retiredBuild("Experimental-twice")
        val tools = dir.parentFile!!
        build(File(tools, ".droiddeck-experimental-old/${dir.name}"), "older")
        build(File(tools, ".droiddeck-experimental-new/${dir.name}"), "newer")
        assertTrue(ExperimentalProtons.remove(activity, dir.name))
        ExperimentalProtons.restoreInterrupted(tools) { true }
        assertFalse(dir.exists())
    }

    @Test
    fun aBuildWhoseOlderCopyCannotBeDeletedStaysInstalled() {
        val dir = retiredBuild("Experimental-stuck")
        val backups = File(dir.parentFile, ".droiddeck-experimental-old")
        build(File(backups, dir.name), "older")
        assertTrue(backups.setWritable(false))
        try {
            org.junit.Assume.assumeFalse(File(backups, "probe").runCatching { createNewFile() }.getOrDefault(false))
            assertFalse(ExperimentalProtons.remove(activity, dir.name))
            assertTrue(dir.isDirectory)
        } finally {
            backups.setWritable(true)
            assertTrue(ExperimentalProtons.remove(activity, dir.name))
        }
    }

    @Test
    fun removeWaitsForAStartingSessionAndThenKeepsTheBuild() {
        val tools = File(com.droiddeck.launcher.runtime.LinuxRuntime.rootDir(activity), "root/.local/share/Steam/compatibilitytools.d")
        val dir = File(tools, "Experimental-starting").apply {
            mkdirs()
            File(this, ".droiddeck-experimental.json").writeText(JSONObject().put("label", name).put("source", name).toString())
            File(this, "proton").writeText("build")
        }
        var removed: Boolean? = null
        val removal = Thread { removed = ExperimentalProtons.remove(activity, dir.name) }
        try {
            synchronized(SessionState.startLock) {
                removal.start()
                val deadline = System.nanoTime() + 10_000_000_000L
                while (removal.state != Thread.State.BLOCKED && System.nanoTime() < deadline) Thread.sleep(5)
                assertEquals(Thread.State.BLOCKED, removal.state)
                assertTrue(File(dir, "proton").isFile)
                SessionState.running = true
            }
            removal.join(10_000)
            assertEquals(false, removed)
            assertTrue(File(dir, "proton").isFile)
        } finally {
            SessionState.running = false
            removal.join(10_000)
        }
        assertTrue(ExperimentalProtons.remove(activity, dir.name))
        assertTrue(!dir.exists())
        assertTrue(File(tools, ".droiddeck-experimental-gone").list().isNullOrEmpty())
    }

    @Test
    fun directArchivesRejectLinksThatClimbAfterAName() {
        val archive = temp.newFile("climb.zip")
        ZipArchiveOutputStream(archive).use { zip ->
            zip.putArchiveEntry(ZipArchiveEntry("build/a/b/top").apply { unixMode = 0xA1FF })
            zip.write("../../..".toByteArray())
            zip.closeArchiveEntry()
            zip.putArchiveEntry(ZipArchiveEntry("build/a/b/out").apply { unixMode = 0xA1FF })
            zip.write("top/../outside".toByteArray())
            zip.closeArchiveEntry()
        }
        val result = runCatching { ExperimentalProtons.extractDirect(archive, temp.newFolder("climb-out"), ExperimentalProtons.ArchiveType.ZIP) }
        assertTrue(result.exceptionOrNull() is ExperimentalProtons.UnsafeArchiveException)
    }

    @Test
    fun directZipRejectsEscapingLinksAndEntries() {
        val linkArchive = temp.newFile("link.zip")
        ZipArchiveOutputStream(linkArchive).use { zip ->
            zip.putArchiveEntry(ZipArchiveEntry("build/link").apply { unixMode = 0xA1FF })
            zip.write("../../outside".toByteArray())
            zip.closeArchiveEntry()
        }
        val entryArchive = temp.newFile("entry.zip")
        ZipArchiveOutputStream(entryArchive).use { zip ->
            zip.putArchiveEntry(ZipArchiveEntry("../outside"))
            zip.write("x".toByteArray())
            zip.closeArchiveEntry()
        }
        val linkResult = runCatching { ExperimentalProtons.extractDirect(linkArchive, temp.newFolder("link-out"), ExperimentalProtons.ArchiveType.ZIP) }
        val entryResult = runCatching { ExperimentalProtons.extractDirect(entryArchive, temp.newFolder("entry-out"), ExperimentalProtons.ArchiveType.ZIP) }
        assertTrue(linkResult.exceptionOrNull() is ExperimentalProtons.UnsafeArchiveException)
        assertTrue(entryResult.exceptionOrNull() is ExperimentalProtons.UnsafeArchiveException)
    }

    @Test
    fun staleDownloadCleanupOnlyDeletesItsOwnUnlistedFiles() {
        val downloads = File(activity.filesDir, "proton-downloads").apply { mkdirs() }
        val stale = File(downloads, "droiddeck-gone-archive.tar.xz").apply { writeText("partial") }
        val kept = File(downloads, "droiddeck-kept-archive.tar.xz").apply { writeText("partial") }
        val other = File(downloads, "other-archive.tar.xz").apply { writeText("partial") }
        ExperimentalProtons.removeStaleDownloads(activity, setOf("kept"))
        assertFalse(stale.exists())
        assertTrue(kept.exists())
        assertTrue(other.exists())
    }

    @Test
    fun staleDownloadCleanupLeavesTheArchiveBeingInstalled() {
        val downloads = File(activity.filesDir, "proton-downloads").apply { mkdirs() }
        val archive = File(downloads, "droiddeck-gone-archive.tar.xz").apply { writeText("partial") }
        ExperimentalProtons.keepingArchive(archive) {
            ExperimentalProtons.removeStaleDownloads(activity, emptySet())
            assertTrue(archive.exists())
        }
        ExperimentalProtons.removeStaleDownloads(activity, emptySet())
        assertFalse(archive.exists())
    }

    @Test
    fun checksumFileWithoutADigestIsRejected() {
        assertNull(ExperimentalProtons.checksumIn("not a checksum\n"))
        val digest = "a".repeat(128)
        assertEquals(digest, ExperimentalProtons.checksumIn("$digest  DroidDeck-Proton.tar.gz\n"))
    }

    @Test
    fun checksumLookupDoesNotSelectTheTarball() {
        assertNull(ExperimentalProtons.checksumEntry(listOf("Proton-sha512.tar.gz"), "Proton-sha512.tar.gz"))
        assertEquals("Proton-sha512.tar.gz.sha512sum", ExperimentalProtons.checksumEntry(
            listOf("Proton-sha512.tar.gz", "Proton-sha512.tar.gz.sha512sum"), "Proton-sha512.tar.gz"))
        assertNull(ExperimentalProtons.checksumEntry(listOf("Proton.tar.gz"), "Proton.tar.gz"))
        assertEquals("Proton.tar.gz.sha512sum", ExperimentalProtons.checksumEntry(
            listOf("Proton-debug.tar.gz.sha512sum", "Proton.tar.gz.sha512sum"), "Proton.tar.gz"))
        assertEquals("Proton.sha512sum", ExperimentalProtons.checksumEntry(listOf("Proton.sha512sum"), "Proton.tar.gz"))
        assertNull(ExperimentalProtons.checksumEntry(listOf("Proton-debug.tar.gz.sha512sum"), "Proton.tar.gz"))
    }

    private fun build(dir: File, marker: String): File = dir.apply {
        mkdirs()
        File(this, "marker").writeText(marker)
    }

    @Test
    fun aBuildWithReadOnlyLibrariesIsReplacedAndDeleted() {
        val tools = temp.newFolder("read-only-tools")
        fun locked(dir: File, marker: String) = build(dir, marker).also {
            val dll = File(it, "files/lib/wine/aarch64-windows/user32.dll").apply { parentFile!!.mkdirs() }
            dll.writeText(marker)
            assertTrue(dll.setReadOnly())
        }
        val installed = locked(File(tools, "Experimental-A"), "old")
        assertTrue(ExperimentalProtons.placeTree(locked(File(tools, "staged"), "new"), tools, "Experimental-A") { true })
        val dll = File(installed, "files/lib/wine/aarch64-windows/user32.dll")
        assertEquals("new", dll.readText())
        assertFalse(Files.getPosixFilePermissions(dll.toPath()).contains(PosixFilePermission.OWNER_WRITE))
        assertTrue(ExperimentalProtons.deleteTree(installed))
        assertFalse(installed.exists())
        val other = locked(File(tools, "Experimental-B"), "old")
        FileUtils.delete(other)
        assertFalse(other.exists())
    }

    @Test
    fun failedPlacementRestoresTheExistingBuild() {
        val tools = temp.newFolder("tools")
        build(File(tools, "Experimental-A"), "old")
        assertFalse(ExperimentalProtons.placeTree(File(tools, "missing"), tools, "Experimental-A") { true })
        assertEquals("old", File(tools, "Experimental-A/marker").readText())
        assertFalse(ExperimentalProtons.placeTree(build(File(tools, "staged"), "new"), tools, "Experimental-A") { false })
        assertEquals("old", File(tools, "Experimental-A/marker").readText())
        assertTrue(tools.walkTopDown().none { it.isFile && it.readText() == "new" })
    }

    @Test
    fun aReplacedBuildIsForgottenWhileNeitherBuildIsInstalled() {
        val tools = temp.newFolder("tools")
        build(File(tools, "Experimental-A"), "old")
        val forgotten = ArrayList<String>()
        assertTrue(ExperimentalProtons.placeTree(build(File(tools, "staged"), "new"), tools, "Experimental-A") {
            assertFalse(File(tools, it).exists())
            forgotten.add(it)
        })
        assertEquals(listOf("Experimental-A"), forgotten)
        assertEquals("new", File(tools, "Experimental-A/marker").readText())
        assertTrue(ExperimentalProtons.placeTree(build(File(tools, "staged"), "first"), tools, "Experimental-B") { forgotten.add(it) })
        assertEquals(listOf("Experimental-A"), forgotten)
        assertEquals(listOf("Experimental-A", "Experimental-B"), tools.walkTopDown().filter { it.name == "marker" }.map { it.parentFile.name }.sorted().toList())
    }

    @Test
    fun anInterruptedReplacementIsFinishedWithItsOldStateForgotten() {
        val tools = temp.newFolder("tools")
        build(File(tools, "Experimental-A"), "old")
        build(File(tools, ".droiddeck-experimental-new/Experimental-A"), "new")
        build(File(tools, ".droiddeck-experimental-old/Experimental-B"), "old")
        build(File(tools, ".droiddeck-experimental-new/Experimental-B"), "new")
        build(File(tools, ".droiddeck-experimental-old/Experimental-C"), "old")
        build(File(tools, ".droiddeck-experimental-old/Experimental-D"), "old")
        build(File(tools, "Experimental-D"), "new")
        val forgotten = ArrayList<String>()
        ExperimentalProtons.restoreInterrupted(tools) { forgotten.add(it) }
        assertEquals(listOf("Experimental-A", "Experimental-B"), forgotten.sorted())
        assertEquals(listOf("new", "new", "old", "new"), listOf("A", "B", "C", "D").map { File(tools, "Experimental-$it/marker").readText() })
        assertTrue(File(tools, ".droiddeck-experimental-old").listFiles().isNullOrEmpty())
        assertTrue(File(tools, ".droiddeck-experimental-new").listFiles().isNullOrEmpty())
    }

    @Test
    fun anInterruptedReplacementKeepsTheOldBuildWhenItsStateCannotBeForgotten() {
        val tools = temp.newFolder("tools")
        build(File(tools, ".droiddeck-experimental-old/Experimental-A"), "old")
        build(File(tools, ".droiddeck-experimental-new/Experimental-A"), "new")
        ExperimentalProtons.restoreInterrupted(tools) { false }
        assertEquals("old", File(tools, "Experimental-A/marker").readText())
        assertTrue(File(tools, ".droiddeck-experimental-new").listFiles().isNullOrEmpty())
    }
}
