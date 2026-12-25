package com.droiddeck.launcher.files

import android.content.Context
import com.droiddeck.launcher.core.ArchivePaths
import com.droiddeck.launcher.runtime.GuestCommand
import com.droiddeck.launcher.runtime.LinuxRuntime
import net.lingala.zip4j.exception.ZipException
import net.lingala.zip4j.io.outputstream.ZipOutputStream
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.AesKeyStrength
import net.lingala.zip4j.model.enums.CompressionLevel
import net.lingala.zip4j.model.enums.CompressionMethod
import net.lingala.zip4j.model.enums.EncryptionMethod
import org.apache.commons.compress.MemoryLimitException
import org.apache.commons.compress.PasswordRequiredException
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.sevenz.SevenZMethod
import org.apache.commons.compress.archivers.sevenz.SevenZMethodConfiguration
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipFile
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import org.apache.commons.compress.utils.MultiReadOnlySeekableByteChannel
import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.XZOutputStream
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Paths
import java.nio.file.attribute.PosixFilePermission
import java.util.Date
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.CRC32
import java.util.zip.CheckedInputStream

internal enum class ArchiveFormat(val suffixes: List<String>) {
    TAR_GZ(listOf("tar.gz", "tgz")),
    TAR_BZ2(listOf("tar.bz2", "tbz2", "tbz")),
    TAR_XZ(listOf("tar.xz", "txz")),
    TAR_ZST(listOf("tar.zst", "tzst")),
    TAR(listOf("tar")),
    ZIP(listOf("zip", "cbz", "jar", "zipx", "ddcompanion")),
    SEVEN_ZIP(listOf("7z", "cb7")),
    RAR(listOf("rar", "cbr")),
    GZ(listOf("gz")),
    BZ2(listOf("bz2")),
    XZ(listOf("xz")),
    ZST(listOf("zst")),
    LIBARCHIVE(listOf("cab", "lha", "lzh", "cpio", "xar"));

    /** Read by the Linux system's libarchive, so it needs that system installed. */
    val guest: Boolean get() = this == RAR || this == LIBARCHIVE

    companion object {
        private val FIRST_PART = Regex("[.]0*1$")
        private val RAR_PART = Regex("[.]part[0-9]+[.]rar$", RegexOption.IGNORE_CASE)

        fun of(name: String): ArchiveFormat? {
            val base = name.lowercase().replace(FIRST_PART, "")
            return entries.firstOrNull { format -> format.suffixes.any { base.length > it.length + 1 && base.endsWith(".$it") } }
        }

        /** What a folder made from this archive is called. */
        fun baseName(name: String): String {
            val plain = name.replace(FIRST_PART, "").replace(RAR_PART, ".rar")
            val suffix = entries.flatMap { it.suffixes }.filter { plain.lowercase().endsWith(".$it") }.maxByOrNull { it.length } ?: return plain
            return plain.dropLast(suffix.length + 1).ifBlank { plain }
        }
    }
}

internal data class ArchiveItem(
    val path: String,
    val isDirectory: Boolean,
    val size: Long,
    val modified: Long,
    val encrypted: Boolean = false,
    val link: String? = null,
    /** Who may run it, as the three execute bits of a Unix mode. */
    val execute: Int = 0,
    /** The earlier entry this one is a second name of. */
    val twin: String? = null,
)

internal class ArchiveException(val reason: Reason, detail: String? = null, cause: Throwable? = null) : IOException(detail ?: reason.name, cause) {
    enum class Reason { PASSWORD_NEEDED, WRONG_PASSWORD, NEEDS_LINUX, UNSUPPORTED, DAMAGED }
}

/** What reading or writing an archive asks of the task running it. */
internal interface ArchiveHost {
    val cancelled: Boolean get() = false
    /** What has to stay free while an archive comes out. */
    val spare: Long get() = 0
    /** Waits while paused, and throws [CancellationException] once cancelled. */
    fun checkpoint()
    fun onItem(name: String)
    fun onBytes(count: Long)
    /** The file to write, or null to leave the entry out. [size] is -1 for a folder. */
    fun place(target: File, size: Long, modified: Long): File?
    /** Whether [target] may take the place of what has its name: the person said so, or this task wrote that itself. */
    fun mayReplace(target: File): Boolean = false
    /** [file] is there now, and was to become [asked]. */
    fun made(file: File, asked: File, replaced: Boolean) = Unit
    fun skipped(path: String, why: FileFault)
}

internal data class Placed(val file: File, val replaced: Boolean, val mark: FileMark)

