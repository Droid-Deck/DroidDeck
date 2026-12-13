package com.droiddeck.launcher.stores.humble

import android.content.Context
import com.droiddeck.launcher.runtime.GuestCommand
import com.droiddeck.launcher.runtime.LinuxRuntime
import org.apache.commons.compress.archivers.zip.ZipFile
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.SeekableByteChannel
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Unpacks the installers Humble ships instead of archives: Inno Setup, NSIS and Windows Installer packages for Windows, and MojoSetup
 * bundles (a script or ELF stub with a zip appended) for Linux. The MojoSetup reading follows Heroic Games Launcher's
 * `humble_bundle/archives.ts` (GPL-3.0).
 */
internal object HumbleSetup {
    private const val INNOEXTRACT = "/usr/local/bin/droiddeck-innoextract"
    private const val SEVENZIP_DIR = "/usr/local/lib/droiddeck-msitools"
    private const val MSI_INSTALL = "/usr/local/bin/droiddeck-msi-install"
    private val PROGRAM_DIRS = setOf("Program Files", "Program Files (x86)")
    private const val SCAN_BYTES = 16L * 1024 * 1024
    private val INNO = "Inno Setup Setup Data".toByteArray()
    private val NSIS = byteArrayOf(0xEF.toByte(), 0xBE.toByte(), 0xAD.toByte(), 0xDE.toByte()) + "NullsoftInst".toByteArray()
    private const val MOJO_PREFIX = "data/"
    private val MOJO_SCRIPTS = setOf("scripts/mojosetup_mainline.lua", "scripts/mojosetup_mainline.luac")

    fun kind(file: File): String? {
        val head = ByteArray(4)
        RandomAccessFile(file, "r").use { if (it.read(head) < 4) return null }
        return when {
            head[0] == 'M'.code.toByte() && head[1] == 'Z'.code.toByte() -> when {
                contains(file, INNO) -> "inno"
                contains(file, NSIS) -> "nsis"
                else -> "pe"
            }
            head[0] == 0x7F.toByte() && head[1] == 'E'.code.toByte() && head[2] == 'L'.code.toByte() && head[3] == 'F'.code.toByte() -> "elf"
            head[0] == '#'.code.toByte() && head[1] == '!'.code.toByte() -> "script"
            head[0] == 0xD0.toByte() && head[1] == 0xCF.toByte() && head[2] == 0x11.toByte() && head[3] == 0xE0.toByte() -> "msi"
            else -> null
        }
    }

    private fun contains(file: File, needle: ByteArray): Boolean {
        val window = ByteArray(1 shl 20)
        var carry = 0
        var read = 0L
        file.inputStream().buffered().use { input ->
            while (read < SCAN_BYTES) {
                val n = input.read(window, carry, window.size - carry)
                if (n <= 0) return false
                read += n
                val end = carry + n
                outer@ for (i in 0..end - needle.size) {
                    for (j in needle.indices) if (window[i + j] != needle[j]) continue@outer
                    return true
                }
                carry = minOf(needle.size - 1, end)
                System.arraycopy(window, end - carry, window, 0, carry)
            }
        }
        return false
    }

    private fun binds(app: Context, vararg files: File): List<String>? {
        val inside = listOf(app.filesDir, app.cacheDir).map { it.absolutePath + "/" }
        val outside = files.map { it.absolutePath }.filter { path -> inside.none { path.startsWith(it) } }
        return outside.ifEmpty { null }
    }

    /** Extracts an Inno Setup installer's game files ("{app}") into [target]. */
    fun innoextract(app: Context, setup: File, target: File, cancelled: AtomicBoolean, log: (String) -> Unit): Boolean {
        if (!LinuxRuntime.isInstalled(app)) return false
        val out = File(target, ".humble-inno-" + java.util.UUID.randomUUID()).apply { mkdirs() }
        val code = GuestCommand.run(app, listOf(INNOEXTRACT, "--silent", "-d", out.absolutePath, setup.absolutePath),
            logName = "humble-innoextract", extraBinds = binds(app, setup.parentFile!!, target), cancelled = cancelled) { line ->
            if (!line.startsWith("proot ")) log("Humble innoextract: $line")
        }
        if (code != 0 || cancelled.get()) {
            out.deleteRecursively()
            if (code != 0) log("Humble: innoextract exited $code")
            return false
        }
        val appDir = File(out, "app").takeIf { it.isDirectory } ?: out
        hoist(appDir, target)
        out.deleteRecursively()
        return true
    }

