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

    // Expands relative paths written beneath [root] to each written path and its ancestor folders under [root].
    fun repairedPaths(root: File, relPaths: Iterable<String>): Set<File> {
        val base = root.absoluteFile
        val out = HashSet<File>()
        for (raw in relPaths) {
            val parts = raw.replace('\\', '/').split('/').filter { it.isNotEmpty() && it != "." }
            if (parts.isEmpty() || parts.any { it == ".." }) continue
            var cur = base
            for (part in parts) {
                cur = File(cur, part)
                out += cur
            }
        }
        return out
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
