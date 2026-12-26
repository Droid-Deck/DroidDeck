package com.droiddeck.launcher.frontend

import com.droiddeck.launcher.stores.StoresState
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap

internal object FolderSizes {
    val known = androidx.compose.runtime.mutableStateMapOf<String, Long>()
    private val measured = ConcurrentHashMap<String, Long>()
    private val latest = ConcurrentHashMap<String, CompletableFuture<Long?>>()
    private var saved: android.content.SharedPreferences? = null

    fun load(context: android.content.Context) {
        if (saved != null) return
        saved = context.applicationContext.getSharedPreferences("folder_sizes_v3", android.content.Context.MODE_PRIVATE)
    }

    fun request(folder: File): CompletableFuture<Long?> {
        val path = folder.path
        val result = InstallSize.submit("folder:$path", folder) { root, cancelled ->
            measured[root.path] ?: run {
                val cached = saved?.getLong(root.path, -1)?.takeIf { it >= 0 }
                StoresState.post { if (cached != null) known[path] = cached else known.remove(path) }
                InstallSize.measure(root, cancelled = cancelled)?.also { total ->
                    measured[root.path] = total
                    saved?.edit()?.putLong(root.path, total)?.apply()
                }
            }
        }
        if (latest.put(path, result) === result) return result
        return result.whenComplete { total, _ ->
            StoresState.post {
                if (latest.remove(path, result)) {
                    if (total == null) known.remove(path) else known[path] = total
                }
            }
        }
    }
}
