package com.droiddeck.launcher.files

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.zip.CRC32
import kotlin.math.abs

/**
 * What a file was when a task made it. Something else that has taken its name since does not match. [inside] stands for
 * what a folder held then: everything below it, or without [deep] only what lies directly in it. [sample] stands for the
 * two ends of a file where its inode says nothing.
 */
internal data class FileMark(val id: String?, val size: Long, val modified: Long, val inside: Long? = null, val deep: Boolean = true, val sample: Long? = null) {
    private val isFolder: Boolean get() = size == FOLDER

    fun holds(file: File): Boolean {
        val now = of(file) ?: return false
        // FAT keeps times to two seconds.
        return now.size == size && abs(now.modified - modified) <= 2000 && (now.id == id || !lasting(file)) && now.sample == sample && (inside == null || inside == tree(file, deep))
    }

    /** For a folder that was renamed to [file]. Where its inode can change, it is told by the names in it. */
    fun renamed(file: File): FileMark = if (isFolder && !lasting(file)) holding(tree(file, deep = false), deep = false) else this

    /** A folder that could not be read matches nothing. */
    private fun holding(inside: Long?, deep: Boolean): FileMark = if (inside == null) copy(size = UNREAD) else copy(inside = inside, deep = deep)

    companion object {
        private const val FOLDER = -1L
        private const val UNREAD = -3L
        private const val SAMPLED = 64 * 1024

        /** A folder is told by its inode alone, because its date moves with whatever is put into it. */
        fun of(file: File): FileMark? = of(file, lasting(file))

        private fun of(file: File, steady: Boolean): FileMark? {
            val path = file.toPath()
            val own = runCatching { Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS) }.getOrNull() ?: return null
            val id = runCatching { Files.readAttributes(path, "unix:dev,ino", LinkOption.NOFOLLOW_LINKS).let { "${it["dev"]}:${it["ino"]}" } }.getOrNull()
            if (own.isDirectory) return FileMark(id, FOLDER, 0)
            val sample = if (steady || !own.isRegularFile) null else sample(file) ?: return null
            return FileMark(id, own.size(), own.lastModifiedTime().toMillis(), sample = sample)
        }

        /** The whole file would take as long to read as it took to copy. */
        private fun sample(file: File): Long? = runCatching {
            RandomAccessFile(file, "r").use { input ->
                val sum = CRC32()
                val buffer = ByteArray(SAMPLED)
                for (at in setOf(0L, (input.length() - SAMPLED).coerceAtLeast(0))) {
                    input.seek(at)
                    val size = minOf(input.length() - at, SAMPLED.toLong()).toInt()
                    input.readFully(buffer, 0, size)
                    sum.update(buffer, 0, size)
                }
                sum.value
            }
        }.getOrNull()

        fun whole(file: File): FileMark? = of(file)?.let { if (it.isFolder) it.holding(tree(file), deep = true) else it }

        /** Cards are mostly FAT, which makes up new inode numbers whenever a file is read again. */
        fun lasting(file: File): Boolean = file.absolutePath.let { !it.startsWith("/storage/") || it.startsWith("/storage/emulated/") }

        /** Changes with every write, even one that puts the old date back. Null where that cannot be told. */
        fun stamp(file: File): String? = runCatching { Files.readAttributes(file.toPath(), "unix:size,lastModifiedTime,ino,ctime", LinkOption.NOFOLLOW_LINKS).toSortedMap().toString() }.getOrNull()

        /**
         * For taking an original away for good, where every write since [file] was read has to show. Cards tell too little
         * about a file, and may round its date later, so there all of it is read instead. Null when something cannot be read.
         */
        fun exact(file: File, cancelled: () -> Boolean = { false }): String? {
            val steady = lasting(file)
            val sum = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(SAMPLED)
            fun step(one: File) {
                if (cancelled()) throw CancellationException()
                val stamp = if (steady) stamp(one) else null
                val path = one.toPath()
                val own = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                val facts = if (own.isDirectory) "folder" else "${own.size()}|${if (steady) own.lastModifiedTime() else ""}"
                sum.update("${one.path.length}|${one.path}|$facts|$stamp\n".toByteArray())
                if (own.isDirectory) (one.listFiles() ?: throw IOException(one.path)).sorted().forEach(::step)
                else if (stamp == null && own.isRegularFile) one.inputStream().use { input ->
                    while (true) {
                        if (cancelled()) throw CancellationException()
                        val read = input.read(buffer)
                        if (read < 0) break
                        sum.update(buffer, 0, read)
                    }
                }
            }
            return try {
                step(file)
                sum.digest().joinToString("") { "%02x".format(it) }
            } catch (_: IOException) {
                null
            }
        }

        /** The marks of [tops], where a folder counts with whatever of [made] is in it and in none of the others. */
        fun gather(tops: Collection<File>, made: Map<File, FileMark>): Map<File, FileMark> {
            val all = tops.toHashSet()
            val sums = HashMap<File, Long>()
            for ((file, mark) in made) {
                if (file in all) continue
                val top = generateSequence(file.parentFile) { it.parentFile }.firstOrNull { it in all } ?: continue
                sums[top] = (sums[top] ?: 0L) + part(top, file, mark, lasting(top))
            }
            return tops.mapNotNull { top -> made[top]?.let { top to if (it.isFolder) it.copy(inside = sums[top] ?: 0L) else it } }.toMap()
        }

        /** Adding the parts up gives the same for the same content in any order. Null when a folder cannot be read. */
        private fun tree(top: File, deep: Boolean = true): Long? {
            val steady = lasting(top)
            var sum = 0L
            val waiting = ArrayDeque(listOf(top))
            while (waiting.isNotEmpty()) {
                for (file in waiting.removeFirst().listFiles() ?: return null) {
                    val mark = of(file, steady) ?: return null
                    sum += part(top, file, mark, steady)
                    if (deep && mark.isFolder) waiting += file
                }
            }
            return sum
        }

        private fun part(top: File, file: File, mark: FileMark, steady: Boolean): Long {
            var hash = -0x340d631b7bdddcdbL
            val text = file.path.substring(top.path.length) + "|" + mark.size + "|" + Math.floorDiv(mark.modified, 2000L) + "|" + if (steady) mark.id else mark.sample
            for (char in text) hash = (hash xor char.code.toLong()) * 0x100000001b3L
            hash = (hash xor (hash ushr 32)) * -0x61c8864680b583ebL
            return hash xor (hash ushr 29)
        }
    }
}
