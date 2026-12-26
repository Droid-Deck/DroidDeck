package com.droiddeck.launcher.runtime

import android.content.Context
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.Process
import android.system.Os
import android.util.Base64
import android.util.Log
import com.droiddeck.launcher.core.FileUtils
import com.droiddeck.launcher.core.HostProcess
import com.droiddeck.launcher.session.SessionPrefs
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

object BwrapSpawner {
    private const val TAG = "BwrapSpawner"
    fun socket(context: Context): String = "${context.packageName}.bwrap"
    private val seq = AtomicInteger()
    @Volatile private var server: LocalServerSocket? = null

    @Synchronized
    fun start(context: Context) {
        if (server != null) return
        val app = context.applicationContext
        val name = socket(app)
        val socket = try {
            LocalServerSocket(name)
        } catch (e: IOException) {
            Log.e(TAG, "cannot listen on $name", e)
            return
        }
        server = socket
        FileUtils.delete(File(LinuxRuntime.liveDir(app), "bwrap"))
        Thread({
            while (true) {
                val client = try { socket.accept() } catch (e: IOException) { Log.e(TAG, "accept", e); break }
                Thread({ serve(app, client) }, "bwrap-${seq.get() + 1}").apply { isDaemon = true; start() }
            }
        }, "bwrap-server").apply { isDaemon = true; start() }
    }

    private fun serve(context: Context, client: LocalSocket) {
        val id = seq.incrementAndGet()
        val dir = File(LinuxRuntime.liveDir(context), "bwrap/$id")
        client.use {
            val out = DataOutputStream(client.outputStream)
            try {
                val peer = client.peerCredentials
                if (peer.uid != Process.myUid()) {
                    Log.w(TAG, "refused a sandbox for uid ${peer.uid}")
                    return
                }
                val input = DataInputStream(client.inputStream)
                val kind = input.readUnsignedByte()
                val body = ByteArray(input.readInt()).also { input.readFully(it) }
                if (kind != 'R'.code) return
                val request = JSONObject(String(body, Charsets.UTF_8))
                val plan = plan(context, request, dir)
                run(context, plan, client, out, id)
            } catch (e: Exception) {
                Log.e(TAG, "sandbox $id", e)
                runCatching {
                    frame(out, 'E', (e.message ?: e.toString()).toByteArray())
                    frame(out, 'X', "1".toByteArray())
                }
            } finally {
                FileUtils.delete(dir)
            }
        }
    }

    class Plan(
        val root: File, val binds: List<Bind>, val cwd: String, val argv: List<String>, val env: Map<String, String>,
        val envTool: String = "/usr/bin/env", val sessionPreloads: List<String> = emptyList(),
    )

    data class Bind(val host: String, val guest: String) {
        val spec: String get() = if (host == guest) host else "$host:$guest"

        companion object {
            fun parse(spec: String): Bind {
                val colon = spec.indexOf(':')
                return if (colon < 0) Bind(spec, spec) else Bind(spec.substring(0, colon), spec.substring(colon + 1))
            }
        }
    }

    internal fun under(path: String, dir: String): Boolean =
        dir == "/" || path == dir || path.startsWith(if (dir.endsWith("/")) dir else "$dir/")

    internal fun hostPath(sessionBinds: List<Bind>, rootfs: String, guest: String): String {
        val bind = sessionBinds.filter { under(guest, it.guest) }.maxByOrNull { it.guest.length }
            ?: return rootfs.trimEnd('/') + guest
        val rest = guest.substring(bind.guest.length).trimStart('/')
        return if (rest.isEmpty()) bind.host else bind.host.trimEnd('/') + "/" + rest
    }

    internal fun bindsFor(sessionBinds: List<Bind>, rootfs: String, src: String, dest: String): List<Bind> {
        val out = ArrayList<Bind>()
        out.add(Bind(hostPath(sessionBinds, rootfs, src), dest))
        for (b in sessionBinds.sortedBy { it.guest.length }) {
            if (b.guest != src && under(b.guest, src)) {
                out.add(Bind(b.host, (dest.trimEnd('/') + "/" + b.guest.substring(src.length).trimStart('/'))))
            }
        }
        return out
    }

    internal fun withKernelPaths(sessionBinds: List<Bind>, canonical: (String) -> String): List<Bind> =
        sessionBinds + sessionBinds.filter { it.host == it.guest }.mapNotNull { bind ->
            runCatching { canonical(bind.host) }.getOrNull()
                ?.takeIf { it != bind.guest && sessionBinds.none { other -> other.guest == it } }
                ?.let { Bind(bind.host, it) }
        }

