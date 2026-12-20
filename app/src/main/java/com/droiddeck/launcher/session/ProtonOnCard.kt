package com.droiddeck.launcher.session

import android.content.Context
import android.os.Environment
import android.os.StatFs
import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * Keeps the Windows half of DroidDeck-Proton (PE DLLs, DXVK, fonts, Gecko) on the SD card, behind symlinks in each
 * build's folder. Android mounts cards noexec and exFAT holds no symlinks, so only folders with neither ELF files nor
 * symlinks move: Wine reads PE files into memory, which a noexec mount allows.
 */
object ProtonOnCard {
    private const val TAG = "ProtonOnCard"
    const val FOLDER = "proton"
    private const val COPYING = ".dd-copying"
    private const val LEAVING = ".dd-leaving"
    private const val MIN_BYTES = 1L shl 20
    private const val SPARE_BYTES = 256L shl 20
    private val ROOTS = listOf("files/lib/wine", "files/share")

    // Proton copies the template prefix into every new prefix and keeps directory links as links,
    // so a moved folder there would tie each new prefix to the card.
    private fun template(name: String) = name.startsWith("default_pfx")
    private val ELF = byteArrayOf(0x7f, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte())

    class NoSpace(val needed: Long) : IOException("needs $needed bytes free")

    /** The card folder Proton's files go to, or null while no removable card is mounted. */
    fun card(context: Context): File? {
        val primary = context.getExternalFilesDir(null)?.absolutePath
        return context.getExternalFilesDirs(null).orEmpty().filterNotNull().firstOrNull { dir ->
            dir.absolutePath != primary && !dir.absolutePath.startsWith("/storage/emulated/") &&
                runCatching { Environment.getExternalStorageState(dir) == Environment.MEDIA_MOUNTED }.getOrDefault(false)
        }?.let { File(it, FOLDER) }
    }

    /** Host folders proot must show at the same path, so the links resolve inside the guest too. */
    @JvmStatic
    fun bindPaths(context: Context): List<String> = listOfNotNull(card(context)?.takeIf { it.isDirectory }?.path)

    private fun real(f: File) = Files.isDirectory(f.toPath(), LinkOption.NOFOLLOW_LINKS)

    private fun link(f: File): Path? = runCatching { Files.readSymbolicLink(f.toPath()) }.getOrNull()

    // Proton's own links are relative; the ones this makes point at the card by absolute path.
    private fun onCard(build: File, target: Path) = target.isAbsolute && !target.startsWith(build.toPath())

    private class Scan(var bytes: Long = 0, var clean: Boolean = true)

