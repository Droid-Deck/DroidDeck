package com.droiddeck.launcher.session

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.droiddeck.launcher.core.DeviceSupport
import com.droiddeck.launcher.core.Hashes
import com.droiddeck.launcher.frontend.Library
import com.droiddeck.launcher.gpu.LinuxVulkanDriver
import com.droiddeck.launcher.runtime.GuestCommand
import com.droiddeck.launcher.runtime.LinuxRuntime
import com.droiddeck.launcher.stores.StoreInstallRoot
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

object ShaderPrecompManager {
    private const val TAG = "ShaderPrecomp"
    internal const val REPLAY = "usr/local/bin/droiddeck-fossilize-replay"
    private const val OWN_ONLY = "DROIDDECK_REPLAY_OWN_ONLY=1"
    internal const val ENV_FILE = "droiddeck-replay.env"
    internal const val OWN_ENV_FILE = "droiddeck-replay-own.env"
    internal const val CACHE_DIR = "mesa_shader_cache_sf"
    internal const val REPLAYED_FILE = "droiddeck-replayed"
    internal const val STAMP_FILE = "droiddeck-shaders-prepared"
    internal const val ATTEMPTED_FILE = "droiddeck-shaders-attempted"
    internal const val REFUSED_FILE = "droiddeck-shaders-refused"
    private const val RECORDING = "steamapprun_pipeline_cache."
    private const val STAMP_FORMAT = "replay-inputs-2"
    internal const val PARTIAL_FILE = "droiddeck-shaders-partial"
    internal const val RUNTIME_ICD = "usr/share/vulkan/icd.d/freedreno_icd.json"
    internal const val PARTIAL_EXIT = 75
    private const val GUARD_MS = 3_000L
    private const val RETRY_MS = 15_000L
    private const val SHORTCUT_FLAG = 0x02000000L
    private val admission = Any()
    private var waiting = false
    private var requests = 0
    @Volatile private var manualRun = false
    @Volatile private var activeFlag: AtomicBoolean? = null
    private const val GUEST_REPLAY = "/$REPLAY"
    internal const val REPLAY_WRAPPER =
        "[ -z \"\$1\" ] || taskset -cp \"\$1\" \"\$\$\" >/dev/null 2>&1 || true; renice -n 19 \"\$\$\" >/dev/null 2>&1 || true; shift; exec \"\$@\""
    private val CPU_DIR = Regex("""cpu(\d+)""")

    data class Game(
        val key: String, val name: String, val shaderDir: File, val archives: List<File>, val env: Map<String, String>,
        val stamp: String = "", val pending: List<File> = archives, val refused: Boolean = false,
    ) {
        val prepared: Boolean get() = pending.isEmpty()
        val compilable: Boolean get() = !prepared && !refused
    }

    internal data class Driver(val env: Map<String, String>, val id: String)

    data class UiState(
        val ready: List<Game> = emptyList(),
        val cacheBytes: Long = 0L,
        val supported: Boolean = false,
        val running: String? = null,
        val runningKey: String? = null,
        val done: Int = 0,
        val total: Int = 0,
        val pipelinesDone: Int = 0,
        val pipelinesTotal: Int = 0,
        val clearing: Boolean = false,
        val failed: String? = null,
    )

    private var runFailures = emptyList<String>()

    var uiState by mutableStateOf(UiState())
        private set

    var queuedKeys by mutableStateOf(emptySet<String>())
        private set
    private val queued = HashSet<String>()

    var requested by mutableStateOf(false)
        private set

    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Any()
    private var worker: Thread? = null
    private val generation = AtomicInteger()
    @Volatile private var latestGames: List<Library.SteamGame> = emptyList()

    internal fun findArchives(shaderDir: File): List<File> {
        val root = File(shaderDir, "fozpipelinesv6")
        val found = ArrayList<File>()
        fun walk(dir: File, depth: Int) {
            for (child in dir.listFiles().orEmpty().sortedBy { it.name }) {
                if (Files.isSymbolicLink(child.toPath())) continue
                if (child.isFile && child.name.endsWith(".foz") && !LIST_DB.containsMatchIn(child.name) && child.length() > 0L) found.add(child)
                else if (child.isDirectory && depth < 1) walk(child, depth + 1)
            }
        }
        if (Files.isDirectory(root.toPath(), LinkOption.NOFOLLOW_LINKS)) walk(root, 0)
        return found
    }

    internal enum class ArchiveKind { PIPELINES, LAYOUTS, HASHES }

    internal fun replayInputs(unprepared: List<File>, archives: List<File> = unprepared): List<File> =
        if (unprepared.any { archiveKind(it) == ArchiveKind.PIPELINES }) archives.filter { archiveKind(it) != ArchiveKind.HASHES } else emptyList()

    internal data class Application(val name: String, val version: Int)

    internal fun replayPasses(inputs: List<File>): List<List<File>> {
        val recordings = inputs.filter { isRecording(it) && archiveKind(it) == ArchiveKind.PIPELINES }
        if (recordings.isEmpty()) return listOf(inputs)
        return recordings.groupBy { recordingName(it) }.values
            .groupBy { bucket -> bucket.flatMap { applications(it) }.toSet() }
            .flatMap { (own, buckets) -> profilePasses(inputs, recordings, buckets.flatten().toSet(), own) }
    }

    private fun profilePasses(inputs: List<File>, recordings: List<File>, group: Set<File>, own: Set<Application>): List<List<File>> {
        val pass = inputs.filter { it in group || it !in recordings }
        if (own.isEmpty()) return listOf(pass)
        val first = firstApplication(pass)
        if (first == null || usable(first, own)) return listOf(pass)
        val alone = pass.filter { it in group || applications(it).all { app -> usable(app, own) } }
        return if (pass.all { it in alone || isRecording(it) }) listOf(alone) else listOf(pass, alone)
    }

    private fun usable(app: Application, own: Set<Application>): Boolean = app in own || app.version in 1..own.maxOf { it.version }

