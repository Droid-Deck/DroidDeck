package com.droiddeck.launcher.files

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import kotlin.math.abs

/** What a file was when a task made it. Something else that has taken its name since does not match. */
internal data class FileMark(val id: String?, val size: Long, val modified: Long) {
    fun holds(file: File): Boolean {
        val now = of(file) ?: return false
        // FAT keeps times to two seconds.
        return now.size == size && abs(now.modified - modified) <= 2000 && (now.id == id || !lasting(file))
    }

    companion object {
        private const val FOLDER = -1L

        /** A folder is told by its inode alone, because its date moves with whatever is put into it. */
        fun of(file: File): FileMark? {
            val path = file.toPath()
            val own = runCatching { Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS) }.getOrNull() ?: return null
            val id = runCatching { Files.readAttributes(path, "unix:dev,ino", LinkOption.NOFOLLOW_LINKS).let { "${it["dev"]}:${it["ino"]}" } }.getOrNull()
            return if (own.isDirectory) FileMark(id, FOLDER, 0) else FileMark(id, own.size(), own.lastModifiedTime().toMillis())
        }

        /** Cards are mostly FAT, which makes up new inode numbers whenever a file is read again. */
        fun lasting(file: File): Boolean = file.absolutePath.let { !it.startsWith("/storage/") || it.startsWith("/storage/emulated/") }
    }
}