/** Gives the finished [part] its name. What came there without being asked about stays, and [part] gets another name. With [was], only if it still is that. */
internal fun ArchiveHost.commit(part: File, target: File, was: FileMark? = null): Placed = FileNames.naming {
    if (was != null && !was.holds(part)) throw FileFaultException(FileFault.CHANGED, part.path)
    val over = mayReplace(target)
    // Taken while nothing else knows the file, so nothing else can have changed it.
    val mark = FileMark.of(part) ?: throw FileFaultException(FileFault.MISSING, part.path)
    val placed = FileNames.put(part, target, over)
    made(placed, target, over)
    Placed(placed, over, mark)
}

internal enum class PackFormat(val suffix: String, val passwords: Boolean) {
    ZIP("zip", true), SEVEN_ZIP("7z", true), TAR_GZ("tar.gz", false), TAR_ZST("tar.zst", false), TAR_XZ("tar.xz", false)
}

internal enum class PackLevel { STORE, FAST, NORMAL, BEST }

/**
 * Where what comes out of one archive goes. A file that already has a folder's name is asked about once, and everything
 * inside that folder follows the answer.
 */
internal class UnpackPlaces(private val dest: File, private val host: ArchiveHost) {
    private val folders = HashMap<String, File?>()
    /** The file each entry became, for the entries that are only another name of it. */
    val written = HashMap<String, File>()

    /** [folder], or the one that stands in for it, made if it is not there. Null when it is left out. */
    fun folder(folder: File): File? {
        if (folder == dest) return dest
        if (folder.path in folders) return folders[folder.path]
        val wanted = file(folder)
        val place = if (wanted == null || wanted.isDirectory || !FileNames.exists(wanted)) wanted else host.place(wanted, -1, 0)
        if (place != null && !place.isDirectory) {
            if (!place.mkdirs()) throw IOException("Could not create ${place.path}")
            host.made(place, place, replaced = false)
        }
        folders[folder.path] = place
        return place
    }

    fun file(target: File): File? {
        val above = folder(target.parentFile ?: return null) ?: return null
        val place = File(above, target.name)
        if (place == target || ArchivePaths.inside(dest, place.path.removePrefix(dest.path)) != null) return place
        host.skipped(target.path, FileFault.OUTSIDE)
        return null
    }
}

internal object Archives {
    private const val BUFFER = 256 * 1024
    private val LISTED = Regex("^(\\S)\\S*\\s+\\d+\\s+\\S+\\s+\\S+\\s+(\\d+)\\s+\\S+\\s+\\S+\\s+\\S+\\s(.*)$")
    private val PATTERN_CHARS = Regex("[\\\\*?\\[]")

    /** A tar or a bare compressed file has to be unpacked from end to end just to be listed. */
    fun listsCheaply(archive: File): Boolean = runCatching { formatOf(archive) }.getOrNull().let { it == ArchiveFormat.ZIP || it == ArchiveFormat.SEVEN_ZIP }

    fun list(context: Context, archive: File, password: String?): List<ArchiveItem> {
        val format = formatOf(archive)
        if (format.guest) return guestList(context, archive)
        return guarded(password) {
            try {
                open(archive, format, password).use { it.items() }
            } catch (e: MemoryLimitException) {
                guestList(context, archive)
            }
        }
    }

    /**
     * Unpacks [archive] into [dest]. [pick] keeps only those entries and what is under them, and [base] is the folder
     * inside the archive the new paths start from.
     */
    fun extract(context: Context, archive: File, dest: File, password: String?, pick: Set<String>?, base: String, host: ArchiveHost) {
        val format = formatOf(archive)
        if (format.guest) return guestExtract(context, archive, dest, pick, base, host)
        var wrote = false
        guarded(password) {
            try {
                val places = UnpackPlaces(dest, host)
                open(archive, format, password).use { reader ->
                    reader.each { item, content ->
                        host.checkpoint()
                        if (picked(item.path, pick) && extractOne(item, content, dest, base, host, places)) wrote = true
                    }
                }
            } catch (e: IOException) {
                // Commons Compress lacks some 7-Zip coders and large dictionaries that libarchive has; libarchive has no passwords.
                val retry = format == ArchiveFormat.SEVEN_ZIP && password == null && !wrote && e !is PasswordRequiredException && e !is ArchiveException
                if (!retry || !LinuxRuntime.isInstalled(context)) throw e
                guestExtract(context, archive, dest, pick, base, host)
            }
        }
    }