    internal fun plan(context: Context, request: JSONObject, dir: File): Plan {
        val rootfs = LinuxRuntime.rootDir(context).path
        val mounts = SessionMounts.select(context, request.optString("deckSession"))
        val session = withKernelPaths(mounts.map { Bind.parse(it) }) { File(it).canonicalPath }
        val root = File(dir, "root").apply { mkdirs() }
        val binds = ArrayList<Bind>()
        var scratch = 0
        fun addBind(b: Bind) {
            binds.removeAll { it.guest == b.guest }
            binds.add(b)
        }
        fun coveringBind(dest: String) = binds.filter { under(dest, it.guest) }.maxByOrNull { it.guest.length }
        fun newScratch(): File = File(dir, "x${scratch++}")
        fun writable(dest: String): File? {
            val cover = coveringBind(dest) ?: return inRoot(root, dest)
            if (!under(cover.host, dir.path)) return null
            return inRoot(File(cover.host), dest.substring(cover.guest.length))
        }
        val ops = request.getJSONArray("ops")
        for (i in 0 until ops.length()) {
            val op = ops.getJSONObject(i)
            val dest = op.optString("dest")
            when (op.getString("t")) {
                "bind" -> {
                    val src = op.getString("src")
                    val all = bindsFor(session, rootfs, src, dest)
                    if (!File(all.first().host).exists()) {
                        if (!op.optBoolean("try")) Log.w(TAG, "sandbox source $src is missing; left out")
                        continue
                    }
                    all.forEach { addBind(it) }
                }
                "proc" -> bindsFor(session, rootfs, "/proc", dest).forEach { addBind(it) }
                "dev" -> bindsFor(session, rootfs, "/dev", dest).forEach { addBind(it) }
                "dir" -> {
                    val perms = op.optInt("perms", 0x1ed)
                    val here = writable(dest)
                    when {
                        op.optBoolean("empty") && coveringBind(dest) != null ->
                            addBind(Bind(newScratch().apply { mkdirs(); chmod(this, perms) }.path, dest))
                        here != null && (here.isDirectory || here.mkdirs()) -> chmod(here, perms)
                        File(hostPath(binds, root.path, dest)).isDirectory -> {}
                        else -> addBind(Bind(newScratch().apply { mkdirs(); chmod(this, perms) }.path, dest))
                    }
                }
                "file" -> {
                    val data = Base64.decode(op.getString("data"), Base64.DEFAULT)
                    val here = writable(dest)
                    val f = if (here != null && here.parentFile?.let { it.isDirectory || it.mkdirs() } == true) here
                            else newScratch().also { addBind(Bind(it.path, dest)) }
                    f.writeBytes(data)
                    chmod(f, op.optInt("perms", 0x1b6))
                }
                "symlink" -> {
                    val target = op.getString("target")
                    val link = writable(dest)
                    if (link != null) {
                        link.parentFile?.mkdirs()
                        if (!Files.isSymbolicLink(link.toPath()) && !link.exists()) Files.createSymbolicLink(link.toPath(), java.nio.file.Paths.get(target))
                    } else {
                        val abs = if (target.startsWith("/")) target else normalize(dest.substringBeforeLast('/') + "/" + target)
                        val host = hostPath(binds, root.path, abs)
                        if (File(host).exists()) addBind(Bind(host, dest)) else Log.w(TAG, "symlink $dest -> $target: nothing there; left out")
                    }
                }
            }
        }
        if (binds.any { it.guest == "/proc" }) genericCpuinfo(context)?.let { addBind(Bind(it.path, "/proc/cpuinfo")) }
        val argv = request.getJSONArray("argv").let { a -> (0 until a.length()).map { a.getString(it) } }
        val env = LinkedHashMap<String, String>()
        request.optJSONObject("env")?.let { e -> e.keys().forEach { k -> env[k] = e.getString(k) } }
        env.remove(SessionMounts.DECK_SESSION)
        withoutRootfsSettings(env, rootfs)
        sdlAudioOnPulse(env)
        val envTool = request.optString("envTool").takeIf { it.startsWith("/") }
        if (envTool == null && binds.any { it.guest == "/dev" }) {
            val glIcd = coveringBind(GL_ICD_DIR) != null && File(hostPath(binds, root.path, GL_ICD_DIR)).isDirectory
            gpu(rootfs, root, env, glIcd = glIcd)?.forEach { addBind(it) }
        }
        val libc = listOf("/usr/lib/aarch64-linux-gnu/libc.so.6", "/lib/aarch64-linux-gnu/libc.so.6").map { hostPath(binds, root.path, it) }
        val (preloads, preloadBinds) =
            if (envTool == null && preloadFits(rootfs, libc.firstOrNull { File(it).isFile } ?: libc.first())) preload(session, rootfs, env)
            else emptyList<String>() to emptyList()
        preloadBinds.forEach { addBind(it) }
        zypakShims(binds, root, dir).forEach { addBind(it) }
        File(rootfs, GuestNameService.DIR).takeIf { it.isDirectory }?.let { addBind(Bind(it.path, "/${GuestNameService.DIR}")) }
        browserSandboxes(env)
        return Plan(root, binds, request.optString("cwd", "/").ifEmpty { "/" }, argv, env, envTool ?: "/usr/bin/env", preloads)
    }