    /** Extracts an NSIS installer with 7-Zip, which reads NSIS archives. */
    fun nsis(app: Context, setup: File, target: File, cancelled: AtomicBoolean, log: (String) -> Unit): Boolean {
        if (!LinuxRuntime.isInstalled(app)) return false
        val out = File(target, ".humble-nsis-" + java.util.UUID.randomUUID()).apply { mkdirs() }
        val argv = listOf("/usr/bin/env", "LD_LIBRARY_PATH=$SEVENZIP_DIR", "$SEVENZIP_DIR/7z", "x", "-y", "-bd", "-o" + out.absolutePath, setup.absolutePath)
        val code = GuestCommand.run(app, argv, logName = "humble-7z", extraBinds = binds(app, setup.parentFile!!, target), cancelled = cancelled) { line ->
            if (!line.startsWith("proot ") && line.isNotBlank()) log("Humble 7z: $line")
        }
        if (code != 0 || cancelled.get()) {
            out.deleteRecursively()
            if (code != 0) log("Humble: 7z exited $code")
            return false
        }
        File(out, "\$PLUGINSDIR").deleteRecursively()
        File(out, "\$TEMP").deleteRecursively()
        val inner = out.listFiles().orEmpty().toList()
        val single = inner.singleOrNull()?.takeIf { it.isDirectory && it.name.equals("\$INSTDIR", ignoreCase = true) }
        hoist(single ?: out, target)
        out.deleteRecursively()
        return true
    }

    /**
     * Installs a Windows Installer package with the runtime's MSI reader, which lays the files out as a `drive_c` tree, then
     * keeps the folder under Program Files that holds the game (the vendor folder when there is one).
     */
    fun msi(app: Context, msi: File, target: File, title: String, cancelled: AtomicBoolean, log: (String) -> Unit): Boolean {
        if (!LinuxRuntime.isInstalled(app)) return false
        val out = File(target, ".humble-msi-" + java.util.UUID.randomUUID()).apply { mkdirs() }
        try {
            val code = GuestCommand.run(app, listOf(MSI_INSTALL, msi.absolutePath, out.absolutePath), logName = "humble-msi",
                extraBinds = binds(app, msi.parentFile!!, target), cancelled = cancelled) { line ->
                if (!line.startsWith("proot ") && !line.startsWith("progress ") && line.isNotBlank()) log("Humble msi: $line")
            }
            if (code != 0 || cancelled.get()) {
                if (code != 0) log("Humble: the MSI reader exited $code")
                return false
            }
            val drive = File(out, "drive_c")
            val exe = com.droiddeck.launcher.stores.StoreExe.pick(drive, null, title).ifBlank { return false }
            var dir = File(drive, exe).parentFile ?: return false
            while (dir != drive && dir.parentFile != null && dir.parentFile != drive && dir.parentFile!!.name !in PROGRAM_DIRS) dir = dir.parentFile!!
            hoist(dir, target)
            return true
        } finally {
            out.deleteRecursively()
        }
    }

    private fun hoist(from: File, to: File) {
        val source = from.canonicalPath
        for (child in from.listFiles().orEmpty()) {
            val dest = File(to, child.name)
            val target = dest.canonicalPath
            if (target == source || source.startsWith(target + File.separator)) continue
            if (dest.exists()) dest.deleteRecursively()
            if (!child.renameTo(dest)) {
                child.copyRecursively(dest, overwrite = true)
                child.deleteRecursively()
            }
        }
    }

    /** Where the zip appended to a stub starts, from its end-of-central-directory record; null when there is none. */
    internal fun embeddedZipOffset(file: File): Long? {
        RandomAccessFile(file, "r").use { raf ->
            val length = raf.length()
            if (length < 22) return null
            val tail = minOf(length, 22L + 0xFFFF).toInt()
            val buf = ByteArray(tail)
            raf.seek(length - tail)
            raf.readFully(buf)
            for (i in tail - 22 downTo 0) {
                if (buf[i] != 0x50.toByte() || buf[i + 1] != 0x4B.toByte() || buf[i + 2] != 0x05.toByte() || buf[i + 3] != 0x06.toByte()) continue
                val bb = ByteBuffer.wrap(buf, i, 22).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                val cdSize = bb.getInt(i + 12).toLong() and 0xFFFFFFFFL
                val cdOffset = bb.getInt(i + 16).toLong() and 0xFFFFFFFFL
                val comment = bb.getShort(i + 20).toInt() and 0xFFFF
                val eocd = length - tail + i
                if (eocd + 22 + comment != length) continue
                zip64Offset(raf, eocd)?.let { return it }
                if (cdSize == 0xFFFFFFFFL || cdOffset == 0xFFFFFFFFL) continue
                val start = eocd - cdSize - cdOffset
                if (cdSize == 0L || start < 0 || !centralDirectoryAt(raf, eocd - cdSize)) continue
                return start
            }
        }
        return null
    }

