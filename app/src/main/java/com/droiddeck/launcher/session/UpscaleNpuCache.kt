package com.droiddeck.launcher.session

import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest

/**
 * The in-game upscaler's NPU graph caches. Ported from Bannerlator 175591cf (NeuralScaleCache).
 *
 * The layer compiles each NPU graph (FSR 4.1.2 Lite, FSR 4.1.1 Full; fixed 1080p tensors, one per HTP generation) the
 * first time a game runs it and saves it in <data>/fsr4/<HTP arch>/ (fsr4_qnn.c cache_rel_path). That folder is in the
 * Linux runtime, which a runtime reinstall replaces, and a graph compiled during a game holds the NPU runtime lock every
 * frame waits for (seconds at 0 fps on the first switch to Full). Here the caches live in files/upscale/npu-cache/<key>
 * (key = HTP arch + QNN runtime + upscaler data version, so a cache never meets other libraries or weights),
 * <data>/fsr4/<arch> links there, graphs the APK ships for the key are copied in, and [UpscaleNpuPrepService] builds the
 * missing ones in its own process.
 */
internal object UpscaleNpuCache {
    private const val TAG = "UpscaleNpuCache"

    /** Graphs shipped in the APK: assets/upscale/npu-graphs/<key>/<cache file>. None ship today. */
    private const val SHIPPED = "upscale/npu-graphs"

    /** A "running" status older than this is a prep process that died. */
    private const val PREP_STALE_MS = 10L * 60L * 1000L

    /** One NPU graph the layer loads (fsr412_lite.c / fsr411_full_gpu.c): the S8 graph, or its U8 fallback. */
    class Graph(
        val id: String, val wpack: String, val cache: String, val name: String,
        val fbWpack: String, val fbCache: String, val fbName: String,
    ) {
        /** Its file names in the cache folder (the layer writes them to the arch folder whatever folder it names). */
        val files: List<String> get() = listOf(cache, fbCache).map { it.substringAfterLast('/') }
    }

    val LITE = Graph("lite",
        "fsr412_lite/fsr412_lite_zc_s8.wpack", "v81/fsr412_lite_zc_s8_cache.bin", "fsr412_lite_zc_s8",
        "fsr412_lite/fsr412_lite_zc_i8.wpack", "v81/fsr412_lite_zc_i8_cache.bin", "fsr412_lite_zc_i8")
    val FULL = Graph("full",
        "fsr411_full/performance/fsr411_full_zc_s8.wpack", "v81/fsr411_full_zc_s8_v2_cache.bin", "fsr411_full_zc_s8_v2",
        "fsr411_full/performance/fsr411_full_zc_i8.wpack", "v81/fsr411_full_zc_i8_v2_cache.bin", "fsr411_full_zc_i8_v2")
    val GRAPHS = listOf(LITE, FULL)

    fun root(context: Context) = File(context.filesDir, "upscale/npu-cache")
    fun fsr4Dir(context: Context) = File(UpscaleComponent.dataDir(context), "fsr4")
    internal fun statusFile(context: Context) = File(context.filesDir, "upscale/npu-prep-status")
    private fun timesFile(context: Context) = File(context.filesDir, "upscale/npu-prep-times.properties")

    /** Holds the prep process's pid while it is in Qualcomm's libraries; still there afterwards = it died in them. */
    fun guardFile(context: Context) = File(context.filesDir, "upscale/npu-prep-guard")

    private fun prepPid(context: Context): Int? = runCatching { guardFile(context).readText().toInt() }.getOrNull()

    /** The pinned upscaler data the graphs are built from ([UpscaleComponent.UPSTREAM_COMMIT]). */
    val dataVersion: String get() = "neuralscale-" + UpscaleComponent.UPSTREAM_COMMIT.take(8)

    /** Whose QNN libraries build and run the graphs: the bundled ones (named by their checksums) or the phone's own
     *  (which change with a system update, so named by the build). */
    fun runtimeId(npu: UpscaleComponent.Npu, fingerprint: String = Build.FINGERPRINT.orEmpty()): String =
        if (npu.systemLibs) "system-" + Integer.toHexString(fingerprint.hashCode())
        else "qnn-" + digest8(UpscaleComponent.FILES.filter { it.group == UpscaleComponent.Group.NPU }.joinToString(",") { it.sha256 })

    /** "v79_qnn-1a2b3c4d_neuralscale-71c140d9". */
    fun key(arch: String, runtime: String, data: String): String =
        "${arch}_${runtime}_$data".replace(Regex("[^A-Za-z0-9._-]"), "_")