    private val ROOTFS_PIPEWIRE = listOf("PIPEWIRE_MODULE_DIR", "SPA_PLUGIN_DIR", "PIPEWIRE_CONFIG_DIR")

    /**
     * The session's Flatpak passes settings for the session's own root on: the native hook's,
     * DroidDeck's PipeWire build, which a runtime does not have (its apps found no PipeWire plugins),
     * and the session's video driver for SDL.
     */
    internal fun withoutRootfsSettings(env: MutableMap<String, String>, rootfs: String) {
        env.keys.removeAll { it.startsWith("DDNATV_") && it != "DDNATV_USER" }
        for (key in ROOTFS_PIPEWIRE) if (env[key]?.startsWith("/usr/local/lib/droiddeck-pipewire") == true) env.remove(key)
        // the session's choice of X11 for SDL, in an app that Flatpak gave Wayland and no X display
        if (env["SDL_VIDEODRIVER"] == "x11" && env["DISPLAY"].isNullOrEmpty() && !env["WAYLAND_DISPLAY"].isNullOrEmpty()) env.remove("SDL_VIDEODRIVER")
        env["LD_PRELOAD"]?.let { preload ->
            val kept = preload.split(':').filter { it.isNotEmpty() && it != rootfs && !it.startsWith("$rootfs/") }
            if (kept.isEmpty()) env.remove("LD_PRELOAD") else env["LD_PRELOAD"] = kept.joinToString(":")
        }
    }

    private val SDL_AUDIO_DRIVER_KEYS = listOf("SDL_AUDIODRIVER", "SDL_AUDIO_DRIVER")

    internal fun sdlAudioOnPulse(env: MutableMap<String, String>) {
        if (env["PULSE_SERVER"].isNullOrEmpty()) return
        for (key in SDL_AUDIO_DRIVER_KEYS) {
            val drivers = env[key]?.split(',')?.map { it.trim() } ?: continue
            if (drivers.none { it.equals("pipewire", true) } || drivers.any { it.equals("pulseaudio", true) }) continue
            env[key] = drivers.map { if (it.equals("pipewire", true)) "pulseaudio" else it }.joinToString(",")
        }
    }

    private const val GPU_DIR = "/run/droiddeck-gpu"
    private const val GL_ICD_DIR = "/usr/lib/aarch64-linux-gnu/GL/vulkan/icd.d"

    private val LIB_DIRS = listOf("usr/lib/aarch64-linux-gnu", "usr/lib")
    private val GPU_LIBS = listOf("libdisplay-info.so.3", "libdisplay-info.so.2", "libSPIRV-Tools.so", "libSPIRV-Tools-opt.so")

    private fun runtimeLib(rootfs: String, name: String): File? =
        LIB_DIRS.map { File(rootfs, "$it/$name") }.firstOrNull { it.exists() }

    internal fun gpu(
        rootfs: String, root: File, env: MutableMap<String, String>,
        kgslAvailable: Boolean = File("/dev/kgsl-3d0").exists(), glIcd: Boolean = false,
    ): List<Bind>? {
        env["VKBRIDGE_SOCKET"]?.let { sock -> if (File(sock).exists()) return bridgeGpu(rootfs, root, env, sock, glIcd) }
        val driver = runtimeLib(rootfs, "libvulkan_freedreno.so")
        if (driver == null || !kgslAvailable) {
            if (!kgslAvailable
                && !env.containsKey("VKBRIDGE_SOCKET")
                && !env.containsKey("VK_ICD_FILENAMES") && !env.containsKey("VK_DRIVER_FILES")
                && !env.containsKey("MESA_LOADER_DRIVER_OVERRIDE") && !env.containsKey("GALLIUM_DRIVER")
                && !env.containsKey("LIBGL_ALWAYS_SOFTWARE")) {
                env["LIBGL_ALWAYS_SOFTWARE"] = "1"
            }
            return null
        }
        if (env.containsKey("VK_ICD_FILENAMES") || env.containsKey("VK_DRIVER_FILES")) return null
        if (env["LIBGL_ALWAYS_SOFTWARE"] == "1" && env["GAMESCOPE_WAYLAND_DISPLAY"] == null) return null
        val binds = arrayListOf(Bind(driver.canonicalPath, "$GPU_DIR/libvulkan_freedreno.so"))
        for (name in GPU_LIBS) {
            val f = runtimeLib(rootfs, name) ?: continue
            binds.add(Bind(f.canonicalPath, "$GPU_DIR/$name"))
        }
        val icd = File(root.parentFile, "freedreno_icd.json")
        icd.writeText("{\"file_format_version\": \"1.0.0\", \"ICD\": {\"library_path\": \"$GPU_DIR/libvulkan_freedreno.so\", \"api_version\": \"1.4.0\"}}\n")
        binds.add(Bind(icd.path, "$GPU_DIR/freedreno_icd.json"))
        if (glIcd) binds.add(icdDir(root, icd))
        env["VK_DRIVER_FILES"] = "$GPU_DIR/freedreno_icd.json"
        env["VK_ICD_FILENAMES"] = "$GPU_DIR/freedreno_icd.json"
        if (!env.containsKey("MESA_LOADER_DRIVER_OVERRIDE") && !env.containsKey("GALLIUM_DRIVER")) {
            env["MESA_LOADER_DRIVER_OVERRIDE"] = "zink"
            env["GALLIUM_DRIVER"] = "zink"
        }
        env["LD_LIBRARY_PATH"] = listOf(env["LD_LIBRARY_PATH"], GPU_DIR).filter { !it.isNullOrEmpty() }.joinToString(":")
        return binds
    }

