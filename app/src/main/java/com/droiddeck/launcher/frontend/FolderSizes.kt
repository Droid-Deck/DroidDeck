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
        val p = context.applicationContext.getSharedPreferences("folder_sizes_v2", android.content.Context.MODE_PRIVATE)
        saved = p
        p.all.forEach { (path, bytes) -> if (bytes is Long && path !in known) known[path] = bytes }
    }

    fun request(folder: File) {
        if (!asked.add(folder.path)) return
        InstallSize.submit { cancelled -> InstallSize.measure(folder, cancelled = cancelled) }.thenAccept { total ->
            if (total != null) {
                saved?.edit()?.putLong(folder.path, total)?.apply()
                StoresState.post { known[folder.path] = total }
            } else asked.remove(folder.path)
        }
    }
}