    private fun extractOne(item: ArchiveItem, content: () -> InputStream, dest: File, base: String, host: ArchiveHost, places: UnpackPlaces): Boolean {
        val relative = item.path.removePrefix(base).trimStart('/')
        if (relative.isEmpty()) return false
        val asked = ArchivePaths.inside(dest, relative)
        if (asked == null) {
            host.skipped(item.path, FileFault.OUTSIDE)
            return false
        }
        if (item.isDirectory) {
            places.folder(asked)
            return false
        }
        host.onItem(asked.name)
        val wanted = places.file(asked) ?: return false
        if (item.link != null) {
            makeLink(item.path, item.link, wanted, dest, host)
            return false
        }
        val twin = item.twin?.let { places.written[it] }
        if (item.twin != null && twin == null) {
            host.skipped(item.path, FileFault.LINKS)
            return false
        }
        val target = host.place(wanted, twin?.length() ?: item.size.coerceAtLeast(0), item.modified) ?: return false
        val place = (if (twin != null) FileInputStream(twin) else content()).use { input -> write(input, target, host, item.modified, item.execute) }
        places.written[item.path] = place
        return true
    }

    private fun allowRunning(file: File, execute: Int) {
        try {
            val allowed = HashSet(Files.getPosixFilePermissions(file.toPath()))
            if (execute and 0b001_000_000 != 0) allowed += PosixFilePermission.OWNER_EXECUTE
            if (execute and 0b000_001_000 != 0) allowed += PosixFilePermission.GROUP_EXECUTE
            if (execute and 0b000_000_001 != 0) allowed += PosixFilePermission.OTHERS_EXECUTE
            Files.setPosixFilePermissions(file.toPath(), allowed)
        } catch (_: Exception) {
            // Shared storage has one fixed mode for everything.
        }
    }

    private fun makeLink(path: String, to: String, target: File, dest: File, host: ArchiveHost) {
        val root = dest.canonicalPath
        val end = File(target.parentFile, to).canonicalPath
        when {
            to.startsWith("/") || (end != root && !end.startsWith(root + File.separator)) -> host.skipped(path, FileFault.OUTSIDE)
            FileNames.exists(target) -> if (!FileOps.isSymlink(target) || !host.mayReplace(target)) host.skipped(path, FileFault.EXISTS) else {
                val part = File(target.parentFile, ".droiddeck-${java.util.UUID.randomUUID()}.part")
                try {
                    Files.createSymbolicLink(part.toPath(), Paths.get(to))
                    host.commit(part, target)
                } catch (_: IOException) {
                    host.skipped(path, FileFault.LINKS)
                } finally {
                    Files.deleteIfExists(part.toPath())
                }
            }
            else -> runCatching { Files.createSymbolicLink(target.toPath(), Paths.get(to)) }
                .onSuccess { host.made(target, target, replaced = false) }.onFailure { host.skipped(path, FileFault.LINKS) }
        }
    }

    /** Writes beside [target] first, so stopping part-way never leaves half a file under the real name. Returns where it went. */
    fun write(input: InputStream, target: File, host: ArchiveHost, modified: Long = 0, execute: Int = 0): File {
        val part = File.createTempFile(".droiddeck-", ".part", target.parentFile)
        try {
            FileOutputStream(part).use { out ->
                val buffer = ByteArray(BUFFER)
                while (true) {
                    host.checkpoint()
                    val read = input.read(buffer)
                    if (read < 0) break
                    out.write(buffer, 0, read)
                    host.onBytes(read.toLong())
                }
            }
            if (execute != 0) allowRunning(part, execute)
            if (modified > 0) part.setLastModified(modified)
            host.checkpoint()
            return host.commit(part, target).file
        } finally {
            part.delete()
        }
    }

    internal fun picked(path: String, pick: Set<String>?): Boolean = pick == null ||
        generateSequence(path) { it.substringBeforeLast('/', "") }.takeWhile { it.isNotEmpty() }.any { it in pick }

    private fun formatOf(archive: File): ArchiveFormat {
        val named = ArchiveFormat.of(archive.name)
        val found = signature(archive) ?: return named ?: throw ArchiveException(ArchiveException.Reason.UNSUPPORTED)
        val same = named == found || when (found) {
            ArchiveFormat.GZ -> named == ArchiveFormat.TAR_GZ
            ArchiveFormat.BZ2 -> named == ArchiveFormat.TAR_BZ2
            ArchiveFormat.XZ -> named == ArchiveFormat.TAR_XZ
            ArchiveFormat.ZST -> named == ArchiveFormat.TAR_ZST
            else -> false
        }
        return if (same && named != null) named else found
    }

