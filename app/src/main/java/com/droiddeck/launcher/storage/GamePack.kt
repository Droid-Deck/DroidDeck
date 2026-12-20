package com.droiddeck.launcher.storage

import com.droiddeck.launcher.core.ArchivePaths
import com.github.luben.zstd.ZstdInputStream
import com.github.luben.zstd.ZstdOutputStream
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Paths
import java.nio.file.StandardCopyOption

/**
 * Packs an installed game's files into one zstd tar inside its own folder, and back. Folders and launch executables stay
 * in place: Steam refuses a launch whose executable is missing and marks the game as needing repair. DroidDeck's compat
 * tools run droiddeck-unpack-game before a packed game starts, which follows the same rules as [unpack].
 */
object GamePack {
    const val ARCHIVE = ".droiddeck-packed.tar.zst"
    const val INFO = ".droiddeck-packed.json"
    private const val PART = ".droiddeck-packed.part"
    private const val UNPACKING = ".droiddeck-unpack.tmp"
    private const val LEVEL = 9
    private val OWN = setOf(ARCHIVE, INFO, PART)
    private val LAUNCHERS = setOf("exe", "bat", "cmd", "sh", "x86", "x86_64")
    private val BUILD = Regex("^\\s*\"buildid\"\\s*\"(\\d+)\"", RegexOption.MULTILINE)
    private val ELF = byteArrayOf(0x7f, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte())

    class NoSpace(val needed: Long) : IOException("needs $needed bytes free")

    private class Item(val file: File, val rel: String, val link: String?, val size: Long, val executable: Boolean, val mtime: Long)

    fun packed(dir: File): Boolean = File(dir, ARCHIVE).isFile

    /** The build Steam has installed, read from the library manifest beside steamapps/common. */
    fun build(gameDir: File, appId: Int): String? = runCatching {
        BUILD.find(File(gameDir.parentFile?.parentFile, "appmanifest_$appId.acf").readText())?.groupValues?.get(1)
    }.getOrNull()

    internal fun stays(file: File): Boolean {
        if (file.name.substringAfterLast('.', "").lowercase() in LAUNCHERS) return true
        val head = ByteArray(4)
        val n = runCatching { FileInputStream(file).use { readFully(it, head) } }.getOrDefault(0)
        return n == 4 && head.contentEquals(ELF)
    }

    private fun readFully(input: InputStream, buf: ByteArray): Int {
        var n = 0
        while (n < buf.size) {
            val r = input.read(buf, n, buf.size - n)
            if (r < 0) break
            n += r
        }
        return n
    }