    private fun scan(dir: File, into: Scan = Scan()): Scan {
        val children = dir.listFiles() ?: return into.also { it.clean = false }
        val head = ByteArray(4)
        for (c in children) {
            val path = c.toPath()
            when {
                Files.isSymbolicLink(path) -> into.clean = false
                real(c) -> scan(c, into)
                Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) -> {
                    into.bytes += c.length()
                    val n = runCatching { FileInputStream(c).use { it.read(head) } }.getOrDefault(-1)
                    if (n == 4 && head.contentEquals(ELF)) into.clean = false
                }
                else -> into.clean = false
            }
            if (!into.clean) return into
        }
        return into
    }

    /** The folders of [build] that can move, relative to it: the largest ones with no ELF file and no symlink. */
    internal fun movable(build: File): List<String> {
        val out = ArrayList<String>()
        fun visit(dir: File, rel: String, depth: Int) {
            if (dir.name.endsWith(COPYING) || dir.name.endsWith(LEAVING) || template(dir.name)) return
            val s = scan(dir)
            if (s.clean) {
                if (s.bytes >= MIN_BYTES) out += rel
                return
            }
            if (depth >= 5) return
            dir.listFiles()?.filter { real(it) }?.sortedBy { it.name }?.forEach { visit(it, "$rel/${it.name}", depth + 1) }
        }
        for (root in ROOTS) File(build, root).listFiles()?.filter { real(it) }?.sortedBy { it.name }?.forEach { visit(it, "$root/${it.name}", 1) }
        return out
    }

    /** The folders of [build] that are links to a card, relative to it, with their targets. */
    internal fun moved(build: File): Map<String, File> {
        val out = LinkedHashMap<String, File>()
        fun visit(dir: File, rel: String, depth: Int) {
            for (c in dir.listFiles().orEmpty().sortedBy { it.name }) {
                val target = link(c)
                if (target != null) { if (onCard(build, target)) out["$rel/${c.name}"] = target.toFile(); continue }
                if (depth < 5 && real(c)) visit(c, "$rel/${c.name}", depth + 1)
            }
        }
        for (root in ROOTS) File(build, root).takeIf { real(it) }?.let { visit(it, root, 1) }
        return out
    }

    /** Whether a build has folders on a card that is not there now. */
    fun missing(context: Context): Boolean =
        ProtonExtras.ownBuildDirs(context).any { build -> moved(build).values.any { !it.isDirectory } }

    private fun copyTree(from: File, to: File, cancelled: () -> Boolean, counted: (Long) -> Unit) {
        val base = from.toPath()
        Files.walk(base).use { paths ->
            for (p in paths) {
                if (cancelled()) throw InterruptedIOException("cancelled")
                val dest = to.toPath().resolve(base.relativize(p).toString())
                if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) Files.createDirectories(dest)
                else {
                    Files.copy(p, dest, StandardCopyOption.REPLACE_EXISTING)
                    counted(Files.size(p))
                }
            }
        }
    }

    private fun sameTree(a: File, b: File): Boolean {
        fun listing(root: File) = root.walkTopDown().filter { it.isFile }.associate { it.relativeTo(root).invariantSeparatorsPath to it.length() }
        return listing(a) == listing(b)
    }

    /** Finishes or undoes a move that was cut short inside [build], so each folder is either inside or a link again. */
    internal fun recover(build: File) {
        val found = ArrayList<File>()
        fun visit(dir: File, depth: Int) {
            for (c in dir.listFiles().orEmpty()) {
                if (!real(c)) continue
                if (c.name.endsWith(LEAVING) || c.name.endsWith(COPYING)) found += c
                else if (depth < 5) visit(c, depth + 1)
            }
        }
        for (root in ROOTS) File(build, root).takeIf { real(it) }?.let { visit(it, 1) }
        run {
            found.sortedBy { !it.name.endsWith(LEAVING) }.forEach { aside ->
                    val home = File(aside.path.removeSuffix(LEAVING).removeSuffix(COPYING))
                    val present = home.exists() || Files.isSymbolicLink(home.toPath())
                    // A folder moved aside (LEAVING) is whole; a copy back (COPYING) is whole only once its link is gone.
                    if (!present && aside.renameTo(home)) Log.w(TAG, "put back $home after an interrupted move")
                    else aside.deleteRecursively()
                }
        }
    }

    private fun swap(place: () -> Unit) = synchronized(SessionState.startLock) {
        if (SessionState.running) throw InterruptedIOException("a session started")
        place()
    }

    /** Moves every movable folder of [build] into [card]; returns the bytes moved. */
    fun moveOut(build: File, card: File, cancelled: () -> Boolean = { false }, counted: (Long) -> Unit = {}): Long {
        val folders = movable(build)
        val bytes = folders.sumOf { scan(File(build, it)).bytes }
        if (bytes == 0L) return 0
        card.mkdirs()
        val free = runCatching { StatFs(card.path).availableBytes }.getOrDefault(card.usableSpace)
        if (free < bytes + SPARE_BYTES) throw NoSpace(bytes + SPARE_BYTES)
        for (rel in folders) {
            val inside = File(build, rel)
            val dest = File(card, "${build.name}/$rel")
            val part = File(dest.path + COPYING)
            part.deleteRecursively()
            dest.deleteRecursively()
            part.parentFile?.mkdirs()
            copyTree(inside, part, cancelled, counted)
            if (!sameTree(inside, part)) throw IOException("the copy of $rel on the card does not match")
            if (!part.renameTo(dest)) throw IOException("cannot name the copy of $rel on the card")
            val leaving = File(inside.path + LEAVING)
            swap {
                if (!inside.renameTo(leaving)) throw IOException("cannot move $rel aside")
                try {
                    Files.createSymbolicLink(inside.toPath(), dest.toPath())
                } catch (e: IOException) {
                    leaving.renameTo(inside)
                    throw e
                }
            }
            leaving.deleteRecursively()
        }
        return bytes
    }

    /** Brings every folder of [build] that is on a card back inside it; returns the bytes brought back. */
    fun bringBack(build: File, cancelled: () -> Boolean = { false }, counted: (Long) -> Unit = {}): Long {
        val links = moved(build)
        val missing = links.filterValues { !it.isDirectory }.keys
        if (missing.isNotEmpty()) throw IOException("the card that holds ${missing.first()} is not there")
        val bytes = links.values.sumOf { scan(it).bytes }
        val free = runCatching { StatFs(build.path).availableBytes }.getOrDefault(build.usableSpace)
        if (free < bytes + SPARE_BYTES) throw NoSpace(bytes + SPARE_BYTES)
        for ((rel, target) in links) {
            val inside = File(build, rel)
            val part = File(inside.path + COPYING)
            part.deleteRecursively()
            copyTree(target, part, cancelled, counted)
            if (!sameTree(target, part)) throw IOException("the copy of $rel does not match the card")
            swap {
                Files.delete(inside.toPath())
                if (!part.renameTo(inside)) {
                    Files.createSymbolicLink(inside.toPath(), target.toPath())
                    throw IOException("cannot put $rel back")
                }
            }
            target.deleteRecursively()
        }
        return bytes
    }

    /** Removes card folders of builds that are gone, and copies an interrupted move left behind. */
    fun prune(card: File, builds: Collection<File>) {
        val kept = builds.map { it.name }.toSet()
        card.listFiles()?.forEach { if (it.name !in kept) it.deleteRecursively() }
        for (build in builds) {
            File(card, build.name).walkTopDown().filter { it.isDirectory && it.name.endsWith(COPYING) }.toList()
                .forEach { it.deleteRecursively() }
        }
    }

    /**
     * Moves every DroidDeck-Proton build to the card ([on]) or back. Returns the bytes moved; throws [NoSpace] or an
     * [IOException] that says what stopped it.
     */
    fun apply(context: Context, on: Boolean, cancelled: () -> Boolean = { false }, onProgress: (Int) -> Unit = {}): Long {
        if (ProtonExtras.heldBySave(context)) throw IOException("a saved session holds Proton's files")
        val builds = ProtonExtras.ownBuildDirs(context)
        builds.forEach(::recover)
        val total = builds.sumOf { b ->
            if (on) movable(b).sumOf { scan(File(b, it)).bytes } else moved(b).values.sumOf { scan(it).bytes }
        }.coerceAtLeast(1)
        var done = 0L
        var shown = -1
        val counted = { n: Long ->
            done += n
            val pct = (done * 100 / total).toInt().coerceAtMost(100)
            if (pct != shown) { shown = pct; onProgress(pct) }
        }
        var bytes = 0L
        if (on) {
            val card = card(context) ?: throw IOException("no SD card")
            for (b in builds) bytes += moveOut(b, card, cancelled, counted)
            prune(card, builds)
        } else {
            for (b in builds) bytes += bringBack(b, cancelled, counted)
            card(context)?.let { prune(it, emptyList()) }
        }
        Log.i(TAG, "${if (on) "moved" else "brought back"} $bytes bytes of ${builds.size} build(s)")
        return bytes
    }

    /** After a DroidDeck-Proton install or removal: moves new builds out while the option is on, and tidies the card. */
    fun follow(context: Context) {
        if (!SessionPrefs.protonOnCard(context) || SessionState.running) return
        runCatching { apply(context, on = true) }.onFailure { Log.w(TAG, "kept new Proton files inside", it) }
    }
}