    internal fun signature(file: File): ArchiveFormat? {
        val head = ByteArray(300)
        val read = runCatching { FileInputStream(file).use { it.read(head) } }.getOrDefault(-1)
        fun at(i: Int, vararg bytes: Int) = read >= i + bytes.size && bytes.indices.all { head[i + it] == bytes[it].toByte() }
        return when {
            at(0, 0x50, 0x4B, 0x03, 0x04) || at(0, 0x50, 0x4B, 0x05, 0x06) || at(0, 0x50, 0x4B, 0x07, 0x08) -> ArchiveFormat.ZIP
            at(0, 0x37, 0x7A, 0xBC, 0xAF, 0x27, 0x1C) -> ArchiveFormat.SEVEN_ZIP
            at(0, 0x52, 0x61, 0x72, 0x21) -> ArchiveFormat.RAR
            at(0, 0x1F, 0x8B) -> ArchiveFormat.GZ
            at(0, 0x42, 0x5A, 0x68) -> ArchiveFormat.BZ2
            at(0, 0xFD, 0x37, 0x7A, 0x58, 0x5A, 0x00) -> ArchiveFormat.XZ
            at(0, 0x28, 0xB5, 0x2F, 0xFD) -> ArchiveFormat.ZST
            at(257, 0x75, 0x73, 0x74, 0x61, 0x72) -> ArchiveFormat.TAR
            else -> null
        }
    }

    private inline fun <T> guarded(password: String?, block: () -> T): T = try {
        block()
    } catch (e: PasswordRequiredException) {
        throw ArchiveException(ArchiveException.Reason.PASSWORD_NEEDED, cause = e)
    } catch (e: ZipException) {
        throw when {
            e.type != ZipException.Type.WRONG_PASSWORD -> ArchiveException(ArchiveException.Reason.DAMAGED, e.message, e)
            password == null -> ArchiveException(ArchiveException.Reason.PASSWORD_NEEDED, cause = e)
            else -> ArchiveException(ArchiveException.Reason.WRONG_PASSWORD, cause = e)
        }
    }

    private abstract class Reader : Closeable {
        abstract fun each(visit: (ArchiveItem, () -> InputStream) -> Unit)
        open fun items(): List<ArchiveItem> = ArrayList<ArchiveItem>().also { out -> each { item, _ -> out += item } }
    }

    private fun open(archive: File, format: ArchiveFormat, password: String?): Reader = when (format) {
        ArchiveFormat.ZIP -> if (splitZip(archive)) SplitZipReader(archive, password) else PlainZipReader(archive, password)
        ArchiveFormat.SEVEN_ZIP -> SevenZipReader(archive, password)
        ArchiveFormat.TAR, ArchiveFormat.TAR_GZ, ArchiveFormat.TAR_BZ2, ArchiveFormat.TAR_XZ, ArchiveFormat.TAR_ZST -> TarReader(archive, format)
        ArchiveFormat.GZ, ArchiveFormat.BZ2, ArchiveFormat.XZ, ArchiveFormat.ZST -> SingleReader(archive, format)
        ArchiveFormat.RAR, ArchiveFormat.LIBARCHIVE -> throw ArchiveException(ArchiveException.Reason.UNSUPPORTED)
    }

    private fun splitZip(archive: File): Boolean {
        val stem = archive.path.substringBeforeLast('.')
        return archive.name.endsWith(".001") || File("$stem.z01").exists() || File("$stem.Z01").exists()
    }

    private fun clean(path: String): String = path.replace('\\', '/').removePrefix("./").trimEnd('/')

    private class PlainZipReader(archive: File, private val password: String?) : Reader() {
        private val zip = ZipFile.builder().setFile(archive).setCharset(Charsets.UTF_8).get()
        private val locked = password?.let { net.lingala.zip4j.ZipFile(archive, it.toCharArray()) }

        override fun each(visit: (ArchiveItem, () -> InputStream) -> Unit) {
            zip.entries.toList().forEachIndexed { index, entry ->
                val encrypted = entry.generalPurposeBit.usesEncryption()
                val link = if (entry.isUnixSymlink && !encrypted) zip.getUnixSymlink(entry) else null
                visit(ArchiveItem(clean(nameOf(entry)), entry.isDirectory, entry.size.coerceAtLeast(0), entry.time, encrypted, link)) {
                    if (encrypted) {
                        // Both libraries keep the central directory's order, so the index names the same entry.
                        val headers = locked ?: throw ArchiveException(ArchiveException.Reason.PASSWORD_NEEDED)
                        headers.getInputStream(headers.fileHeaders[index])
                    } else Checked(zip.getInputStream(entry) ?: throw ArchiveException(ArchiveException.Reason.UNSUPPORTED, "Compression method ${entry.method}"), entry)
                }
            }
        }

        private fun nameOf(entry: ZipArchiveEntry): String {
            val raw = entry.rawName ?: return entry.name
            return if (entry.generalPurposeBit.usesUTF8ForNames()) entry.name else decodeName(raw)
        }

        override fun close() {
            locked?.close()
            zip.close()
        }
    }