    private fun icdDir(root: File, icd: File): Bind {
        val dir = File(root.parentFile, "icd.d")
        dir.mkdirs()
        icd.copyTo(File(dir, icd.name), overwrite = true)
        return Bind(dir.path, GL_ICD_DIR)
    }

    private fun bridgeGpu(rootfs: String, root: File, env: MutableMap<String, String>, socket: String, glIcd: Boolean): List<Bind>? {
        val driver = File(rootfs, "usr/local/lib/vkbridge/libvulkan_droidbridge.so")
        if (!driver.isFile) { Log.w(TAG, "gpu: vkbridge session but no bridge ICD in the runtime"); return null }
        val binds = ArrayList<Bind>()
        binds.add(Bind(driver.canonicalPath, "$GPU_DIR/libvulkan_droidbridge.so"))
        val sockDir = File(socket).parent ?: return null
        binds.add(Bind(sockDir, sockDir))
        val icd = File(root.parentFile, "vkbridge_icd.json")
        val api = runCatching {
            JSONObject(File(rootfs, "usr/local/share/vkbridge/droidbridge_icd.json").readText()).getJSONObject("ICD").getString("api_version")
        }.getOrNull() ?: run { Log.w(TAG, "gpu: vkbridge session but the runtime's bridge manifest is unreadable"); return null }
        icd.writeText("{\"file_format_version\": \"1.0.0\", \"ICD\": {\"library_path\": \"$GPU_DIR/libvulkan_droidbridge.so\", \"api_version\": \"$api\"}}\n")
        binds.add(Bind(icd.path, "$GPU_DIR/vkbridge_icd.json"))
        if (glIcd) binds.add(icdDir(root, icd))
        env["VK_DRIVER_FILES"] = "$GPU_DIR/vkbridge_icd.json"
        env["VK_ICD_FILENAMES"] = "$GPU_DIR/vkbridge_icd.json"
        if (!env.containsKey("MESA_LOADER_DRIVER_OVERRIDE") && !env.containsKey("GALLIUM_DRIVER")) {
            env["MESA_LOADER_DRIVER_OVERRIDE"] = "zink"
            env["GALLIUM_DRIVER"] = "zink"
        }
        return binds
    }

    private fun preload(session: List<Bind>, rootfs: String, env: MutableMap<String, String>): Pair<List<String>, List<Bind>> {
        val configured = FileUtils.readString(File(rootfs, "etc/ld.so.preload"))?.lines()
            ?.map { it.trim() }?.filter { it.startsWith("/") && File(rootfs + it).isFile } ?: emptyList()
        val lseDisabled = env["LSE_EMU"] == "0"
        val libs = configured.filterNot { lseDisabled && it.endsWith("/liblse_emu.so") }
        val inherited = env["LD_PRELOAD"]?.split(Regex("[\\s:]+"))
            ?.filter { it.isNotEmpty() && !(lseDisabled && it.substringAfterLast('/') == "liblse_emu.so") }
            ?: emptyList()
        if (libs.isEmpty()) {
            if (lseDisabled) {
                if (inherited.isEmpty()) env.remove("LD_PRELOAD")
                else env["LD_PRELOAD"] = inherited.joinToString(":")
            }
            return emptyList<String>() to emptyList()
        }
        val binds = ArrayList<Bind>()
        val paths = libs.map { lib -> "$PRELOAD_DIR/${lib.substringAfterLast('/')}".also { binds.add(Bind(rootfs + lib, it)) } }
        env["LD_PRELOAD"] = (paths + inherited).joinToString(":")
        if (libs.any { it.endsWith("/liblse_emu.so") }) {
            env.putIfAbsent("LSE_EMU", "1")
        }
        File(rootfs, NET_LINK).takeIf { it.isFile }?.let { binds.add(Bind(it.path, "/$NET_LINK")) }
        env["FAKE_EVDEV_DIR"]?.let { File(it).parent }?.let { dev ->
            binds.addAll(bindsFor(session, rootfs, dev, dev))
        }
        return paths to binds
    }

