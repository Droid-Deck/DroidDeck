package com.droiddeck.launcher.core

import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Which upscalers a game folder ships, found like droiddeck-game-env upscale_scan does at launch (same DLL names and
 * skipped data folders): the game folder [GAME_DEPTH] levels down, and Unreal plugin folders (Engine/Plugins and
 * <Game>/Plugins) [PLUGIN_DEPTH] levels down; at most [MAX_DIRS] folders or [BUDGET_MS] in all.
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
    const val GAME_DEPTH = 5
    const val PLUGIN_DEPTH = 7
    const val MAX_DIRS = 800
    const val BUDGET_MS = 1500L

    private val cache = ConcurrentHashMap<String, Set<Kind>>()

    /**
     * The kinds in [root]; null when it is not a folder or the scan ran out of folders or time before it found any
     * (unknown, not "none"). Blocks: call it off the main thread.
     */
    fun scan(root: File, now: () -> Long = System::currentTimeMillis): Set<Kind>? {
        if (!root.isDirectory) return null
        val found = sortedSetOf<Kind>()
        val start = now()
        val queue = ArrayDeque<Pair<File, Int>>()
        queue.add(root to GAME_DEPTH)
        fun child(dir: File, name: String): File? = dir.listFiles()?.firstOrNull { it.isDirectory && it.name.equals(name, ignoreCase = true) }
        child(root, "Engine")?.let { engine -> child(engine, "Plugins")?.let { queue.add(it to PLUGIN_DEPTH) } }
        root.listFiles()?.filter { it.isDirectory }?.forEach { game -> child(game, "Plugins")?.let { queue.add(it to PLUGIN_DEPTH) } }
        val seen = HashSet<String>()
        var dirs = 0
        while (queue.isNotEmpty() && dirs < MAX_DIRS && found.size < Kind.entries.size && now() - start < BUDGET_MS) {
            val (dir, left) = queue.removeFirst()
            if (!seen.add(dir.path)) continue
            dirs++
            for (entry in dir.listFiles() ?: continue) {
                val name = entry.name.lowercase()
                if (entry.isDirectory) {
                    if (left > 0 && name !in SKIP) queue.add(entry to left - 1)
                } else when (name) {
                    in DLSS -> found += Kind.DLSS
                    in FSR -> found += Kind.FSR
                    in XESS -> found += Kind.XESS
                }
            }
        }
        val complete = queue.isEmpty() || found.size == Kind.entries.size
        return if (complete || found.isNotEmpty()) found else null
    }

    fun cached(root: File): Set<Kind>? = cache[root.path]

    /** [scan], kept per folder; an unknown result is not kept, so the next call scans again. */
    fun scanCached(root: File): Set<Kind>? = cache[root.path] ?: scan(root)?.also { cache[root.path] = it }
}
