package com.droiddeck.launcher.files

import android.content.Context
import com.droiddeck.launcher.core.ArchivePaths
import java.io.File

/** Something a pane can show. */
internal sealed interface Place {
    val key: String
    /** For keeping a place between runs. A folder's own name can hold the mark an archive's [key] has. */
    val saved: String get() = key

    data class Folder(val dir: File) : Place {
        override val key: String get() = dir.path
        override val saved: String get() = FOLDER + dir.path
    }

    /** A folder inside an archive. [inner] is empty at its top. */
    data class Archive(val file: File, val inner: String = "") : Place {
        override val key: String get() = file.path + FileEntry.ARCHIVE_MARK + inner
        override val saved: String get() = ARCHIVE + file.path.length + ":" + file.path + inner
    }

    data object Trash : Place {
        override val key: String get() = "trash:"
    }

    companion object {
        private const val FOLDER = "folder:"
        private const val ARCHIVE = "archive:"

        fun parse(saved: String): Place = when {
            saved == Trash.saved -> Trash
            saved.startsWith(ARCHIVE) -> saved.removePrefix(ARCHIVE).let { rest ->
                val paths = rest.substringAfter(':')
                val length = rest.substringBefore(':').toInt()
                Archive(File(paths.take(length)), paths.drop(length))
            }
            else -> Folder(File(saved.removePrefix(FOLDER)))
        }

        /** One level up, or null at the top of [root]. */
        fun parent(place: Place, root: File): Place? = when (place) {
            is Folder -> if (canNavigateUp(place.dir, root)) place.dir.parentFile?.let(::Folder) else null
            is Archive -> if (place.inner.isEmpty()) place.file.parentFile?.let(::Folder) else Archive(place.file, place.inner.substringBeforeLast('/', ""))
            Trash -> null
        }

        /** The steps from [root] down to [place], for a breadcrumb trail. */
        fun trail(place: Place, root: File): List<Place> = generateSequence(place) { parent(it, root) }.toList().asReversed()
    }
}

/** Internal storage has several names. The explorer goes by one, so that a folder is the same place however it was reached. */
internal fun oneName(file: File): File {
    val alias = listOf("/sdcard", "/mnt/sdcard", "/storage/self/primary").firstOrNull { file.path == it || file.path.startsWith("$it/") } ?: return file
    return File(ExplorerState.INTERNAL + file.path.removePrefix(alias))
}

/** The volume, or the app's own files, that [dir] belongs to. Going up stops there. */
internal fun rootOf(context: Context, dir: File): File {
    val path = dir.absolutePath
    val internal = "/storage/emulated/0"
    if (path == internal || path.startsWith("$internal/")) return File(internal)
    if (path.startsWith("/storage/")) {
        val volume = path.removePrefix("/storage/").substringBefore('/')
        if (volume.isNotEmpty() && volume != "emulated" && volume != "self") return File("/storage/$volume")
    }
    val linux = com.droiddeck.launcher.runtime.LinuxRuntime.rootDir(context)
    if (path == linux.absolutePath || path.startsWith(linux.absolutePath + "/")) return linux
    val own = context.filesDir
    return generateSequence(dir) { it.parentFile }.firstOrNull { it == own || runCatching { it.canonicalPath == own.canonicalPath }.getOrDefault(false) } ?: dir
}

internal enum class ReadProblem { NEEDS_ALL_FILES, PROTECTED, UNREADABLE, MISSING, NEEDS_LINUX, NEEDS_PASSWORD, WRONG_PASSWORD, DAMAGED, UNSUPPORTED }

internal class Listing(val entries: List<FileEntry>, val problem: ReadProblem? = null)

internal object PlaceReader {
    private class Index(val stamp: Long, val size: Long, val items: List<ArchiveItem>)