    private fun firstApplication(pass: List<File>): Application? = pass.flatMap { applications(it) }.minByOrNull { it.name }

    internal fun passProfile(pass: List<File>): String {
        val own = pass.filter { isRecording(it) && archiveKind(it) == ArchiveKind.PIPELINES }.flatMap { applications(it) }.toSet()
        val first = firstApplication(pass)
        val selected = if (own.isNotEmpty() && (first == null || usable(first, own))) own.map { it.name }.sorted() else listOfNotNull(first?.name)
        return sha256(selected.joinToString("\n")).take(PROFILE_LENGTH)
    }

    internal fun replayedFile(pass: List<File>): String = "$REPLAYED_FILE-${passProfile(pass)}"

    internal fun adoptReplayed(cache: File, passes: List<List<File>>, inputs: List<File>) {
        val shared = cache.listFiles { file -> file.name.startsWith("$REPLAYED_FILE.") }.orEmpty()
        for (file in shared) runCatching {
            if (passes == listOf(inputs)) Files.move(file.toPath(), File(cache, replayedFile(inputs) + file.name.removePrefix(REPLAYED_FILE)).toPath())
            else Files.delete(file.toPath())
        }.onFailure { runCatching { Files.deleteIfExists(file.toPath()) } }
    }

    internal fun passProgress(before: Int, done: Int, total: Int, later: Int, bytes: Long): (UiState) -> UiState =
        { it.copy(pipelinesDone = before + done, pipelinesTotal = before + total + later, cacheBytes = bytes) }

    private fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

    internal fun applications(archive: File): Set<Application> {
        val key = fileKey(archive)
        synchronized(archiveApplications) { archiveApplications[key]?.let { return it } }
        val found = LinkedHashSet<Application>()
        readEntries(archive, { name, flags, data -> found.add(Application(name, apiVersion(flags, data))) }) { _, _, _ -> true }
        synchronized(archiveApplications) { archiveApplications[key] = found }
        return found
    }

    private fun apiVersion(flags: Int, data: ByteArray): Int {
        val text = runCatching {
            if (flags == FOZ_DEFLATE) java.util.zip.InflaterInputStream(data.inputStream()).use(::readApplication) else data
        }.getOrNull()?.toString(Charsets.UTF_8) ?: return 0
        val version = API_VERSION.find(text)?.groupValues?.get(1)?.toLongOrNull() ?: return 0
        return if (version ushr 29 != 0L) 0 else (version ushr 12).toInt()
    }

