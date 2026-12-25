package com.droiddeck.launcher.files

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import kotlin.math.abs

/**
 * What a file was when a task made it. Something else that has taken its name since does not match. [inside] stands for
 * what a folder held then: everything below it, or without [deep] only what lies directly in it.
 */
internal data class FileMark(val id: String?, val size: Long, val modified: Long, val inside: Long? = null, val deep: Boolean = true) {
    private val isFolder: Boolean get() = size == FOLDER

    fun holds(file: File): Boolean {
        val now = of(file) ?: return false
        // FAT keeps times to two seconds.
        return now.size == size && abs(now.modified - modified) <= 2000 && (now.id == id || !lasting(file)) && (inside == null || inside == tree(file, deep))
    }

    /** For a folder that was renamed to [file]. Where its inode can change, it is told by the names in it. */
    fun renamed(file: File): FileMark = if (isFolder && !lasting(file)) copy(inside = tree(file, deep = false), deep = false) else this

    companion object {
        private const val FOLDER = -1L

        /** A folder is told by its inode alone, because its date moves with whatever is put into it. */
        fun of(file: File): FileMark? {
            val path = file.toPath()
            val own = runCatching { Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS) }.getOrNull() ?: return null
            val id = runCatching { Files.readAttributes(path, "unix:dev,ino", LinkOption.NOFOLLOW_LINKS).let { "${it["dev"]}:${it["ino"]}" } }.getOrNull()
            return if (own.isDirectory) FileMark(id, FOLDER, 0) else FileMark(id, own.size(), own.lastModifiedTime().toMillis())
        }

        fun whole(file: File): FileMark? = of(file)?.let { if (it.isFolder) it.copy(inside = tree(file)) else it }

        /** Cards are mostly FAT, which makes up new inode numbers whenever a file is read again. */
        fun lasting(file: File): Boolean = file.absolutePath.let { !it.startsWith("/storage/") || it.startsWith("/storage/emulated/") }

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
                    val mark = of(file) ?: return null
                    sum += part(top, file, mark, steady)
                    if (deep && mark.isFolder) waiting += file
                }
            }
            return sum
        }

        private fun part(top: File, file: File, mark: FileMark, steady: Boolean): Long {
            var hash = -0x340d631b7bdddcdbL
            val text = file.path.substring(top.path.length) + "|" + mark.size + "|" + Math.floorDiv(mark.modified, 2000L) + "|" + if (steady) mark.id else ""
            for (char in text) hash = (hash xor char.code.toLong()) * 0x100000001b3L
            hash = (hash xor (hash ushr 32)) * -0x61c8864680b583ebL
            return hash xor (hash ushr 29)
        }
    }
}
