package com.droiddeck.launcher.core

import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Which upscalers a game folder ships, found like droiddeck-game-env upscale_scan does at launch (same DLL names and
 * skipped data folders): the folder and its subfolders a few levels down, at most [MAX_DIRS] folders or [BUDGET_MS].
 * Results are kept per folder for the app's lifetime; the launch scan still decides what a launch uses.
 */
object UpscalerDllScan {
    enum class Kind(val label: String) { DLSS("DLSS"), FSR("FSR"), XESS("XeSS") }

    private val DLSS = setOf("nvngx_dlss.dll")
    private val XESS = setOf("libxess.dll")
    private val FSR = setOf(
        "ffx_fsr3upscaler_x64.dll", "ffx_fsr2_api_x64.dll", "amd_fidelityfx_vk.dll", "amd_fidelityfx_dx12.dll",
        "amd_fidelityfx_upscaler_vk.dll", "amd_fidelityfx_upscaler_dx12.dll", "amd_fidelityfx_loader_dx12.dll",
    )
    private val SKIP = setOf(
        "content", "resources", "source", "shaders", "intermediate", "config", "saved", "paks", "movies",
        "localization", "docs", "cache", "archive", "streamingassets", "videos", "audio", "sound", "music",
    )
    const val MAX_DEPTH = 7
    const val MAX_DIRS = 800
    const val BUDGET_MS = 1500L

    private val cache = ConcurrentHashMap<String, Set<Kind>>()

    /** The kinds in [root], or null when it is not a folder. Blocks: call it off the main thread. */
    fun scan(root: File, now: () -> Long = System::currentTimeMillis): Set<Kind>? {
        if (!root.isDirectory) return null
        val found = sortedSetOf<Kind>()
        val start = now()
        val queue = ArrayDeque<Pair<File, Int>>().apply { add(root to 0) }
        var dirs = 0
        while (queue.isNotEmpty() && dirs < MAX_DIRS && found.size < Kind.entries.size && now() - start < BUDGET_MS) {
            val (dir, depth) = queue.removeFirst()
            dirs++
            for (child in dir.listFiles() ?: continue) {
                val name = child.name.lowercase()
                if (child.isDirectory) {
                    if (depth < MAX_DEPTH && name !in SKIP) queue.add(child to depth + 1)
                } else when (name) {
                    in DLSS -> found += Kind.DLSS
                    in FSR -> found += Kind.FSR
                    in XESS -> found += Kind.XESS
                }
            }
        }
        return found
    }

    fun cached(root: File): Set<Kind>? = cache[root.path]

    /** [scan], kept per folder. */
    fun scanCached(root: File): Set<Kind>? = cache[root.path] ?: scan(root)?.also { cache[root.path] = it }
}