    private fun readApplication(input: java.io.InputStream): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (out.size() <= FOZ_APPLICATION_LIMIT) {
            val count = input.read(buffer)
            if (count < 0) return out.toByteArray()
            out.write(buffer, 0, count)
        }
        return null
    }

    private fun recordingName(archive: File): String =
        (archive.parentFile?.name?.takeIf { it.startsWith(RECORDING) } ?: archive.name).split('.').take(2).joinToString(".")

    internal fun pipelineTotal(archives: List<File>): Int = pipelineNames(archives).size

    private fun pipelineNames(archives: List<File>): Set<String> {
        val names = HashSet<String>()
        archives.forEach { archive -> readEntries(archive) { name, tag, _ -> if (tag in PIPELINE_TAGS) names.add("$tag:$name"); true } }
        return names
    }

    internal data class Compiled(val done: Int = 0, val skipped: Int = 0) {
        operator fun plus(other: Compiled) = Compiled(done + other.done, skipped + other.skipped)
        val mostlySkipped get() = skipped > done
    }

    internal fun compiled(line: String): Compiled? =
        COMPILED.find(line)?.let { match ->
            val (done, skipped, cached) = match.groupValues.drop(1).map { it.toIntOrNull() ?: return null }
            Compiled(done + cached, skipped)
        }

    internal fun mostlySkipped(shaderDir: File, stored: String, passes: List<List<File>>): Boolean {
        if (COUNTED in stored.lines()) return false
        val lists = File(shaderDir, CACHE_DIR).listFiles { file -> file.name.startsWith(REPLAYED_FILE) && Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS) }.orEmpty()
        val compared = passes.flatMap { pass -> listOf(replayedFile(pass)) + pass.map { fileKey(it) } }
        val key = (lists.sortedBy { it.name }.map { fileKey(it) } + compared + stored).joinToString("\n")
        synchronized(skippedGames) { skippedGames[key]?.let { return it } }
        val found = passes.any { pass ->
            val own = lists.filter { it.name.startsWith("${replayedFile(pass)}.") || it.name.startsWith("$REPLAYED_FILE.") }
            if (own.isEmpty()) return@any false
            val names = pipelineNames(pass)
            val devices = own.groupBy { REPLAYED_DEVICE.find(it.name)?.value ?: it.name }.values
            devices.maxOf { fragments -> pipelineNames(fragments).count { it in names } } * 2 < names.size
        }
        synchronized(skippedGames) { skippedGames[key] = found }
        return found
    }

    internal fun passesResult(results: List<Int>): Int =
        results.firstOrNull { replayFailed(it) } ?: results.firstOrNull { it == PARTIAL_EXIT } ?: 0

    internal fun hasPipelines(archive: File): Boolean = archiveKind(archive) == ArchiveKind.PIPELINES

    internal fun archiveKind(archive: File): ArchiveKind {
        val key = fileKey(archive)
        synchronized(pipelineArchives) { pipelineArchives[key]?.let { return it } }
        var hashes = false
        val dataFree = readEntries(archive) { _, tag, stored ->
            if (tag in PIPELINE_TAGS) hashes = true
            tag !in PIPELINE_TAGS || stored == 0L
        }
        val found = if (!dataFree) ArchiveKind.PIPELINES else if (hashes) ArchiveKind.HASHES else ArchiveKind.LAYOUTS
        synchronized(pipelineArchives) { pipelineArchives[key] = found }
        return found
    }

    private fun fileKey(archive: File): String = "${archive.path}:${archive.length()}:${archive.lastModified()}"

    private fun readEntries(
        archive: File,
        application: ((String, Int, ByteArray) -> Unit)? = null,
        visit: (String, Int, Long) -> Boolean,
    ): Boolean = runCatching {
        java.io.RandomAccessFile(archive, "r").use { file ->
            val magic = ByteArray(FOZ_HEADER)
            if (file.read(magic) != FOZ_HEADER || !magic.copyOf(FOZ_MAGIC.size).contentEquals(FOZ_MAGIC) || magic[FOZ_HEADER - 1].toInt() !in FOZ_VERSIONS) return@use false
            val name = ByteArray(FOZ_NAME)
            val sizes = ByteArray(FOZ_PAYLOAD_HEADER)
            val length = file.length()
            while (file.filePointer < length) {
                if (file.filePointer + FOZ_NAME + FOZ_PAYLOAD_HEADER > length) return@use false
                file.readFully(name)
                file.readFully(sizes)
                val stored = java.nio.ByteBuffer.wrap(sizes).order(java.nio.ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xffffffffL
                val tag = String(name, FOZ_TAG_START, FOZ_TAG_LENGTH, Charsets.US_ASCII).toIntOrNull(16) ?: return@use false
                if (file.filePointer + stored > length) return@use false
                if (!visit(String(name, FOZ_TAG_START, FOZ_NAME - FOZ_TAG_START, Charsets.US_ASCII), tag, stored)) return@use false
                val next = file.filePointer + stored
                if (application != null && tag == APPLICATION_TAG && stored in 1L..FOZ_APPLICATION_LIMIT) {
                    val flags = java.nio.ByteBuffer.wrap(sizes).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt(4)
                    application(String(name, FOZ_TAG_START + FOZ_TAG_LENGTH, FOZ_NAME - FOZ_TAG_START - FOZ_TAG_LENGTH, Charsets.US_ASCII), flags, ByteArray(stored.toInt()).also(file::readFully))
                }
                file.seek(next)
            }
            true
        }
    }.getOrDefault(false)

    private fun isRecording(archive: File): Boolean =
        archive.name.startsWith(RECORDING) || archive.parentFile?.name?.startsWith(RECORDING) == true

    internal fun attempted(stamp: String, archives: List<File>): String {
        val passes = replayPasses(archives.filter { archiveKind(it) != ArchiveKind.HASHES }).groupBy({ passProfile(it) }, { it })
        val lists = passes.flatMap { (profile, inputs) ->
            val names = LinkedHashSet<String>()
            inputs.flatten().distinct().forEach { archive -> readEntries(archive) { name, tag, stored -> if (tag !in APP_TAGS && stored > 0L) names.add(name); true } }
            listOf(PROFILE_MARK + profile) + names
        }
        return (listOf(stamp.lines().first()) + lists).joinToString("\n")
    }

    private fun onlyRepeats(recordings: List<File>, stamp: String, tried: () -> String, passes: List<List<File>>): Boolean {
        if (!recordings.all { isRecording(it) }) return false
        if (recordings.isEmpty()) return true
        val list = tried().lines()
        if (list.first() != stamp.lines().first()) return false
        val attempted = HashMap<String, HashSet<String>>()
        var names = attempted.getOrPut("") { HashSet() }
        list.drop(1).forEach { line -> if (line.startsWith(PROFILE_MARK)) names = attempted.getOrPut(line.removePrefix(PROFILE_MARK)) { HashSet() } else names.add(line) }
        fun known(name: String, profile: String) = name in attempted[profile].orEmpty() || (passes.size == 1 && name in attempted.getValue(""))
        val profiled = passes.map { it.toSet() to passProfile(it) }
        return recordings.all { recording ->
            val profiles = profiled.filter { recording in it.first }.map { it.second }
            profiles.isNotEmpty() && readEntries(recording) { name, tag, _ -> tag in APP_TAGS || profiles.all { known(name, it) } }
        }
    }

    internal fun readEnv(file: File): Map<String, String> {
        if (!Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) return emptyMap()
        return runCatching { file.readLines() }.getOrDefault(emptyList()).mapNotNull { line ->
            val key = line.substringBefore('=', "")
            if (key.isEmpty() || key in OWN_KEYS || !ENV_KEY.matches(key)) null else key to line.substringAfter('=')
        }.toMap()
    }

    private val ENV_KEY = Regex("""(VK_ICD_FILENAMES|VK_DRIVER_FILES|(TU|FD|IR3|MESA)_[A-Z0-9_]+)""")
    private val OWN_KEYS = setOf("MESA_SHADER_CACHE_DIR", "MESA_SHADER_CACHE_DISABLE")
    private val DRIVER_KEYS = setOf("VK_ICD_FILENAMES", "VK_DRIVER_FILES")
    private val STORAGE_KEYS = setOf(
        "MESA_DISK_CACHE_READ_ONLY_FOZ_DBS", "MESA_GLSL_CACHE_DIR", "MESA_GLSL_CACHE_MAX_SIZE", "MESA_SHADER_CACHE_MAX_SIZE",
    )
    private const val UNUSED_DATABASE = "MESA_DISK_CACHE_DATABASE"
    private val PIPELINES = Regex("""Pipelines (\d+) / (\d+)""")
    private val COMPILED = Regex("""Compile (?:graphics|compute|raytracing) (\d+) / \d+, skipped (\d+), cached (\d+)""")
    private val REPLAYED_DEVICE = Regex("""^.*\.[0-9a-f]{32}(?=(\.\d+)?\.foz$)""")
    private val LIBRARY_PATH = Regex(""""library_path"\s*:\s*"([^"]*)"""")
    private val LIBRARY_DIRS = listOf("usr/lib/aarch64-linux-gnu", "usr/lib64", "usr/lib")
    private val LIST_DB = Regex("""_(white|black)list\.foz$""")
    private val FOZ_MAGIC = byteArrayOf(0x81.toByte()) + "FOSSILIZEDB".toByteArray(Charsets.US_ASCII) + byteArrayOf(0, 0, 0)
    private const val FOZ_HEADER = 16
    private val FOZ_VERSIONS = 5..6
    private const val FOZ_NAME = 40
    private const val FOZ_PAYLOAD_HEADER = 16
    private const val FOZ_TAG_START = 16
    private const val FOZ_TAG_LENGTH = 8
    private val PIPELINE_TAGS = setOf(6, 7, 9)
    private const val PASSES = "replay-passes-1"
    private const val COUNTED = "replay-counts-1"
    private const val REPLAYER = "replayer="
    private const val SKIPPED = "skipped="
    private const val PROFILE_MARK = "@"
    private const val PROFILE_LENGTH = 16
    private const val APPLICATION_TAG = 0
    private const val FOZ_APPLICATION_LIMIT = 1L shl 20
    private const val FOZ_DEFLATE = 2
    private val API_VERSION = Regex(""""apiVersion"\s*:\s*(\d+)""")
    private val APP_TAGS = setOf(APPLICATION_TAG, 8)
    private const val PIPELINE_ARCHIVE_CACHE_LIMIT = 256
    private val pipelineArchives = archiveCache<ArchiveKind>()
    private val archiveApplications = archiveCache<Set<Application>>()
    private val skippedGames = archiveCache<Boolean>()

    private fun <T> archiveCache() = object : LinkedHashMap<String, T>(PIPELINE_ARCHIVE_CACHE_LIMIT, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, T>?): Boolean =
            size > PIPELINE_ARCHIVE_CACHE_LIMIT
    }

    internal fun usesSingleFileCache(env: Map<String, String>): Boolean =
        env["MESA_DISK_CACHE_SINGLE_FILE"]?.trim()?.lowercase() in setOf("1", "true", "yes", "y")

    internal fun replayEnv(recorded: Map<String, String>, guestShaderDir: String, driver: Map<String, String>): Map<String, String> =
        recorded.filterKeys { it !in DRIVER_KEYS } + driver + mapOf(
            "MESA_SHADER_CACHE_DIR" to guestShaderDir,
            "MESA_SHADER_CACHE_DISABLE" to "false",
            "DISABLE_GAMESCOPE_WSI" to "1",
            "VK_LOADER_LAYERS_DISABLE" to "~implicit~",
        )

    internal fun threads(cpus: Int = Runtime.getRuntime().availableProcessors(), auto: Boolean = false): Int =
        if (auto) (cpus / 4).coerceIn(1, 2) else (cpus / 2).coerceIn(1, 4)

    internal fun replayFailed(rc: Int): Boolean = rc != 0 && rc != PARTIAL_EXIT

    internal fun replayDone(rc: Int, partialStamp: String, stamp: String): Boolean =
        rc == 0 || (rc == PARTIAL_EXIT && partialStamp == stamp)

    internal enum class Outcome { PREPARED, REFUSED, PARTIAL, FAILED }

    internal fun outcome(rc: Int, partialStamp: String, stamp: String, mostlySkipped: Boolean): Outcome = when {
        replayFailed(rc) -> Outcome.FAILED
        !replayDone(rc, partialStamp, stamp) -> Outcome.PARTIAL
        mostlySkipped -> Outcome.REFUSED
        else -> Outcome.PREPARED
    }

    // Excludes the prime cluster on 3+ tier SoCs and 2-tier perf+prime SoCs (lower tier >= half of max).
    internal fun backgroundCpus(cpuDir: File = File("/sys/devices/system/cpu")): String? {
        val entries = cpuDir.listFiles { f -> f.isDirectory && CPU_DIR.matches(f.name) }
            ?.mapNotNull { dir -> dir.name.removePrefix("cpu").toIntOrNull()?.let { it to dir } }
            ?.sortedBy { it.first }
            .orEmpty()
        if (entries.size < 2) return null
        for (metric in listOf("cpu_capacity", "cpufreq/cpuinfo_max_freq")) {
            val speeds = entries.mapNotNull { (idx, dir) ->
                runCatching { File(dir, metric).readText().trim().toLongOrNull() }.getOrNull()
                    ?.takeIf { it > 0L }?.let { idx to it }
            }
            if (speeds.size != entries.size) continue
            val min = speeds.minOf { it.second }
            val max = speeds.maxOf { it.second }
            if (min >= max) return null
            val nonPrime = speeds.filter { it.second < max }
            val hasMid = nonPrime.any { it.second > min }
            if (!hasMid && (metric != "cpu_capacity" || min * 2L < max)) return null
            return nonPrime.joinToString(",") { it.first.toString() }.ifEmpty { null }
        }
        return null
    }

    internal fun replayCommand(
        env: Map<String, String>,
        archives: List<String>,
        threads: Int,
        cpus: String? = null,
        replayed: String? = null,
    ): List<String> =
        listOf("/usr/bin/env") + env.toSortedMap().map { (k, v) -> "$k=$v" } +
            listOf("/bin/sh", "-c", REPLAY_WRAPPER, "_", cpus.orEmpty(), GUEST_REPLAY,
                "--progress", "--num-threads", threads.toString(), "--timeout-seconds", "30") +
            replayed?.let { listOf("--replayer-cache", it) }.orEmpty() + archives

    internal fun pipelineCount(line: String): Pair<Int, Int>? =
        PIPELINES.find(line)?.let { m -> m.groupValues[1].toIntOrNull()?.let { done -> m.groupValues[2].toIntOrNull()?.let { done to it } } }

    internal fun dirBytes(dir: File): Long {
        if (!Files.isDirectory(dir.toPath(), LinkOption.NOFOLLOW_LINKS)) return 0L
        return runCatching {
            Files.walk(dir.toPath()).use { paths ->
                paths.filter { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }.mapToLong { Files.size(it) }.sum()
            }
        }.getOrDefault(0L)
    }

    internal fun icdLibrary(icd: File, rootfs: File): File? {
        val path = runCatching { LIBRARY_PATH.find(icd.readText())?.groupValues?.get(1)?.replace("\\/", "/") }.getOrNull() ?: return null
        val direct = File(path)
        return when {
            !direct.isAbsolute && '/' !in path ->
                (listOf(File(icd.parentFile, path)) + LIBRARY_DIRS.map { File(rootfs, "$it/$path") }).firstOrNull { it.isFile }
            !direct.isAbsolute -> File(icd.parentFile, path)
            direct.isFile -> direct
            else -> File(rootfs, path.removePrefix("/"))
        }?.takeIf { it.isFile }
    }

    internal fun identity(file: File): String = "${file.path}:${file.length()}:${file.lastModified()}"

    internal fun driverFor(imported: String?, rootfs: File, adreno: Boolean): Driver {
        val runtime = File(rootfs, RUNTIME_ICD).takeIf { imported == null && adreno && it.isFile }
        val guest = imported ?: runtime?.let { "/$RUNTIME_ICD" } ?: return Driver(emptyMap(), "runtime")
        val host = runtime ?: File(guest)
        return Driver(mapOf("VK_DRIVER_FILES" to guest, "VK_ICD_FILENAMES" to guest), identity(icdLibrary(host, rootfs) ?: host))
    }

    private fun driver(context: Context): Driver = driverFor(
        runCatching { LinuxVulkanDriver.resolveIcdPath(context, SessionPrefs.linuxDriver(context)) }.getOrNull(),
        LinuxRuntime.rootDir(context), DeviceSupport.adreno(),
    )

    internal fun stamp(driver: Driver, env: Map<String, String>, shaderDir: File, archives: List<File>): String {
        val mixed = archives.size > 1 && archives.any { isRecording(it) }
        val text = buildString {
            append(STAMP_FORMAT).append('\n')
            if (mixed) append("recorded-profile-3\n")
            append(driver.id).append('\n')
            stampEnv(env).toSortedMap().forEach { (k, v) -> append(k).append('=').append(v).append('\n') }
        }
        return (listOf(sha256(text)) + archives.map { archiveEntry(shaderDir, it) } + PASSES + COUNTED).joinToString("\n")
    }

    private fun stampEnv(env: Map<String, String>): Map<String, String> =
        env.filterKeys { it !in DRIVER_KEYS && it !in STORAGE_KEYS }
            .mapValues { (key, value) -> if (key == UNUSED_DATABASE && usesSingleFileCache(env)) "1" else value }

    private fun archiveEntry(shaderDir: File, archive: File): String = "${archive.relativeTo(shaderDir).path}:${archive.length()}"

    internal fun pendingArchives(
        stored: String, stamp: String, shaderDir: File, archives: List<File>, tried: () -> String = { readStamp(shaderDir, ATTEMPTED_FILE) },
    ): List<File> {
        val done = stored.lines()
        if (done.first() != stamp.lines().first()) return archives
        val entries = done.drop(1).toHashSet()
        val inputs = archives.filter { archiveKind(it) != ArchiveKind.HASHES }
        val passes = replayPasses(inputs)
        if (PASSES !in entries && passes != listOf(inputs)) return archives
        if (mostlySkipped(shaderDir, stored, replayPasses(inputs.filter { archiveEntry(shaderDir, it) in entries }))) return archives
        val added = archives.filter { archiveEntry(shaderDir, it) !in entries }
        return if (onlyRepeats(added, stamp, tried, passes)) emptyList() else added
    }

    internal fun refusal(stamp: String, attempted: String, replayer: String, counts: Compiled): String =
        (listOf(stamp, REPLAYER + replayer, "$SKIPPED${counts.skipped}/${counts.done + counts.skipped}") + attempted.lines().drop(1)).joinToString("\n")

    private fun recordedArchives(refusal: String): Set<String> =
        refusal.lines().drop(1).takeWhile { !it.startsWith(REPLAYER) }.filter { it != PASSES && it != COUNTED }.mapTo(HashSet()) { it.substringBeforeLast(':') }

    internal fun refused(stored: String, stamp: String, replayer: () -> String, shaderDir: File, archives: List<File>): Boolean =
        stored.isNotEmpty() && archives.mapTo(HashSet()) { it.relativeTo(shaderDir).path }.containsAll(recordedArchives(stored)) &&
            pendingArchives(stored, stamp, shaderDir, archives) { stored }.all { archiveKind(it) == ArchiveKind.HASHES } &&
            REPLAYER + replayer() in stored.lines()

    internal fun toPrepare(games: List<Game>): List<Game> = games.filter { it.compilable }

    internal fun finishLater(todo: MutableList<Game>, index: Int, game: Game) {
        writeStamp(game.shaderDir, game.stamp, PARTIAL_FILE)
        if (readStamp(game.shaderDir, PARTIAL_FILE) == game.stamp) todo.add(index + 1, game)
    }

    internal fun dropRefusal(shaderDir: File) {
        runCatching { Files.deleteIfExists(File(shaderDir, REFUSED_FILE).toPath()) }
            .onFailure { Log.w(TAG, "${shaderDir.name}: earlier refusal not removed", it) }
    }

    internal fun preparedStamp(stamp: String, counted: Boolean): String =
        if (counted) stamp else stamp.lines().filter { it != COUNTED }.joinToString("\n")

    internal fun failedNames(current: List<String>, ready: List<Game>): String? =
        (current + ready.filter { it.refused }.map { it.name }).distinct().joinToString(", ").ifEmpty { null }

    internal fun shownFailures(state: UiState, run: List<String>, ready: List<Game>): String? =
        if (state.running == null) failedNames(run, ready) else state.failed

    private fun bundledReplayer(context: Context): String =
        runCatching { context.assets.open("linuxfs/$REPLAY").use { Hashes.sha256(it) } }.getOrElse { replayer(context) }

    private fun replayer(context: Context): String =
        runCatching { Hashes.sha256(File(LinuxRuntime.rootDir(context), REPLAY)) }.getOrDefault("")

    internal fun readStamp(shaderDir: File, name: String = STAMP_FILE): String {
        val file = File(shaderDir, name)
        if (!Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) return ""
        return runCatching { file.readText().trim() }.getOrDefault("")
    }

    internal fun writeStamp(shaderDir: File, stamp: String, name: String = STAMP_FILE) {
        val file = File(shaderDir, name)
        val staged = File(shaderDir, "$name.tmp")
        if (Files.isSymbolicLink(file.toPath()) || Files.isSymbolicLink(staged.toPath())) return
        runCatching {
            staged.writeText(stamp + "\n")
            Files.move(staged.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        }.onFailure { Log.w(TAG, "${shaderDir.name}: preparation not recorded", it) }
    }

    internal fun fallbackEnv(recorded: List<File>): Map<String, String> =
        recorded.filter { Files.isRegularFile(it.toPath(), LinkOption.NOFOLLOW_LINKS) }
            .filterNot { file -> runCatching { OWN_ONLY in file.readLines() }.getOrDefault(true) }
            .sortedByDescending { it.lastModified() }
            .map { readEnv(it) }.firstOrNull { usesSingleFileCache(it) }.orEmpty()

    fun supported(context: Context): Boolean =
        !VenusComponent.wanted(context) && !DeviceSupport.vkBridge(context) &&
            (File(LinuxRuntime.rootDir(context), REPLAY).isFile ||
                LinuxRuntime.isInstalled(context) && SessionFiles.bundled(context, REPLAY))

    private fun shaderCacheRoots(context: Context): List<File> {
        val roots = Library.steamLibraries(context, "arm64").map { it.first } +
            Library.steamLibraries(context, "x86_64").map { it.first } +
            listOf(SessionPrefs.steamRoot(context, "arm64"), SessionPrefs.steamRoot(context, "x86_64")) +
            StoreInstallRoot.externalRoots(context).map { it.first }
        return roots.map { File(it.toString()) }
            .map { root -> SecondaryLibrary.privateRoot(context.filesDir, root).takeIf { File(it, "steamapps/shadercache").isDirectory } ?: root }
            .map { File(it, "steamapps/shadercache") }
    }

    private fun realDirs(dirs: List<File>): List<File> =
        dirs.filter { Files.isDirectory(it.toPath(), LinkOption.NOFOLLOW_LINKS) }
            .distinctBy { runCatching { it.canonicalPath }.getOrDefault(it.path) }

    private fun recordedEnvs(roots: List<File>): List<File> =
        realDirs(roots).flatMap { root -> realDirs(root.listFiles()?.toList().orEmpty()) }
            .flatMap { listOf(File(it, ENV_FILE), File(it, OWN_ENV_FILE)) }

    internal fun shaderKey(appId: Int, gameId: Long): String =
        if (gameId and SHORTCUT_FLAG != 0L && gameId ushr 32 != 0L) (gameId ushr 32).toString() else Integer.toUnsignedString(appId)

    val Library.SteamGame.shaderKey: String get() = shaderKey(appId, gameId)

    private fun candidates(games: List<Library.SteamGame>) =
        games.filter { !it.soundtrack && it.library != Library.EPIC_LAUNCHER && com.droiddeck.launcher.runtime.WindowsClient.byLibrary(it.library) == null }
            .distinctBy { it.shaderKey }

    internal fun scan(context: Context, games: List<Library.SteamGame>, driver: Driver = driver(context)): UiState {
        val roots = shaderCacheRoots(context)
        val found = candidates(games).flatMap { game -> realDirs(roots.map { File(it, game.shaderKey) }).map { game to it } }
        val fallback = fallbackEnv(recordedEnvs(roots))
        val ready = found.mapNotNull { (game, dir) ->
            val archives = findArchives(dir)
            if (archives.isEmpty()) return@mapNotNull null
            val env = readEnv(File(dir, OWN_ENV_FILE)).ifEmpty { readEnv(File(dir, ENV_FILE)).ifEmpty { fallback } }
            if (!usesSingleFileCache(env)) {
                val reason = if (env.isEmpty()) "no recorded launch settings" else "recorded launch does not use Mesa's single-file cache"
                Log.i(TAG, "${game.name}: $reason; skipped")
                return@mapNotNull null
            }
            val stamp = stamp(driver, env, dir, archives)
            val cached = Files.isDirectory(File(dir, CACHE_DIR).toPath(), LinkOption.NOFOLLOW_LINKS)
            val pending = replayInputs(if (cached) pendingArchives(readStamp(dir), stamp, dir, archives) else archives, archives)
            val refused = cached && pending.isNotEmpty() && refused(readStamp(dir, REFUSED_FILE), stamp, { bundledReplayer(context) }, dir, archives)
            Game(game.shaderKey, game.name, dir, archives, env, stamp, pending, refused)
        }
        return UiState(
            ready = ready, cacheBytes = ready.sumOf { dirBytes(File(it.shaderDir, CACHE_DIR)) }, supported = supported(context),
            failed = failedNames(emptyList(), ready),
        )
    }

    fun refreshAsync(context: Context, games: List<Library.SteamGame>) {
        val app = context.applicationContext
        latestGames = games
        val stamp = generation.incrementAndGet()
        Thread({
            val fresh = runCatching { scan(app, games) }.getOrNull() ?: return@Thread
            mainHandler.post {
                if (stamp == generation.get()) uiState = fresh.copy(
                    running = uiState.running, runningKey = uiState.runningKey, done = uiState.done, total = uiState.total,
                    pipelinesDone = uiState.pipelinesDone, pipelinesTotal = uiState.pipelinesTotal,
                    clearing = uiState.clearing, failed = shownFailures(uiState, runFailures, fresh.ready),
                )
            }
        }, "shader-precomp-scan").start()
    }

    private fun guestPath(context: Context, rootfs: File, host: File, fallback: String, binds: MutableList<String>): String {
        val root = runCatching { rootfs.canonicalPath }.getOrDefault(rootfs.path).trimEnd('/')
        val files = runCatching { context.filesDir.canonicalPath }.getOrDefault(context.filesDir.path).trimEnd('/')
        val target = runCatching { host.canonicalPath }.getOrDefault(host.path)
        if (target.startsWith("$root/")) return target.removePrefix(root)
        if (target == files || target.startsWith("$files/")) return target
        binds.add("$target:$fallback")
        return fallback
    }

    private fun launch(name: String, body: () -> Unit): Boolean = synchronized(lock) {
        if (worker?.isAlive == true) return false
        generation.incrementAndGet()
        worker = Thread(body, name).also { it.start() }
        true
    }

    internal fun programActive(
        sessionRunning: Boolean,
        mode: String,
        steamGame: Boolean,
        auto: Boolean = true,
    ): Boolean = steamGame || (sessionRunning && (auto || mode != SessionService.MODE_STEAM))

    internal fun thermalBusy(powerSave: Boolean, thermalStatus: Int, auto: Boolean): Boolean {
        if (powerSave) return true
        val limit = if (auto) PowerManager.THERMAL_STATUS_LIGHT else PowerManager.THERMAL_STATUS_MODERATE
        return thermalStatus >= limit
    }

    private fun thermalBusy(context: Context, auto: Boolean): Boolean {
        val power = context.getSystemService(PowerManager::class.java)
        val powerSave = power?.isPowerSaveMode == true
        val status = if (Build.VERSION.SDK_INT >= 29) {
            power?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE
        } else PowerManager.THERMAL_STATUS_NONE
        return thermalBusy(powerSave, status, auto)
    }

    private fun mustWait(context: Context, auto: Boolean): Boolean {
        val running = SessionState.running
        val mode = SessionState.mode
        if (programActive(running, mode, steamGame = false, auto = auto)) return true
        if (running && SteamGameProcess.running()) return true
        return thermalBusy(context, auto)
    }

    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    fun request(context: Context, manual: Boolean = false) {
        val app = context.applicationContext
        synchronized(admission) {
            if (manual) {
                markManual(true)
                (admission as Object).notifyAll()
            } else if (SessionPrefs.shaderPrepManual(app)) return
            requests++
            if (waiting) return
            waiting = true
        }
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            try {
                while (true) {
                    val seen = synchronized(admission) { requests }
                    while (!halted(app) && !prepareInBackground(app)) awaitRetry()
                    synchronized(admission) {
                        if (seen == requests) {
                            markManual(false)
                            waiting = false
                            return@Thread
                        }
                    }
                }
            } catch (e: InterruptedException) {
                synchronized(admission) {
                    markManual(false)
                    waiting = false
                }
            }
        }, "shader-precomp-wait").apply { isDaemon = true; start() }
    }

    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private fun awaitRetry() = synchronized(admission) {
        (admission as Object).wait(if (manualRun) GUARD_MS else RETRY_MS)
    }

    private fun markManual(on: Boolean) {
        manualRun = on
        mainHandler.post { requested = on }
    }

    private fun halted(context: Context): Boolean = SessionPrefs.shaderPrepManual(context) && !manualRun

    fun stop() {
        synchronized(admission) {
            markManual(false)
            activeFlag?.set(true)
        }
    }

    private fun prepareInBackground(context: Context): Boolean {
        val auto = synchronized(admission) { !manualRun }
        return prepare(context, "shader-precomp-auto", auto = auto, checkHalted = true) {
            runCatching { Library.steamGames(it) }.getOrDefault(emptyList())
        }
    }

    fun prepareGame(context: Context, game: Library.SteamGame) {
        val app = context.applicationContext
        val key = game.shaderKey
        synchronized(admission) { if (!queued.add(key)) return }
        mainHandler.post { queuedKeys = queuedKeys + key }
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            try {
                while (!prepare(app, "shader-precomp-game", auto = false, checkHalted = false) { listOf(game) }) Thread.sleep(GUARD_MS)
            } catch (e: InterruptedException) {
            } finally {
                synchronized(admission) { queued.remove(key) }
                mainHandler.post { queuedKeys = queuedKeys - key }
            }
        }, "shader-precomp-game-wait").apply { isDaemon = true; start() }
    }

    internal fun offered(steamClientGame: Boolean, manualMode: Boolean): Boolean = !steamClientGame || manualMode

    fun offered(context: Context, game: Library.SteamGame): Boolean =
        offered(Library.fromSteamClient(game), SessionPrefs.shaderPrepManual(context))

    fun pending(context: Context, game: Library.SteamGame): Boolean =
        supported(context) && scan(context, listOf(game)).ready.any { it.compilable }

    private fun prepare(
        context: Context,
        name: String,
        auto: Boolean,
        checkHalted: Boolean,
        games: (Context) -> List<Library.SteamGame>,
    ): Boolean {
        val app = context.applicationContext
        val flag = AtomicBoolean(false)
        val started = synchronized(lock) {
            if (!supported(app)) return true
            if (worker?.isAlive == true || mustWait(app, auto)) return false
            synchronized(admission) {
                if (checkHalted && halted(app)) return true
                activeFlag = flag
            }
            val launched = launch(name) {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                val guard = Thread({
                    try {
                        while (!flag.get()) {
                            if (mustWait(app, auto)) flag.set(true) else Thread.sleep(GUARD_MS)
                        }
                    } catch (e: InterruptedException) {
                    }
                }, "shader-precomp-guard").apply { isDaemon = true; start() }
                try {
                    run(app, games(app), flag, auto)
                } finally {
                    guard.interrupt()
                }
            }
            if (!launched) return false
            worker
        }
        started?.join()
        return !flag.get()
    }

    private fun post(update: (UiState) -> UiState) = mainHandler.post { uiState = update(uiState) }

    private fun run(context: Context, games: List<Library.SteamGame>, cancelled: AtomicBoolean, auto: Boolean) {
        val failures = ArrayList<String>()
        try {
            val selected = driver(context)
            val state = scan(context, games, selected)
            if (!state.supported) return
            val rootfs = LinuxRuntime.rootDir(context)
            val driver = selected.env
            val todo = toPrepare(state.ready).toMutableList()
            Log.i(TAG, "${games.size} game(s), ${state.ready.size} with recordings, ${todo.size} to prepare")
            var knownBytes = state.cacheBytes
            var next = 0
            while (next < todo.size) {
                if (cancelled.get()) break
                val index = next++
                val game = todo[index]
                post { it.copy(running = game.name, runningKey = game.key, done = index, total = todo.size, pipelinesDone = 0, pipelinesTotal = 0, failed = null) }
                val binds = ArrayList<String>()
                val shaderDir = guestPath(context, rootfs, game.shaderDir, "/mnt/dd-shader-cache/${game.key}", binds)
                val passes = replayPasses(game.pending)
                val cache = File(game.shaderDir, CACHE_DIR).apply { mkdirs() }
                adoptReplayed(cache, passes, game.pending)
                val otherBytes = knownBytes - dirBytes(cache)
                val attempted = attempted(game.stamp, game.archives)
                var last = ""
                val results = ArrayList<Int>()
                val expected = if (passes.size > 1) passes.map { pipelineTotal(it) } else listOf(0)
                var finished = 0
                var mostlySkipped = false
                var counted = true
                var allCounts = Compiled()
                for ((number, pass) in passes.withIndex()) {
                    if (cancelled.get()) break
                    val archives = pass.map { "$shaderDir/${it.relativeTo(game.shaderDir).path}" }
                    val later = expected.drop(number + 1).sum()
                    var passTotal = expected[number]
                    var counts: Compiled? = null
                    results += try {
                        GuestCommand.run(
                            context = context,
                            argv = replayCommand(replayEnv(game.env, shaderDir, driver), archives, threads(auto = auto), backgroundCpus(), "$shaderDir/$CACHE_DIR/${replayedFile(pass)}"),
                            logName = "shader-precomp-${game.key}",
                            appendLog = number > 0,
                            extraBinds = binds.takeIf { it.isNotEmpty() },
                            cancelled = cancelled,
                        ) { line ->
                            if (line.isNotBlank()) last = line.trim()
                            compiled(line)?.let { counts = (counts ?: Compiled()) + it }
                            pipelineCount(line)?.let { (done, total) ->
                                passTotal = total
                                val bytes = otherBytes + dirBytes(cache)
                                post(passProgress(finished, done, total, later, bytes))
                            }
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "${game.name}: replay could not start", e)
                        -1
                    }
                    finished += passTotal
                    counted = counted && counts != null
                    mostlySkipped = mostlySkipped || counts?.mostlySkipped == true
                    allCounts += counts ?: Compiled()
                }
                knownBytes = otherBytes + dirBytes(cache)
                if (cancelled.get()) break
                val rc = passesResult(results)
                when (outcome(rc, readStamp(game.shaderDir, PARTIAL_FILE), game.stamp, mostlySkipped)) {
                    Outcome.PREPARED -> {
                        writeStamp(game.shaderDir, attempted, ATTEMPTED_FILE)
                        writeStamp(game.shaderDir, preparedStamp(game.stamp, counted))
                        dropRefusal(game.shaderDir)
                    }
                    Outcome.REFUSED -> {
                        writeStamp(game.shaderDir, refusal(game.stamp, attempted, replayer(context), allCounts), REFUSED_FILE)
                        Log.w(TAG, "${game.name}: most pipelines were skipped, replay exited $rc")
                    }
                    Outcome.FAILED -> {
                        failures.add(game.name)
                        Log.w(TAG, "${game.name}: replay exited $rc: $last")
                    }
                    Outcome.PARTIAL -> {
                        finishLater(todo, index, game)
                        Log.i(TAG, "${game.name}: a replay worker died, another pass finishes its pipelines")
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "shader preparation stopped", e)
        } finally {
            val fresh = runCatching { scan(context, games) }.getOrDefault(uiState)
            val failed = failedNames(failures, fresh.ready)
            mainHandler.post {
                generation.incrementAndGet()
                runFailures = failures
                uiState = fresh.copy(running = null, runningKey = null, clearing = false, failed = failed)
                if (latestGames.isNotEmpty() && latestGames != games) refreshAsync(context, latestGames)
            }
        }
    }

    fun clear(context: Context, games: List<Library.SteamGame>) {
        val app = context.applicationContext
        uiState = uiState.copy(clearing = true)
        val started = launch("shader-precomp-clear") {
            try {
                runCatching { scan(app, games) }.getOrNull()?.ready?.forEach {
                    listOf(STAMP_FILE, PARTIAL_FILE, ATTEMPTED_FILE, REFUSED_FILE).forEach { name ->
                        runCatching { Files.deleteIfExists(File(it.shaderDir, name).toPath()) }
                            .onFailure { e -> Log.w(TAG, "${it.name}: preparation record not removed", e) }
                    }
                    ExperimentalProtons.deleteTree(File(it.shaderDir, CACHE_DIR))
                }
            } finally {
                val fresh = runCatching { scan(app, games) }.getOrDefault(uiState)
                mainHandler.post {
                    generation.incrementAndGet()
                    runFailures = emptyList()
                    uiState = fresh.copy(running = uiState.running, runningKey = uiState.runningKey, clearing = false, failed = null)
                    if (latestGames.isNotEmpty() && latestGames != games) refreshAsync(app, latestGames)
                    request(app)
                }
            }
        }
        if (!started) {
            val busy = synchronized(lock) { worker }
            Thread({
                runCatching { busy?.join() }
                mainHandler.post { clear(app, games) }
            }, "shader-precomp-clear-wait").apply { isDaemon = true; start() }
        }
    }
}