    /** The key for this device now; null without a usable NPU or before the upscaler data is downloaded. */
    fun currentKey(context: Context, npu: UpscaleComponent.Npu? = UpscaleComponent.npu()): String? {
        if (npu == null || !File(fsr4Dir(context), LITE.wpack).isFile) return null
        return key(npu.arch, runtimeId(npu), dataVersion)
    }

    private fun isLink(f: File) = runCatching { Files.isSymbolicLink(f.toPath()) }.getOrDefault(false)

    /**
     * <fsr4>/<arch> -> <root>/<key>, caches of other keys dropped. A real <arch> folder (caches an older build saved in
     * the runtime, made with the same data) moves its files in first. Returns the cache folder; [key] null: only the
     * link goes. Never throws.
     */
    fun link(root: File, fsr4: File, arch: String, key: String?): File? {
        val link = File(fsr4, arch)
        if (key == null) {
            if (isLink(link)) link.delete()
            return null
        }
        return try {
            val dir = File(root, key).apply { mkdirs() }
            root.listFiles()?.forEach { if (it.name != key) it.deleteRecursively() }
            if (link.isDirectory && !isLink(link)) {
                link.listFiles()?.forEach { f -> val t = File(dir, f.name); if (!t.exists()) f.renameTo(t) }
                link.deleteRecursively()
            }
            if (isLink(link) && runCatching { Files.readSymbolicLink(link.toPath()).toString() }.getOrNull() != dir.absolutePath) link.delete()
            if (!isLink(link)) {
                fsr4.mkdirs()
                Files.createSymbolicLink(link.toPath(), dir.toPath())
            }
            dir
        } catch (t: Throwable) {
            Log.w(TAG, "NPU cache link failed", t)
            null
        }
    }

    /** Copies the graphs the APK ships for [key] that [dir] does not have yet. */
    fun seed(context: Context, dir: File, key: String) {
        val names = runCatching { context.assets.list("$SHIPPED/$key") }.getOrNull().orEmpty()
        for (n in names) {
            val dst = File(dir, n)
            if (dst.isFile && dst.length() > 0) continue
            val tmp = File(dir, "$n.tmp")
            val ok = runCatching {
                context.assets.open("$SHIPPED/$key/$n").use { input -> tmp.outputStream().use { input.copyTo(it) } }
                tmp.renameTo(dst)
            }.getOrDefault(false)
            if (!ok) tmp.delete()
            Log.i(TAG, "shipped NPU graph $n: " + if (ok) "copied" else "copy failed")
        }
    }

    /** The cache file of [g] in <root>/<key> (its S8 graph or the U8 fallback), or null. */
    fun cached(root: File, key: String, g: Graph): File? =
        g.files.map { File(File(root, key), it) }.firstOrNull { it.isFile && it.length() > 0 }

    /**
     * After the upscaler files are in place (session start, a download): links the caches and copies shipped graphs,
     * then, with [prep], builds the missing graphs in [UpscaleNpuPrepService]. Never throws.
     */
    fun afterFiles(context: Context, prep: Boolean) {
        val app = context.applicationContext
        Thread({
            runCatching {
                if (prepPid(app)?.let { File("/proc/$it").exists() } == true) return@runCatching
                val npu = UpscaleComponent.npu() ?: return@runCatching
                val key = currentKey(app, npu) ?: return@runCatching
                val dir = link(root(app), fsr4Dir(app), npu.arch, key) ?: return@runCatching
                seed(app, dir, key)
                if (prep && !guardFile(app).exists() && npuFilesReady(app, npu) && GRAPHS.any { cached(root(app), key, it) == null }) prepare(app, npu = npu)
            }.onFailure { Log.w(TAG, "NPU cache setup failed", it) }
        }, "upscale-npu-cache").start()
    }

    fun npuFilesReady(context: Context, npu: UpscaleComponent.Npu): Boolean =
        npu.systemLibs || UpscaleComponent.filesReady(context, setOf(UpscaleComponent.Group.NPU), npu.arch)

    // ── Prep (UpscaleNpuPrepService) ──────────────────────────────────────────────────────────────────

    /**
     * What the Prepare NPU row shows. [known] false: no key (no usable NPU, or the data is not downloaded). [fraction]
     * 0..1 while it runs: exact at each finished graph, in between estimated from that graph's last build time on this
     * device (never past 95 % of its step).
     */
    class PrepState(val known: Boolean, val ready: Set<String>, val running: String?, val failed: String?, val fraction: Float? = null) {
        val allReady: Boolean get() = known && GRAPHS.all { it.id in ready }
    }

    fun state(context: Context, nowMs: Long = System.currentTimeMillis()): PrepState {
        val key = runCatching { currentKey(context) }.getOrNull()
        val ready = if (key == null) emptySet() else GRAPHS.filter { cached(root(context), key, it) != null }.map { it.id }.toSet()
        val pid = prepPid(context)
        return prepState(key != null, ready, readStatus(context), nowMs, died = pid != null && !File("/proc/$pid").exists())
    }