    private fun centralDirectoryAt(raf: RandomAccessFile, at: Long): Boolean {
        if (at < 0) return false
        val sig = ByteArray(4)
        raf.seek(at)
        if (raf.read(sig) < 4) return false
        return sig[0] == 0x50.toByte() && sig[1] == 0x4B.toByte() && sig[2] == 0x01.toByte() && sig[3] == 0x02.toByte()
    }

    private fun zip64Offset(raf: RandomAccessFile, eocd: Long): Long? {
        if (eocd < 20) return null
        val loc = ByteArray(20)
        raf.seek(eocd - 20)
        raf.readFully(loc)
        val lb = ByteBuffer.wrap(loc).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        if (lb.getInt(0) != 0x07064b50) return null
        val recordAt = eocd - 20 - 56
        if (recordAt < 0) return null
        val rec = ByteArray(56)
        raf.seek(recordAt)
        raf.readFully(rec)
        val rb = ByteBuffer.wrap(rec).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        if (rb.getInt(0) != 0x06064b50) return null
        val start = recordAt - rb.getLong(40) - rb.getLong(48)
        return start.takeIf { it >= 0 }
    }

    /** A view of [channel] from [offset] on, so a zip appended to a stub reads as a zip of its own. */
    private class Slice(private val channel: FileChannel, private val offset: Long) : SeekableByteChannel {
        private var position = 0L
        override fun read(dst: ByteBuffer): Int {
            val n = channel.read(dst, offset + position)
            if (n > 0) position += n
            return n
        }
        override fun write(src: ByteBuffer): Int = throw java.nio.channels.NonWritableChannelException()
        override fun position(): Long = position
        override fun position(newPosition: Long): SeekableByteChannel = apply { position = newPosition }
        override fun size(): Long = channel.size() - offset
        override fun truncate(size: Long): SeekableByteChannel = throw java.nio.channels.NonWritableChannelException()
        override fun isOpen(): Boolean = channel.isOpen
        override fun close() = channel.close()
    }

    /** A link target that is relative and, resolved from the link's folder, stays inside [root]. */
    internal fun linkStaysInside(link: File, target: String, root: File): Boolean {
        if (target.isEmpty() || target.startsWith("/")) return false
        val resolved = java.nio.file.Paths.get(link.parentFile!!.absolutePath).resolve(target).normalize()
        return resolved.startsWith(java.nio.file.Paths.get(root.absolutePath).normalize())
    }

    /** Extracts a MojoSetup bundle's `data/` files into [target]; false when [file] is not one. */
    fun mojo(file: File, target: File, cancelled: AtomicBoolean, progress: (Long, Long) -> Unit): Boolean {
        val offset = embeddedZipOffset(file) ?: return false
        val channel = FileChannel.open(file.toPath())
        ZipFile.builder().setSeekableByteChannel(Slice(channel, offset)).get().use { zip ->
            val entries = zip.entries.toList()
            if (entries.none { it.name in MOJO_SCRIPTS }) return false
            val root = target.canonicalPath
            val data = entries.filter { it.name.startsWith(MOJO_PREFIX) && it.name.length > MOJO_PREFIX.length }
            val total = data.sumOf { it.size.coerceAtLeast(0) }
            var done = 0L
            val buffer = ByteArray(128 * 1024)
            for (entry in data) {
                if (cancelled.get()) return true
                val dest = File(target, entry.name.removePrefix(MOJO_PREFIX))
                if (!dest.canonicalPath.startsWith(root + File.separator)) continue
                if (entry.isDirectory) { dest.mkdirs(); continue }
                dest.parentFile?.mkdirs()
                if (entry.isUnixSymlink) {
                    val link = zip.getUnixSymlink(entry)
                    if (!linkStaysInside(dest, link, target)) continue
                    dest.delete()
                    runCatching { java.nio.file.Files.createSymbolicLink(dest.toPath(), java.nio.file.Paths.get(link)) }
                    continue
                }
                zip.getInputStream(entry).use { input ->
                    FileOutputStream(dest).use { out ->
                        while (true) {
                            if (cancelled.get()) return true
                            val n = input.read(buffer)
                            if (n < 0) break
                            out.write(buffer, 0, n)
                            done += n
                            progress(done, total)
                        }
                    }
                }
                if (entry.unixMode and 0b001_001_001 != 0) dest.setExecutable(true, false)
            }
        }
        return true
    }
}