    /** Commons Compress does not compare a zip entry with its checksum. */
    private class Checked(stream: InputStream, private val entry: ZipArchiveEntry) : CheckedInputStream(stream, CRC32()) {
        override fun read(): Int = super.read().also { if (it < 0) compare() }
        override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it < 0) compare() }

        private fun compare() {
            if (entry.crc >= 0 && entry.crc != checksum.value) throw ArchiveException(ArchiveException.Reason.DAMAGED, entry.name)
        }
    }

    private class SplitZipReader(archive: File, password: String?) : Reader() {
        private val zip = net.lingala.zip4j.ZipFile(archive, password?.toCharArray())

        override fun each(visit: (ArchiveItem, () -> InputStream) -> Unit) = zip.fileHeaders.forEach { header ->
            visit(ArchiveItem(clean(header.fileName), header.isDirectory, header.uncompressedSize, header.lastModifiedTimeEpoch, header.isEncrypted)) {
                zip.getInputStream(header)
            }
        }

        override fun close() = zip.close()
    }

    private class SevenZipReader(archive: File, private val password: String?) : Reader() {
        private val seven: SevenZFile

        init {
            val parts = parts(archive)
            val channel: SeekableByteChannel = if (parts.size == 1) Files.newByteChannel(parts[0].toPath())
                else MultiReadOnlySeekableByteChannel.forFiles(*parts.toTypedArray())
            val limitKb = (Runtime.getRuntime().maxMemory() / 4 / 1024).coerceIn(32L * 1024, Int.MAX_VALUE.toLong()).toInt()
            seven = try {
                SevenZFile.builder().setSeekableByteChannel(channel).setMaxMemoryLimitKb(limitKb)
                    .apply { if (password != null) setPassword(password.toCharArray()) }.get()
            } catch (e: Throwable) {
                channel.close()
                throw if (e is IOException) translated(e) else e
            }
        }

        private fun item(entry: SevenZArchiveEntry) = ArchiveItem(
            clean(entry.name ?: seven.defaultName ?: "file"), entry.isDirectory, entry.size,
            if (entry.hasLastModifiedDate) entry.lastModifiedDate.time else 0L,
        )

        override fun items(): List<ArchiveItem> = seven.entries.map(::item)

        override fun each(visit: (ArchiveItem, () -> InputStream) -> Unit) {
            while (true) {
                val entry = decoding { seven.nextEntry } ?: break
                visit(item(entry)) {
                    object : InputStream() {
                        private val one = ByteArray(1)
                        override fun read(): Int = if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
                        override fun read(b: ByteArray, off: Int, len: Int): Int = decoding { seven.read(b, off, len) }
                    }
                }
            }
        }

        private inline fun <T> decoding(block: () -> T): T = try {
            block()
        } catch (e: IOException) {
            throw translated(e)
        }

        // 7-Zip has no password check of its own: a wrong one shows up as data that does not decode.
        private fun translated(e: IOException): IOException =
            if (password != null && e !is MemoryLimitException) ArchiveException(ArchiveException.Reason.WRONG_PASSWORD, cause = e) else e

        override fun close() = seven.close()

        private fun parts(first: File): List<File> {
            if (!first.name.endsWith(".001")) return listOf(first)
            val stem = first.path.dropLast(3)
            return generateSequence(1) { it + 1 }.map { File(stem + "%03d".format(Locale.ROOT, it)) }.takeWhile { it.exists() }.toList()
        }
    }

    private class TarReader(archive: File, format: ArchiveFormat) : Reader() {
        private val tar = TarArchiveInputStream(decompress(FileInputStream(archive), format), "UTF-8")

        override fun each(visit: (ArchiveItem, () -> InputStream) -> Unit) {
            while (true) {
                val entry = tar.nextEntry ?: break
                if (entry.isCharacterDevice || entry.isBlockDevice || entry.isFIFO) continue
                val link = entry.linkName.takeIf { entry.isSymbolicLink }
                visit(ArchiveItem(clean(entry.name), entry.isDirectory, entry.size, entry.modTime.time, link = link, execute = entry.mode and ANY_EXECUTE, twin = if (entry.isLink) clean(entry.linkName) else null)) { Unclosed(tar) }
            }
        }

        override fun close() = tar.close()
    }

    private class SingleReader(private val archive: File, private val format: ArchiveFormat) : Reader() {
        override fun each(visit: (ArchiveItem, () -> InputStream) -> Unit) =
            visit(ArchiveItem(ArchiveFormat.baseName(archive.name), false, 0L, archive.lastModified())) { decompress(FileInputStream(archive), format) }

        override fun close() = Unit
    }

    private class Unclosed(private val stream: InputStream) : InputStream() {
        override fun read() = stream.read()
        override fun read(b: ByteArray, off: Int, len: Int) = stream.read(b, off, len)
        override fun close() = Unit
    }

    private fun decompress(raw: InputStream, format: ArchiveFormat): InputStream {
        val input = BufferedInputStream(raw, BUFFER)
        return try {
            when (format) {
                ArchiveFormat.TAR_GZ, ArchiveFormat.GZ -> GzipCompressorInputStream(input, true)
                ArchiveFormat.TAR_BZ2, ArchiveFormat.BZ2 -> BZip2CompressorInputStream(input, true)
                ArchiveFormat.TAR_XZ, ArchiveFormat.XZ -> XZCompressorInputStream(input, true)
                ArchiveFormat.TAR_ZST, ArchiveFormat.ZST -> com.github.luben.zstd.ZstdInputStream(input)
                else -> input
            }
        } catch (e: Throwable) {
            input.close()
            throw e
        }
    }

    /** Zip files without the UTF-8 flag store names in whatever their maker's system used. */
    internal fun decodeName(raw: ByteArray, locale: Locale = Locale.getDefault()): String {
        fun strict(charset: Charset): String? = runCatching {
            charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(raw)).toString()
        }.getOrNull()
        strict(Charsets.UTF_8)?.let { return it }
        val local = when (locale.language) {
            "zh" -> if (locale.country == "TW" || locale.country == "HK") "Big5" else "GB18030"
            "ko" -> "EUC-KR"
            "ru", "uk", "bg" -> "IBM866"
            else -> "windows-31j"
        }
        for (name in listOf(local, "IBM437")) runCatching { Charset.forName(name) }.getOrNull()?.let(::strict)?.let { return it }
        return String(raw, Charsets.ISO_8859_1)
    }

    private fun bsdtar(context: Context, args: List<String>, archive: File, writable: File?, host: ArchiveHost?, onLine: (String) -> Unit): Int {
        if (!LinuxRuntime.isInstalled(context)) throw ArchiveException(ArchiveException.Reason.NEEDS_LINUX)
        val stop = AtomicBoolean(false)
        val full = AtomicBoolean(false)
        // The folder rather than the file, because an archive in parts reads its neighbours.
        val binds = listOfNotNull(archive.absoluteFile.parentFile, writable)
            .filterNot { dir -> listOf(context.filesDir, context.cacheDir).any { dir.absolutePath.startsWith(it.absolutePath + "/") } }.map { it.absolutePath }
        val watcher = host?.let {
            Thread({
                try {
                    val before = writable?.usableSpace ?: 0
                    while (!it.cancelled && !full.get()) {
                        Thread.sleep(200)
                        val free = writable?.usableSpace ?: continue
                        if (free < it.spare && before - free >= FileGate.CHECKED) full.set(true)
                    }
                    stop.set(true)
                } catch (_: InterruptedException) {
                }
            }, "archive-cancel").apply { isDaemon = true; start() }
        }
        val code = try {
            GuestCommand.run(
                context, listOf("/usr/bin/bsdtar") + args, logName = "files-archive",
                extraBinds = binds.ifEmpty { null }, fastPath = true, cancelled = stop,
            ) { line ->
                try {
                    host?.checkpoint()
                } catch (e: CancellationException) {
                    stop.set(true)
                }
                if (!stop.get() && !line.startsWith("proot ")) onLine(line)
            }
        } finally {
            watcher?.interrupt()
        }
        host?.checkpoint()
        if (full.get()) throw FileFaultException(FileFault.NO_SPACE)
        return code
    }

    internal fun parseListed(line: String): ArchiveItem? {
        val (type, size, rest) = LISTED.find(line)?.destructured ?: return null
        val link = type == "l"
        return ArchiveItem(clean(if (link) rest.substringBefore(" -> ") else rest), type == "d", size.toLong(), 0L,
            link = if (link) rest.substringAfter(" -> ", "") else null)
    }

    private fun guestList(context: Context, archive: File): List<ArchiveItem> {
        val out = ArrayList<ArchiveItem>()
        var last = ""
        val code = bsdtar(context, listOf("-tvf", archive.absolutePath), archive, null, null) { line ->
            val item = parseListed(line)
            if (item != null) out += item else last = line
        }
        if (code != 0) throw guestFailure(last)
        return out
    }

    private fun guestFailure(message: String): ArchiveException {
        val locked = message.contains("passphrase", true) || message.contains("encrypt", true)
        return ArchiveException(if (locked) ArchiveException.Reason.UNSUPPORTED else ArchiveException.Reason.DAMAGED, message.ifBlank { null })
    }

    private fun guestExtract(context: Context, archive: File, dest: File, pick: Set<String>?, base: String, host: ArchiveHost) {
        val staging = Files.createTempDirectory(dest.toPath(), ".droiddeck-unpack-").toFile()
        try {
            var last = ""
            val names = pick.orEmpty().map { path -> path.replace(PATTERN_CHARS) { "\\" + it.value } }
            val args = listOf("-xvf", archive.absolutePath, "-C", staging.absolutePath) + if (names.isEmpty()) emptyList() else listOf("--") + names
            val code = bsdtar(context, args, archive, staging, host) { line ->
                if (line.startsWith("x ")) host.onItem(line.substringAfterLast('/').removePrefix("x ")) else last = line
            }
            if (code != 0) throw guestFailure(last)
            publish(staging, staging, dest, base.trim('/'), host)
        } finally {
            FileOps.delete(staging)
        }
    }

    internal fun publish(folder: File, staging: File, dest: File, base: String, host: ArchiveHost, places: UnpackPlaces = UnpackPlaces(dest, host)) {
        for (file in folder.listFiles().orEmpty()) {
            host.checkpoint()
            val path = file.relativeTo(staging).invariantSeparatorsPath
            if (FileOps.isSymlink(file)) {
                host.skipped(path, FileFault.LINKS)
                continue
            }
            val above = base.isNotEmpty() && (base == path || base.startsWith("$path/"))
            val target = if (above) dest else ArchivePaths.inside(dest, path.removePrefix(base).trimStart('/'))
            if (target == null) {
                host.skipped(path, FileFault.OUTSIDE)
                continue
            }
            if (file.isDirectory) {
                if (above || places.folder(target) != null) publish(file, staging, dest, base, host, places)
                continue
            }
            val size = file.length()
            val wanted = places.file(target) ?: continue
            host.place(wanted, size, file.lastModified())?.let { host.commit(file, it) }
            host.onBytes(size)
        }
    }

    /** Packs [sources] into [target], which only appears once it is complete. Returns what it was then. */
    fun pack(sources: List<File>, target: File, format: PackFormat, level: PackLevel, password: String?, host: ArchiveHost): FileMark? {
        val part = File.createTempFile(".droiddeck-", ".part", target.parentFile)
        try {
            when (format) {
                PackFormat.ZIP -> packZip(sources, part, level, password, host)
                PackFormat.SEVEN_ZIP -> packSevenZip(sources, part, level, password, host)
                else -> packTar(sources, part, format, level, host)
            }
            host.checkpoint()
            return FileNames.naming {
                Files.move(part.toPath(), target.toPath())
                FileMark.of(target)
            }
        } finally {
            part.delete()
        }
    }

    /**
     * What of [sources] goes into an archive, and under which path: the bare name, or the path below the folder they share
     * when two have the same name. One inside another is left out, because it comes with that one.
     */
    internal fun named(sources: List<File>): List<Pair<File, String>> {
        val all = sources.toSet()
        val apart = all.filter { file -> generateSequence(file.parentFile) { it.parentFile }.none { it in all } }
        if (apart.distinctBy { it.name.lowercase() }.size == apart.size) return apart.map { it to it.name }
        val shared = generateSequence(apart.first().parentFile) { it.parentFile }.firstOrNull { root -> apart.all { it.startsWith(root) } }
        return apart.map { it to if (shared == null) it.name else it.relativeTo(shared).invariantSeparatorsPath }
    }

    /** Visits every folder before its contents. Links are passed on, never followed. */
    private fun walk(sources: List<File>, part: File, host: ArchiveHost, visit: (file: File, name: String, folder: Boolean) -> Unit) {
        fun step(file: File, name: String) {
            host.checkpoint()
            // The archive being written can be inside what it packs. Its name is random, so nothing else has it.
            if (file.name == part.name) return
            if (file.isDirectory && !FileOps.isSymlink(file)) {
                visit(file, name, true)
                (file.listFiles() ?: throw IOException("Could not read ${file.path}")).sortedBy { it.name }.forEach { step(it, "$name/${it.name}") }
            } else {
                host.onItem(file.name)
                visit(file, name, false)
            }
        }
        named(sources).forEach { (file, name) -> step(file, name) }
    }

    private inline fun pour(file: File, host: ArchiveHost, sink: (ByteArray, Int) -> Unit) {
        val buffer = ByteArray(BUFFER)
        FileInputStream(file).use { input ->
            while (true) {
                host.checkpoint()
                val read = input.read(buffer)
                if (read < 0) break
                sink(buffer, read)
                host.onBytes(read.toLong())
            }
        }
    }

    private fun packZip(sources: List<File>, part: File, level: PackLevel, password: String?, host: ArchiveHost) {
        ZipOutputStream(BufferedOutputStream(FileOutputStream(part), BUFFER), password?.toCharArray(), Charsets.UTF_8).use { zip ->
            walk(sources, part, host) { file, name, folder ->
                if (FileOps.isSymlink(file)) return@walk host.skipped(name, FileFault.LINKS)
                if (!folder && !file.isFile) return@walk host.skipped(name, FileFault.MISSING)
                zip.putNextEntry(ZipParameters().apply {
                    fileNameInZip = if (folder) "$name/" else name
                    lastModifiedFileTime = file.lastModified()
                    if (folder || level == PackLevel.STORE) {
                        compressionMethod = CompressionMethod.STORE
                        entrySize = if (folder) 0 else file.length()
                    }
                    compressionLevel = when (level) {
                        PackLevel.FAST -> CompressionLevel.FASTEST
                        PackLevel.BEST -> CompressionLevel.ULTRA
                        else -> CompressionLevel.NORMAL
                    }
                    if (password != null && !folder) {
                        isEncryptFiles = true
                        encryptionMethod = EncryptionMethod.AES
                        aesKeyStrength = AesKeyStrength.KEY_STRENGTH_256
                    }
                })
                if (!folder) pour(file, host) { b, n -> zip.write(b, 0, n) }
                zip.closeEntry()
            }
        }
    }

    // Higher presets take more heap for the match finder than smaller devices give an app.
    private fun xzOptions(level: PackLevel) = LZMA2Options(when (level) { PackLevel.STORE, PackLevel.FAST -> 1; PackLevel.NORMAL -> 3; PackLevel.BEST -> 5 })

    private fun packSevenZip(sources: List<File>, part: File, level: PackLevel, password: String?, host: ArchiveHost) {
        val out = if (password != null) SevenZOutputFile(part, password.toCharArray()) else SevenZOutputFile(part)
        out.use { seven ->
            seven.setContentMethods(
                listOf(if (level == PackLevel.STORE) SevenZMethodConfiguration(SevenZMethod.COPY) else SevenZMethodConfiguration(SevenZMethod.LZMA2, xzOptions(level))),
            )
            walk(sources, part, host) { file, name, folder ->
                if (FileOps.isSymlink(file)) return@walk host.skipped(name, FileFault.LINKS)
                if (!folder && !file.isFile) return@walk host.skipped(name, FileFault.MISSING)
                seven.putArchiveEntry(SevenZArchiveEntry().apply {
                    this.name = name
                    isDirectory = folder
                    lastModifiedDate = Date(file.lastModified())
                })
                if (!folder) pour(file, host) { b, n -> seven.write(b, 0, n) }
                seven.closeArchiveEntry()
            }
        }
    }

    private fun packTar(sources: List<File>, part: File, format: PackFormat, level: PackLevel, host: ArchiveHost) {
        val raw = BufferedOutputStream(FileOutputStream(part), BUFFER)
        val packed: OutputStream = when (format) {
            PackFormat.TAR_ZST -> com.github.luben.zstd.ZstdOutputStream(raw, when (level) { PackLevel.STORE, PackLevel.FAST -> 1; PackLevel.NORMAL -> 6; PackLevel.BEST -> 15 })
            PackFormat.TAR_XZ -> XZOutputStream(raw, xzOptions(level))
            else -> object : java.util.zip.GZIPOutputStream(raw, 64 * 1024) {
                init { def.setLevel(when (level) { PackLevel.STORE, PackLevel.FAST -> 1; PackLevel.NORMAL -> 6; PackLevel.BEST -> 9 }) }
            }
        }
        TarArchiveOutputStream(packed, "UTF-8").use { tar ->
            tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
            tar.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX)
            walk(sources, part, host) { file, name, folder ->
                val link = FileOps.isSymlink(file)
                if (!folder && !link && !file.isFile) return@walk host.skipped(name, FileFault.UNSUPPORTED)
                val entry = if (link) TarArchiveEntry(name, TarArchiveEntry.LF_SYMLINK) else TarArchiveEntry(if (folder) "$name/" else name)
                if (link) entry.linkName = Files.readSymbolicLink(file.toPath()).toString() else {
                    entry.setModTime(file.lastModified())
                    entry.size = if (folder) 0 else file.length()
                    entry.mode = if (folder) EXECUTABLE else PLAIN or executeBits(file)
                }
                tar.putArchiveEntry(entry)
                if (!folder && !link) pour(file, host) { b, n -> tar.write(b, 0, n) }
                tar.closeArchiveEntry()
            }
        }
    }

    private fun executeBits(file: File): Int = try {
        Files.getPosixFilePermissions(file.toPath()).fold(0) { bits, permission ->
            bits or when (permission) {
                PosixFilePermission.OWNER_EXECUTE -> 0b001_000_000
                PosixFilePermission.GROUP_EXECUTE -> 0b000_001_000
                PosixFilePermission.OTHERS_EXECUTE -> 0b000_000_001
                else -> 0
            }
        }
    } catch (_: UnsupportedOperationException) {
        if (file.canExecute()) ANY_EXECUTE else 0
    }

    private const val EXECUTABLE = 0b111_101_101
    private const val PLAIN = 0b110_100_100
    private const val ANY_EXECUTE = 0b001_001_001
}
