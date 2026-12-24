package com.droiddeck.launcher.runtime

import android.content.Context
import android.util.Log
import com.droiddeck.launcher.R
import com.droiddeck.launcher.core.FileUtils
import com.droiddeck.launcher.session.SessionFiles
import java.io.DataInputStream
import java.io.File
import java.util.zip.GZIPInputStream

internal object DesktopRemoval {
    const val PENDING = ".droiddeck-desktop-removing"
    private const val CLEANING = ".droiddeck-lxqt-cleaning-v1"
    private const val CLEANED = ".droiddeck-lxqt-cleaned-v1"

    private fun lines(context: Context, name: String) =
        GZIPInputStream(context.assets.open("desktop-removal/$name")).bufferedReader().use { it.readLines() }

    private fun protected(context: Context, root: File) =
        DesktopFileRemoval.runtimeFiles(root) + lines(context, "emulators-keep.txt.gzip")

    fun installedSize(context: Context): Long {
        val root = LinuxRuntime.rootDir(context)
        if (DesktopPack.info(root) != null) return DesktopPack.installedSize(root)
        return lines(context, "kde-remove.tsv.gzip").sumOf { line -> line.split('\t').getOrNull(1)?.toLongOrNull() ?: 0L }
    }

    fun installedMetaDir(context: Context): File? {
        val root = LinuxRuntime.rootDir(context)
        if (DesktopPack.info(root) == null) return null
        return DesktopPack.inside(root, DesktopPack.META)?.takeIf {
            java.nio.file.Files.isDirectory(it.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)
        }
    }

    fun installedPaths(context: Context): List<File> {
        val root = LinuxRuntime.rootDir(context)
        if (DesktopPack.info(root) != null) {
            if (!DesktopPack.installed(root)) return emptyList()
            val metaPrefix = "${DesktopPack.META}/"
            return DesktopPack.entries(root)
                .filter { it.kind == 'N' && it.type == 'F' }
                .mapNotNull { DesktopPack.inside(root, it.path) }
                .filter { file ->
                    val rel = file.toRelativeString(root)
                    rel != DesktopPack.META && !rel.startsWith(metaPrefix)
                }
                .distinctBy { it.path }
        }
        val keep = protected(context, root)
        return lines(context, "kde-remove.tsv.gzip")
            .map(DesktopFileRemoval.Entry::parse)
            .filter { it.kind == "F" && it.path !in keep }
            .mapNotNull { DesktopFileRemoval.safeFile(root, it.path) }
            .distinctBy { it.path }
    }

    fun cleanLegacy(context: Context, listener: LinuxRuntimeInstaller.ProgressListener? = null) {
        val root = LinuxRuntime.rootDir(context)
        if (FileUtils.readString(File(root, CLEANED))?.trim() == "1") return
        if (!File(root, CLEANING).exists() && !File(root, ".droiddeck-pkg-desktop").exists() && !File(root, "usr/bin/lxqt-session").exists()) return
        listener?.onProgress(context.getString(R.string.desktop_cleaning_legacy), -1)
        val keep = protected(context, root) + lines(context, "kde-keep.txt.gzip")
        val pending = File(root, CLEANING)
        FileUtils.writeString(pending, "1")
        check(FileUtils.readString(pending)?.trim() == "1") { "Could not reserve LXQt cleanup" }
        val result = GZIPInputStream(context.assets.open("desktop-removal/lxqt-r1.tsv.gzip")).bufferedReader().use { reader ->
            DesktopFileRemoval.remove(root, reader.lineSequence().map(DesktopFileRemoval.Entry::parse).asIterable(), keep)
        }
        FileUtils.writeString(File(root, CLEANED), "1")
        check(FileUtils.readString(File(root, CLEANED))?.trim() == "1") { "Could not finish LXQt cleanup" }
        File(root, ".droiddeck-pkg-desktop").delete()
        pending.delete()
        Log.i("DesktopRemoval", "LXQt: $result")
    }

    fun remove(context: Context, listener: LinuxRuntimeInstaller.ProgressListener): String? {
        val root = LinuxRuntime.rootDir(context)
        return if (DesktopPack.info(root) != null) removePack(context, root, listener) else removeLegacy(context, root, listener)
    }

