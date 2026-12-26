package com.droiddeck.launcher.session

import android.content.Context
import android.util.Log
import com.droiddeck.launcher.R
import com.droiddeck.launcher.core.DownloadSource
import com.droiddeck.launcher.runtime.LinuxNetworkLinkComponent
import com.droiddeck.launcher.runtime.LinuxRuntime
import com.droiddeck.launcher.runtime.LinuxRuntimeInstaller
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Downloads Valve's Steam client while the session is stopped, so the first Play does not wait on it.
 * It runs the same droiddeck-steam-install the session runs, which keeps what arrived when it is cut
 * short and resumes from there.
 */
object SteamClientPrefetch {
    private const val TAG = "SteamClientPrefetch"
    private val DOWNLOADING = Regex("""downloading Steam: .*, (\d+) of (\d+) MB""")

    internal val DEFAULT_CDNS = listOf(
        "https://client-update.steamstatic.com",
        "https://client-update.akamai.steamstatic.com",
        "https://client-update.fastly.steamstatic.com",
    )
    private const val BETA_CHANNEL = "steamdeck_publicbeta"
    private const val STABLE_CHANNEL = "steamdeck_stable"
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 15_000
    private const val PROBE_TIMEOUT_MS = 4_000
    private const val PROBE_BYTES = 512 * 1024L
    private const val DOWNLOAD_WORKERS = 6
    private const val BUFFER_SIZE = 1 shl 16
    private const val CRAWL_WARMUP_MS = 5_000L
    private const val CRAWL_WINDOW_MS = 10_000L
    private const val CRAWL_MIN_BPS = 32L * 1024L
    private const val MANIFEST_MAX_ATTEMPTS = 3
    private const val MANIFEST_RETRY_DELAY_MS = 1_500L

    private const val CANCELLED = "cancelled"
    private const val CACHED = "root/.local/share/Steam/package/droiddeck-cached"

    private val lock = Any()
    private var process: Process? = null
    private var cancelled = false
    @Volatile private var retryableFailure = true
    private val applyingState = MutableStateFlow(false)
    val applyingFlow: StateFlow<Boolean> = applyingState.asStateFlow()
    private val activeConnections = ConcurrentHashMap.newKeySet<HttpURLConnection>()
    private val activeStreams = ConcurrentHashMap.newKeySet<InputStream>()
    private val cancelExecutor = Executors.newCachedThreadPool { r ->
        Thread(r, "steam-prefetch-cancel").apply { isDaemon = true }
    }
    @Volatile private var thread: Thread? = null

    internal fun parse(line: String): Pair<Int, Int>? {
        val match = DOWNLOADING.find(line) ?: return null
        val done = match.groupValues[1].toLongOrNull() ?: return null
        val total = match.groupValues[2].toLongOrNull()?.takeIf { it > 0 } ?: return null
        return (done * 100 / total).toInt().coerceIn(0, 100) to total.toInt()
    }

    fun running(): Boolean = thread?.isAlive == true

    fun applying(): Boolean = applyingState.value

    fun installPending(context: Context): Boolean = SteamDownloadMonitor.clientInstallPending(LinuxRuntime.rootDir(context))

    internal fun pendingIn(rootDir: File): Boolean =
        SteamDownloadMonitor.clientInstallPending(rootDir) || !File(rootDir, CACHED).isFile

    fun pending(context: Context): Boolean = pendingIn(LinuxRuntime.rootDir(context))

    internal fun cacheDir(context: Context): File = File(context.filesDir, "steam-client-cache")

    private fun disconnectActiveHttp() {
        val conns = activeConnections.toList()
        val streams = activeStreams.toList()
        if (conns.isNotEmpty() || streams.isNotEmpty()) {
            cancelExecutor.execute {
                for (conn in conns) {
                    runCatching { conn.disconnect() }
                }
                for (stream in streams) {
                    runCatching { stream.close() }
                }
            }
        }
    }

    /** Stops a running download so a session can take over; the script resumes the partial files. */
    fun cancel() {
        val current: Thread?
        synchronized(lock) {
            cancelled = true
            process?.destroy()
            current = thread
        }
        current?.interrupt()
        disconnectActiveHttp()
    }

