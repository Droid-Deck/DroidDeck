package com.droiddeck.launcher.files

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.util.UUID

internal data class TrashedFile(val id: String, val slot: File, val file: File, val original: File, val deletedAt: Long)

/**
 * Deleted files wait in a hidden folder on the volume they were on, so deleting is a rename and never a copy.
 * Each one has a slot folder holding the file under its own name beside a record of where it came from.
 */
internal object FileTrash {
    const val FOLDER = ".droiddeck-trash"
    const val KEEP_DAYS = 30
    private const val RECORD = "record.json"
    private const val CONTENT = "content"
    private const val DAY_MS = 86_400_000L

    fun bins(context: Context): List<File> = buildList {
        add(File(context.filesDir, FOLDER))
        StorageRoots.list(context).forEach { add(File(it.dir, FOLDER)) }
        context.getExternalFilesDirs(null).orEmpty().filterNotNull().forEach { add(File(it, FOLDER)) }
    }.distinctBy { it.absolutePath }

    fun isInTrash(file: File): Boolean = generateSequence(file.absoluteFile) { it.parentFile }.any { it.name == FOLDER }

    /** Bins that could take [file] with a rename, the closest first. */
    internal fun binsFor(file: File, bins: List<File>): List<File> = bins.filter { bin ->
        val home = bin.parentFile?.absolutePath ?: return@filter false
        file.absolutePath.startsWith("$home/") || file.absolutePath.startsWith(home + File.separator)
    }.sortedByDescending { it.path.length }

    fun put(file: File, bins: List<File>, now: Long = System.currentTimeMillis()): TrashedFile {
        var last: Exception? = null
        for (bin in binsFor(file, bins)) {
            val slot = File(bin, "$now-${UUID.randomUUID().toString().take(8)}")
            val content = File(slot, CONTENT)
            try {
                if (!content.mkdirs()) throw IOException("Could not create ${content.path}")
                File(bin, ".nomedia").apply { if (!exists()) createNewFile() }
                File(slot, RECORD).writeText(JSONObject().put("path", file.absolutePath).put("at", now).toString())
                val kept = File(content, file.name)
                Files.move(file.toPath(), kept.toPath(), StandardCopyOption.ATOMIC_MOVE)
                return TrashedFile(slot.name, slot, kept, file.absoluteFile, now)
            } catch (e: Exception) {
                last = e
                if (content.list().isNullOrEmpty()) FileOps.delete(slot)
            }
        }
        val fault = last?.let(FileFault::of)
        throw if (fault == FileFault.MISSING || fault == FileFault.NO_ACCESS || fault == FileFault.READ_ONLY) last!! else FileFaultException(FileFault.NO_TRASH, last?.message)
    }

    fun list(bins: List<File>): List<TrashedFile> = bins.flatMap { bin -> bin.listFiles().orEmpty().filter { it.isDirectory }.mapNotNull(::read) }
        .distinctBy { it.id }.sortedByDescending { it.deletedAt }

    fun find(id: String, bins: List<File>): TrashedFile? = bins.map { File(it, id) }.firstOrNull { it.isDirectory }?.let(::read)

    private fun read(slot: File): TrashedFile? {
        val file = File(slot, CONTENT).listFiles()?.firstOrNull() ?: return null
        val record = runCatching { JSONObject(File(slot, RECORD).readText()) }.getOrNull()
        val at = record?.optLong("at") ?: slot.lastModified()
        // The record lies on shared storage, where anything can write, so it may only name a place on the bin's own volume.
        val home = slot.parentFile?.parentFile
        val original = record?.optString("path")?.takeIf { it.isNotEmpty() }?.let(::File)?.takeIf { home != null && isWithin(it, home) } ?: File(home, file.name)
        return TrashedFile(slot.name, slot, file, original, at)
    }

    /** Puts [item] back, beside anything that has since taken its name. */
    fun restore(item: TrashedFile): File {
        val parent = item.original.parentFile ?: throw FileFaultException(FileFault.MISSING)
        if (!parent.isDirectory && !parent.mkdirs()) throw FileFaultException(FileFault.NO_ACCESS, parent.path)
        val target = FileNames.put(item.file, item.original, over = false)
        FileOps.delete(item.slot)
        return target
    }

    fun purgeOld(bins: List<File>, now: Long = System.currentTimeMillis()): Int =
        list(bins).filter { now - it.deletedAt > KEEP_DAYS * DAY_MS }.count { FileOps.delete(it.slot) }
}