    private fun walk(dir: File): List<Item> {
        val out = ArrayList<Item>()
        fun visit(d: File, prefix: String) {
            val names = d.list() ?: throw IOException("cannot list $d")
            for (name in names.sorted()) {
                if (prefix.isEmpty() && name in OWN || name == UNPACKING) continue
                val f = File(d, name)
                val path = f.toPath()
                val rel = prefix + name
                when {
                    Files.isSymbolicLink(path) -> out += Item(f, rel, Files.readSymbolicLink(path).toString(), 0, false, 0)
                    Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) -> visit(f, "$rel/")
                    Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && !stays(f) ->
                        out += Item(f, rel, null, f.length(), f.canExecute(), f.lastModified())
                }
            }
        }
        visit(dir, "")
        return out
    }

    /**
     * Packs [dir]; returns how many bytes of files moved into the archive. [commit] runs the step that puts the archive in
     * place and deletes the packed files, and returns false to drop the archive instead.
     */
    fun pack(
        dir: File, build: String?, cancelled: () -> Boolean = { false }, commit: (() -> Unit) -> Boolean = { it(); true },
        onProgress: (Int) -> Unit = {},
    ): Long {
        if (packed(dir)) return 0
        val items = walk(dir)
        if (items.isEmpty()) return 0
        val total = items.sumOf { it.size }
        val part = File(dir, PART)
        var done = 0L
        var shown = -1
        val buf = ByteArray(1 shl 16)
        var moved = false
        try {
            val zstd = ZstdOutputStream(BufferedOutputStream(FileOutputStream(part), 1 shl 16), LEVEL)
            runCatching { zstd.setWorkers(Runtime.getRuntime().availableProcessors().coerceIn(1, 8)) }
            TarArchiveOutputStream(zstd).use { tar ->
                tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
                tar.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX)
                for (item in items) {
                    if (cancelled()) throw InterruptedIOException("cancelled")
                    val entry = if (item.link != null) {
                        TarArchiveEntry(item.rel, TarConstants.LF_SYMLINK).apply { linkName = item.link }
                    } else {
                        TarArchiveEntry(item.rel).apply {
                            size = item.size
                            mode = if (item.executable) 0x81ed else 0x81a4
                            setModTime(item.mtime)
                        }
                    }
                    tar.putArchiveEntry(entry)
                    if (item.link == null) FileInputStream(item.file).use { input ->
                        var left = item.size
                        while (left > 0) {
                            val r = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                            if (r < 0) throw EOFException("${item.rel} shrank while it was packed")
                            tar.write(buf, 0, r)
                            left -= r
                            done += r
                            val pct = if (total > 0) (done * 100 / total).toInt() else 100
                            if (pct != shown) { shown = pct; onProgress(pct) }
                        }
                    }
                    tar.closeArchiveEntry()
                }
            }
            FileOutputStream(part, true).use { it.fd.sync() }
            check(listed(part) == items.associate { it.rel to it.size }) { "the archive does not match the game's files" }
            FileOutputStream(File(dir, INFO)).use { out ->
                out.write(JSONObject().put("build", build ?: "").put("bytes", total).put("files", items.size).toString().toByteArray())
                out.fd.sync()
            }
            val committed = commit {
                Files.move(part.toPath(), File(dir, ARCHIVE).toPath(), StandardCopyOption.ATOMIC_MOVE)
                moved = true
                for (item in items) item.file.delete()
            }
            if (!committed) throw InterruptedIOException("cancelled")
        } catch (e: Throwable) {
            if (!moved) {
                part.delete()
                File(dir, INFO).delete()
            }
            throw e
        }
        return total
    }

    private fun listed(archive: File): Map<String, Long> {
        val out = HashMap<String, Long>()
        val buf = ByteArray(1 shl 16)
        TarArchiveInputStream(ZstdInputStream(BufferedInputStream(FileInputStream(archive), 1 shl 16))).use { tar ->
            while (true) {
                val e = tar.nextEntry ?: break
                var n = 0L
                while (true) { val r = tar.read(buf); if (r < 0) break; n += r }
                out[e.name] = if (e.isSymbolicLink) 0 else n
            }
        }
        return out
    }

    /**
     * Restores [dir]. Files that exist are kept when Steam changed the build since the pack (an update wrote them),
     * and replaced otherwise (left from an unpack that was cut short).
     */
    fun unpack(dir: File, build: String?, cancelled: () -> Boolean = { false }, onProgress: (Int) -> Unit = {}): Boolean {
        val archive = File(dir, ARCHIVE)
        if (!archive.isFile) return false
        val info = runCatching { JSONObject(File(dir, INFO).readText()) }.getOrNull()
        val packedBuild = info?.optString("build").orEmpty()
        val overwrite = packedBuild.isNotEmpty() && packedBuild == build
        val total = info?.optLong("bytes") ?: 0L
        if (total > 0 && dir.usableSpace in 0 until total) throw NoSpace(total)
        var done = 0L
        var shown = -1
        val buf = ByteArray(1 shl 16)
        TarArchiveInputStream(ZstdInputStream(BufferedInputStream(FileInputStream(archive), 1 shl 16))).use { tar ->
            while (true) {
                val e = tar.nextEntry ?: break
                if (cancelled()) throw InterruptedIOException("cancelled")
                val target = ArchivePaths.inside(dir, e.name) ?: continue
                if (e.isDirectory) { target.mkdirs(); continue }
                val path = target.toPath()
                if (!overwrite && (Files.exists(path, LinkOption.NOFOLLOW_LINKS))) continue
                target.parentFile?.mkdirs()
                if (e.isSymbolicLink) {
                    Files.deleteIfExists(path)
                    Files.createSymbolicLink(path, Paths.get(e.linkName))
                    continue
                }
                if (!e.isFile) continue
                val tmp = File(target.parentFile, UNPACKING)
                FileOutputStream(tmp).use { out -> copy(tar, out, buf) { r -> done += r } }
                tmp.setLastModified(e.modTime.time)
                if (e.mode and 0x49 != 0) tmp.setExecutable(true, false)
                Files.move(tmp.toPath(), path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                val pct = if (total > 0) (done * 100 / total).toInt().coerceAtMost(100) else 0
                if (pct != shown) { shown = pct; onProgress(pct) }
            }
        }
        archive.delete()
        File(dir, INFO).delete()
        return true
    }

    private inline fun copy(input: InputStream, out: OutputStream, buf: ByteArray, counted: (Int) -> Unit) {
        while (true) {
            val r = input.read(buf)
            if (r < 0) break
            out.write(buf, 0, r)
            counted(r)
        }
    }
}
