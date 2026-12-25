package com.droiddeck.launcher.runtime

import android.content.Context
import android.os.Looper
import android.util.Log
import com.droiddeck.launcher.R
import com.droiddeck.launcher.core.AddonPack
import com.droiddeck.launcher.core.FileUtils
import com.droiddeck.launcher.session.SessionFiles
import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.util.zip.GZIPInputStream

internal object DesktopRemoval {
    const val PENDING = ".droiddeck-desktop-removing"
    private const val CLEANING = ".droiddeck-lxqt-cleaning-v1"
    private const val CLEANED = ".droiddeck-lxqt-cleaned-v1"

    private fun openInventory(context: Context, name: String): InputStream {
        val packed = AddonPack.DESKTOP_REMOVAL.takeIf { it.installed(context) }?.file(context, name)
        if (packed != null && packed.isFile) return packed.inputStream()
        return context.assets.open("desktop-removal/$name")
    }

    private fun hasInventory(context: Context): Boolean {
        if (AddonPack.DESKTOP_REMOVAL.installed(context)) return true
        return runCatching { context.assets.open("desktop-removal/versions.txt").close(); true }.getOrDefault(false)
    }

    private fun ensureInventory(context: Context) {
        if (!hasInventory(context)) AddonPack.DESKTOP_REMOVAL.await(context)
    }

    private fun lines(context: Context, name: String) =
        GZIPInputStream(openInventory(context, name)).bufferedReader().use { it.readLines() }

    private fun protected(context: Context, root: File) =
        DesktopFileRemoval.runtimeFiles(root) + lines(context, "emulators-keep.txt.gzip")

    fun installedSize(context: Context): Long {
        val root = LinuxRuntime.rootDir(context)
        if (DesktopPack.info(root) != null) return DesktopPack.installedSize(root)
        if (!hasInventory(context)) {
            if (Looper.myLooper() != Looper.getMainLooper()) {
                ensureInventory(context)
            } else {
                AddonPack.DESKTOP_REMOVAL.ensure(context)
            }
            if (!hasInventory(context)) return 0L
        }
        return lines(context, "kde-remove.tsv.gzip").sumOf { line -> line.split('\t').getOrNull(1)?.toLongOrNull() ?: 0L }
    }

    fun cleanLegacy(context: Context, listener: LinuxRuntimeInstaller.ProgressListener? = null) {
        val root = LinuxRuntime.rootDir(context)
        if (FileUtils.readString(File(root, CLEANED))?.trim() == "1") return
        if (!File(root, CLEANING).exists() && !File(root, ".droiddeck-pkg-desktop").exists() && !File(root, "usr/bin/lxqt-session").exists()) return
        listener?.onProgress(context.getString(R.string.desktop_cleaning_legacy), -1)
        ensureInventory(context)
        val keep = protected(context, root) + lines(context, "kde-keep.txt.gzip")
        val pending = File(root, CLEANING)
        FileUtils.writeString(pending, "1")
        check(FileUtils.readString(pending)?.trim() == "1") { "Could not reserve LXQt cleanup" }
        val result = GZIPInputStream(openInventory(context, "lxqt-r1.tsv.gzip")).bufferedReader().use { reader ->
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
        ensureInventory(context)
        val needMaliComparison = SessionFiles.maliXwaylandFiles.any { (asset, path) ->
            val target = DesktopFileRemoval.safeFile(root, path) ?: return@any false
            isRegularFile(target) && openLinuxAsset(context, asset)?.use { false } ?: true
        }
        if (needMaliComparison && !AddonPack.MALI_XWAYLAND.installed(context)) {
            check(AddonPack.MALI_XWAYLAND.available && AddonPack.MALI_XWAYLAND.await(context)) {
                "Could not download Mali comparison files"
            }
        }
        val pending = File(root, PENDING)
        val marker = File(root, ".droiddeck-pkg-${DesktopCatalog.DESKTOP_ID}")
        val installing = DesktopCatalog.interrupted(root).firstOrNull { it.id == DesktopCatalog.DESKTOP_ID }
        val version = FileUtils.readString(pending)?.trim() ?: installing?.version ?: FileUtils.readString(marker)?.trim()
        val versions = openInventory(context, "versions.txt").bufferedReader().use { it.readLines() }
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

    private fun openLinuxAsset(context: Context, asset: String): InputStream? {
        val mali = AddonPack.MALI_XWAYLAND.takeIf { it.installed(context) }?.file(context, "linuxfs/$asset")
        if (mali != null && mali.isFile) return mali.inputStream()
        return runCatching { context.assets.open("linuxfs/$asset") }.getOrNull()
    }

    // Legacy removals preserve local edits. Compare large Mesa libraries with bounded memory.
    private fun matchesAsset(context: Context, asset: String, target: File): Boolean {
        val sourceStream = openLinuxAsset(context, asset) ?: return false
        sourceStream.use { source ->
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
