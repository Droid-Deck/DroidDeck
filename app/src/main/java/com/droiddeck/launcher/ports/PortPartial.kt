package com.droiddeck.launcher.ports

import java.io.File

internal object PortPartial {
    // A finished target is ready without declaring its incomplete ancestor or siblings ready.
    // Retain the earlier test builds' on-disk prefix for completed targets.
    private const val FILE_READY = "file-ready:"
    private const val FOLDER_READY = "folder-ready:"

    data class PendingEdits(val added: Set<String> = emptySet(), val removed: Set<String> = emptySet()) {
        fun applyTo(before: Set<String>): Set<String> = before - removed + added
    }

    fun isPartial(paths: Set<String>, path: String): Boolean {
        val file = File(path).absoluteFile
        for (ancestor in generateSequence(file) { it.parentFile }) {
            if (ancestor.path in paths) return true
            if (FOLDER_READY + ancestor.path in paths || (ancestor == file && FILE_READY + ancestor.path in paths)) return false
        }
        return false
    }

    // A whole-folder archive must not include incomplete children, even when its root is ready.
    fun isTreePartial(paths: Set<String>, path: String): Boolean {
        if (isPartial(paths, path)) return true
        val folder = File(path).absoluteFile
        return paths.any { mark -> readyPath(mark) == null && beneath(File(mark), folder) }
    }

    fun begin(paths: Set<String>, path: String): Set<String> {
        val file = File(path).absoluteFile
        return paths.filterNotTo(HashSet()) {
            readyPath(it)?.let { ready ->
                beneath(ready, file) || beneath(file, ready)
            } == true
        } + file.path
    }

    fun finish(
        paths: Set<String>,
        path: String,
        folder: Boolean = false,
        repaired: Set<File> = emptySet(),
    ): Set<String> {
        val file = File(path).absoluteFile
        val exact = if (folder) repaired.mapTo(HashSet()) { it.absoluteFile } else emptySet()
        val cleared = paths.filterNotTo(HashSet()) { mark ->
            val target = readyPath(mark) ?: File(mark)
            target == file || target in exact
        }
        return if (isPartial(cleared, file.path)) {
            cleared + ((if (folder) FOLDER_READY else FILE_READY) + file.path)
        } else cleared
    }

    // Paths beneath [root] that this write completely repaired: every written regular file, plus any
    // directory strictly below [root] whose entire on-disk subtree (no symlinks, no leftover untouched
    // files or empty folders) is covered by [relPaths]. When [marks] is given, only marked directories
    // are inspected on disk.
    fun repairedPaths(root: File, relPaths: Iterable<String>, marks: Set<String>? = null): Set<File> {
        val base = root.absoluteFile
        val written = HashSet<File>()
        val candidates = HashSet<File>()
        for (raw in relPaths) {
            val parts = raw.replace('\\', '/').split('/').filter { it.isNotEmpty() && it != "." }
            if (parts.isEmpty() || parts.any { it == ".." }) continue
            var cur = base
            for (i in parts.indices) {
                cur = File(cur, parts[i])
                if (i == parts.lastIndex) written += cur
                candidates += cur
            }
        }
        val markedDirs = marks?.mapNotNullTo(HashSet()) { mark ->
            val target = readyPath(mark) ?: File(mark)
            target.takeIf { it != base && beneath(it, base) }
        }
        val out = HashSet<File>()
        for (file in written) {
            if (!java.nio.file.Files.isSymbolicLink(file.toPath()) && !file.isDirectory) out += file
        }
        for (dir in candidates) {
            if (markedDirs != null && dir !in markedDirs) continue
            if (isSubtreeCovered(dir, written)) out += dir
        }
        return out
    }

    private fun isSubtreeCovered(dir: File, written: Set<File>): Boolean {
        if (!dir.isDirectory || java.nio.file.Files.isSymbolicLink(dir.toPath())) return false
        var covered = true
        var sawCoveredEntry = dir in written
        try {
            java.nio.file.Files.walkFileTree(dir.toPath(), object : java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
                override fun preVisitDirectory(p: java.nio.file.Path, attrs: java.nio.file.attribute.BasicFileAttributes): java.nio.file.FileVisitResult {
                    if (attrs.isSymbolicLink) {
                        covered = false
                        return java.nio.file.FileVisitResult.TERMINATE
                    }
                    val f = p.toFile().absoluteFile
                    if (f != dir) {
                        val children = f.list()
                        if (children == null) {
                            covered = false
                            return java.nio.file.FileVisitResult.TERMINATE
                        }
                        if (children.isEmpty()) {
                            if (f !in written) {
                                covered = false
                                return java.nio.file.FileVisitResult.TERMINATE
                            }
                            sawCoveredEntry = true
                        }
                    }
                    return java.nio.file.FileVisitResult.CONTINUE
                }

                override fun visitFile(p: java.nio.file.Path, attrs: java.nio.file.attribute.BasicFileAttributes): java.nio.file.FileVisitResult {
                    val f = p.toFile().absoluteFile
                    if (attrs.isSymbolicLink || !attrs.isRegularFile || f !in written) {
                        covered = false
                        return java.nio.file.FileVisitResult.TERMINATE
                    }
                    sawCoveredEntry = true
                    return java.nio.file.FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(p: java.nio.file.Path, exc: java.io.IOException): java.nio.file.FileVisitResult {
                    covered = false
                    return java.nio.file.FileVisitResult.TERMINATE
                }
            })
        } catch (_: Exception) {
            return false
        }
        return covered && sawCoveredEntry
    }

    fun prune(paths: Set<String>, keep: (File) -> Boolean): Set<String> {
        val pending = paths.filterTo(HashSet()) { readyPath(it) == null && keep(File(it)) }
        return pending + paths.filter {
            readyPath(it)?.let { file -> keep(file) && isPartial(pending, file.path) } == true
        }
    }

    private fun readyPath(mark: String): File? = when {
        mark.startsWith(FILE_READY) -> File(mark.removePrefix(FILE_READY))
        mark.startsWith(FOLDER_READY) -> File(mark.removePrefix(FOLDER_READY))
        else -> null
    }

    private fun beneath(child: File, parent: File): Boolean =
        generateSequence(child) { it.parentFile }.any { it == parent }
}