    internal fun prepState(known: Boolean, ready: Set<String>, st: Map<String, String>, nowMs: Long, died: Boolean = false): PrepState {
        val fresh = !died && nowMs - (st["ts"]?.toLongOrNull() ?: 0L) < PREP_STALE_MS
        val running = if (st["state"] == "running" && fresh) st["graph"].orEmpty() else null
        val failed = if (st["state"] == "failed") st["error"].orEmpty() else if (died && st["state"] == "running") "" else null
        return PrepState(known, ready, running, failed, if (running == null) null else fraction(st, nowMs))
    }

    internal fun fraction(st: Map<String, String>, nowMs: Long): Float {
        val total = (st["total"]?.toIntOrNull() ?: 1).coerceAtLeast(1)
        val index = (st["index"]?.toIntOrNull() ?: 0).coerceIn(0, total - 1)
        val since = st["since"]?.toLongOrNull() ?: nowMs
        val expect = (st["expect"]?.toLongOrNull() ?: 5000L).coerceAtLeast(500L)
        val within = ((nowMs - since).toFloat() / expect).coerceIn(0f, 0.95f)
        return (index + within) / total
    }

    internal fun parseStatus(lines: List<String>): Map<String, String> = lines.mapNotNull { l ->
        val eq = l.indexOf('=')
        if (eq <= 0) null else l.substring(0, eq) to l.substring(eq + 1)
    }.toMap()

    private fun readStatus(context: Context): Map<String, String> =
        parseStatus(runCatching { statusFile(context).readLines() }.getOrDefault(emptyList()))

    /** [index] of [total] graphs this run builds; [expectMs] = that graph's last build time on this device. */
    fun writeStatus(context: Context, state: String, graph: String?, error: String? = null,
                    index: Int = 0, total: Int = 1, expectMs: Long = 0L, npu: UpscaleComponent.Npu? = null) {
        runCatching {
            val file = statusFile(context)
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            val now = System.currentTimeMillis()
            tmp.writeText("state=$state\ngraph=${graph.orEmpty()}\nerror=${error.orEmpty()}\nts=$now\n" +
                "index=$index\ntotal=$total\nsince=$now\nexpect=$expectMs\n" +
                (npu?.let { "arch=${it.arch}\narch_from=${it.archSource}\n" } ?: ""))
            tmp.renameTo(file)
        }
    }

    /** How long [g] took to build last time on this device (first time: about what the Odin 3 Portal takes). */
    fun expectedMs(context: Context, g: Graph): Long =
        runCatching { timesFile(context).readLines() }.getOrDefault(emptyList())
            .firstOrNull { it.startsWith("${g.id}=") }?.substringAfter('=')?.toLongOrNull()
            ?: if (g === FULL) 4500L else 5000L

    fun rememberMs(context: Context, g: Graph, ms: Long) {
        runCatching {
            val f = timesFile(context)
            f.parentFile?.mkdirs()
            val lines = (if (f.isFile) f.readLines() else emptyList()).filterNot { it.startsWith("${g.id}=") } + "${g.id}=$ms"
            f.writeText(lines.joinToString("\n") + "\n")
        }
    }

    /**
     * Builds the missing graphs in [UpscaleNpuPrepService]'s own process ([ids]: "lite", "full", in that order; empty =
     * both). Never throws; false when the service could not be started (a game then compiles what it needs, as before).
     */
    fun prepare(context: Context, ids: List<String> = emptyList(), npu: UpscaleComponent.Npu? = UpscaleComponent.npu()): Boolean = runCatching {
        val i = Intent(context, UpscaleNpuPrepService::class.java)
            .putExtra(UpscaleNpuPrepService.EXTRA_GRAPHS, ids.ifEmpty { GRAPHS.map { it.id } }.toTypedArray())
            .putExtra(UpscaleNpuPrepService.EXTRA_NPU, npu)
        context.applicationContext.startService(i) != null
    }.onFailure { Log.w(TAG, "NPU prep not started", it) }.getOrDefault(false)

    private fun digest8(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).take(4).joinToString("") { "%02x".format(it) }
}

/** JNI of the upscaler layer library (tools/upscale/layer/upscale_prep_jni.c), loaded only in the prep process. */
internal object UpscaleNpuPrepNative {
    /** 2 = the cache was there, 1 = built, 0 = failed. */
    @JvmStatic external fun nativePrecompile(dir: String, wpack: String, cache: String, graph: String, power: String): Int
    @JvmStatic external fun nativeLastError(): String
}
