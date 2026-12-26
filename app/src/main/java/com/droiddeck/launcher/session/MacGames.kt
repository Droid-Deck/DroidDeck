package com.droiddeck.launcher.session

import android.content.Context
import android.util.Log
import com.droiddeck.launcher.core.AddonPack
import com.droiddeck.launcher.gpu.GpuInfo
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * macOS arm64 games through Steam: stages the Machlator runtime from its add-on pack into the rootfs, where
 * steam-compatibility registers it as the "Machlator macOS" compatibility tool. Machlator runs on any Adreno (Turnip).
 */
object MacGames {
    private const val TAG = "MacGames"
    internal const val DIR = "usr/local/lib/droiddeck-machlator"
    private val ADRENO = setOf(
        GpuInfo.Family.A8XX, GpuInfo.Family.A7XX, GpuInfo.Family.A7XX_LOW, GpuInfo.Family.A6XX, GpuInfo.Family.ADRENO_UNKNOWN,
    )

    internal fun supported(family: GpuInfo.Family): Boolean = family in ADRENO

    /**
     * Before the session's steam-compatibility runs. A downloaded pack is staged as soon as it lands; the session's
     * periodic steam-compatibility then registers the tool, which Steam lists from its next client start.
     */
    fun stage(context: Context, root: File) {
        val target = File(root, DIR)
        val pack = AddonPack.MACHLATOR
        if (!supported(GpuInfo.detect().family)) {
            if (target.exists()) target.deleteRecursively()
            return
        }
        if (!pack.installed(context)) {
            if (pack.available) {
                pack.ensure(context) { app ->
                    runCatching { stageFrom(pack.dir(app), target) }.onFailure { Log.w(TAG, "could not stage the downloaded runtime", it) }
                }
            } else if (target.exists()) {
                target.deleteRecursively()
            }
            return
        }
        stageFrom(pack.dir(context), target)
    }

    @Synchronized
    internal fun stageFrom(pack: File, target: File): Boolean {
        // The pack's directory is named by its SHA-256: builds of one Machlator version differ there.
        val packaged = File(pack, "version").readText().trim() + " " + pack.name
        val runtime = File(target, "machlator")
        if (runtime.canExecute() && runCatching { File(target, "version").readText() }.getOrNull() == packaged) return true
        // Never create the rootfs above the target: during a runtime update the root is renamed away, and recreating
        // it makes the installer's swap fail. Every write below fails instead while the root is missing.
        if (!target.isDirectory && !target.mkdir()) return false
        // The runtime opens lib/ beside itself first (FFmpeg for movies).
        val lib = File(target, "lib")
        val libStaged = File(target, "lib.staged")
        libStaged.deleteRecursively()
        val libs = File(pack, "lib")
        if (libs.isDirectory && !runCatching { libs.copyRecursively(libStaged, overwrite = true) }.getOrDefault(false)) {
            libStaged.deleteRecursively()
            Log.w(TAG, "could not stage the runtime's libraries into $target")
            return false
        }
        val staged = File(target, "machlator.staged")
        File(pack, "machlator").inputStream().use { input -> staged.outputStream().use { input.copyTo(it) } }
        staged.setExecutable(true, false)
        val version = File(target, "version")
        if ((version.exists() && !version.delete()) || (runtime.isFile && !runtime.delete())) {
            staged.delete()
            libStaged.deleteRecursively()
            Log.w(TAG, "could not stage the runtime into $target")
            return false
        }
        lib.deleteRecursively()
        if (libStaged.exists() && !libStaged.renameTo(lib)) {
            staged.delete()
            libStaged.deleteRecursively()
            Log.w(TAG, "could not stage the runtime's libraries into $target")
            return false
        }
        val moved = runCatching {
            Files.move(staged.toPath(), runtime.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        }
        if (moved.isFailure) {
            staged.delete()
            Log.w(TAG, "could not stage the runtime into $target", moved.exceptionOrNull())
            return false
        }
        version.writeText(packaged)
        return true
    }
}
