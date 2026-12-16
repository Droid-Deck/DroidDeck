package com.droiddeck.launcher.stores

import android.content.Context
import com.droiddeck.launcher.runtime.GuestCommand
import com.droiddeck.launcher.runtime.LinuxRuntime
import com.droiddeck.launcher.stores.download.DownloadQueue
import com.droiddeck.launcher.stores.itch.ItchArchives
import org.apache.commons.compress.MemoryLimitException
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.zip.ZipFile
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean

internal class StoreArchiveUnpacker(
    private val app: Context,
    private val cancelled: AtomicBoolean,
    private val label: String,
    private val unsupported: Int,
    private val extractFailed: Int,
    private val logName: String,
) {
    var work: File = File("")
    var limit = Long.MAX_VALUE
    /** Fail an archive that holds symbolic links instead of unpacking it without them. */
    var refuseLinks = false

    class TooLarge : java.io.IOException()

    fun unpack(archive: File, filename: String, handle: DownloadQueue.JobHandle) =
        unpack(archive, filename, { done, total -> handle.stageProgress(done, total) }, handle::log)

    fun unpack(archive: File, filename: String, progress: (Long, Long) -> Unit, log: (String) -> Unit) {
        when (val kind = ItchArchives.kind(archive, filename)) {
            "zip" -> unzip(archive, progress, log)
            "7z" -> {
                val created = mutableListOf<File>()
                try {
                    sevenZip(archive, progress, log, created)
                } catch (e: MemoryLimitException) {
                    log("$label: ${archive.name} needs more memory than the app has, unpacking it in the runtime")
                    discard(created, log)
                    unrar(archive, progress, log, kind)
                } catch (e: TooLarge) {
                    throw e
                } catch (e: java.io.IOException) {
                    // Commons Compress lacks some 7-Zip coders, such as the BCJ2 filter F4SE's archives use; libarchive has them.
                    if (!LinuxRuntime.isInstalled(app)) throw e
                    log("$label: ${archive.name} could not be read here (${e.message}), unpacking it in the runtime")
                    discard(created, log)
                    unrar(archive, progress, log, kind)
                }
            }
            "rar" -> unrar(archive, progress, log, kind)
            "exe" -> copy(archive, File(work, filename.ifBlank { "game.exe" }))
            "tar" -> untar(archive, null, progress, log)
            "gz", "bz2", "xz" -> untar(archive, kind, progress, log) ?: single(archive, kind, progress, log)
            else -> copy(archive, File(work, filename.ifBlank { "game" }))
        }
    }

    private fun target(name: String): File? {
        val file = File(work, name.replace('\\', '/'))
        val root = work.canonicalPath
        val path = file.canonicalPath
        return if (path == root || path.startsWith(root + File.separator)) file else null
    }

    private fun unrar(archive: File, progress: (Long, Long) -> Unit, log: (String) -> Unit, kind: String) {
        if (!LinuxRuntime.isInstalled(app)) throw IllegalStateException(app.getString(unsupported, kind))
        val binds = if (listOf(app.filesDir, app.cacheDir).any { work.absolutePath.startsWith(it.absolutePath + "/") }) null
            else listOf(work.absolutePath)
        fun bsdtar(args: List<String>, onLine: (String) -> Unit) =
            GuestCommand.run(app, listOf("/usr/bin/bsdtar") + args, logName = logName, extraBinds = binds, fastPath = true, cancelled = cancelled) { line ->
                if (!line.startsWith("proot ")) onLine(line)
            }
        var entries = 0L
        var size = 0L
        var unsized = 0
        val listed = bsdtar(listOf("-tvf", archive.absolutePath)) { line ->
            entries++
            val bytes = LISTED_SIZE.find(line)?.groupValues?.get(1)?.toLongOrNull()
            if (bytes == null) unsized++ else size += bytes
        }
        if (cancelled.get()) return
        // A budget is only as good as the listing it is checked against.
        if (limit != Long.MAX_VALUE && (listed != 0 || unsized > 0)) {
            log("$label: could not size ${archive.name} (listing exited $listed, $unsized entries without a size)")
            throw IllegalStateException(app.getString(extractFailed, listed))
        }
        if (size > limit) throw TooLarge()
        var done = 0L
        val tail = ArrayDeque<String>()
        // A folder of its own, so only what the archive wrote is swept, and [work] may already hold a game's files.
        val out = File(work, ".unpack-${System.nanoTime()}")
        out.mkdirs()
        try {
            val code = bsdtar(listOf("-xvf", archive.absolutePath, "-C", out.absolutePath)) { line ->
                if (line.startsWith("x ")) progress(++done, entries) else {
                    if (tail.size == 5) tail.removeFirst()
                    tail.addLast(line)
                }
            }
            val links = dropLinks(out, keepContained = !refuseLinks)
            if (links > 0) log("$label: removed $links symbolic links or special files ${archive.name} unpacked")
            if (cancelled.get()) return
            if (code != 0) {
                log("$label: bsdtar exited $code: ${tail.joinToString(" | ")}")
                throw IllegalStateException(app.getString(extractFailed, code))
            }
            if (links > 0 && refuseLinks) throw IllegalStateException(app.getString(extractFailed, code))
            mergeInto(out, work)
        } finally {
            deleteTree(out)
        }
    }

    /** Deletes the files [created] lists, so a retry in the runtime does not sit beside a partial first pass. */
    private fun discard(created: List<File>, log: (String) -> Unit) {
        val gone = created.count { it.delete() }
        if (gone > 0) log("$label: removed $gone files from the first attempt")
    }

    private fun sevenZip(archive: File, progress: (Long, Long) -> Unit, log: (String) -> Unit, created: MutableList<File>) {
        val total = archive.length()
        var written = 0L
        val buffer = ByteArray(64 * 1024)
        val limitKb = (Runtime.getRuntime().maxMemory() / 4 / 1024).coerceIn(32L * 1024, Int.MAX_VALUE.toLong()).toInt()
        Files.newByteChannel(archive.toPath()).use { channel ->
            SevenZFile.builder().setSeekableByteChannel(channel).setMaxMemoryLimitKb(limitKb).get().use { seven ->
                while (true) {
                    if (cancelled.get()) return
                    val entry = seven.nextEntry ?: break
                    val file = target(entry.name)
                    if (file == null) {
                        log("$label: skipped an entry outside the game folder")
                        continue
                    }
                    if (entry.isDirectory) {
                        file.mkdirs()
                        continue
                    }
                    file.parentFile?.mkdirs()
                    if (!file.exists()) created += file
                    FileOutputStream(file).use { out ->
                        while (true) {
                            if (cancelled.get()) return
                            val read = seven.read(buffer, 0, buffer.size)
                            if (read < 0) break
                            out.write(buffer, 0, read)
                            written += read
                            if (written > limit) throw TooLarge()
                            progress(written, total)
                        }
                    }
                }
            }
        }
    }

    private fun untar(archive: File, codec: String?, progress: (Long, Long) -> Unit, log: (String) -> Unit): Unit? {
        val total = archive.length()
        var written = 0L
        var entries = 0
        val buffer = ByteArray(64 * 1024)
        val opened = runCatching {
            FileInputStream(archive).use { raw ->
                val stream = when (codec) {
                    "gz" -> GzipCompressorInputStream(BufferedInputStream(raw))
                    "bz2" -> BZip2CompressorInputStream(BufferedInputStream(raw))
                    "xz" -> XZCompressorInputStream(BufferedInputStream(raw))
                    else -> BufferedInputStream(raw)
                }
                stream.use { input ->
                    TarArchiveInputStream(input).use { tar ->
                        while (true) {
                            if (cancelled.get()) return null
                            val entry = tar.nextEntry ?: break
                            entries++
                            val file = target(entry.name)
                            if (file == null) {
                                log("$label: skipped an entry outside the game folder")
                                continue
                            }
                            if (entry.isDirectory) {
                                file.mkdirs()
                                continue
                            }
                            file.parentFile?.mkdirs()
                            FileOutputStream(file).use { out ->
                                while (true) {
                                    if (cancelled.get()) return null
                                    val read = tar.read(buffer, 0, buffer.size)
                                    if (read < 0) break
                                    out.write(buffer, 0, read)
                                    written += read
                                    if (written > limit) throw TooLarge()
                                    progress(written, total)
                                }
                            }
                        }
                    }
                }
            }
            true
        }
        if (opened.isSuccess && entries > 0) return Unit
        if (opened.isFailure && codec == null) throw opened.exceptionOrNull() ?: IllegalStateException("tar")
        return null
    }

    private fun single(archive: File, codec: String, progress: (Long, Long) -> Unit, log: (String) -> Unit) {
        val name = archive.name.substringBeforeLast('.')
        val file = target(name.ifBlank { "game" }) ?: throw IllegalStateException("archive")
        file.parentFile?.mkdirs()
        val total = archive.length()
        var written = 0L
        val buffer = ByteArray(64 * 1024)
        FileInputStream(archive).use { raw ->
            val stream = when (codec) {
                "bz2" -> BZip2CompressorInputStream(BufferedInputStream(raw))
                "xz" -> XZCompressorInputStream(BufferedInputStream(raw))
                else -> GzipCompressorInputStream(BufferedInputStream(raw))
            }
            stream.use { input ->
                FileOutputStream(file).use { out ->
                    while (true) {
                        if (cancelled.get()) return
                        val read = input.read(buffer)
                        if (read < 0) break
                        out.write(buffer, 0, read)
                        written += read
                        if (written > limit) throw TooLarge()
                        progress(written, total)
                    }
                }
            }
        }
    }

    private fun copy(source: File, target: File) {
        target.parentFile?.mkdirs()
        FileInputStream(source).use { input -> FileOutputStream(target).use { out -> input.copyTo(out, 128 * 1024) } }
    }

    private fun unzip(archive: File, progress: (Long, Long) -> Unit, log: (String) -> Unit) {
        val total = archive.length()
        var written = 0L
        val buffer = ByteArray(64 * 1024)
        ZipFile.builder().setFile(archive).get().use { zip ->
            for (entry in zip.entries) {
                if (cancelled.get()) return
                val target = target(entry.name)
                if (target == null) {
                    log("$label: skipped an entry outside the game folder")
                    continue
                }
                if (entry.isDirectory) {
                    target.mkdirs()
                    continue
                }
                target.parentFile?.mkdirs()
                zip.getInputStream(entry).use { input ->
                    FileOutputStream(target).use { out ->
                        while (true) {
                            if (cancelled.get()) return
                            val read = input.read(buffer)
                            if (read < 0) break
                            out.write(buffer, 0, read)
                            written += read
                            if (written > limit) throw TooLarge()
                            progress(written, total)
                        }
                    }
                }
            }
        }
    }

    internal companion object {
        private val LISTED_SIZE = Regex("""^\S+\s+\d+\s+\S+\s+\S+\s+(\d+)\s""")

        /** Moves everything in [from] into [to], merging folders and replacing files and links of the same name. */
        fun mergeInto(from: File, to: File) {
            to.mkdirs()
            for (child in from.listFiles() ?: throw java.io.IOException("cannot list ${from.path}")) {
                val target = File(to, child.name)
                val folder = child.isDirectory && !Files.isSymbolicLink(child.toPath())
                if (folder && target.isDirectory && !Files.isSymbolicLink(target.toPath())) mergeInto(child, target)
                else Files.move(child.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            }
        }

        /**
         * Deletes the symbolic links and special files under [root] without following any, and makes every folder in it
         * writable so it can be emptied. With [keepContained], a link that can only lead further down from its own
         * folder (relative, with no `.` or `..` step) stays, as games ship such aliases for their libraries.
         * Returns how many were deleted.
         */
        fun dropLinks(root: File, keepContained: Boolean = false): Int {
            if (!root.isDirectory) return 0
            var dropped = 0
            Files.walkFileTree(root.toPath(), object : java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
                override fun preVisitDirectory(dir: java.nio.file.Path, attrs: java.nio.file.attribute.BasicFileAttributes): java.nio.file.FileVisitResult {
                    dir.toFile().run { setReadable(true, true); setWritable(true, true); setExecutable(true, true) }
                    return java.nio.file.FileVisitResult.CONTINUE
                }

                override fun visitFile(file: java.nio.file.Path, attrs: java.nio.file.attribute.BasicFileAttributes): java.nio.file.FileVisitResult {
                    if (attrs.isOther || (attrs.isSymbolicLink && !(keepContained && contained(file)))) {
                        Files.deleteIfExists(file)
                        dropped++
                    }
                    return java.nio.file.FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: java.nio.file.Path, exc: java.io.IOException): java.nio.file.FileVisitResult {
                    if (Files.isSymbolicLink(file)) {
                        Files.deleteIfExists(file)
                        dropped++
                    }
                    return java.nio.file.FileVisitResult.CONTINUE
                }
            })
            return dropped
        }

        private fun contained(link: java.nio.file.Path): Boolean {
            val target = runCatching { Files.readSymbolicLink(link) }.getOrNull() ?: return false
            if (target.isAbsolute || target.root != null || target.toString().isEmpty()) return false
            return target.none { it.toString().let { name -> name.isEmpty() || name == "." || name == ".." } }
        }

        /** Deletes [root] and everything in it without following a link out of it. */
        fun deleteTree(root: File) {
            dropLinks(root)
            root.deleteRecursively()
        }
    }
}
