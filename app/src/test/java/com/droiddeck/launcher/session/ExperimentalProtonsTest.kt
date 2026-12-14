package com.droiddeck.launcher.session

import java.io.ByteArrayInputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.net.HttpURLConnection
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import com.droiddeck.launcher.artifact.GitHubArtifacts
import com.droiddeck.launcher.artifact.RepositorySources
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
    fun hidingAndReopeningTheSourceInvalidatesAnAlreadyRenderedOffer() {
        val generation = ProtonExtras.sourceGeneration(activity)
        val offer = ExperimentalProtons.Release("old", "old.tar.gz", "https://example.invalid/old.tar.gz", null, 42,
            sourceGeneration = generation)
        val sources = ProtonExtras.sources(activity)
        ProtonExtras.saveSources(activity, sources.map { if (it.id == ProtonExtras.ownSourceId) it.copy(hidden = true) else it })
        val gone = activity.getString(com.droiddeck.launcher.R.string.pextra_no_release, "DroidDeck-Proton", "ARM64")
        assertEquals(gone, ExperimentalProtons.installRelease(activity, offer) { _, _ -> error("unexpected download") })
        ProtonExtras.saveSources(activity, sources)
        assertEquals(gone, ExperimentalProtons.installRelease(activity, offer) { _, _ -> error("unexpected download") })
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
    fun supersededRemovalRechecksAfterWaitingForEitherLock() {
        val tools = File(com.droiddeck.launcher.runtime.LinuxRuntime.rootDir(activity), "root/.local/share/Steam/compatibilitytools.d")
        val complete = ProtonExtras.ReleaseFetch(JSONArray(), true)
        val dir = File(tools, "Experimental-old").apply { mkdirs() }
        File(dir, ".droiddeck-experimental.json").writeText(JSONObject().put("releaseTag", "old").toString())
        for (lock in listOf(ExperimentalProtons, SessionState.startLock)) {
            val current = AtomicBoolean(true)
            val task = FutureTask {
                ExperimentalProtons.reconcile(activity, complete, current = current::get,
                    onRemoved = { error("superseded check detached the tool") }) { true }
            }
            val worker = Thread(task)
            synchronized(lock) {
                worker.start()
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (worker.state != Thread.State.BLOCKED && !task.isDone && System.nanoTime() < deadline) Thread.sleep(5)
                assertEquals(Thread.State.BLOCKED, worker.state)
                assertTrue(worker.stackTrace.any { it.className == ExperimentalProtons::class.java.name && it.methodName == "remove" })
                current.set(false)
            }
            task.get(5, TimeUnit.SECONDS)
            assertTrue(dir.isDirectory)
        }
        assertTrue(ExperimentalProtons.remove(activity, dir.name))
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
    fun aRefreshSupersededDuringFetchCannotDeleteAnArchive() {
        val downloads = File(activity.filesDir, "proton-downloads").apply { mkdirs() }
        val archive = File(downloads, "droiddeck-new-archive.tar.xz").apply { writeText("partial") }
        val production = GitHubArtifacts.openConnection
        var request = 1
        try {
            GitHubArtifacts.openConnection = { url ->
                object : HttpURLConnection(url) {
                    override fun connect() {}
                    override fun disconnect() {}
                    override fun usingProxy() = false
                    override fun getResponseCode() = 200
                    override fun getInputStream(): ByteArrayInputStream {
                        if (url.path.startsWith("/repos/")) {
                            return ByteArrayInputStream(JSONObject()
                                .put("id", 42).put("full_name", "droid-deck/droiddeck-proton")
                                .toString().toByteArray())
                        }
                        if (request == 1) {
                            request = 2
                            return ByteArrayInputStream("[]".toByteArray())
                        }
                        return ByteArrayInputStream("""[{"tag_name":"new","prerelease":true,"published_at":"2026-11-21T00:00:00Z","assets":[
                            {"name":"new-aarch64.tar.xz","browser_download_url":"https://example/new"}]}]""".toByteArray())
                    }
                }
            }
            assertNull(ExperimentalProtons.refresh(activity) { request == 1 })
            assertTrue(archive.exists())
            assertEquals(listOf("new"), ExperimentalProtons.refresh(activity) { request == 2 }?.map { it.tag })
            assertTrue(archive.exists())
        } finally {
            GitHubArtifacts.openConnection = production
        }
    }

    @Test
    fun staleDownloadCleanupSkipsAnActiveArchiveAndItsValidator() {
        val downloads = File(activity.filesDir, "proton-downloads").apply { mkdirs() }
        val archive = File(downloads, "droiddeck-active-archive.tar.xz").apply { writeText("partial") }
        val validator = File(archive.path + ".resume.properties").apply { writeText("ETag") }
        val orphan = File(downloads, "droiddeck-stale-archive.tar.xz.resume.properties").apply { writeText("ETag") }
        assertTrue(ExperimentalProtons.claimArchive(archive))
        try {
            assertFalse(ExperimentalProtons.claimArchive(archive))
            ExperimentalProtons.removeStaleDownloads(activity, emptySet())
            assertTrue(archive.exists())
            assertTrue(validator.exists())
            assertFalse(orphan.exists())
        } finally {
            ExperimentalProtons.releaseArchive(archive)
        }
        ExperimentalProtons.removeStaleDownloads(activity, emptySet())
        assertFalse(archive.exists())
        assertFalse(validator.exists())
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
    fun hiddenRemoteSourceCannotPublishAnExtractedTree() {
        val visible = ProtonExtras.saveSources(activity, ProtonExtras.sources(activity).map {
            if (it.id == ProtonExtras.ownSourceId) it.copy(hidden = false) else it
        })
        val source = visible.single { it.id == ProtonExtras.ownSourceId }
        val tools = temp.newFolder("guarded-tools")
        val old = build(File(tools, "Experimental-A"), "old")
        val staged = build(File(tools, "staged"), "new")
        try {
            ProtonExtras.saveSources(activity, visible.map {
                if (it.id == ProtonExtras.ownSourceId) it.copy(hidden = true) else it
            })
            assertNull(ExperimentalProtons.placeTreeIfSourceCurrent(
                activity, source, staged, tools, "Experimental-A",
            ) { true })
            assertEquals("old", File(old, "marker").readText())
            assertFalse(staged.exists())
            assertTrue(tools.walkTopDown().none { it.isFile && it.readText() == "new" })
        } finally {
            ProtonExtras.saveSources(activity, visible)
        }
    }

    private fun visibleSource() = ProtonExtras.saveSources(activity, ProtonExtras.sources(activity).map {
        if (it.id == ProtonExtras.ownSourceId) it.copy(hidden = false) else it
    }).single { it.id == ProtonExtras.ownSourceId }

    private fun savedChoices(name: String): File {
        val dxvk = JSONObject().put("file", "current.wcp").put("protonVersion", "v1")
        val byTool = JSONObject().put(name, JSONObject().put("dxvk", dxvk))
        return File(activity.filesDir, "components/state.json").apply {
            parentFile!!.mkdirs()
            writeText(JSONObject().put("active", byTool).put("queued", byTool).toString())
        }
    }

    @Test
    fun aRemoteBuildWithTheSameNameAndVersionKeepsLocalFilesAndChoices() {
        val tools = File(com.droiddeck.launcher.runtime.LinuxRuntime.rootDir(activity), "root/.local/share/Steam/compatibilitytools.d")
        val old = protonTree(File(tools, "Experimental-Build-v1"))
        File(old, "version").writeText("1 v1")
        File(old, "user_settings.py").writeText("local settings")
        val original = File(activity.filesDir, "components/originals/${old.name}/v1/dxvk.wcp").apply {
            parentFile!!.mkdirs()
            writeText("local original")
        }
        val state = savedChoices(old.name)
        val before = state.readText()
        val tree = protonTree(temp.newFolder("Build"))
        File(tree, "version").writeText("1 v1")
        val name = ExperimentalProtons.prepareTree(tree, tools, "v1", "v1", "v1")
        assertEquals("Experimental-Build-v1-download", name)
        assertEquals(true, ExperimentalProtons.placeTreeIfSourceCurrent(activity, visibleSource(), tree, tools, name) {
            error("publishing a download must not retire a component selection")
        })

        val downloaded = File(tools, name)
        assertEquals(ExperimentalProtons.compatVdf(name), File(downloaded, "compatibilitytool.vdf").readText())
        assertEquals("v1", ExperimentalProtons.installed(activity).single { it.dir == name }.releaseTag)
        assertEquals(setOf(old.name, name), ComponentsManager.protons(activity).map { it.id }.toSet())
        assertEquals("local settings", File(old, "user_settings.py").readText())
        assertEquals("local original", original.readText())
        assertEquals(before, state.readText())
    }

    @Test
    fun aClaimedNameCannotBeOverwrittenAtTheSourceGuard() {
        val tools = temp.newFolder("occupied-tools")
        val tree = protonTree(temp.newFolder("Build"))
        build(File(tools, "Experimental-Build-v1"), "first")
        build(File(tools, "Experimental-Build-v1-download"), "second")
        val name = ExperimentalProtons.prepareTree(tree, tools, "v1", "v1", "v1")
        assertEquals("Experimental-Build-v1-download-2", name)
        val existing = build(File(tools, name), "claimed while staging")
        assertEquals(false, ExperimentalProtons.placeTreeIfSourceCurrent(activity, visibleSource(), tree, tools, name) {
            error("late collision must not retire the claimant")
        })
        assertEquals("claimed while staging", File(existing, "marker").readText())
    }

    @Test
    fun aThrowingLocalRetirementRestoresTheOldBuild() {
        val tools = temp.newFolder("throwing-tools")
        val old = build(File(tools, "Experimental-A"), "old")
        val staged = build(File(tools, "staged"), "new")
        assertFalse(ExperimentalProtons.placeTree(staged, tools, old.name) {
            assertFalse(old.exists())
            throw java.io.IOException("desired.tsv read failed")
        })
        assertEquals("old", File(old, "marker").readText())
    }

    @Test
    fun aLeftoverBackupNeverRetiresChoicesMadeAfterPublication() {
        val tools = temp.newFolder("backup-tools")
        val final = build(File(tools, "Experimental-A"), "new")
        val marker = File(final, ".droiddeck-experimental.json").apply {
            writeText(JSONObject().put("releaseTag", "v1").toString())
            assertTrue(setLastModified(10_000))
        }
        val state = savedChoices(final.name)
        val before = state.readText()
        assertTrue(state.lastModified() > marker.lastModified())
        repeat(2) {
            build(File(tools, ".droiddeck-experimental-old/${final.name}"), "old")
            ExperimentalProtons.restoreInterrupted(activity, tools) { error("replayed retirement") }
            assertEquals("new", File(final, "marker").readText())
            assertEquals(before, state.readText())
            assertFalse(File(tools, ".droiddeck-experimental-old/${final.name}").exists())
        }
    }

    @Test
    fun anInterruptedLegacyRemoteReplacementRestoresTheOldOwnerAndSeparatesTheDownload() {
        val tools = temp.newFolder("legacy-tools")
        val final = build(File(tools, "Experimental-A"), "new")
        val backup = build(File(tools, ".droiddeck-experimental-old/${final.name}"), "old")
        val state = savedChoices(final.name)
        val before = state.readText()
        assertTrue(state.setLastModified(10_000))
        File(final, ".droiddeck-experimental.json").writeText(JSONObject().put("releaseTag", "v1").toString())

        ExperimentalProtons.restoreInterrupted(activity, tools) { error("legacy choices were erased") }

        assertFalse(backup.exists())
        assertEquals("old", File(final, "marker").readText())
        val download = File(tools, "Experimental-A-download")
        assertEquals("new", File(download, "marker").readText())
        assertEquals(ExperimentalProtons.compatVdf(download.name), File(download, "compatibilitytool.vdf").readText())
        assertEquals(before, state.readText())
    }

    @Test
    fun republishingStateAfterAnInterruptedRemoteInstallKeepsEarlierOriginalsWithTheLocalBuild() {
        val tools = temp.newFolder("republished-state")
        val final = build(File(tools, "Experimental-A"), "new")
        build(File(tools, ".droiddeck-experimental-old/${final.name}"), "old")
        val original = File(activity.filesDir, "components/originals/${final.name}/v1/dxvk.wcp")
        original.parentFile!!.mkdirs()
        original.writeText("local original")
        assertTrue(original.setLastModified(10_000))
        val marker = File(final, ".droiddeck-experimental.json")
        marker.writeText(JSONObject().put("releaseTag", "v1").toString())
        assertTrue(marker.setLastModified(20_000))
        val state = savedChoices(final.name)
        assertTrue(state.lastModified() > marker.lastModified())

        ExperimentalProtons.restoreInterrupted(activity, tools) { error("replayed retirement") }

        assertEquals("old", File(final, "marker").readText())
        assertEquals("new", File(tools, "Experimental-A-download/marker").readText())
        assertEquals("local original", original.readText())
    }

    @Test
    fun recoveryResumesALegacySplitAfterTheDownloadWasMovedAside() {
        val tools = temp.newFolder("split-tools")
        build(File(tools, ".droiddeck-experimental-old/Experimental-Build"), "local")
        val remote = build(File(tools, ".droiddeck-experimental-split/Experimental-Build"), "download")
        File(remote, ".droiddeck-experimental.json").writeText(JSONObject().put("releaseTag", "v1").toString())

        ExperimentalProtons.restoreInterrupted(activity, tools) { error("unexpected component retirement") }

        assertEquals("local", File(tools, "Experimental-Build/marker").readText())
        val downloaded = File(tools, "Experimental-Build-download")
        assertEquals("download", File(downloaded, "marker").readText())
        assertEquals(downloaded.name, JSONObject(File(downloaded, ".droiddeck-experimental.json").readText()).getString("label"))
        assertFalse(remote.exists())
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
        ExperimentalProtons.restoreInterrupted(activity, tools) { forgotten.add(it) }
        assertEquals(listOf("Experimental-A", "Experimental-B"), forgotten.sorted())
        assertEquals(listOf("new", "new", "old", "new"), listOf("A", "B", "C", "D").map { File(tools, "Experimental-$it/marker").readText() })
        assertTrue(File(tools, ".droiddeck-experimental-old").listFiles().isNullOrEmpty())
        assertTrue(File(tools, ".droiddeck-experimental-new").listFiles().isNullOrEmpty())
    }

    @Test
    fun recoveryDiscardsARemoteTreeThatNeverReachedTheSourceCommitGuard() {
        val tools = temp.newFolder("remote-recovery-tools")
        build(File(tools, "Experimental-A"), "old")
        build(File(tools, ".droiddeck-experimental-remote/Experimental-A"), "unvalidated")

        ExperimentalProtons.restoreInterrupted(activity, tools) { error("unvalidated remote tree was published") }

        assertEquals("old", File(tools, "Experimental-A/marker").readText())
        assertFalse(File(tools, ".droiddeck-experimental-remote").exists())
        assertTrue(tools.walkTopDown().none { it.isFile && it.readText() == "unvalidated" })
    }

    @Test
    fun recoveryDoesNotPublishALegacyRemoteTreeLeftInLocalIncoming() {
        val tools = temp.newFolder("legacy-remote-recovery-tools")
        build(File(tools, ".droiddeck-experimental-old/Experimental-A"), "old")
        val incoming = build(File(tools, ".droiddeck-experimental-new/Experimental-A"), "unvalidated")
        File(incoming, ".droiddeck-experimental.json").writeText(
            JSONObject().put("source", "v2").put("releaseTag", "v2").toString(),
        )

        ExperimentalProtons.restoreInterrupted(activity, tools) { error("unvalidated remote tree was published") }

        assertEquals("old", File(tools, "Experimental-A/marker").readText())
        assertTrue(File(tools, ".droiddeck-experimental-new").listFiles().isNullOrEmpty())
        assertTrue(tools.walkTopDown().none { it.isFile && it.readText() == "unvalidated" })
    }

    @Test
    fun anInterruptedReplacementKeepsTheOldBuildWhenItsStateCannotBeForgotten() {
        val tools = temp.newFolder("tools")
        build(File(tools, ".droiddeck-experimental-old/Experimental-A"), "old")
        build(File(tools, ".droiddeck-experimental-new/Experimental-A"), "new")
        ExperimentalProtons.restoreInterrupted(activity, tools) { false }
        assertEquals("old", File(tools, "Experimental-A/marker").readText())
        assertTrue(File(tools, ".droiddeck-experimental-new").listFiles().isNullOrEmpty())
    }
}
