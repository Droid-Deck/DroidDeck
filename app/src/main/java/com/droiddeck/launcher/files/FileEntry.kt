package com.droiddeck.launcher.files

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes

/** One row of a listing, read once off the main thread. [inner] is the path inside the archive for an archive's entries. */
internal data class FileEntry(
    val file: File,
    val name: String,
    val isDirectory: Boolean,
    val size: Long,
    val modified: Long,
    val link: String? = null,
    val broken: Boolean = false,
    val inner: String? = null,
    val encrypted: Boolean = false,
    val trashId: String? = null,
    val origin: File? = null,
    /** Who the entry belongs to when its own name does not say. */
    val note: String? = null,
) {
    val key: String get() = trashId ?: if (inner != null) file.path + ARCHIVE_MARK + inner else file.path
    val hidden: Boolean get() = name.startsWith(".")
    val extension: String get() = FileKinds.extension(name)
    /** An ordinary file or folder, which this app can read and write itself. */
    val isPlain: Boolean get() = inner == null && trashId == null && !ProtectedFiles.covers(file)
    val kind: FileKind get() = if (isDirectory) FileKind.FOLDER else FileKinds.of(name)

    companion object {
        const val ARCHIVE_MARK = "!/"

        fun of(file: File): FileEntry? {
            val path = file.toPath()
            val own = runCatching { Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS) }.getOrNull() ?: return null
            if (!own.isSymbolicLink) return FileEntry(file, file.name, own.isDirectory, own.size(), own.lastModifiedTime().toMillis())
            val target = runCatching { Files.readSymbolicLink(path).toString() }.getOrDefault("")
            val real = runCatching { Files.readAttributes(path, BasicFileAttributes::class.java) }.getOrNull()
            return FileEntry(
                file, file.name, real?.isDirectory == true, real?.size() ?: 0L, (real ?: own).lastModifiedTime().toMillis(),
                link = target, broken = real == null,
            )
        }
    }
}

internal enum class SortBy(val id: String) {
    NAME("name"), DATE("date"), SIZE("size"), TYPE("type");

    companion object { fun of(id: String?) = entries.firstOrNull { it.id == id } ?: NAME }
}

internal data class ListOptions(
    val sort: SortBy = SortBy.NAME,
    val descending: Boolean = false,
    val foldersFirst: Boolean = true,
    val showHidden: Boolean = true,
)

internal object FileListing {
    /** Null when the folder cannot be read, which is not the same as an empty one. */
    fun read(dir: File): List<FileEntry>? = dir.listFiles()?.mapNotNull(FileEntry::of)

    fun arrange(entries: List<FileEntry>, options: ListOptions, folderSizes: Map<String, Long> = emptyMap()): List<FileEntry> =
        entries.filter { options.showHidden || !it.hidden }.sortedWith(comparator(options, folderSizes))

    fun comparator(options: ListOptions, folderSizes: Map<String, Long> = emptyMap()): Comparator<FileEntry> {
        val byName = Comparator<FileEntry> { a, b -> compareNatural(a.name, b.name) }
        val base: Comparator<FileEntry> = when (options.sort) {
            SortBy.NAME -> byName
            SortBy.DATE -> compareBy<FileEntry> { it.modified }.then(byName)
            SortBy.SIZE -> compareBy<FileEntry> { if (it.isDirectory) folderSizes[it.key] ?: -1L else it.size }.then(byName)
            SortBy.TYPE -> compareBy<FileEntry> { it.extension }.then(byName)
        }
        val directed = if (options.descending) base.reversed() else base
        return if (options.foldersFirst) compareBy<FileEntry> { if (it.isDirectory) 0 else 1 }.then(directed) else directed
    }

    /** Orders runs of digits by value, so "Disc 2" comes before "Disc 10". */
    fun compareNatural(a: String, b: String): Int {
        var i = 0
        var j = 0
        while (i < a.length && j < b.length) {
            if (a[i] in '0'..'9' && b[j] in '0'..'9') {
                var endA = i
                while (endA < a.length && a[endA] in '0'..'9') endA++
                var endB = j
                while (endB < b.length && b[endB] in '0'..'9') endB++
                val numA = a.substring(i, endA).trimStart('0')
                val numB = b.substring(j, endB).trimStart('0')
                if (numA.length != numB.length) return numA.length - numB.length
                val order = numA.compareTo(numB)
                if (order != 0) return order
                i = endA
                j = endB
            } else {
                val order = a[i].lowercaseChar().compareTo(b[j].lowercaseChar())
                if (order != 0) return order
                i++
                j++
            }
        }
        val left = (a.length - i) - (b.length - j)
        return if (left != 0) left else a.compareTo(b)
    }
}