    private val archives = object : LinkedHashMap<String, Index>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Index>) = size > 6
    }

    fun read(context: Context, place: Place, password: String? = null): Listing = when (place) {
        is Place.Folder -> folder(context, place.dir)
        is Place.Archive -> archive(context, place, password)
        Place.Trash -> Listing(FileTrash.list(FileTrash.bins(context)).mapNotNull { item ->
            FileEntry.of(item.file)?.copy(modified = item.deletedAt, trashId = item.id, origin = item.original)
        })
    }

    private val started = System.currentTimeMillis() - (android.os.SystemClock.elapsedRealtime() - android.os.Process.getStartElapsedRealtime())

    /** What is left from before this app was last started is nothing it still works on, and takes up space. */
    internal fun unfinished(entry: FileEntry) = entry.name.startsWith(".droiddeck-") && entry.name.endsWith(".part") && entry.modified >= started - 2000

    private fun folder(context: Context, dir: File): Listing {
        if (ProtectedFiles.covers(dir) && dir.list() == null) {
            if (!ProtectedFiles.ready(context)) return Listing(emptyList(), ReadProblem.PROTECTED)
            return try {
                Listing(ProtectedFiles.list(context, dir).orEmpty().filterNot(::unfinished))
            } catch (e: Exception) {
                Listing(emptyList(), if (FileFault.of(e) == FileFault.MISSING) ReadProblem.MISSING else ReadProblem.PROTECTED)
            }
        }
        FileListing.read(dir)?.let { all ->
            val shown = all.filterNot { it.name == FileTrash.FOLDER || unfinished(it) }
            val games = SteamFolders.names(dir)
            return Listing(if (games.isEmpty()) shown else shown.map { entry -> games[entry.name]?.let { entry.copy(note = it) } ?: entry })
        }
        return Listing(emptyList(), when {
            AllFilesAccess.missing() && AllFilesAccess.covers(dir.path) -> ReadProblem.NEEDS_ALL_FILES
            !dir.exists() -> ReadProblem.MISSING
            else -> ReadProblem.UNREADABLE
        })
    }

    private fun archive(context: Context, place: Place.Archive, password: String?): Listing = try {
        Listing(children(place.file, items(context, place.file, password), place.inner))
    } catch (e: ArchiveException) {
        Listing(emptyList(), when (e.reason) {
            ArchiveException.Reason.PASSWORD_NEEDED -> ReadProblem.NEEDS_PASSWORD
            ArchiveException.Reason.WRONG_PASSWORD -> ReadProblem.WRONG_PASSWORD
            ArchiveException.Reason.NEEDS_LINUX -> ReadProblem.NEEDS_LINUX
            ArchiveException.Reason.UNSUPPORTED -> ReadProblem.UNSUPPORTED
            ArchiveException.Reason.DAMAGED -> ReadProblem.DAMAGED
        })
    } catch (e: Exception) {
        Listing(emptyList(), if (place.file.exists()) ReadProblem.DAMAGED else ReadProblem.MISSING)
    }

    private fun items(context: Context, file: File, password: String?): List<ArchiveItem> {
        val stamp = file.lastModified()
        val size = file.length()
        synchronized(archives) { archives[file.path]?.takeIf { it.stamp == stamp && it.size == size } }?.let { return it.items }
        val items = Archives.list(context, file, password)
        synchronized(archives) { archives[file.path] = Index(stamp, size, items) }
        return items
    }

    /** Archives often leave out the folders their files are in, so those are made up from the paths. */
    internal fun children(archive: File, items: List<ArchiveItem>, inner: String): List<FileEntry> {
        val prefix = if (inner.isEmpty()) "" else "$inner/"
        val out = LinkedHashMap<String, FileEntry>()
        for (item in items) {
            val path = item.path.trimStart('/')
            if (!path.startsWith(prefix) || path.length == prefix.length) continue
            if (ArchivePaths.inside(archive, path) == null) continue
            val rest = path.substring(prefix.length)
            val name = rest.substringBefore('/')
            val whole = prefix + name
            val folder = item.isDirectory || rest.contains('/')
            val known = out[name]
            if (known == null || (rest == name && known.modified == 0L)) {
                out[name] = FileEntry(archive, name, folder || known?.isDirectory == true, if (folder) 0 else item.size, if (rest == name) item.modified else 0L,
                    link = item.link.takeIf { rest == name }, inner = whole, encrypted = item.encrypted && rest == name)
            }
        }
        return out.values.toList()
    }
}

internal fun isWithin(child: File, ancestor: File): Boolean {
    val c = runCatching { child.canonicalPath }.getOrDefault(child.absolutePath)
    val a = runCatching { ancestor.canonicalPath }.getOrDefault(ancestor.absolutePath)
    return c == a || c.startsWith(a + File.separator)
}