    fun awaitStopped(timeoutMs: Long): Boolean {
        val current = thread ?: return true
        if (!current.isAlive) return true
        try {
            current.join(timeoutMs.coerceAtLeast(1L))
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        return !current.isAlive
    }

    internal fun resetCancelForTest() {
        synchronized(lock) { cancelled = false }
        retryableFailure = true
    }

    internal fun isRetryableFailureForTest(): Boolean = retryableFailure

    private fun isCancelled() = synchronized(lock) { cancelled }

    private fun cancellableSleep(ms: Long): Boolean {
        var left = ms
        while (left > 0L) {
            if (isCancelled() || SessionState.running) return false
            val slice = minOf(left, 50L)
            try {
                Thread.sleep(slice)
            } catch (_: InterruptedException) {
                return false
            }
            left -= slice
        }
        return !isCancelled() && !SessionState.running
    }

    @Synchronized
    fun start(context: Context, label: (Int) -> String, failedLabel: String) {
        if (running() || SessionState.running) return
        val app = context.applicationContext
        if (!pending(app)) {
            val cache = cacheDir(app)
            if (cache.exists()) {
                Thread({ cleanupCacheIfReady(app) }, "steam-cache-clean").apply { isDaemon = true; start() }
            }
            return
        }
        val worker = Thread({
            retryableFailure = true
            Onboarding.report(Onboarding.Step.STEAM, label(-1), -1)
            val problem = runCatching { run(app, label) }.getOrElse { it.message ?: it.javaClass.simpleName }
            synchronized(lock) { process = null }
            val steamReady = LinuxRuntime.isInstalled(app) && !pending(app)
            if (steamReady) cacheDir(app).deleteRecursively()
            Onboarding.facts.update { it.copy(steam = steamReady) }
            if (steamReady || SessionState.running || problem == CANCELLED || isCancelled() ||
                (problem == null && !LinuxRuntime.isInstalled(app))
            ) {
                Onboarding.finish(Onboarding.Step.STEAM)
            } else {
                Onboarding.fail(Onboarding.Step.STEAM, problem ?: failedLabel, again = retryableFailure)
            }
            Onboarding.settle()
        }, "steam-client-prefetch")
        synchronized(lock) {
            if (running() || SessionState.running) return
            cancelled = false
            thread = worker
            worker.start()
        }
    }

    internal fun cleanupCacheIfNotPending(rootDir: File, cache: File) {
        if (!pendingIn(rootDir) && !running()) {
            cache.deleteRecursively()
        }
    }

    internal fun cleanupCacheIfReady(context: Context) {
        cleanupCacheIfNotPending(LinuxRuntime.rootDir(context), cacheDir(context))
    }

    /** The guest asks Android to look up hosts, through a service that otherwise only a session starts. */
    internal fun connect(context: Context, root: File) = LinuxNetworkLinkComponent(context, root).publish(details = false)

    private fun acquireRuntimeLease(context: Context): AutoCloseable? {
        while (true) {
            if (isCancelled() || SessionState.running) return null
            LinuxRuntimeInstaller.reserveForUse(context)?.let { return it }
            if (!LinuxRuntimeInstaller.isBusy()) return null
            if (!cancellableSleep(200L)) return null
        }
    }

    internal fun withGuestScriptLease(lease: AutoCloseable, block: () -> String?): String? {
        applyingState.value = true
        return try {
            block()
        } finally {
            applyingState.value = false
            runCatching { lease.close() }
        }
    }

    internal fun hasInstalledStamp(steamRoot: File): Boolean =
        File(steamRoot, "package/droiddeck-installed").isFile ||
            File(steamRoot, "package/bannerlator-installed").isFile

    internal fun requiredDiskBytes(
        cache: File,
        steamRoot: File,
        blocks: List<SteamClientPreapply.Block>,
    ): Long {
        if (blocks.isEmpty()) return 0L
        var remainingDownload = 0L
        var installGrowth = 0L
        var maxBlock = 0L
        val stamped = hasInstalledStamp(steamRoot)
        val guestPackageDir = File(steamRoot, "package")
        for (block in blocks) {
            val needDownload = block.estimatedBytes
            val full = File(cache, block.preferredFile)
            val guestFull = File(guestPackageDir, block.preferredFile)
            val part = File(cache, "${block.preferredFile}.part")
            val have = when {
                full.isFile && (block.preferredSize <= 0L || full.length() == block.preferredSize) ->
                    full.length().coerceAtMost(needDownload)
                guestFull.isFile && (block.preferredSize <= 0L || guestFull.length() == block.preferredSize) ->
                    guestFull.length().coerceAtMost(needDownload)
                part.isFile && (block.preferredSize <= 0L || part.length() <= block.preferredSize) ->
                    part.length().coerceAtMost(needDownload)
                else -> 0L
            }
            remainingDownload += (needDownload - have).coerceAtLeast(0L)
            val blockUnpacked = maxOf(block.size, block.preferredSize)
            if (!stamped) installGrowth += blockUnpacked
            if (blockUnpacked > maxBlock) maxBlock = blockUnpacked
        }
        return remainingDownload + installGrowth + maxBlock + 64L * 1024 * 1024
    }

    private fun usableSpaceAt(file: File): Long {
        var cur: File? = file
        while (cur != null && !cur.exists()) cur = cur.parentFile
        return cur?.usableSpace?.takeIf { it > 0L } ?: Long.MAX_VALUE
    }

    private fun run(context: Context, label: (Int) -> String): String? {
        if (isCancelled() || SessionState.running) return CANCELLED
        val root = LinuxRuntime.rootDir(context)
        if (File(root, "root/.dd-steam-repair").exists()) {
            val lease = acquireRuntimeLease(context)
                ?: return if (isCancelled() || SessionState.running) CANCELLED
                else if (!LinuxRuntime.isInstalled(context)) null
                else "runtime busy"
            return withGuestScriptLease(lease) { runGuestScript(context, label) }
        }

        val nativeResult = runNative(context, label)
        if (nativeResult == null || nativeResult == CANCELLED || !retryableFailure || isCancelled() || SessionState.running) {
            return nativeResult
        }
        if (!LinuxRuntime.isInstalled(context)) return nativeResult
        val lease = acquireRuntimeLease(context)
            ?: return if (isCancelled() || SessionState.running) CANCELLED else nativeResult

        Log.w(TAG, "native Steam prefetch failed ($nativeResult); falling back to guest script")
        return withGuestScriptLease(lease) { runGuestScript(context, label) }
    }

    internal fun runNative(
        context: Context,
        label: (Int) -> String,
        cdns: List<String> = DEFAULT_CDNS,
        reserveLease: () -> AutoCloseable? = { LinuxRuntimeInstaller.reserveForUse(context) },
        isRuntimeInstalled: () -> Boolean = { LinuxRuntime.isInstalled(context) },
        isRuntimeBusy: () -> Boolean = { LinuxRuntimeInstaller.isBusy() },
        usableSpace: (File, File) -> Long = { c, s -> minOf(usableSpaceAt(c), usableSpaceAt(s)) },
    ): String? {
        val root = LinuxRuntime.rootDir(context)
        val cache = cacheDir(context).apply { mkdirs() }

        val (channel, pinned) = wantedChannel(root)
        val fetched = fetchManifest(channel, pinned, cdns)
            ?: return if (isCancelled() || SessionState.running) CANCELLED else "no Steam client CDN answered"

        val totalBytes = fetched.manifest.blocks.sumOf { it.estimatedBytes }
        val totalMb = (totalBytes / 1_000_000L).toInt()

        val steamRoot = File(root, "root/.local/share/Steam")
        val guestHome = File(root, "root")

        val expectedFiles = fetched.manifest.blocks.map { it.preferredFile }.toSet()
        cache.listFiles()?.forEach { f ->
            if (f.isFile && !f.name.startsWith("manifest.") && f.name !in expectedFiles &&
                f.name.removeSuffix(".part") !in expectedFiles
            ) {
                f.delete()
            }
        }

        val needBytes = requiredDiskBytes(cache, steamRoot, fetched.manifest.blocks)
        val freeBytes = usableSpace(cache, steamRoot)
        if (freeBytes != Long.MAX_VALUE && needBytes > 0L && freeBytes < needBytes) {
            retryableFailure = false
            return context.getString(R.string.onboarding_steam_no_space)
        }

        val probeBlock = fetched.manifest.blocks.maxByOrNull { it.estimatedBytes }
        val rankedCdns = if (probeBlock != null) rankCdns(fetched.cdns, probeBlock.preferredFile) else fetched.cdns
        Log.i(TAG, "Steam CDN order for ${fetched.manifestName} (${fetched.manifest.version}, $totalMb MB): $rankedCdns")

        val preserveExistingInstall = hasInstalledStamp(steamRoot)
        val sessionLock = Any()
        var preapplySession: SteamClientPreapply.Session? = null
        var runtimeLease: AutoCloseable? = null
        var closed = false
        val readyForApply = ConcurrentHashMap<Int, File>()
        val verifiedInSession = ConcurrentHashMap.newKeySet<String>()
        var applied = false

        fun getOrCreateSession(): SteamClientPreapply.Session? {
            synchronized(sessionLock) {
                if (closed || isCancelled() || SessionState.running) return null
                val existing = preapplySession
                if (existing != null) return existing
                val lease = reserveLease() ?: return null
                applyingState.value = true
                return try {
                    SteamClientPreapply.Session(
                        steamRoot = steamRoot,
                        guestHome = guestHome,
                        packageDir = cache,
                        manifestName = fetched.manifestName,
                        manifestText = fetched.manifestText,
                        manifest = fetched.manifest,
                        channel = fetched.channel,
                        fallbackChannel = fetched.fallback,
                        cancelled = { isCancelled() || SessionState.running },
                    ).also {
                        runtimeLease = lease
                        preapplySession = it
                    }
                } catch (t: Throwable) {
                    applyingState.value = false
                    runCatching { lease.close() }
                    throw t
                }
            }
        }

        fun maybeStartPipeline(idx: Int, file: File) {
            if (isCancelled() || SessionState.running) return
            readyForApply[idx] = file
            if (preserveExistingInstall || hasInstalledStamp(steamRoot)) return
            val session = getOrCreateSession() ?: return
            for ((readyIdx, readyFile) in readyForApply) {
                if (isCancelled() || SessionState.running) return
                session.submit(readyIdx, readyFile)
            }
        }

        try {
            val dlProblem = downloadPackagesParallel(
                cache = cache,
                blocks = fetched.manifest.blocks,
                cdns = rankedCdns,
                totalBytes = totalBytes,
                verifiedInSession = verifiedInSession,
                guestPackageDir = File(steamRoot, "package"),
                onBlockReady = ::maybeStartPipeline,
                onProgress = { pct ->
                    if (!isCancelled()) {
                        Onboarding.report(Onboarding.Step.STEAM, label(totalMb), (pct * 85 / 100).coerceIn(0, 85))
                    }
                },
            )
            if (dlProblem != null) return dlProblem
            if (isCancelled() || SessionState.running) return CANCELLED

            var session: SteamClientPreapply.Session? = null
            var unexpectedRefusals = 0
            while (session == null) {
                if (isCancelled() || SessionState.running) return CANCELLED
                session = getOrCreateSession()
                if (session != null) break
                val runtimeBusy = isRuntimeBusy()
                val runtimeInstalled = isRuntimeInstalled()
                if (!runtimeBusy && !runtimeInstalled && !Onboarding.active.value.containsKey(Onboarding.Step.RUNTIME)) {
                    return null
                }
                if (!runtimeBusy && runtimeInstalled) {
                    if (++unexpectedRefusals >= 3) return "runtime busy"
                } else {
                    unexpectedRefusals = 0
                }
                if (!cancellableSleep(200L)) return CANCELLED
            }

            val activeSession = session ?: return "runtime busy"
            for ((readyIdx, readyFile) in readyForApply.entries.sortedByDescending { fetched.manifest.blocks[it.key].estimatedBytes }) {
                if (isCancelled() || SessionState.running) return CANCELLED
                activeSession.submit(readyIdx, readyFile) { finished, total ->
                    if (!isCancelled()) {
                        Onboarding.report(Onboarding.Step.STEAM, label(totalMb), 85 + (finished * 15 / total).coerceIn(0, 15))
                    }
                }
            }
            activeSession.finish { pct ->
                if (!isCancelled()) {
                    Onboarding.report(Onboarding.Step.STEAM, label(totalMb), 85 + (pct * 15 / 100).coerceIn(0, 15))
                }
            }
            applied = true
            return null
        } catch (_: InterruptedException) {
            return CANCELLED
        } catch (_: CancellationException) {
            return CANCELLED
        } catch (t: Throwable) {
            if (isCancelled() || SessionState.running) return CANCELLED
            Log.w(TAG, "native Steam preapply failed", t)
            return t.message ?: t.javaClass.simpleName
        } finally {
            Thread.interrupted()
            val sessionToClose: SteamClientPreapply.Session?
            var leaseToRelease: AutoCloseable?
            synchronized(sessionLock) {
                closed = true
                sessionToClose = preapplySession
                leaseToRelease = runtimeLease
                runtimeLease = null
            }
            try {
                sessionToClose?.close()
                if (applied || !pending(context)) {
                    cache.deleteRecursively()
                } else {
                    if (leaseToRelease == null) {
                        leaseToRelease = reserveLease()
                    }
                    if (leaseToRelease != null) {
                        applyingState.value = true
                        handoffVerifiedCacheToGuest(
                            cache = cache,
                            steamPackageDir = File(steamRoot, "package"),
                            blocks = fetched.manifest.blocks,
                            verifiedInSession = verifiedInSession,
                            allowHashing = !isCancelled() && !SessionState.running,
                        )
                    }
                }
            } finally {
                applyingState.value = false
                leaseToRelease?.let { runCatching { it.close() } }
            }
        }
    }

    internal fun handoffVerifiedCacheToGuest(
        cache: File,
        steamPackageDir: File,
        blocks: List<SteamClientPreapply.Block>,
        verifiedInSession: Set<String> = emptySet(),
        allowHashing: Boolean = true,
    ) {
        if (!cache.isDirectory) return
        steamPackageDir.mkdirs()
        for (block in blocks) {
            moveVerifiedIfPresent(cache, steamPackageDir, block.preferredFile, block.preferredSize, block.preferredSha256, verifiedInSession, allowHashing)
            if (block.file != block.preferredFile) {
                moveVerifiedIfPresent(cache, steamPackageDir, block.file, block.size, block.sha2, verifiedInSession, allowHashing)
            }
        }
        val completePartSizes = blocks.associate { "${it.preferredFile}.part" to it.preferredSize }
        cache.listFiles()?.forEach { f ->
            if (f.name == ".preapply-tmp") {
                f.deleteRecursively()
            } else if (f.name.endsWith(".part")) {
                val expectedSize = completePartSizes[f.name] ?: 0L
                val keepComplete = expectedSize > 0L && f.isFile && f.length() == expectedSize
                if (!keepComplete) f.deleteRecursively()
            }
        }
        if (cache.listFiles().isNullOrEmpty()) {
            cache.delete()
        }
    }

    private fun moveVerifiedIfPresent(
        cache: File,
        destDir: File,
        fileName: String,
        expectedSize: Long,
        expectedSha256: String,
        verifiedInSession: Set<String>,
        allowHashing: Boolean,
    ) {
        if (!SteamClientPreapply.isSafePackageFileName(fileName)) return
        val src = File(cache, fileName)
        if (!src.isFile || src.length() <= 0L) return
        if (expectedSize > 0L && src.length() != expectedSize) return
        if (fileName !in verifiedInSession) {
            if (!allowHashing || checkSha256(src, expectedSha256) != HashCheck.Match) return
        }
        val dest = File(destDir, fileName)
        runCatching {
            Files.move(src.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        }.recoverCatching {
            Files.move(src.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    internal data class FetchedManifest(
        val channel: String,
        val manifestName: String,
        val manifestText: String,
        val manifest: SteamClientPreapply.Manifest,
        val cdns: List<String>,
        val fallback: Boolean,
    )

    internal sealed class ManifestFetch {
        data class Fetched(val manifest: FetchedManifest) : ManifestFetch()
        data object MissingOrEmpty : ManifestFetch()
        data object Unreachable : ManifestFetch()
        data object Cancelled : ManifestFetch()
    }

    internal fun hasClientBlocks(manifest: SteamClientPreapply.Manifest): Boolean {
        val hasClient = manifest.blocks.any {
            it.name.endsWith("_all") || it.name.endsWith("_linuxarm64_linuxarm64")
        }
        return hasClient && manifest.blocks.all {
            it.preferredSha256.length == 64 && it.preferredSha256.all { c -> c in '0'..'9' || c in 'a'..'f' }
        }
    }

    private fun wantedChannel(root: File): Pair<String, Boolean> {
        val raw = runCatching { File(root, "root/.config/droiddeck/steam-channel").readText().trim() }.getOrDefault("")
        return when (raw) {
            "stable", STABLE_CHANNEL -> STABLE_CHANNEL to true
            "beta", BETA_CHANNEL -> BETA_CHANNEL to true
            else -> {
                val saved = runCatching {
                    File(root, "root/.local/share/Steam/package/droiddeck-channel").readText().trim()
                }.getOrDefault("")
                (if (saved == STABLE_CHANNEL) STABLE_CHANNEL else BETA_CHANNEL) to false
            }
        }
    }

    internal fun fetchManifest(
        channel: String,
        pinned: Boolean,
        cdns: List<String>,
        retryDelayMs: Long = MANIFEST_RETRY_DELAY_MS,
    ): FetchedManifest? {
        return when (val first = fetchManifestOnce(channel, cdns, retryDelayMs)) {
            is ManifestFetch.Fetched -> first.manifest.copy(fallback = false)
            is ManifestFetch.Cancelled, is ManifestFetch.Unreachable -> null
            is ManifestFetch.MissingOrEmpty -> {
                if (isCancelled() || pinned || channel == STABLE_CHANNEL) return null
                when (val stable = fetchManifestOnce(STABLE_CHANNEL, cdns, retryDelayMs)) {
                    is ManifestFetch.Fetched -> stable.manifest.copy(fallback = true)
                    else -> null
                }
            }
        }
    }

    internal fun fetchManifestOnce(
        channel: String,
        cdns: List<String>,
        retryDelayMs: Long = MANIFEST_RETRY_DELAY_MS,
    ): ManifestFetch {
        val name = "steam_client_${channel}_linuxarm64"
        var sawEmptyManifest = false
        var saw404 = false
        var sawUnreachable = false
        for (cdn in cdns) {
            if (isCancelled()) return ManifestFetch.Cancelled
            var attempt = 0
            while (attempt < MANIFEST_MAX_ATTEMPTS && !isCancelled()) {
                val res = httpGetString("$cdn/$name")
                when (res) {
                    is HttpResult.Ok -> {
                        val parsed = SteamClientPreapply.parseManifest(res.body)
                        if (parsed.version.isNotEmpty() && hasClientBlocks(parsed)) {
                            val ordered = listOf(cdn) + cdns.filter { it != cdn }
                            return ManifestFetch.Fetched(FetchedManifest(channel, name, res.body, parsed, ordered, false))
                        }
                        sawEmptyManifest = true
                        break
                    }
                    is HttpResult.NotFound -> {
                        saw404 = true
                        break
                    }
                    is HttpResult.Cancelled -> return ManifestFetch.Cancelled
                    is HttpResult.Error -> {
                        sawUnreachable = true
                        attempt++
                        if (attempt < MANIFEST_MAX_ATTEMPTS && !cancellableSleep(retryDelayMs * attempt)) {
                            return ManifestFetch.Cancelled
                        }
                    }
                }
            }
        }
        if (isCancelled()) return ManifestFetch.Cancelled
        return if (sawEmptyManifest || (saw404 && !sawUnreachable)) {
            ManifestFetch.MissingOrEmpty
        } else {
            ManifestFetch.Unreachable
        }
    }

    internal fun rankCdns(cdns: List<String>, sampleFile: String): List<String> {
        if (cdns.size <= 1) return cdns
        val pool = Executors.newFixedThreadPool(cdns.size) { r ->
            Thread(r, "steam-cdn-probe").apply { isDaemon = true }
        }
        try {
            val completion = ExecutorCompletionService<Pair<String, Long>>(pool)
            for (cdn in cdns) {
                completion.submit { cdn to probeCdnSpeed("$cdn/$sampleFile") }
            }
            val speeds = LinkedHashMap<String, Long>(cdns.size)
            var graceDeadlineNs = 0L
            for (i in cdns.indices) {
                val future = if (graceDeadlineNs == 0L) {
                    completion.poll(PROBE_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
                } else {
                    val leftMs = ((graceDeadlineNs - System.nanoTime()) / 1_000_000L).coerceAtLeast(1L)
                    completion.poll(leftMs, TimeUnit.MILLISECONDS)
                } ?: break
                val (cdn, bps) = runCatching { future.get() }.getOrNull() ?: continue
                speeds[cdn] = bps
                if (bps > 0L && graceDeadlineNs == 0L) {
                    graceDeadlineNs = System.nanoTime() + 400_000_000L
                }
            }
            for (cdn in cdns) speeds.putIfAbsent(cdn, 0L)
            return speeds.entries.sortedByDescending { it.value }.map { it.key }
        } finally {
            pool.shutdownNow()
        }
    }

    private fun probeCdnSpeed(url: String): Long {
        if (isCancelled()) return 0L
        var conn: HttpURLConnection? = null
        return try {
            val startedNs = System.nanoTime()
            conn = openHttp(url, PROBE_TIMEOUT_MS, PROBE_TIMEOUT_MS)
            conn.setRequestProperty("Range", "bytes=0-${PROBE_BYTES - 1}")
            val code = conn.responseCode
            if (code / 100 != 2) return 0L
            var got = 0L
            val buf = ByteArray(16 * 1024)
            conn.inputStream.use { input ->
                activeStreams.add(input)
                try {
                    while (got < PROBE_BYTES && !isCancelled()) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        got += n
                    }
                } finally {
                    activeStreams.remove(input)
                }
            }
            val elapsedNs = (System.nanoTime() - startedNs).coerceAtLeast(1L)
            if (got <= 0L) 0L else (got * 1_000_000_000L) / elapsedNs
        } catch (_: Exception) {
            0L
        } finally {
            conn?.let {
                activeConnections.remove(it)
                runCatching { it.disconnect() }
            }
        }
    }

    internal fun downloadPackagesParallel(
        cache: File,
        blocks: List<SteamClientPreapply.Block>,
        cdns: List<String>,
        totalBytes: Long,
        workers: Int = DOWNLOAD_WORKERS,
        verifiedInSession: MutableSet<String> = ConcurrentHashMap.newKeySet(),
        guestPackageDir: File? = null,
        onBlockReady: (Int, File) -> Unit = { _, _ -> },
        onProgress: (Int) -> Unit = {},
    ): String? {
        val ordered = blocks.mapIndexed { idx, block -> idx to block }.sortedByDescending { it.second.estimatedBytes }
        val completedBytes = AtomicLong(0L)
        val lastReportedPct = AtomicInteger(-1)

        fun report(delta: Long) {
            val now = completedBytes.addAndGet(delta)
            if (totalBytes > 0) {
                val pct = ((now * 100L) / totalBytes).toInt().coerceIn(0, 100)
                val prev = lastReportedPct.get()
                if (pct > prev && lastReportedPct.compareAndSet(prev, pct)) {
                    onProgress(pct)
                }
            }
        }

        val todo = ArrayList<Pair<Int, SteamClientPreapply.Block>>(ordered.size)
        for ((idx, block) in ordered) {
            if (isCancelled() || SessionState.running) return CANCELLED
            val target = File(cache, block.preferredFile)
            val guestTarget = guestPackageDir?.let { File(it, block.preferredFile) }
            var readyFile: File? = null
            if (target.isFile && target.length() > 0 &&
                (block.preferredSize <= 0L || target.length() == block.preferredSize)
            ) {
                when (val check = checkSha256(target, block.preferredSha256)) {
                    HashCheck.Match -> readyFile = target
                    HashCheck.Cancelled -> return CANCELLED
                    is HashCheck.ReadError -> return "checksum read failed for ${block.name}: ${check.detail}"
                    HashCheck.Mismatch -> target.delete()
                }
            } else if (target.exists()) {
                target.delete()
            }
            if (readyFile == null && guestTarget != null && guestTarget.isFile && guestTarget.length() > 0 &&
                (block.preferredSize <= 0L || guestTarget.length() == block.preferredSize)
            ) {
                when (checkSha256(guestTarget, block.preferredSha256)) {
                    HashCheck.Match -> readyFile = guestTarget
                    HashCheck.Cancelled -> return CANCELLED
                    is HashCheck.ReadError, HashCheck.Mismatch -> Unit
                }
            }
            if (readyFile != null) {
                if (readyFile == target) verifiedInSession.add(block.preferredFile)
                report(block.estimatedBytes.coerceAtLeast(readyFile.length()))
                if (isCancelled() || SessionState.running) return CANCELLED
                try {
                    onBlockReady(idx, readyFile)
                } catch (t: Throwable) {
                    if (t is InterruptedException || isCancelled() || SessionState.running) return CANCELLED
                    return t.message ?: t.javaClass.simpleName
                }
            } else {
                if (isCancelled() || SessionState.running || Thread.currentThread().isInterrupted) return CANCELLED
                todo.add(idx to block)
            }
        }
        if (todo.isEmpty()) {
            onProgress(100)
            return null
        }

        val queue = ConcurrentLinkedQueue(todo)
        val failed = AtomicBoolean(false)
        val failureMessage = AtomicReference<String?>(null)
        fun failDownload(msg: String) {
            failureMessage.compareAndSet(null, msg)
            if (failed.compareAndSet(false, true)) disconnectActiveHttp()
        }
        val workerCount = minOf(workers, todo.size)
        val pool = Executors.newFixedThreadPool(workerCount) { r ->
            Thread(r, "steam-pkg-dl").apply { isDaemon = true }
        }
        try {
            val futures = (0 until workerCount).map {
                pool.submit {
                    try {
                        while (!failed.get() && !isCancelled() && !SessionState.running) {
                            val (idx, block) = queue.poll() ?: break
                            val err = downloadOnePackage(cache, block, cdns, ::report) { failed.get() }
                            if (err != null) {
                                if (err != CANCELLED) {
                                    failDownload(err)
                                }
                                break
                            }
                            verifiedInSession.add(block.preferredFile)
                            if (!failed.get() && !isCancelled() && !SessionState.running) {
                                onBlockReady(idx, File(cache, block.preferredFile))
                            }
                        }
                    } catch (_: InterruptedException) {
                        if (!isCancelled() && !SessionState.running && !failed.get()) {
                            failDownload("Steam package download interrupted")
                        }
                    } catch (t: Throwable) {
                        if (!isCancelled() && !SessionState.running && !failed.get()) {
                            failDownload(t.message ?: t.javaClass.simpleName)
                        }
                    }
                }
            }
            for (f in futures) {
                try {
                    f.get()
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                } catch (_: CancellationException) {
                    if (!isCancelled() && !SessionState.running && !failed.get()) {
                        failDownload("Steam package download cancelled")
                    }
                } catch (e: ExecutionException) {
                    val cause = e.cause ?: e
                    if (cause !is InterruptedException && !isCancelled() && !SessionState.running && !failed.get()) {
                        failDownload(cause.message ?: cause.javaClass.simpleName)
                    }
                }
            }
        } finally {
            if (failed.get() || isCancelled() || SessionState.running) {
                disconnectActiveHttp()
            }
            pool.shutdownNow()
            val wasInterrupted = Thread.interrupted()
            try {
                var terminated = false
                while (!terminated) {
                    try {
                        terminated = pool.awaitTermination(1, TimeUnit.SECONDS)
                    } catch (_: InterruptedException) {
                    }
                }
            } finally {
                if (wasInterrupted) Thread.currentThread().interrupt()
            }
        }
        if (isCancelled() || SessionState.running) return CANCELLED
        return if (failed.get()) (failureMessage.get() ?: "Steam package download failed") else null
    }

    private fun downloadOnePackage(
        cache: File,
        block: SteamClientPreapply.Block,
        cdns: List<String>,
        reportDelta: (Long) -> Unit,
        abort: () -> Boolean = { false },
    ): String? {
        val target = File(cache, block.preferredFile)
        val part = File(cache, "${block.preferredFile}.part")
        var lastError = "${block.name}: failed on every CDN"

        for (pass in 0 until 2) {
            val enforceCrawl = pass == 0 && cdns.size > 1
            var hadCrawl = false
            for (cdn in cdns) {
                if (isCancelled() || SessionState.running || abort()) return CANCELLED
                val url = "$cdn/${block.preferredFile}"
                var retries = 0
                while (retries <= 2 && !isCancelled() && !SessionState.running && !abort()) {
                    val outcome = fetchPackageOnce(url, part, block, enforceCrawl, reportDelta, abort)
                    when (outcome.state) {
                        PkgState.DONE -> {
                            Files.move(part.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                            return null
                        }
                        PkgState.CANCELLED -> return CANCELLED
                        PkgState.CRAWLING -> {
                            hadCrawl = true
                            lastError = "${block.name}: stalled on $cdn"
                            break
                        }
                        PkgState.RETRY_SAME -> {
                            retries++
                            lastError = outcome.error ?: lastError
                            if (retries <= 2 && (!cancellableSleep(500L * retries) || abort())) return CANCELLED
                        }
                        PkgState.NEXT_CDN -> {
                            lastError = outcome.error ?: lastError
                            break
                        }
                    }
                }
            }
            if (!hadCrawl) break
        }
        return lastError
    }

    internal enum class PkgState { DONE, RETRY_SAME, NEXT_CDN, CRAWLING, CANCELLED }
    internal data class PkgOutcome(val state: PkgState, val error: String? = null)

    internal sealed class HashCheck {
        data object Match : HashCheck()
        data object Mismatch : HashCheck()
        data object Cancelled : HashCheck()
        data class ReadError(val detail: String) : HashCheck()
    }

    internal fun fetchPackageOnce(
        url: String,
        part: File,
        block: SteamClientPreapply.Block,
        enforceCrawl: Boolean,
        reportDelta: (Long) -> Unit,
        abort: () -> Boolean = { false },
        openHashStream: (File) -> InputStream = { it.inputStream() },
    ): PkgOutcome {
        var conn: HttpURLConnection? = null
        var have = if (part.isFile) part.length() else 0L
        if (block.preferredSize > 0L && have > block.preferredSize) {
            part.delete()
            have = 0L
        }
        var reportedInAttempt = 0L
        try {
            if (have > 0L && block.preferredSize > 0L && have == block.preferredSize) {
                when (val check = checkSha256(part, block.preferredSha256, abort, openHashStream)) {
                    HashCheck.Match -> {
                        reportDelta(have)
                        return PkgOutcome(PkgState.DONE)
                    }
                    HashCheck.Cancelled -> return PkgOutcome(PkgState.CANCELLED)
                    is HashCheck.ReadError -> return PkgOutcome(PkgState.RETRY_SAME, "checksum read failed for ${block.name}: ${check.detail}")
                    HashCheck.Mismatch -> {
                        part.delete()
                        have = 0L
                    }
                }
            }
            conn = openHttp(url, CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS, abort)
            if (have > 0L) conn.setRequestProperty("Range", "bytes=$have-")
            val code = conn.responseCode
            if (code == 416) {
                part.delete()
                return PkgOutcome(PkgState.RETRY_SAME, "HTTP 416")
            }
            if (code == 429) {
                return PkgOutcome(PkgState.RETRY_SAME, "HTTP 429")
            }
            if (code in 400..499) {
                return PkgOutcome(PkgState.NEXT_CDN, "HTTP $code")
            }
            if (code / 100 != 2) {
                return PkgOutcome(PkgState.RETRY_SAME, "HTTP $code")
            }
            val appending = code == HttpURLConnection.HTTP_PARTIAL && have > 0L
            if (!appending) {
                have = 0L
            } else {
                reportDelta(have)
                reportedInAttempt += have
            }

            val digest = if (!appending) MessageDigest.getInstance("SHA-256") else null
            val expectedLen = conn.contentLengthLong
            var readTotal = 0L
            val startNs = System.nanoTime()
            var winStartNs = startNs
            var winBytes = 0L
            var warmed = false

            val raw = conn.inputStream
            activeStreams.add(raw)
            var earlyOutcome: PkgOutcome? = null
            var input: BufferedInputStream? = null
            var out: FileOutputStream? = null
            try {
                input = BufferedInputStream(raw, BUFFER_SIZE)
                out = FileOutputStream(part, appending)
                val buf = ByteArray(BUFFER_SIZE)
                while (true) {
                    if (isCancelled() || SessionState.running || abort()) {
                        earlyOutcome = PkgOutcome(PkgState.CANCELLED)
                        break
                    }
                    val n = input.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    digest?.update(buf, 0, n)
                    readTotal += n
                    reportDelta(n.toLong())
                    reportedInAttempt += n

                    if (enforceCrawl) {
                        val now = System.nanoTime()
                        if (!warmed) {
                            if ((now - startNs) / 1_000_000L >= CRAWL_WARMUP_MS) {
                                warmed = true
                                winStartNs = now
                                winBytes = readTotal
                            }
                        } else {
                            val winMs = (now - winStartNs) / 1_000_000L
                            if (winMs >= CRAWL_WINDOW_MS) {
                                val bps = ((readTotal - winBytes) * 1000L) / winMs.coerceAtLeast(1L)
                                if (bps < CRAWL_MIN_BPS) {
                                    earlyOutcome = PkgOutcome(PkgState.CRAWLING)
                                    break
                                }
                                winStartNs = now
                                winBytes = readTotal
                            }
                        }
                    }
                }
            } finally {
                runCatching { out?.close() }
                runCatching { input?.close() }
                activeStreams.remove(raw)
            }
            if (earlyOutcome != null) {
                reportDelta(-reportedInAttempt)
                return earlyOutcome
            }

            if (isCancelled() || SessionState.running || abort()) {
                reportDelta(-reportedInAttempt)
                return PkgOutcome(PkgState.CANCELLED)
            }
            if (expectedLen > 0L && readTotal < expectedLen) {
                reportDelta(-reportedInAttempt)
                return PkgOutcome(PkgState.RETRY_SAME, "truncated $readTotal/$expectedLen")
            }
            val hashCheck = if (digest != null) {
                val actual = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
                if (block.preferredSha256.isNotEmpty() && actual.equals(block.preferredSha256, ignoreCase = true)) {
                    HashCheck.Match
                } else {
                    HashCheck.Mismatch
                }
            } else {
                checkSha256(part, block.preferredSha256, abort, openHashStream)
            }
            return when (hashCheck) {
                HashCheck.Match -> PkgOutcome(PkgState.DONE)
                HashCheck.Cancelled -> {
                    reportDelta(-reportedInAttempt)
                    PkgOutcome(PkgState.CANCELLED)
                }
                is HashCheck.ReadError -> {
                    reportDelta(-reportedInAttempt)
                    PkgOutcome(PkgState.RETRY_SAME, "checksum read failed for ${block.name}: ${hashCheck.detail}")
                }
                HashCheck.Mismatch -> {
                    part.delete()
                    reportDelta(-reportedInAttempt)
                    PkgOutcome(PkgState.NEXT_CDN, "checksum mismatch for ${block.name}")
                }
            }
        } catch (e: Exception) {
            reportDelta(-reportedInAttempt)
            if (isCancelled() || SessionState.running || abort()) return PkgOutcome(PkgState.CANCELLED)
            return PkgOutcome(PkgState.RETRY_SAME, e.message ?: e.javaClass.simpleName)
        } finally {
            conn?.let {
                activeConnections.remove(it)
                runCatching { it.disconnect() }
            }
        }
    }

    internal fun checkSha256(
        file: File,
        expected: String,
        abort: () -> Boolean = { false },
        openStream: (File) -> InputStream = { it.inputStream() },
    ): HashCheck {
        if (expected.isEmpty()) return HashCheck.Mismatch
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(BUFFER_SIZE)
        return try {
            openStream(file).use { input ->
                while (true) {
                    if (isCancelled() || SessionState.running || Thread.currentThread().isInterrupted || abort()) {
                        return HashCheck.Cancelled
                    }
                    val n = input.read(buf)
                    if (n <= 0) break
                    digest.update(buf, 0, n)
                }
            }
            val actual = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
            if (actual.equals(expected, ignoreCase = true)) HashCheck.Match else HashCheck.Mismatch
        } catch (e: IOException) {
            if (isCancelled() || SessionState.running || Thread.currentThread().isInterrupted || abort()) {
                HashCheck.Cancelled
            } else {
                HashCheck.ReadError(e.message ?: e.javaClass.simpleName)
            }
        }
    }

    private sealed class HttpResult {
        data class Ok(val body: String) : HttpResult()
        data object NotFound : HttpResult()
        data object Cancelled : HttpResult()
        data class Error(val detail: String) : HttpResult()
    }

    private fun httpGetString(url: String): HttpResult {
        if (isCancelled()) return HttpResult.Cancelled
        var conn: HttpURLConnection? = null
        return try {
            conn = openHttp(url, CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS)
            val code = conn.responseCode
            if (code == HttpURLConnection.HTTP_NOT_FOUND) return HttpResult.NotFound
            if (code / 100 != 2) return HttpResult.Error("HTTP $code")
            val raw = conn.inputStream
            activeStreams.add(raw)
            try {
                HttpResult.Ok(raw.readBytes().toString(StandardCharsets.UTF_8))
            } finally {
                activeStreams.remove(raw)
            }
        } catch (e: Exception) {
            if (isCancelled()) HttpResult.Cancelled else HttpResult.Error(e.message ?: e.javaClass.simpleName)
        } finally {
            conn?.let {
                activeConnections.remove(it)
                runCatching { it.disconnect() }
            }
        }
    }

    internal fun openHttp(
        url: String,
        connectMs: Int,
        readMs: Int,
        abort: () -> Boolean = { false },
    ): HttpURLConnection {
        if (isCancelled() || abort()) throw IOException("cancelled")
        val proxy = DownloadSource.httpProxy()
        val conn = (if (proxy != null) URL(url).openConnection(proxy) else URL(url).openConnection()) as HttpURLConnection
        conn.connectTimeout = connectMs
        conn.readTimeout = readMs
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("User-Agent", "DroidDeck-Android")
        activeConnections.add(conn)
        if (isCancelled() || abort()) {
            activeConnections.remove(conn)
            runCatching { conn.disconnect() }
            throw IOException("cancelled")
        }
        return conn
    }

    private fun runGuestScript(context: Context, label: (Int) -> String): String? {
        if (isCancelled()) return CANCELLED
        val root = LinuxRuntime.rootDir(context)
        LinuxRuntime.writeAccounts(context)
        SessionFiles.stage(context, root)
        connect(context, root)
        val install = installPending(context)
        val cacheProblem = script(context, listOf("--cache"), label, 0, if (install) 90 else 100)
        if (cacheProblem == CANCELLED || !install) return cacheProblem
        return script(context, emptyList(), label, 90, 100)
    }

    private fun script(context: Context, args: List<String>, label: (Int) -> String, from: Int, to: Int): String? {
        val guest = listOf(
            "/usr/bin/env", "-i", "HOME=/root", "USER=root", "PATH=/usr/local/bin:/usr/bin:/bin",
            "LANG=C.UTF-8", "XDG_DATA_HOME=/root/.local/share", "/usr/local/bin/droiddeck-steam-install",
        ) + args
        if (isCancelled()) return CANCELLED
        val child = ProtonExtras.guestProcess(context, guest).start()
        synchronized(lock) {
            if (cancelled) {
                child.destroy()
                return CANCELLED
            }
            process = child
        }
        child.inputStream.bufferedReader().useLines { lines ->
            lines.forEach { line ->
                Log.i(TAG, line)
                val progress = parse(line)
                if (progress != null) Onboarding.report(Onboarding.Step.STEAM, label(progress.second), from + progress.first * (to - from) / 100)
            }
        }
        val status = child.waitFor()
        return if (status == 0) null else "droiddeck-steam-install exited $status"
    }
}
