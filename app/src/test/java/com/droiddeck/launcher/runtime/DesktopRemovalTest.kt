package com.droiddeck.launcher.runtime

import android.content.ContextWrapper
import com.droiddeck.launcher.BuildConfig
import com.droiddeck.launcher.core.AddonPack
import com.droiddeck.launcher.session.SessionFiles
import java.io.File
import java.nio.file.Files
import java.nio.file.Paths
import java.util.zip.GZIPInputStream
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class DesktopRemovalTest {
    private val dir = Files.createTempDirectory("desktop-removal").toFile()
    private val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
        override fun getFilesDir() = File(dir, "files").apply { mkdirs() }
        override fun getCacheDir() = File(dir, "cache").apply { mkdirs() }
    }
    private val root = LinuxRuntime.rootDir(context).apply { mkdirs() }
    private val marker = File(root, ".droiddeck-pkg-${DesktopCatalog.DESKTOP_ID}")
    private val journal = File(root, marker.name + ".installing")
    private val pending = File(root, DesktopRemoval.PENDING)
    private val listener = LinuxRuntimeInstaller.ProgressListener { _, _ -> }

    @Before fun seedPacks() {
        val removalVersion = BuildConfig.PACK_DESKTOP_REMOVAL_SHA256.ifEmpty { "test" }
        val removalDir = File(context.filesDir, "addons/desktop-removal/$removalVersion").apply { mkdirs() }
        val repoAssets = listOf(File("src/main/assets/desktop-removal"), File("app/src/main/assets/desktop-removal"))
            .first { it.isDirectory }
        repoAssets.listFiles().orEmpty().filter { it.isFile }.forEach { it.copyTo(File(removalDir, it.name), overwrite = true) }
        File(removalDir, AddonPack.COMPLETE).writeText(removalVersion)

        val maliVersion = BuildConfig.PACK_MALI_XWAYLAND_SHA256.ifEmpty { "test" }
        val maliDir = File(context.filesDir, "addons/mali-xwayland/$maliVersion").apply { mkdirs() }
        SessionFiles.desktopAssets(installed = true, mali = true).drop(SessionFiles.DESKTOP_FILES.size).forEach { (asset, _) ->
            File(maliDir, "linuxfs/$asset").apply { parentFile!!.mkdirs(); writeText("mali-fixture:$asset") }
        }
        File(maliDir, AddonPack.COMPLETE).writeText(maliVersion)
    }

    @After fun cleanup() { dir.deleteRecursively() }

    @Test fun packRemovalCleansThePrivateDesktopBundleEvenWithoutTheDesktopMarker() {
        file(DesktopPack.INFO, """{"tag":"ubuntu-r1-desktop","url":"https://example.invalid/test","sha256":"00","size":1}""")
        val paths = SessionFiles.desktopAssets(installed = true, mali = true).drop(SessionFiles.DESKTOP_FILES.size)
        val privateFiles = paths.map { (_, path) -> file(path, "staged") }
        val neighbour = file(privateFiles.first().parentFile!!.relativeTo(root).path + "/custom.so", "keep")
        assertNull(DesktopRemoval.remove(context, listener))
        assertEquals(8, privateFiles.size)
        privateFiles.forEach { assertFalse(it.path, it.exists()) }
        assertEquals("keep", neighbour.readText())
    }

    @Test fun legacyRemovalOnlyDeletesUnchangedPrivateDesktopFiles() {
        desktopFiles()
        marker.writeText(BuildConfig.DESKTOP_KDE_TAG)
        val paths = SessionFiles.desktopAssets(installed = true, mali = true)
        fun stage(name: String): File {
            val (asset, path) = paths.single { it.second.endsWith("/$name") }
            val target = file(path, "")
            AddonPack.MALI_XWAYLAND.file(context, "linuxfs/$asset").inputStream().use { input ->
                target.outputStream().use { input.copyTo(it) }
            }
            return target
        }
        val staged = stage("libEGL_mesa.so.0")
        val edited = stage("libdroiddeck-server-env.so")
        val changed = edited.readBytes().apply { this[lastIndex] = (last().toInt() xor 1).toByte() }
        edited.writeBytes(changed)
        val linked = file("root/private", "keep")
        val symlink = File(root, paths.single { it.second.endsWith("/libgbm.so.1") }.second)
        Files.createSymbolicLink(symlink.toPath(), linked.toPath())
        assertNull(DesktopRemoval.remove(context, listener))
        assertFalse(staged.exists())
        assertArrayEquals(changed, edited.readBytes())
        assertTrue(Files.isSymbolicLink(symlink.toPath()))
        assertEquals("keep", linked.readText())
    }

    @Test fun legacyRemovalFailsBeforeDeletingWhenMaliComparisonSourceIsMissing() {
        val desktop = desktopFiles()
        marker.writeText(BuildConfig.DESKTOP_KDE_TAG)
        val (_, path) = SessionFiles.maliXwaylandFiles.first()
        val maliFile = file(path, "staged-mali")
        File(context.filesDir, "addons/mali-xwayland").deleteRecursively()

        assertNotNull(DesktopRemoval.remove(context, listener))
        assertTrue(maliFile.exists())
        assertEquals(BuildConfig.DESKTOP_KDE_TAG, marker.readText())
        assertTrue(Files.isSymbolicLink(desktop.toPath()))
    }

    @Test fun removesTheDesktopWhileKeepingRuntimeAppsGamesAndSettings() {
        val desktop = desktopFiles()
        marker.writeText(BuildConfig.DESKTOP_KDE_TAG)
        val keep = listOf("root/.local/share/Steam/steamapps/common/game/data", "root/.config/kdeglobals",
            "opt/appimages/custom.AppImage", "usr/lib/shared.so", "usr/share/plasma/custom")
            .map { file(it, "keep") }

        assertTrue(DesktopCatalog.desktopPresent(context))
        assertNull(DesktopCatalog.removeDesktop(context, listener))

        assertFalse(Files.exists(desktop.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
        keep.forEach { assertEquals("keep", it.readText()) }
        assertFalse(DesktopCatalog.desktopPresent(context))
        assertFalse(DesktopCatalog.desktopInstalled(context))
    }

    @Test fun interruptedInstallCanBeRemovedWithoutBeingResumedAtTheNextLaunch() {
        desktopFiles()
        val entry = DesktopCatalog.desktopEntry(context)
        journal.writeText(DesktopCatalog.entryJson(entry).toString())
        val download = File(context.cacheDir, "pkg-${entry.id}-${entry.sha256.take(12)}.download").apply { writeText("download") }
        val resume = File(download.path + ".resume.properties").apply { writeText("resume") }
        val unrelated = file(".droiddeck-pkg-emulators.installing", DesktopCatalog.entryJson(DesktopCatalog.Entry(
            "emulators", "Emulators", 1, "1", "tar", "https://example.invalid/emulators", "a".repeat(64), 1L, "", "", "",
        )).toString())
        assertTrue(DesktopCatalog.desktopPresent(context))

        assertNotNull(DesktopCatalog.removeDesktop(context) { _, _ -> error("interrupted") })
        assertTrue(pending.exists())
        assertTrue(journal.exists())
        assertTrue(DesktopCatalog.desktopPresent(context))
        assertNull(DesktopCatalog.removeDesktop(context, listener))

        assertFalse(journal.exists())
        assertFalse(pending.exists())
        assertFalse(download.exists())
        assertFalse(resume.exists())
        assertFalse(DesktopCatalog.desktopPresent(context))
        assertEquals(listOf("emulators"), DesktopCatalog.interrupted(context).map { it.id })
        assertTrue(unrelated.exists())
    }

    @Test fun refusesUnknownDesktopVersionsAndMissingRuntimeOwnershipBeforeDeletingAnything() {
        val desktop = desktopFiles()
        marker.writeText("future-desktop")
        assertNotNull(DesktopCatalog.removeDesktop(context, listener))
        assertEquals("future-desktop", marker.readText())
        marker.writeText(BuildConfig.DESKTOP_KDE_TAG)
        journal.writeText(DesktopCatalog.entryJson(DesktopCatalog.desktopEntry(context)).put("version", "future-desktop").toString())
        assertNotNull(DesktopCatalog.removeDesktop(context, listener))
        assertTrue(journal.exists())
        journal.delete()
        File(root, "var/lib/pacman/local/base-1/files").delete()
        assertNotNull(DesktopCatalog.removeDesktop(context, listener))
        assertEquals(BuildConfig.DESKTOP_KDE_TAG, marker.readText())
        assertFalse(pending.exists())
        assertTrue(Files.isSymbolicLink(desktop.toPath()))
    }

    @Test fun failedDownloadCleanupKeepsTheInstallRecordSoRemovalCanRetry() {
        val entry = DesktopCatalog.desktopEntry(context)
        val download = File(context.cacheDir, "pkg-${entry.id}-${entry.sha256.take(12)}.download")
        for (blocked in listOf(download, File(download.path + ".resume.properties"))) {
            desktopFiles()
            journal.writeText(DesktopCatalog.entryJson(entry).toString())
            blocked.mkdirs()
            val blocker = File(blocked, "blocker").apply { writeText("fixture") }

            assertNotNull(DesktopCatalog.removeDesktop(context, listener))
            assertTrue(journal.exists())
            assertTrue(pending.exists())
            assertTrue(blocker.delete())
            assertNull(DesktopCatalog.removeDesktop(context, listener))
            assertFalse(blocked.exists())
            assertFalse(journal.exists())
            assertFalse(pending.exists())
        }
    }

    private fun file(path: String, text: String) = File(root, path).apply { parentFile!!.mkdirs(); writeText(text) }

    private fun desktopFiles(): File {
        file("var/lib/pacman/local/base-1/files", "%FILES%\nusr/lib/shared.so\n")
        val entry = GZIPInputStream(AddonPack.DESKTOP_REMOVAL.file(context, "kde-remove.tsv.gzip").inputStream()).bufferedReader().use { reader ->
            reader.lineSequence().map(DesktopFileRemoval.Entry::parse).first { it.kind == "L" && it.path.startsWith("usr/") }
        }
        return File(root, entry.path).apply {
            parentFile!!.mkdirs()
            Files.createSymbolicLink(toPath(), Paths.get(entry.identity))
        }
    }
}
