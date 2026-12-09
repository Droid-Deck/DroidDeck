package com.droiddeck.launcher.ports

import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import java.io.File
import java.io.IOException
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

// Copies a PC game's files from where a store installed them to where its Android port reads them.
object PortData {
    enum class Shape { FOLDER, ZIP }

    // What to copy: the whole game folder, or the one file the port asks for.
    // [only]: the files and folders to take, each placed at the top of the target (as instructions such as "copy
    // `main.pak` and `properties`" mean); empty takes the whole game folder.
    class Plan(val source: File, val target: File, val shape: Shape, val only: List<File> = emptyList()) {
        val onlyFile: File? get() = only.singleOrNull()?.takeIf { it.isFile }
        val zipFile: File get() = if (target.name.endsWith(".zip", ignoreCase = true)) target else File(target.parentFile, target.name + ".zip")
        val result: File get() = if (shape == Shape.ZIP) zipFile else onlyFile?.let { File(target, it.name) } ?: target
    }

    fun storageRoot(): File = Environment.getExternalStorageDirectory()

    // The folder the catalog names, or a folder of DroidDeck's own under Download that the port's file picker can open.
    fun defaultTarget(port: PortCatalog.Port, need: PortCatalog.DataNeed?, root: File = storageRoot()): File =
        need?.path?.let { File(root, it) } ?: File(root, "Download/DroidDeck Ports/${safeName(port.game.ifBlank { port.name })}")

    internal fun safeName(name: String): String = name.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), " ").replace(Regex("\\s+"), " ").trim().ifEmpty { "Game" }

    // Android keeps other apps' Android/data and Android/obb folders from every app but the owner since Android 11.
    fun isPrivateAppFolder(path: String?): Boolean {
        val p = path?.trim('/')?.lowercase() ?: return false
        return p.startsWith("android/data/") || p.startsWith("android/obb/") || p == "android/data" || p == "android/obb"
    }

    fun packageOfPrivateFolder(path: String?): String? =
        path?.trim('/')?.split('/')?.takeIf { it.size >= 3 && isPrivateAppFolder(path) }?.get(2)

    // A folder the copy can create and fill. Inside another app's Android/data or Android/obb folder only an
    // existing, writable folder of that app counts: from Android 11 the parent says nothing about it.
    fun canWrite(dir: File, root: File = storageRoot(), sdk: Int = android.os.Build.VERSION.SDK_INT): Boolean {
        val rel = dir.absolutePath.removePrefix(root.absolutePath).trim('/')
        val private = isPrivateAppFolder(rel) && sdk >= 30
        var d: File? = dir
        while (d != null && !d.exists()) d = d.parentFile
        if (d == null || !d.isDirectory) return false
        if (private && d.absolutePath.removePrefix(root.absolutePath).trim('/').split('/').size < 3) return false
        return d.canWrite()
    }

    // A folder picked with ACTION_OPEN_DOCUMENT_TREE, as a path: internal storage ("primary:") or a volume by its UUID.
    fun treeToFile(uri: Uri): File? {
        if (uri.authority != "com.android.externalstorage.documents") return null
        val id = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull() ?: return null
        val volume = id.substringBefore(':')
        val rel = id.substringAfter(':', "")
        val base = if (volume.equals("primary", ignoreCase = true)) storageRoot() else File("/storage/$volume")
        return if (rel.isEmpty()) base else File(base, rel)
    }

    fun plan(port: PortCatalog.Port, need: PortCatalog.DataNeed?, source: File, target: File, shape: Shape, named: List<String> = emptyList()): Plan {
        val only = need?.fileName?.let { PortMatch.locate(source, it) }?.takeIf { it.isFile }
        if (only != null) return Plan(source, target, shape, listOf(only))
        return Plan(source, target, shape, named.mapNotNull { PortMatch.locate(source, it) }.distinct())
    }

    // Which of the names a port's instructions mention this copy of the game has, so the page can offer them alone.
    fun present(source: File, names: List<String>): List<String> = names.filter { PortMatch.locate(source, it) != null }

    class Item(val file: File, val rel: String, val size: Long)

    // One attribute read per entry: shared storage and SD cards go through FUSE, where each stat costs milliseconds.
    fun files(plan: Plan): List<Item> {
        val roots = plan.only.ifEmpty { null }
        val out = mutableListOf<Item>()
        if (roots == null) walk(plan.source, plan.source, out)
        else roots.forEach { r -> if (r.isFile) out += Item(r, r.name, r.length()) else walk(r, r.parentFile ?: r, out) }
        return out.distinctBy { it.rel }.sortedBy { it.rel }
    }

    private fun walk(dir: File, base: File, out: MutableList<Item>) {
        val root = base.toPath()
        java.nio.file.Files.walkFileTree(dir.toPath(), object : java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
            override fun visitFile(file: java.nio.file.Path, attrs: java.nio.file.attribute.BasicFileAttributes): java.nio.file.FileVisitResult {
                if (attrs.isRegularFile) out += Item(file.toFile(), root.relativize(file).toString().replace('\\', '/'), attrs.size())
                return java.nio.file.FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: java.nio.file.Path, exc: IOException): java.nio.file.FileVisitResult = java.nio.file.FileVisitResult.CONTINUE
        })
    }

    class Progress(val done: Long, val total: Long, val file: String)

    // Files already in the target with the same size are kept, so a stopped copy picks up where it was.
    fun copy(plan: Plan, cancelled: () -> Boolean = { false }, progress: (Progress) -> Unit = {}): File {
        val list = files(plan)
        if (list.isEmpty()) throw IOException("no files in ${plan.source}")
        val total = list.sumOf { it.size }
        var done = 0L
        val buf = ByteArray(1 shl 20)
        if (plan.shape == Shape.ZIP) {
            val zip = plan.zipFile
            zip.parentFile?.mkdirs()
            val part = File(zip.parentFile, zip.name + ".part")
            ZipOutputStream(part.outputStream().buffered(1 shl 20)).use { out ->
                out.setLevel(Deflater.BEST_SPEED)
                for (item in list) {
                    val file = item.file; val rel = item.rel
                    if (cancelled()) throw InterruptedException()
                    out.putNextEntry(ZipEntry(rel).apply { time = file.lastModified() })
                    file.inputStream().use { input ->
                        while (true) {
                            val n = input.read(buf); if (n < 0) break
                            out.write(buf, 0, n); done += n
                            progress(Progress(done, total, rel))
                            if (cancelled()) throw InterruptedException()
                        }
                    }
                    out.closeEntry()
                }
            }
            if (zip.exists()) zip.delete()
            if (!part.renameTo(zip)) throw IOException("could not write $zip")
            return zip
        }
        if (!plan.target.isDirectory && !plan.target.mkdirs()) throw IOException("could not create ${plan.target}")
        for (item in list) {
            val file = item.file; val rel = item.rel
            if (cancelled()) throw InterruptedException()
            val dest = File(plan.target, rel)
            if (dest.isFile && dest.length() == item.size) { done += item.size; progress(Progress(done, total, rel)); continue }
            dest.parentFile?.mkdirs()
            val part = File(dest.parentFile, dest.name + ".part")
            file.inputStream().use { input ->
                part.outputStream().use { out ->
                    while (true) {
                        val n = input.read(buf); if (n < 0) break
                        out.write(buf, 0, n); done += n
                        progress(Progress(done, total, rel))
                        if (cancelled()) throw InterruptedException()
                    }
                }
            }
            if (dest.exists()) dest.delete()
            if (!part.renameTo(dest)) throw IOException("could not write $dest")
            dest.setLastModified(file.lastModified())
        }
        return plan.result
    }
}
