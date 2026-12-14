package com.droiddeck.launcher.ports

import java.io.File

internal object PortPartial {
    // A finished target is ready without declaring its incomplete ancestor or siblings ready.
    // Retain the earlier test builds' on-disk prefix for completed targets.
    private const val TARGET_READY = "file-ready:"

    data class PendingEdits(val added: Set<String> = emptySet(), val removed: Set<String> = emptySet()) {
        fun applyTo(before: Set<String>): Set<String> = before - removed + added
    }

    fun isPartial(paths: Set<String>, path: String): Boolean {
        val file = File(path).absoluteFile
        return TARGET_READY + file.path !in paths && isMarked(paths, file)
    }

    fun begin(paths: Set<String>, path: String): Set<String> {
        val file = File(path).absoluteFile
        return paths.filterNotTo(HashSet()) {
            it.startsWith(TARGET_READY) && File(it.removePrefix(TARGET_READY)).let { ready ->
                beneath(ready, file) || beneath(file, ready)
            }
        } + file.path
    }

    fun finish(paths: Set<String>, path: String): Set<String> {
        val file = File(path).absoluteFile
        val cleared = paths - file.path
        return if (isMarked(cleared, file)) cleared + (TARGET_READY + file.path) else cleared
    }

    fun prune(paths: Set<String>, keep: (File) -> Boolean): Set<String> {
        val pending = paths.filterTo(HashSet()) { !it.startsWith(TARGET_READY) && keep(File(it)) }
        return pending + paths.filter {
            if (!it.startsWith(TARGET_READY)) false else File(it.removePrefix(TARGET_READY)).let { file ->
                keep(file) && isMarked(pending, file)
            }
        }
    }

    private fun isMarked(paths: Set<String>, file: File): Boolean =
        paths.isNotEmpty() && generateSequence(file) { it.parentFile }.any { it.path in paths }

    private fun beneath(child: File, parent: File): Boolean =
        generateSequence(child) { it.parentFile }.any { it == parent }
}
