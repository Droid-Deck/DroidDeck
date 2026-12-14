package com.droiddeck.launcher.ports

import java.io.File

internal object PortPartial {
    // The persisted array used by older test builds contains only absolute paths. A finished file
    // under an incomplete folder can be ready without declaring any of its siblings ready.
    private const val FILE_READY = "file-ready:"

    data class PendingEdits(val added: Set<String> = emptySet(), val removed: Set<String> = emptySet()) {
        fun applyTo(before: Set<String>): Set<String> = before - removed + added
    }

    fun isPartial(paths: Set<String>, path: String): Boolean {
        val file = File(path).absoluteFile
        return FILE_READY + file.path !in paths && isMarked(paths, file)
    }

    fun begin(paths: Set<String>, path: String): Set<String> {
        val file = File(path).absoluteFile
        return paths.filterNotTo(HashSet()) {
            it.startsWith(FILE_READY) && beneath(File(it.removePrefix(FILE_READY)), file)
        } + file.path
    }

    fun finish(paths: Set<String>, path: String, isFile: Boolean): Set<String> {
        val file = File(path).absoluteFile
        val cleared = paths - file.path
        return if (isFile && isMarked(cleared, file)) cleared + (FILE_READY + file.path) else cleared
    }

    fun prune(paths: Set<String>, keep: (File) -> Boolean): Set<String> {
        val pending = paths.filterTo(HashSet()) { !it.startsWith(FILE_READY) && keep(File(it)) }
        return pending + paths.filter {
            if (!it.startsWith(FILE_READY)) false else File(it.removePrefix(FILE_READY)).let { file ->
                keep(file) && isMarked(pending, file)
            }
        }
    }

    private fun isMarked(paths: Set<String>, file: File): Boolean =
        paths.isNotEmpty() && generateSequence(file) { it.parentFile }.any { it.path in paths }

    private fun beneath(child: File, parent: File): Boolean =
        generateSequence(child) { it.parentFile }.any { it == parent }
}