    private fun removeLegacy(context: Context, root: File, listener: LinuxRuntimeInstaller.ProgressListener): String? = try {
        val pending = File(root, PENDING)
        val marker = File(root, ".droiddeck-pkg-${DesktopCatalog.DESKTOP_ID}")
        val installing = DesktopCatalog.interrupted(root).firstOrNull { it.id == DesktopCatalog.DESKTOP_ID }
        val version = FileUtils.readString(pending)?.trim() ?: installing?.version ?: FileUtils.readString(marker)?.trim()
        val versions = context.assets.open("desktop-removal/versions.txt").bufferedReader().use { it.readLines() }
        check(version in versions && (installing == null || installing.version in versions)) { context.getString(R.string.desktop_removal_unknown) }
        val entries = lines(context, "kde-remove.tsv.gzip").map(DesktopFileRemoval.Entry::parse)
        val keep = protected(context, root)
        val records = DesktopFileRemoval.desktopRecords(root)
        cleanLegacy(context, listener)
        FileUtils.writeString(pending, version!!)
        check(FileUtils.readString(pending)?.trim() == version) { "Could not reserve desktop removal" }
        if (marker.exists() && !marker.delete()) error("Could not clear desktop marker")
        val removing = context.getString(R.string.desktop_removing)
        val result = DesktopFileRemoval.remove(root, entries, keep) { listener.onProgress(removing, it) }
        DesktopFileRemoval.removeRecords(root, records)
        for ((asset, path) in SessionFiles.allDesktopAssets) {
            val target = DesktopFileRemoval.safeFile(root, path) ?: continue
            if (!isRegularFile(target)) continue
            if (matchesAsset(context, asset, target)) {
                if (!target.delete()) error("Could not remove $path")
            }
        }
        DesktopCatalog.discardDesktopInstall(context)
        if (!pending.delete()) error("Could not finish desktop removal")
        Log.i("DesktopRemoval", "KDE: $result")
        listener.onProgress(context.getString(R.string.desktop_removed), 100)
        null
    } catch (e: Exception) {
        Log.e("DesktopRemoval", "remove", e)
        e.message ?: context.getString(R.string.deskpkg_install_failed)
    }

    private fun removePack(context: Context, root: File, listener: LinuxRuntimeInstaller.ProgressListener): String? = try {
        val pending = File(root, PENDING)
        val marker = File(root, ".droiddeck-pkg-${DesktopCatalog.DESKTOP_ID}")
        FileUtils.writeString(pending, DesktopPack.info(root)!!.tag)
        check(pending.isFile) { "Could not reserve desktop removal" }
        if (marker.exists() && !marker.delete()) error("Could not clear desktop marker")
        val removing = context.getString(R.string.desktop_removing)
        for ((_, path) in SessionFiles.allDesktopAssets) {
            DesktopFileRemoval.safeFile(root, path)?.takeIf { isRegularFile(it) }?.delete()
        }
        for (path in DESKTOP_STATE) DesktopPack.inside(root, path)?.let(FileUtils::delete)
        val result = if (DesktopPack.installed(root)) DesktopPack.remove(root) { listener.onProgress(removing, it) } else null
        DesktopCatalog.discardDesktopInstall(context)
        if (!pending.delete()) error("Could not finish desktop removal")
        Log.i("DesktopRemoval", "pack: $result")
        listener.onProgress(context.getString(R.string.desktop_removed), 100)
        null
    } catch (e: Exception) {
        Log.e("DesktopRemoval", "remove", e)
        e.message ?: context.getString(R.string.deskpkg_install_failed)
    }

    private val DESKTOP_STATE = listOf("var/lib/PackageKit", "var/cache/swcatalog")

    // Legacy removals preserve local edits. Compare large Mesa libraries with bounded memory.
    private fun matchesAsset(context: Context, asset: String, target: File): Boolean {
        context.assets.open("linuxfs/$asset").use { source ->
            DataInputStream(target.inputStream()).use { file ->
                val expected = ByteArray(64 * 1024)
                val actual = ByteArray(expected.size)
                var remaining = target.length()
                while (true) {
                    val n = source.read(expected)
                    if (n == -1) return remaining == 0L
                    if (n > remaining) return false
                    file.readFully(actual, 0, n)
                    if (!expected.contentEquals(actual)) return false
                    remaining -= n
                }
            }
        }
    }

    private fun isRegularFile(file: File) = java.nio.file.Files.isRegularFile(file.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)
}
