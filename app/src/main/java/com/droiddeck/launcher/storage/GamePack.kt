package com.droiddeck.launcher.storage

import com.droiddeck.launcher.core.ArchivePaths
import com.github.luben.zstd.ZstdInputStream
import com.github.luben.zstd.ZstdOutputStream
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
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
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission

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
    private const val PART_PREFIX = ".droiddeck-unpack-"
    private const val LEVEL = 9
    private val OWN = setOf(ARCHIVE, INFO, PART)
    private val LAUNCHERS = setOf("exe", "bat", "cmd", "sh", "x86", "x86_64")
    private val BUILD = Regex("^\\s*\"buildid\"\\s*\"(\\d+)\"", RegexOption.MULTILINE)
    private val ELF = byteArrayOf(0x7f, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte())
    private const val EM_AARCH64 = 183
    private val MACH_O = listOf(0xfeedface, 0xfeedfacf, 0xcefaedfe, 0xcffaedfe, 0xcafebabe).map { m ->
        ByteArray(4) { i -> (m shr (24 - 8 * i)).toByte() }
    }

    class NoSpace(val needed: Long) : IOException("needs $needed bytes free")

    /** The game ships an ARM64 Linux build, which Steam starts without a compat tool to unpack it. */
    class NativeArm : IOException("the game has an ARM64 build")

    private enum class Kind { PACK, STAY, NATIVE_ARM }

    private class Item(val file: File, val rel: String, val size: Long, val mode: Int, val mtime: Long) {
        fun unchanged() = file.length() == size && file.lastModified() == mtime && modeOf(file) == mode
    }

    fun packed(dir: File): Boolean = File(dir, ARCHIVE).isFile

    /** The build Steam has installed, read from the library manifest beside steamapps/common. */
    fun build(gameDir: File, appId: Int): String? = runCatching {
        BUILD.find(File(gameDir.parentFile?.parentFile, "appmanifest_$appId.acf").readText())?.groupValues?.get(1)
    }.getOrNull()

    internal fun stays(file: File): Boolean = kind(file) != Kind.PACK

    // Anything Steam or a launch script may start stays: Windows launchers, scripts, ELF and Mach-O programs.
    private fun kind(file: File): Kind {
        if (file.name.substringAfterLast('.', "").lowercase() in LAUNCHERS) return Kind.STAY
        val head = ByteArray(20)
        val n = runCatching { FileInputStream(file).use { readFully(it, head) } }.getOrDefault(0)
        if (n >= 2 && head[0] == '#'.code.toByte() && head[1] == '!'.code.toByte()) return Kind.STAY
        if (n < 4) return Kind.PACK
        val magic = head.copyOf(4)
        if (magic.contentEquals(ELF)) {
            val little = head[5].toInt() == 1
            val lo = head[if (little) 18 else 19].toInt() and 0xff
            val hi = head[if (little) 19 else 18].toInt() and 0xff
            return if (n >= 20 && (lo or (hi shl 8)) == EM_AARCH64) Kind.NATIVE_ARM else Kind.STAY
        }
        return if (MACH_O.any { magic.contentEquals(it) }) Kind.STAY else Kind.PACK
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
        val linked = ArrayList<java.nio.file.Path>()
        var nativeArm = false
        fun visit(d: File, prefix: String) {
            val names = d.list() ?: throw IOException("cannot list $d")
            for (name in names.sorted()) {
                if (prefix.isEmpty() && (name in OWN || name == UNPACKING)) continue
                val f = File(d, name)
                val path = f.toPath()
                val rel = prefix + name
                // Links and what they point at stay: one may name the launch executable, which Steam checks before the
                // unpack runs.
                when {
                    Files.isSymbolicLink(path) -> runCatching { linked.add(path.toRealPath()) }
                    Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) -> visit(f, "$rel/")
                    Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) -> when (kind(f)) {
                        Kind.PACK -> out += Item(f, rel, f.length(), modeOf(f), f.lastModified())
                        Kind.NATIVE_ARM -> nativeArm = true
                        Kind.STAY -> Unit
                    }
                }
            }
        }
        visit(dir, "")
        if (nativeArm) throw NativeArm()
        if (linked.isEmpty()) return out
        val root = dir.toPath().toRealPath()
        return out.filter { item -> root.resolve(item.rel).normalize().let { p -> linked.none { p.startsWith(it) } } }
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
                    tar.putArchiveEntry(TarArchiveEntry(item.rel).apply {
                        size = item.size
                        mode = 0x8000 or item.mode
                        setModTime(item.mtime)
                    })
                    FileInputStream(item.file).use { input ->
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
                items.firstOrNull { !it.unchanged() }?.let { throw IOException("${it.rel} changed while it was packed") }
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
                out[e.name] = n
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
                if (!e.isFile) continue
                target.parentFile?.mkdirs()
                // Created exclusively, so no file of the game's own is ever opened as the staging file.
                val tmp = Files.createTempFile(target.parentFile!!.toPath(), PART_PREFIX, null).toFile()
                try {
                    FileOutputStream(tmp).use { out -> copy(tar, out, buf) { r -> done += r } }
                    tmp.setLastModified(e.modTime.time)
                    restoreMode(tmp, e.mode)
                    Files.move(tmp.toPath(), path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                } finally {
                    tmp.delete()
                }
                val pct = if (total > 0) (done * 100 / total).toInt().coerceAtMost(100) else 0
                if (pct != shown) { shown = pct; onProgress(pct) }
            }
        }
        if (!archive.delete() && archive.exists()) throw IOException("cannot remove $archive")
        File(dir, INFO).delete()
        return true
    }

    private fun modeOf(file: File): Int = runCatching {
        Files.getPosixFilePermissions(file.toPath()).sumOf { 0x100 shr it.ordinal }
    }.getOrElse { if (file.canExecute()) 0x1ed else 0x1a4 }

    /**
     * The mode the file was packed with, always readable and writable by its owner. A volume without POSIX modes, such
     * as an SD card, only gets the exec bit.
     */
    private fun restoreMode(file: File, mode: Int) {
        val perms = PosixFilePermission.entries.filterIndexed { i, _ -> (mode or 0x180) and (0x100 shr i) != 0 }.toSet()
        if (runCatching { Files.setPosixFilePermissions(file.toPath(), perms) }.isFailure && mode and 0x49 != 0) {
            file.setExecutable(true, false)
        }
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
