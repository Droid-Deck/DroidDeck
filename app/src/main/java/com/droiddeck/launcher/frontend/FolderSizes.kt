package com.droiddeck.launcher.frontend

import com.droiddeck.launcher.stores.StoresState
import java.io.File

internal object FolderSizes {
    val known = androidx.compose.runtime.mutableStateMapOf<String, Long>()
    private val asked = java.util.Collections.synchronizedSet(HashSet<String>())
    private var saved: android.content.SharedPreferences? = null

    // The last walk of each folder shows at once after a restart; a fresh walk still replaces it.
    fun load(context: android.content.Context) {
        if (saved != null) return
        val p = context.applicationContext.getSharedPreferences("folder_sizes", android.content.Context.MODE_PRIVATE)
        saved = p
        p.all.forEach { (path, bytes) -> if (bytes is Long && path !in known) known[path] = bytes }
    }

    fun request(folder: File) {
        if (!asked.add(folder.path)) return
        Thread({
            var total = 0L
            val walked = runCatching {
                java.nio.file.Files.walkFileTree(folder.toPath(), object : java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
                    override fun visitFile(file: java.nio.file.Path, attrs: java.nio.file.attribute.BasicFileAttributes): java.nio.file.FileVisitResult {
                        if (attrs.isRegularFile) total += attrs.size()
                        return java.nio.file.FileVisitResult.CONTINUE
                    }
                    override fun visitFileFailed(file: java.nio.file.Path, exc: java.io.IOException): java.nio.file.FileVisitResult = java.nio.file.FileVisitResult.CONTINUE
                })
            }.isSuccess
            if (walked) {
                saved?.edit()?.putLong(folder.path, total)?.apply()
                StoresState.post { known[folder.path] = total }
            } else asked.remove(folder.path)
        }, "folder-size").start()
    }
}