    private val GLIBC_RELEASE = Regex("release version 2\\.(\\d+)")
    private val GLIBC_NEED = Regex("GLIBC_2\\.(\\d+)")
    private val glibcMinors = java.util.concurrent.ConcurrentHashMap<String, Int>()

    private fun glibcMinor(file: File, pattern: Regex, pick: (Sequence<Int>) -> Int?): Int? {
        val key = "${file.path}:${file.length()}:${file.lastModified()}:${pattern.pattern}"
        glibcMinors[key]?.let { return it }
        val text = runCatching { String(file.readBytes(), Charsets.ISO_8859_1) }.getOrNull() ?: return null
        return pick(pattern.findAll(text).map { it.groupValues[1].toInt() })?.also { glibcMinors[key] = it }
    }

    internal fun preloadFits(rootfs: String, sandboxLibc: String): Boolean {
        val libc = File(sandboxLibc)
        if (!libc.isFile) return true
        val have = glibcMinor(libc, GLIBC_RELEASE) { it.firstOrNull() } ?: return true
        val libs = FileUtils.readString(File(rootfs, "etc/ld.so.preload"))?.lines()
            ?.map { it.trim() }?.filter { it.startsWith("/") } ?: return true
        val need = libs.mapNotNull { File(rootfs + it).takeIf { f -> f.isFile }?.let { f -> glibcMinor(f, GLIBC_NEED) { m -> m.maxOrNull() } } }.maxOrNull() ?: return true
        return have >= need
    }

    private const val PRELOAD_DIR = "/run/droiddeck-preload"
    private const val NET_LINK = "etc/droiddeck-net"

    private const val ZYPAK_SHIM = "#!/bin/sh\nprogram=\$1\nshift\nif [ -n \"\${ELECTRON_RUN_AS_NODE:-}\" ]; then\n  exec \"\$program\" \"\$@\"\nfi\nexec \"\$program\" --no-sandbox \"\$@\"\n"

