package com.droiddeck.launcher.session

import android.content.Context
import android.os.Build
import com.droiddeck.launcher.gpu.TurnipDriver
import com.droiddeck.launcher.runtime.GuestCommand
import com.droiddeck.launcher.runtime.LinuxRuntime
import java.io.DataInputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.concurrent.atomic.AtomicBoolean

internal object BionicShaderReplay {
    const val TOOL = "DD_REPLAY_BIONIC"
    private const val REPLAYER = "libddfossilize.so"
    private val settings = setOf("TU_DEBUG", "FD_DEV_FEATURES", "MESA_NO_ERROR")
    private val appId = Regex("[1-9][0-9]{0,9}")

    internal fun cache(files: File, shader: File): File? {
        val apps = shader.parentFile?.takeIf { it.name == "shadercache" }?.parentFile ?: return null
        if (apps.name != "steamapps" || !appId.matches(shader.name)) return null
        val prefixes = File(apps, "compatdata")
        val home = File(prefixes, shader.name)
        if (!Files.isDirectory(home.toPath(), NOFOLLOW_LINKS) || Files.isSymbolicLink(prefixes.toPath())) return null
        if (!home.canonicalFile.toPath().startsWith(files.canonicalFile.toPath())) return null
        val base = File(home, ".cache")
        val cache = File(base, "mesa_shader_cache")
        if (listOf(base, cache, File(cache, "index")).any { Files.isSymbolicLink(it.toPath()) }) return null
        return cache
    }

    // Mesa's multi-file cache keeps the allocated bytes in the first uint64 of its index.
    // Walking tens of thousands of shader files on every progress update stalls the replayer.
    internal fun bytes(cache: File): Long {
        val index = File(cache, "index")
        if (!Files.isRegularFile(index.toPath(), NOFOLLOW_LINKS)) return 0L
        return runCatching {
            java.lang.Long.reverseBytes(DataInputStream(index.inputStream()).use { it.readLong() }).coerceAtLeast(0L)
        }.getOrDefault(0L)
    }

    internal fun driver(root: File, imported: String?, display: String?, library: (String) -> String?): File? {
        fun build(id: String?): File? {
            if (id.isNullOrBlank() || File(id).name != id || id.startsWith('.')) return null
            val name = library(id)?.takeUnless { it.isEmpty() } ?: "libvulkan_freedreno.so"
            if (File(name).name != name) return null
            val so = File(File(root, id), name)
            return so.takeIf { it.isFile && it.canonicalFile.toPath().startsWith(root.canonicalFile.toPath()) }
        }
        return build(imported) ?: build(display) ?: root.list()?.sorted()?.firstNotNullOfOrNull { build(it) }
    }

    internal fun resolve(context: Context, name: String, selected: ShaderPrecompManager.Driver): ShaderPrecompManager.Driver? {
        if (Build.VERSION.SDK_INT < 30 || name == "-") return null
        val tool = ProtonExtras.bionicBuildDir(context, name) ?: return null
        val replayer = File(context.applicationInfo.nativeLibraryDir, REPLAYER)
        if (!replayer.canExecute() || !File(tool, "bionic/launch.sh").isFile) return null
        val graphics = TurnipDriver(context)
        val imported = selected.env["VK_DRIVER_FILES"]?.let { File(it).parentFile?.name }
        val so = driver(File(context.filesDir, "graphics_driver"), imported, graphics.effectiveId(), graphics::libraryName) ?: return null
        val files = File(tool, "files")
        val pack = File(files, "runtime")
        val icd = File(pack, "adapter/icd.json")
        val loader = File(pack, "lib/libvulkan.so.1")
        val wrapper = File(pack, "adapter/libvulkan_wrapper.so")
        if (listOf(icd, loader, wrapper).any { !it.isFile || !it.canonicalFile.toPath().startsWith(context.filesDir.canonicalFile.toPath()) }) return null
        val env = mapOf(
            "LD_LIBRARY_PATH" to "$pack/egl:$files/lib:$pack/lib:/system/lib64",
            "VK_ICD_FILENAMES" to icd.path,
            "ADRENOTOOLS_DRIVER_PATH" to "${so.parent}/",
            "ADRENOTOOLS_HOOKS_PATH" to "$pack/lib",
            "ADRENOTOOLS_DRIVER_NAME" to so.name,
        )
        // Android moves nativeLibraryDir on every app update. Only the driver and runtime identify this cache.
        val id = listOf(so, loader, wrapper, icd).joinToString("\n") { ShaderPrecompManager.identity(it) }
        return ShaderPrecompManager.Driver(env, id)
    }

    internal fun environment(driver: Map<String, String>, recorded: Map<String, String>, cache: File): Map<String, String> =
        recorded.filterKeys { it in settings } + driver + mapOf(
            "HOME" to requireNotNull(cache.parentFile?.parent),
            "MESA_SHADER_CACHE_DISABLE" to "false",
            "DISABLE_GAMESCOPE_WSI" to "1",
            "VK_LOADER_LAYERS_DISABLE" to "~implicit~",
        )

    fun run(context: Context, game: ShaderPrecompManager.Game, driver: ShaderPrecompManager.Driver, threads: Int,
            cancelled: AtomicBoolean, onLine: (String) -> Unit): Int {
        val target = resolve(context, game.env.getValue(TOOL), driver) ?: return -1
        if (cache(context.filesDir, game.shaderDir) != game.cacheDir ||
            ShaderPrecompManager.stamp(target, game.env, game.shaderDir, game.archives) != game.stamp) return -1
        if (!game.cacheDir.mkdirs() && !Files.isDirectory(game.cacheDir.toPath(), NOFOLLOW_LINKS)) return -1
        val binary = File(context.applicationInfo.nativeLibraryDir, REPLAYER)
        val replayed = File(game.cacheDir, ShaderPrecompManager.REPLAYED_FILE)
        val command = listOf(binary.path) + ShaderPrecompManager.replayArgs(game.replayPaths(), threads, replayed.path)
        val builder = ProcessBuilder(command).directory(game.cacheDir).redirectErrorStream(true)
        builder.environment().apply {
            keys.removeAll { it in settings || it.startsWith("VK_") || it.startsWith("MESA_") || it == "XDG_CACHE_HOME" }
            putAll(environment(target.env, game.env, game.cacheDir))
        }
        return GuestCommand.withLog(LinuxRuntime.logDir(context), game.logName, listOf(binary.name), onLine) { emit ->
            GuestCommand.runProcess(builder, cancelled, emit)
        }
    }
}