internal object FileNames {
    private val NUMBERED = Regex("^(.*) \\((\\d+)\\)$")
    /** The number of one part of a split archive. */
    private val PART = Regex("[.][0-9]{2,3}$")
    private const val MOST_CHARS = 120
    private const val MOST_BYTES = 200
    /** What a file system takes. */
    private const val MOST_NAME = 255
    private const val MOST_ENDING = 24
    private const val FORBIDDEN = "/\u0000"
    private const val FORBIDDEN_SHARED = "\\:*?\"<>|"

    fun exists(file: File): Boolean = Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)

    /** "a.tar.gz" splits before "tar.gz", so a second copy keeps opening as the same kind of file. */
    fun split(name: String, folder: Boolean = false): Pair<String, String> {
        if (folder) return name to ""
        val archive = ArchiveFormat.entries.flatMap { it.suffixes }.filter { it.contains('.') && name.lowercase().endsWith(".$it") }.maxByOrNull { it.length }
        val at = if (archive != null) name.length - archive.length - 1 else name.lastIndexOf('.')
        return if (at <= 0) name to "" else name.substring(0, at) to name.substring(at)
    }

    /** [wanted], or the first of "name (1)", "name (2)" that nothing has. */
    fun free(wanted: File, taken: (File) -> Boolean = ::exists): File {
        if (!taken(wanted)) return wanted
        val (stem, end) = split(wanted.name, wanted.isDirectory).let { if (it.second.toByteArray().size > MOST_NAME / 2) wanted.name to "" else it }
        val base = NUMBERED.find(stem)?.groupValues?.get(1) ?: stem
        return generateSequence(1) { it + 1 }.map { File(wanted.parentFile, fit(base, " ($it)$end", MOST_NAME)) }.first { !taken(it) }
    }

    private val turn = Any()

    /** Shared storage has no move that refuses to replace a file, so whatever gives a finished file its name takes turns. */
    inline fun <T> naming(block: () -> T): T = synchronized(turn, block)

    /** Gives [from] the name [wanted], or unless [over] is set the next free one if something has taken that by now. */
    fun put(from: File, wanted: File, over: Boolean): File = naming {
        val target = if (over) wanted else free(wanted)
        move(from, target)
        target
    }

    /** Takes the place of [target]. Shared storage goes on showing the date of a file that was replaced, until one is set. */
    fun move(from: File, target: File) {
        val date = if (exists(target) && !FileOps.isSymlink(from)) runCatching { Files.getLastModifiedTime(from.toPath()) }.getOrNull() else null
        Files.move(from.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
        date?.let { runCatching { Files.setLastModifiedTime(target.toPath(), it) } }
    }

    /** Null when [name] can be used in [dir]. Shared storage refuses more characters than Linux does. */
    fun problem(name: String, dir: File?): FileFault? = when {
        name.isBlank() || name == "." || name == ".." || name.any { it in FORBIDDEN } -> FileFault.BAD_NAME
        name.toByteArray().size > MOST_NAME -> FileFault.BAD_NAME
        dir != null && isShared(dir) && name.any { it in FORBIDDEN_SHARED || it < ' ' } -> FileFault.BAD_NAME
        else -> null
    }

    /** Makes a name another app gave us safe to create here. A long one keeps its ending, which tells what kind of file it is. */
    fun clean(name: String): String = name.substringAfterLast('/').map { if (it in FORBIDDEN || it in FORBIDDEN_SHARED || it < ' ') '_' else it }
        .joinToString("").trim().trimStart('.').let(::shorten).ifBlank { "file" }

    private fun shorten(name: String): String {
        if (name.length <= MOST_CHARS && name.toByteArray().size <= MOST_BYTES) return name
        val part = PART.find(name)?.value.orEmpty()
        val end = (split(name.dropLast(part.length)).second + part).takeIf { it.toByteArray().size <= MOST_ENDING }.orEmpty()
        return fit(name.dropLast(end.length).take(MOST_CHARS - end.length), end, MOST_BYTES)
    }

    /** [stem] and [end], with as much of the stem as [most] bytes leave room for. */
    private fun fit(stem: String, end: String, most: Int): String {
        var kept = stem
        while ((kept + end).toByteArray().size > most || kept.lastOrNull()?.isHighSurrogate() == true) kept = kept.dropLast(1)
        return kept + end
    }

    private fun isShared(dir: File) = dir.path.replace('\\', '/').let { it.startsWith("/storage/") || it.startsWith("/mnt/") || it.startsWith("/sdcard") }
}