    private fun zypakShims(binds: List<Bind>, root: File, dir: File): List<Bind> {
        val wrappers = listOf("/app/bin/zypak-wrapper.sh", "/app/bin/zypak-wrapper").filter { guest ->
            val host = File(hostPath(binds, root.path, guest)).toPath()
            Files.isRegularFile(host, java.nio.file.LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(host)
        }
        if (wrappers.isEmpty()) return emptyList()
        val shim = File(dir, "zypak-wrapper")
        shim.writeText(ZYPAK_SHIM)
        chmod(shim, 0x1ed)
        return wrappers.map { Bind(shim.path, it) }
    }

    private fun browserSandboxes(env: MutableMap<String, String>) {
        env.putIfAbsent("ZYPAK_ZYGOTE_STRATEGY_SPAWN", "0")
        env.putIfAbsent("QTWEBENGINE_DISABLE_SANDBOX", "1")
        if (env.containsKey("DISPLAY")) env["XDG_SESSION_TYPE"] = "x11"
        for (name in listOf("MOZ_DISABLE_CONTENT_SANDBOX", "MOZ_DISABLE_GMP_SANDBOX", "MOZ_DISABLE_RDD_SANDBOX",
                            "MOZ_DISABLE_SOCKET_PROCESS_SANDBOX", "MOZ_DISABLE_UTILITY_SANDBOX",
                            "MOZ_SHM_NO_SEALS")) {
            env.putIfAbsent(name, "1")
        }
    }

    private fun genericCpuinfo(context: Context): File? = try {
        val out = File(LinuxRuntime.liveDir(context), "cpuinfo-generic")
        val text = File("/proc/cpuinfo").readLines()
            .filterNot { it.startsWith("CPU implementer") || it.startsWith("CPU part") || it.startsWith("CPU variant") || it.startsWith("CPU revision") }
            .joinToString("\n", postfix = "\n")
        if (!out.isFile || out.readText() != text) {
            val staged = File.createTempFile("cpuinfo", null, LinuxRuntime.liveDir(context))
            staged.writeText(text)
            if (!staged.renameTo(out)) staged.delete()
        }
        out
    } catch (e: Exception) {
        Log.w(TAG, "cpuinfo", e); null
    }

    internal fun normalize(path: String): String {
        val out = ArrayList<String>()
        for (part in path.split('/')) when (part) {
            "", "." -> {}
            ".." -> if (out.isNotEmpty()) out.removeAt(out.size - 1)
            else -> out.add(part)
        }
        return "/" + out.joinToString("/")
    }

    private fun inRoot(root: File, guest: String): File? {
        var f = root
        for (part in guest.split('/').filter { it.isNotEmpty() }) {
            if (part == "..") return null
            f = File(f, part)
            if (Files.isSymbolicLink(f.toPath())) return null
        }
        return f
    }

    private fun chmod(f: File, mode: Int) {
        try { Os.chmod(f.path, mode) } catch (e: Exception) {   }
    }

    private val SANDBOX_LOADERS = listOf("/usr/lib/aarch64-linux-gnu/ld-linux-aarch64.so.1", "/usr/lib/ld-linux-aarch64.so.1",
        "/lib/ld-linux-aarch64.so.1", "/lib64/ld-linux-aarch64.so.1")
    private val SANDBOX_LIBCS = listOf("/usr/lib/aarch64-linux-gnu/libc.so.6", "/usr/lib/libc.so.6", "/lib/aarch64-linux-gnu/libc.so.6")
    private val SANDBOX_LIB_DIRS = listOf("/app/lib/aarch64-linux-gnu", "/app/lib", "/usr/lib/aarch64-linux-gnu", "/usr/lib")
    private val seccompPatched = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * The sandbox started by the runtime's own glibc loader with the native hook, which maps the
     * sandbox's mounts; null when the runtime cannot load the hook (older glibc), so proot runs it.
     */
    private fun nativeLaunch(context: Context, plan: Plan): Pair<List<String>, Map<String, String>>? {
        val rootfs = LinuxRuntime.rootDir(context)
        val sandbox = plan.root.path
        fun host(guest: String) = File(hostPath(plan.binds, sandbox, guest))
        if (!hasEnvTool(plan)) {
            val program = plan.argv.firstOrNull()?.takeIf { it.startsWith("/") }?.let(::host)?.canonicalFile
                ?.takeIf { it.isFile && isStaticElf(it) } ?: return null
            if (!linkMounts(plan)) return null
            return (NativeGuest.execPrefix(program.path) + listOf(program.path) + plan.argv.drop(1)) to plan.env
        }
        val loader = SANDBOX_LOADERS.map(::host).firstOrNull { it.isFile }?.canonicalFile ?: return null
        val libc = SANDBOX_LIBCS.map(::host).firstOrNull { it.isFile }?.canonicalFile ?: return null
        val hook = NativeGuest.hook(rootfs)
        val need = glibcMinor(hook, GLIBC_NEED) { it.maxOrNull() } ?: return null
        val have = glibcMinor(libc, GLIBC_RELEASE) { it.firstOrNull() } ?: return null
        if (have < need) {
            Log.i(TAG, "native userland: this runtime's glibc 2.$have cannot load the hook (2.$need); proot runs the sandbox")
            return null
        }
        for (file in listOf(loader, libc)) {
            val key = "${file.path}:${file.length()}:${file.lastModified()}"
            if (key in seccompPatched) continue
            // an unpatched loader or libc dies under Android's filter before the hook loads: proot runs it
            val patched = runCatching { ElfSeccompPatch.patchFile(file) }
                .onFailure { Log.e(TAG, "native userland: could not patch $file for Android's seccomp filter; proot runs the sandbox", it) }
            if (patched.isFailure) return null
            seccompPatched.add("${file.path}:${file.length()}:${file.lastModified()}")
        }
        val program = host(plan.envTool).canonicalFile.takeIf { it.isFile } ?: return null
        if (!linkMounts(plan)) return null
        writeRunpathConf(plan, ::host)
        val launch = envToolLaunch(loader, program, plan)
        val env = linkedMapOf(
            "DDNATV_USER" to plan.env["DDNATV_USER"].orEmpty(),
            "DDNATV_ROOT" to sandbox,
            "DDNATV_EXEC" to NativeGuest.execLoader.orEmpty(),
            "DDNATV_LINK_ROOT" to rootfs.path,
            "DDNATV_REAL_EXE" to program.path,
            "DDNATV_BINDS" to plan.binds.joinToString("|") { "${it.host}:${it.guest}" },
            "DDNATV_HOSTNAME" to SessionPrefs.guestHostname(context),
            "LD_LIBRARY_PATH" to SANDBOX_LIB_DIRS.map(::host).filter { it.isDirectory }.joinToString(":") { it.path },
            "DDNATV_PRELOAD" to plan.sessionPreloads.joinToString(":"),
            "LD_PRELOAD" to hook.path,
        ).filterValues { it.isNotEmpty() }
        return (NativeGuest.simulator(rootfs)?.let { it + launch } ?: (NativeGuest.execPrefix(loader.path) + launch)) to env
    }

    internal fun envToolLaunch(loader: File, program: File, plan: Plan): List<String> =
        listOf(loader.path, "--argv0", File(plan.envTool).name, program.path, "-i") +
            plan.env.map { (k, v) -> "$k=$v" } + plan.argv

    private val runpathDirs = java.util.concurrent.ConcurrentHashMap<String, List<String>>()

    /**
     * ld.so opens a library's absolute RUNPATH (libpulse's pulseaudio/ directory) without the hook,
     * on Android's own filesystem, so those directories are listed for the hook in the sandbox's
     * ld.so.conf too, as [NativeGuest.syncLibraryDirs] does for the rootfs. A checkout never changes.
     */
    private fun writeRunpathConf(plan: Plan, host: (String) -> File) {
        val confDir = inRoot(plan.root, "/run/flatpak/ld.so.conf.d")?.takeIf { it.isDirectory } ?: return
        val dirs = sortedSetOf<String>()
        for (top in listOf("/usr/lib", "/app/lib")) {
            val real = host(top).takeIf { it.isDirectory }?.canonicalFile ?: continue
            dirs += runpathDirs.getOrPut(real.path) {
                real.walkTopDown().maxDepth(4).onEnter { !Files.isSymbolicLink(it.toPath()) }
                    .filter { it.isFile && ".so" in it.name && !Files.isSymbolicLink(it.toPath()) }
                    .flatMap { runCatching { ElfRunpath.read(it) }.getOrDefault(emptyList()) }
                    .filter { it.startsWith("/usr/") || it.startsWith("/app/") || it.startsWith("/lib") }
                    .distinct().toList()
            }
        }
        if (dirs.isEmpty()) return
        runCatching { File(confDir, "runtime-999-droiddeck-runpath.conf").writeText(dirs.joinToString("\n", postfix = "\n")) }
    }

    /** A runtime extension's apply_extra runs in a sandbox with nothing but the extension itself. */
    private fun hasEnvTool(plan: Plan): Boolean =
        File(hostPath(plan.binds, plan.root.path, plan.envTool)).let { it.exists() || Files.isSymbolicLink(it.toPath()) }

    internal fun isStaticElf(file: File): Boolean = try {
        java.io.RandomAccessFile(file, "r").use { f ->
            val head = ByteArray(64).also { f.readFully(it) }
            if (head[0] != 0x7f.toByte() || head[1] != 'E'.code.toByte() || head[4] != 2.toByte() || head[5] != 1.toByte()) return false
            val le = java.nio.ByteBuffer.wrap(head).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            val phoff = le.getLong(32)
            val phentsize = le.getShort(54).toInt() and 0xffff
            val phnum = le.getShort(56).toInt() and 0xffff
            val entry = ByteArray(4)
            (0 until phnum).none { i ->
                f.seek(phoff + i.toLong() * phentsize)
                f.readFully(entry)
                java.nio.ByteBuffer.wrap(entry).order(java.nio.ByteOrder.LITTLE_ENDIAN).int == 3 // PT_INTERP
            }
        }
    } catch (_: java.io.IOException) {
        false
    }

    /**
     * The kernel follows paths the hook does not see (ld.so, symbolic links), so each top-level
     * mount of the sandbox is also a link to its source in the sandbox's own root, and the
     * sandbox's links with absolute guest targets are made relative, which reaches them through those.
     * False when a mount's place could not be made; proot then runs the sandbox, whose mounts hide
     * whatever was left at their places.
     */
    private fun linkMounts(plan: Plan): Boolean {
        val root = plan.root.toPath()
        plan.root.walkTopDown().onEnter { !Files.isSymbolicLink(it.toPath()) }.map { it.toPath() }
            .filter { Files.isSymbolicLink(it) }.toList().forEach { link ->
                runCatching {
                    val target = Files.readSymbolicLink(link).toString()
                    if (!target.startsWith("/")) return@runCatching
                    Files.delete(link)
                    Files.createSymbolicLink(link, link.parent.relativize(root.resolve(target.removePrefix("/"))))
                }
            }
        // a mount inside another mount (a GL extension at /usr/lib/aarch64-linux-gnu/GL) needs its own
        // place: the links of the mounts it is in become directories of links to their entries
        val entryLinks = HashSet<java.nio.file.Path>()
        for (bind in plan.binds.sortedBy { it.guest.length }) {
            if (bind.guest == "/") continue
            val at = try {
                mountPlace(plan.root, bind.guest, entryLinks)?.also { at ->
                    val path = at.toPath()
                    if (path in entryLinks) {
                        Files.delete(path)
                        entryLinks.remove(path)
                    }
                }
            } catch (e: java.io.IOException) {
                Log.e(TAG, "native userland: could not make a place for ${bind.guest}; proot runs the sandbox", e)
                return false
            } ?: continue
            val path = at.toPath()
            if (at.exists() || Files.isSymbolicLink(path)) continue
            at.parentFile?.mkdirs()
            runCatching { Files.createSymbolicLink(path, java.nio.file.Paths.get(bind.host)) }
        }
        return true
    }

    private fun mountPlace(root: File, guest: String, entryLinks: MutableSet<java.nio.file.Path>): File? {
        val parts = guest.split('/').filter { it.isNotEmpty() }
        var f = root
        for ((i, part) in parts.withIndex()) {
            if (part == "..") return null
            f = File(f, part)
            val path = f.toPath()
            if (i == parts.lastIndex || !Files.isSymbolicLink(path)) continue
            val target = Files.readSymbolicLink(path)
            // a link of the sandbox's own tree, made relative above, is not a mount
            if (!target.isAbsolute) return null
            Files.delete(path)
            entryLinks.remove(path)
            Files.createDirectory(path)
            target.toFile().listFiles()?.forEach { entry ->
                val link = path.resolve(entry.name)
                Files.createSymbolicLink(link, entry.toPath())
                entryLinks.add(link)
            }
        }
        return f
    }

    internal fun prootEnvironment(plan: Plan, startsThroughEnvTool: Boolean): Map<String, String> =
        if (startsThroughEnvTool) emptyMap() else plan.env - "LD_PRELOAD"

    private fun run(context: Context, plan: Plan, client: LocalSocket, out: DataOutputStream, id: Int) {
        val verbose = plan.env["DROIDDECK_PROOT_VERBOSE"]?.toIntOrNull()
        val nativeSession = NativeGuest.forSession(context)
        val native = if (nativeSession) nativeLaunch(context, plan) else null
        val builder = if (native != null) {
            ProcessBuilder(native.first).redirectErrorStream(true)
                .directory(File(hostPath(plan.binds, plan.root.path, plan.cwd)).takeIf { it.isDirectory } ?: plan.root)
                .also { b -> b.environment().apply { clear(); putAll(native.second) } }
        } else {
            val reason = if (nativeSession) "sandbox native launch unavailable" else "parent guest uses PRoot"
            Log.i(TAG, "Flatpak: using PRoot ($reason)")
            val cmd = LinuxRuntime.prootPrefix(context, plan.root, plan.cwd)
            if (verbose != null) { cmd.add("-v"); cmd.add(verbose.toString()) }
            plan.binds.forEach { cmd.add("-b"); cmd.add(it.spec) }
            val envTool = hasEnvTool(plan)
            if (envTool) {
                cmd.add(plan.envTool)
                cmd.add("-i")
                plan.env.forEach { (k, v) -> cmd.add("$k=$v") }
            }
            cmd.addAll(plan.argv)
            ProcessBuilder(cmd).redirectErrorStream(true).directory(plan.root).also { b ->
                b.environment().apply {
                    clear()
                    putAll(prootEnvironment(plan, envTool))
                    put("PROOT_LOADER", LinuxRuntime.prootLoader(context).path)
                    put("PROOT_TMP_DIR", LinuxRuntime.prootTempDir(context).path)
                    LinuxRuntime.prootLibraryPath(context).takeIf { it.isNotEmpty() }?.let { put("LD_LIBRARY_PATH", it) }
                }
            }
        }
        val process = builder.start()
        val pid = HostProcess.pidOf(process)
        com.droiddeck.launcher.session.OrphanReaper.keep(pid)
        Log.i(TAG, "sandbox $id pid $pid: ${plan.argv.joinToString(" ")} (${plan.binds.size} binds)")
        synchronized(out) { frame(out, 'P', pid.toString().toByteArray()) }
        Thread({
            try { while (client.inputStream.read() >= 0) {   } }
            catch (e: IOException) {   }
            if (process.isAlive) {
                Log.i(TAG, "sandbox $id: its bwrap is gone; stopping it")
                if (pid > 0) {
                    runCatching { android.system.Os.kill(pid, android.system.OsConstants.SIGQUIT) }
                } else {
                    process.destroy()
                }
                try {
                    if (!process.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) process.destroyForcibly()
                } catch (_: InterruptedException) {
                }
            }
        }, "bwrap-$id-watch").apply { isDaemon = true; start() }
        val buffer = ByteArray(16384)
        var logged = 0
        process.inputStream.use { stream ->
            while (true) {
                val n = try { stream.read(buffer) } catch (e: IOException) { -1 }
                if (n < 0) break
                if (logged < 4096 || verbose != null) {
                    String(buffer, 0, if (verbose != null) n else minOf(n, 4096 - logged)).lines().filter { it.isNotBlank() }
                        .forEach { Log.i(TAG, "sandbox $id: $it") }
                    logged += n
                }
                try { synchronized(out) { frame(out, 'O', buffer.copyOf(n)) } } catch (e: IOException) { break }
            }
        }
        val status = process.waitFor()
        com.droiddeck.launcher.session.OrphanReaper.release(pid)
        Log.i(TAG, "sandbox $id exited $status")
        runCatching { synchronized(out) { frame(out, 'X', status.toString().toByteArray()) } }
    }

    private fun frame(out: DataOutputStream, kind: Char, payload: ByteArray) {
        out.writeByte(kind.code)
        out.writeInt(payload.size)
        out.write(payload)
        out.flush()
    }
}
