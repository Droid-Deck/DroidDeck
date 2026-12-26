package com.droiddeck.launcher.files

import android.system.Os
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermission
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/** Copies, moves and removes trees for one task. A source is only removed once its copy is complete and on the disk. */
internal class FileTransfer(
    private val host: ArchiveHost, private val failed: (String, Throwable) -> Unit, private val changed: () -> Unit,
    private val force: (File) -> Boolean = ::onDisk, private val batch: Long = SETTLE_BYTES,
) {
    /** [source] is what the original was before it was read, and [mark] what the copy was when it got its name. Folders have no [to]. */
    private class Copied(val from: File, val to: File? = null, val source: FileMark? = null, val mark: FileMark? = null, val merged: Boolean = false, val into: File? = null)

    private data class Look(val mark: FileMark?, val stamp: String?) {
        constructor(file: File) : this(FileMark.of(file), FileMark.stamp(file))
    }

    /** Everything new this made, each with where it came from. A folder stands for all that is in it. */
    val landed = ArrayList<Pair<File, File>>()
    /** What was renamed into place, as it was then. */
    val marks = HashMap<File, FileMark>()
    /** Every file, link and folder that was copied, also those inside the ones in [landed]. */
    val made = HashMap<File, FileMark>()
    /** Folders whose contents went into one that was already there, and which are gone since. */
    val merged = ArrayList<File>()
    /** Cancelled before a copy was known to be whole, so its original stayed. */
    var interrupted = false
        private set

    private val waiting = ArrayList<Copied>()
    private var waitingBytes = 0L
    /** Folders made here, whose own names have to reach the disk too. */
    private val created = HashSet<File>()
    private val limits = HashMap<String, Long>()

    fun measure(files: List<File>): Pair<Long, Int> {
        var bytes = 0L
        var items = 0
        fun step(file: File) {
            host.checkpoint()
            if (FileOps.isSymlink(file)) items++
            else if (file.isDirectory) file.listFiles()?.forEach(::step)
            else {
                bytes += file.length()
                items++
            }
        }
        files.forEach(::step)
        return bytes to items
    }

    fun count(files: List<File>): Int {
        fun step(file: File): Int {
            host.checkpoint()
            return 1 + if (file.isDirectory && !FileOps.isSymlink(file)) file.listFiles()?.sumOf(::step) ?: 0 else 0
        }
        return files.sumOf(::step)
    }

    fun folder(dir: File): Boolean {
        val missing = generateSequence(dir.absoluteFile) { it.parentFile }.takeWhile { !it.exists() }.toList()
        if (!dir.isDirectory && !dir.mkdirs()) return false
        created += missing
        return true
    }

    /** An answer about the target can take a while, and something else can have the name of [from] by then. */
    private fun still(from: File, was: FileMark?) { if (was != null && !was.holds(from)) throw FileFaultException(FileFault.CHANGED, from.path) }

    /** Where [from] ended up, or null when nothing of it was copied. */
    fun copy(from: File, to: File): File? = copyTree(from, if (same(from, to)) FileNames.free(to) else to, moving = false, record = true)

    /** A move between volumes. The original goes at the next [settle]. */
    internal fun copyToMove(from: File, to: File, was: FileMark? = null): File? = copyTree(from, to, moving = true, record = true, was)

    /** With [was], only what [from] was then. */
    fun move(from: File, to: File, was: FileMark? = null): File? {
        host.checkpoint()
        if (same(from, to) && from.name == to.name) return null
        if (from.isDirectory && !FileOps.isSymlink(from)) {
            if (within(to, from)) {
                failed(from.path, FileFaultException(FileFault.ITSELF))
                return null
            }
            if (to.isDirectory && !same(from, to)) {
                val children = from.listFiles()
                if (children == null) {
                    failed(from.path, FileFaultException(FileFault.NO_ACCESS))
                    return null
                }
                val marks = children.map { child -> was?.let { FileMark.whole(child) } }
                // Only now is it certain that these are the marks of what was in the right folder.
                if (was != null && !was.holds(from)) {
                    failed(from.path, FileFaultException(FileFault.CHANGED))
                    return null
                }
                children.forEachIndexed { at, child ->
                    if (was != null && marks[at] == null) failed(child.path, FileFaultException(FileFault.CHANGED)) else move(child, File(to, child.name), marks[at])
                }
                if (from.list()?.isEmpty() == true) {
                    if (from.delete()) merged += from else failed(from.path, FileFaultException(FileFault.NO_ACCESS))
                } else if (waiting.isNotEmpty()) waiting += Copied(from, merged = true, into = to)
                return to
            }
        }
        if (!sameVolume(from, to)) return copyToMove(from, to, was)
        return try {
            to.parentFile?.let { if (!folder(it)) throw FileFaultException(FileFault.NO_ACCESS, it.path) }
            val target = host.place(to, if (from.isDirectory && !FileOps.isSymlink(from)) -1 else from.length(), from.lastModified()) ?: return null
            host.onItem(from.name)
            val (placed, over, mark) = host.commit(from, target, was)
            if (!over) {
                landed += from to placed
                marks[placed] = mark.renamed(placed)
            }
            placed
        } catch (e: AtomicMoveNotSupportedException) {
            copyToMove(from, to, was)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failed(from.path, e)
            null
        }
    }

    /** [record] is off below a folder that is new itself, since that folder's own record covers them. */
    private fun copyTree(from: File, to: File, moving: Boolean, record: Boolean, was: FileMark? = null): File? {
        host.checkpoint()
        try {
            if (FileOps.isSymlink(from)) return copyLink(from, to, moving, record, was)
            if (!from.isDirectory) return copyFile(from, to, moving, record, was)
            if (within(to, from)) throw FileFaultException(FileFault.ITSELF)
            val children = from.listFiles() ?: throw FileFaultException(FileFault.NO_ACCESS)
            val target = if (to.isDirectory) to else if (FileNames.exists(to)) host.place(to, -1, from.lastModified()) ?: return null else to
            val marks = children.map { child -> was?.let { FileMark.of(child) ?: throw FileFaultException(FileFault.CHANGED, child.path) } }
            still(from, was)
            val fresh = !target.isDirectory
            if (fresh && !folder(target)) throw IOException("Could not create ${target.path}")
            if (fresh) FileMark.of(target)?.let { made[target] = it }
            if (fresh && record) landed += from to target
            val modified = from.lastModified()
            children.forEachIndexed { at, child -> copyTree(child, File(target, child.name), moving, record && !fresh, marks[at]) }
            if (modified > 0) target.setLastModified(modified)
            if (moving) waiting += Copied(from, merged = record && !fresh, into = target)
            return target
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failed(from.path, e)
            return null
        }
    }

    private fun copyLink(from: File, to: File, moving: Boolean, record: Boolean, was: FileMark?): File? {
        val target = host.place(to, 0, from.lastModified()) ?: return null
        still(from, was)
        host.onItem(from.name)
        val source = FileMark.of(from)
        val points = Files.readSymbolicLink(from.toPath())
        val part = File(target.absoluteFile.parentFile, ".droiddeck-${UUID.randomUUID()}.part")
        val (placed, over, mark) = try {
            Files.createSymbolicLink(part.toPath(), points)
            host.commit(part, target)
        } catch (e: IOException) {
            throw FileFaultException(FileFault.LINKS, e.message)
        } finally {
            Files.deleteIfExists(part.toPath())
        }
        made[placed] = mark
        if (record && !over) landed += from to placed
        if (moving) waiting += Copied(from, placed, source, mark)
        return placed
    }

    private fun copyFile(from: File, to: File, moving: Boolean, record: Boolean, was: FileMark?): File? {
        val source = FileMark.of(from) ?: throw FileFaultException(FileFault.MISSING)
        val size = source.size
        val modified = source.modified
        val parent = to.absoluteFile.parentFile ?: throw FileFaultException(FileFault.MISSING)
        if (!folder(parent)) throw FileFaultException(FileFault.NO_ACCESS, parent.path)
        if (size > limits.getOrPut(parent.path) { sizeLimit(parent) }) throw FileFaultException(FileFault.TOO_BIG)
        val target = host.place(to, size, modified) ?: return null
        still(from, was)
        host.onItem(from.name)
        val part = File.createTempFile(".droiddeck-", ".part", parent)
        val (placed, over, mark) = try {
            FileInputStream(from).channel.use { input ->
                FileOutputStream(part).channel.use { output ->
                    var at = 0L
                    while (true) {
                        host.checkpoint()
                        val sent = input.transferTo(at, CHUNK, output)
                        if (sent <= 0) break
                        at += sent
                        host.onBytes(sent)
                    }
                    if (at < input.size()) throw IOException("Copied $at of ${input.size()} bytes")
                }
            }
            copyMode(from, part)
            if (modified > 0) part.setLastModified(modified)
            host.checkpoint()
            host.commit(part, target)
        } finally {
            part.delete()
        }
        made[placed] = mark
        if (record && !over) landed += from to placed
        if (moving) {
            waiting += Copied(from, placed, source, mark)
            waitingBytes += size
            if (waiting.size >= SETTLE_FILES || waitingBytes >= batch) settle()
        }
        return placed
    }

    private fun copyMode(from: File, to: File) {
        try {
            val mode = HashSet(Files.getPosixFilePermissions(from.toPath()))
            mode += PosixFilePermission.OWNER_READ
            mode += PosixFilePermission.OWNER_WRITE
            Files.setPosixFilePermissions(to.toPath(), mode)
        } catch (_: Exception) {
            // Shared storage has one fixed mode for everything.
        }
    }

    /** Removes the sources of the copies made so far, after the copies have reached the disk. */
    fun settle() {
        if (waiting.isEmpty()) return
        val all = ArrayList(waiting)
        waiting.clear()
        waitingBytes = 0
        val synced = sync()
        val flushed = HashSet<File>()
        for (one in all.filter { it.to != null }) {
            if (!synced && FileNames.exists(one.to!!) && !flush(one.to, flushed)) {
                keep(one.from, FileFaultException(FileFault.NO_ACCESS))
                continue
            }
            val copy = Look(one.to!!)
            val source = Look(one.from)
            val ours = try {
                copy.mark != null && source.mark != null && stillCopied(one, source.mark, copy.mark)
            } catch (_: CancellationException) {
                // Not known to be whole, so both stay.
                landed.removeAll { it.first == one.from }
                interrupted = true
                continue
            }
            // Nothing in this app can change either of the two between this look and the removal.
            FileNames.naming {
                // Without a stamp a write in between would not show.
                val told = copy.stamp != null && source.stamp != null
                if (!ours || Look(one.to) != copy || Look(one.from) != source || !told && !alike(one.from, one.to)) keep(one.from, FileFaultException(FileFault.CHANGED))
                else runCatching { Files.deleteIfExists(one.from.toPath()) }.onFailure { keep(one.from, it) }
            }
        }
        for (one in all.filter { it.to == null }) {
            if (one.from.list()?.isEmpty() != true) continue
            if (!synced && one.into?.let { flush(it, flushed) } == false || !one.from.delete()) failed(one.from.path, FileFaultException(FileFault.NO_ACCESS)) else if (one.merged) merged += one.from
        }
        changed()
    }

    /** A file on the disk is still lost when its name in the folder is not there as well. */
    private fun flush(copy: File, done: MutableSet<File>): Boolean {
        if (!force(copy)) return false
        for (dir in generateSequence(copy.absoluteFile.parentFile) { it.parentFile }) {
            if (dir !in done && !force(dir)) return false
            done += dir
            if (dir !in created) return true
        }
        return true
    }

    /** With the original still there, moving the copy back would only make a second one. */
    private fun keep(from: File, why: Throwable) {
        landed.removeAll { it.first == from }
        failed(from.path, why)
    }

    private fun stillCopied(one: Copied, source: FileMark, copy: FileMark): Boolean {
        val to = one.to!!
        val read = one.source ?: return false
        val put = one.mark ?: return false
        // The same contents do not make another file the one that was copied.
        if (FileMark.lasting(one.from) && source.id != read.id || FileMark.lasting(to) && copy.id != put.id) return false
        if (FileOps.isSymlink(one.from)) return alike(one.from, to)
        // FAT keeps times to two seconds, and may only round them once the file has left memory.
        if (source.size != read.size || abs(source.modified - read.modified) > 2000 || copy.size != put.size || abs(copy.modified - put.modified) > 2000) return false
        // No date proves that nothing was written, because whoever writes can put the old one back.
        // Stops when cancelled only where it takes long.
        return alike(one.from, to) { source.size > batch && host.cancelled }
    }

    fun remove(file: File) {
        host.checkpoint()
        if (file.isDirectory && !FileOps.isSymlink(file)) {
            // The Linux side keeps some folders read-only, which stops their contents being deleted.
            if (!file.canWrite()) file.setWritable(true, true)
            val children = file.listFiles() ?: run { file.setReadable(true, true); file.listFiles() } ?: return failed(file.path, FileFaultException(FileFault.NO_ACCESS))
            children.forEach(::remove)
        }
        host.onItem(file.name)
        try {
            Files.delete(file.toPath())
        } catch (e: java.nio.file.DirectoryNotEmptyException) {
            // What is left inside has already been reported.
        } catch (e: Exception) {
            failed(file.path, e)
        }
    }

    companion object {
        /** Whether both hold the same: files by their contents, links by where they lead, and folders by all that is in them. */
        fun alike(a: File, b: File, cancelled: () -> Boolean = { false }): Boolean = try {
            when {
                FileOps.isSymlink(a) || FileOps.isSymlink(b) -> Files.readSymbolicLink(a.toPath()) == Files.readSymbolicLink(b.toPath())
                a.isDirectory -> {
                    val names = a.list()?.toSet()
                    names != null && names == b.list()?.toSet() && names.all { alike(File(a, it), File(b, it), cancelled) }
                }
                else -> sameContent(a, b, cancelled)
            }
        } catch (_: IOException) {
            false
        }

        private fun sameContent(a: File, b: File, cancelled: () -> Boolean): Boolean = FileInputStream(a).use { one ->
            FileInputStream(b).use { other ->
                val left = java.io.DataInputStream(one)
                val right = java.io.DataInputStream(other)
                val mine = ByteArray(COMPARED)
                val theirs = ByteArray(COMPARED)
                var rest = a.length()
                while (rest > 0) {
                    if (cancelled()) throw CancellationException()
                    val next = minOf(rest, COMPARED.toLong()).toInt()
                    left.readFully(mine, 0, next)
                    right.readFully(theirs, 0, next)
                    if (!mine.contentEquals(theirs)) return false
                    rest -= next
                }
                one.read() < 0 && other.read() < 0
            }
        }

        private const val CHUNK = 4L * 1024 * 1024
        private const val COMPARED = 256 * 1024
        private const val SETTLE_FILES = 1000
        /** Few enough that most of it is still in memory when it is compared. */
        private const val SETTLE_BYTES = 1024L * 1024 * 1024
        private const val FAT_LIMIT = 4L * 1024 * 1024 * 1024 - 1

        private fun sync(): Boolean = runCatching {
            val process = ProcessBuilder("/system/bin/sync").redirectErrorStream(true).start()
            process.waitFor(60, TimeUnit.SECONDS) && process.exitValue() == 0
        }.getOrDefault(false)

        /** A link has no contents of its own, only its name in the folder. */
        internal fun onDisk(file: File): Boolean = FileOps.isSymlink(file) || runCatching {
            FileChannel.open(file.toPath(), if (file.isDirectory) StandardOpenOption.READ else StandardOpenOption.WRITE).use { it.force(true) }
        }.isSuccess

        fun same(a: File, b: File): Boolean = runCatching { a.canonicalPath == b.canonicalPath }.getOrDefault(a.absolutePath == b.absolutePath) ||
            runCatching { Files.isSameFile(a.toPath(), b.toPath()) && !FileOps.isSymlink(a) && !FileOps.isSymlink(b) }.getOrDefault(false)

        fun within(child: File, folder: File): Boolean = isWithin(child, folder)

        fun sameVolume(from: File, to: File): Boolean {
            val near = generateSequence(to.absoluteFile.parentFile) { it.parentFile }.firstOrNull { it.exists() } ?: return true
            return runCatching { Os.lstat(from.path).st_dev == Os.stat(near.path).st_dev }.getOrDefault(true)
        }

        /** Shared storage hides the card's own format, which only the mount underneath names. */
        internal fun sizeLimit(dir: File, mounts: List<StorageRoots.MountPoint> = mounts()): Long {
            val volume = dir.absolutePath.removePrefix("/storage/").substringBefore('/').takeIf { dir.absolutePath.startsWith("/storage/") } ?: return Long.MAX_VALUE
            return if (mounts.any { it.target.name == volume && it.type == "vfat" }) FAT_LIMIT else Long.MAX_VALUE
        }

        private fun mounts() = runCatching { StorageRoots.parseMountPoints(File("/proc/mounts").readText()) }.getOrDefault(emptyList())
    }
}
