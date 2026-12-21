package com.droiddeck.launcher.session

import android.system.Os
import android.util.Log
import org.apache.commons.compress.archivers.zip.ZipFile
import org.tukaani.xz.LZMAInputStream
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermission
import java.security.MessageDigest
import java.time.DateTimeException
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.Date
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import java.util.zip.CRC32

internal object SteamClientPreapply {
    private const val TAG = "SteamClientPreapply"
    private const val OSVER = "-184"
    // Steam's .installed records add +8h (PST offset) to raw DOS entry timestamps treated as UTC.
    private const val MTIME_OFFSET = 28800L
    private const val STREAM_BUF = 1 shl 16
    private const val MIN_MEMORY_BUDGET_KIB = 32 * 1024
    private const val EOCD_SIG = 0x06054b50
    private const val ZIP64_LOCATOR_SIG = 0x07064b50
    private const val ZIP64_EOCD_SIG = 0x06064b50
    private const val CD_ENTRY_SIG = 0x02014b50
    private val UTC: TimeZone = TimeZone.getTimeZone("UTC")

    data class Block(
        val name: String,
        val file: String,
        val sha2: String,
        val size: Long,
        val zipvz: String?,
        val sha2vz: String?,
    ) {
        val preferredFile: String get() = zipvz ?: file
        val preferredSha256: String get() = (sha2vz ?: sha2).lowercase(Locale.ROOT)
        val preferredSize: Long
            get() {
                val vz = zipvz ?: return size
                return vz.substringAfterLast('_', "").toLongOrNull() ?: 0L
            }
        val estimatedBytes: Long get() = preferredSize.takeIf { it > 0L } ?: size
        val isVZip: Boolean get() = zipvz != null
    }

    data class Manifest(
        val version: String,
        val blocks: List<Block>,
    )

    private data class InstalledRow(val size: Long, val mtime: Long, val crc: Long)

    internal class LzmaMemoryBudget(val maxKiB: Int) {
        private val lock = ReentrantLock()
        private val freed = lock.newCondition()
        private var activeKiB = 0

        fun acquire(needKiB: Int, cancelled: () -> Boolean) {
            if (needKiB > maxKiB) {
                throw IOException("LZMA decoder requires $needKiB KiB, exceeding limit $maxKiB KiB")
            }
            lock.lock()
            try {
                while (activeKiB > 0 && activeKiB + needKiB > maxKiB) {
                    if (cancelled()) throw InterruptedException("cancelled")
                    freed.await(100, TimeUnit.MILLISECONDS)
                }
                if (cancelled()) throw InterruptedException("cancelled")
                activeKiB += needKiB
            } finally {
                lock.unlock()
            }
        }

        fun release(usedKiB: Int) {
            lock.lock()
            try {
                activeKiB = (activeKiB - usedKiB).coerceAtLeast(0)
                freed.signalAll()
            } finally {
                lock.unlock()
            }
        }
    }

    private val BLOCK_HEADER = Regex("""^\t"([^"]+)"\s*$""")
    private val BLOCK_ATTR = Regex("""^\t\t"([^"]+)"\s+"([^"]*)"\s*$""")
    private val VERSION_LINE = Regex("""^\t"version"\s+"([^"]+)"\s*$""")

    fun defaultMemoryBudgetKiB(): Int {
        val heapKiB = (Runtime.getRuntime().maxMemory() / 1024L)
            .coerceAtMost(Int.MAX_VALUE.toLong())
            .toInt()
        return (heapKiB * 40L / 100L).toInt().coerceAtLeast(MIN_MEMORY_BUDGET_KIB)
    }

    internal fun isSafePackageFileName(name: String): Boolean =
        name.isNotEmpty() && name != "." && name != ".." && !name.startsWith(".") &&
            !name.contains('/') && !name.contains('\\') && !name.contains('\u0000')

    fun parseManifest(text: String): Manifest {
        var version = ""
        val raw = LinkedHashMap<String, MutableMap<String, String>>()
        var current: String? = null
        for (line in text.lineSequence()) {
            val trimmed = line.trimEnd('\r')
            val attr = BLOCK_ATTR.matchEntire(trimmed)
            if (attr != null && current != null) {
                raw.getValue(current)[attr.groupValues[1]] = attr.groupValues[2]
                continue
            }
            val header = BLOCK_HEADER.matchEntire(trimmed)
            if (header != null) {
                current = header.groupValues[1]
                raw.putIfAbsent(current, LinkedHashMap())
                continue
            }
            if (version.isEmpty()) {
                val verMatch = VERSION_LINE.matchEntire(trimmed)
                if (verMatch != null) version = verMatch.groupValues[1]
            }
        }
        val blocks = ArrayList<Block>(raw.size)
        for ((name, attrs) in raw) {
            val rawFile = attrs["file"]?.takeIf { it.isNotEmpty() } ?: continue
            if (!isSafePackageFileName(rawFile)) {
                Log.w(TAG, "rejecting manifest with unsafe package filename: $rawFile")
                return Manifest("", emptyList())
            }
            val rawZipvz = attrs["zipvz"]?.takeIf { it.isNotEmpty() }
            if (rawZipvz != null && !isSafePackageFileName(rawZipvz)) {
                Log.w(TAG, "rejecting manifest with unsafe vzip filename: $rawZipvz")
                return Manifest("", emptyList())
            }
            val sha2 = attrs["sha2"].orEmpty()
            val size = attrs["size"]?.toLongOrNull() ?: 0L
            val sha2vz = attrs["sha2vz"]?.takeIf { it.isNotEmpty() }
            blocks.add(Block(name, rawFile, sha2, size, rawZipvz, sha2vz))
        }
        return Manifest(version, blocks)
    }

    fun decompressVZip(
        src: File,
        destZip: File,
        cancelled: () -> Boolean = { false },
        memoryBudget: LzmaMemoryBudget? = null,
        memoryLimitKiB: Int = defaultMemoryBudgetKiB(),
    ) {
        if (cancelled()) throw InterruptedException("cancelled")
        val fileLen = src.length()
        if (fileLen < 22L) throw IOException("VZip too short: ${src.name} ($fileLen bytes)")
        val header = ByteArray(12)
        val trailer = ByteArray(10)
        RandomAccessFile(src, "r").use { raf ->
            raf.readFully(header)
            raf.seek(fileLen - 10L)
            raf.readFully(trailer)
        }
        if (header[0] != 'V'.code.toByte() || header[1] != 'Z'.code.toByte() || header[2] != 'a'.code.toByte()
            || trailer[8] != 'z'.code.toByte() || trailer[9] != 'v'.code.toByte()
        ) {
            throw IOException("not a VZip: ${src.name}")
        }
        val props = header[7]
        val dictSize = ByteBuffer.wrap(header, 8, 4).order(ByteOrder.LITTLE_ENDIAN).int
        val tailBuf = ByteBuffer.wrap(trailer, 0, 8).order(ByteOrder.LITTLE_ENDIAN)
        val expectedCrc = tailBuf.int.toLong() and 0xFFFFFFFFL
        val expectedSize = tailBuf.int.toLong() and 0xFFFFFFFFL
        val payloadLen = fileLen - 22L

        val needKiB = LZMAInputStream.getMemoryUsage(dictSize, props)
        if (memoryBudget == null && needKiB > memoryLimitKiB) {
            throw IOException("VZip ${src.name} needs $needKiB KiB, exceeding limit $memoryLimitKiB KiB")
        }
        memoryBudget?.acquire(needKiB, cancelled)

        var ok = false
        try {
            val (written, crcValue) = decompressLzmaStream(src, destZip, payloadLen, expectedSize, props, dictSize, cancelled)
            if (cancelled()) throw InterruptedException("cancelled")
            if (written != expectedSize || crcValue != expectedCrc) {
                throw IOException("bad VZip ${src.name}: size=$written/$expectedSize crc=$crcValue/$expectedCrc")
            }
            ok = true
        } finally {
            memoryBudget?.release(needKiB)
            if (!ok) destZip.delete()
        }
    }

    private fun decompressLzmaStream(
        src: File,
        destZip: File,
        payloadLen: Long,
        expectedSize: Long,
        props: Byte,
        dictSize: Int,
        cancelled: () -> Boolean,
    ): Pair<Long, Long> {
        val crc = CRC32()
        var written = 0L
        var fis: FileInputStream? = null
        var lzma: LZMAInputStream? = null
        var out: BufferedOutputStream? = null
        try {
            fis = FileInputStream(src)
            var skipLeft = 12L
            while (skipLeft > 0) {
                val skipped = fis.skip(skipLeft)
                if (skipped <= 0) throw IOException("unexpected EOF skipping VZip header in ${src.name}")
                skipLeft -= skipped
            }
            val bounded = BoundedInputStream(BufferedInputStream(fis, STREAM_BUF), payloadLen)
            lzma = LZMAInputStream(bounded, expectedSize, props, dictSize)
            // Valve VZip streams often omit the LZMA end-of-payload marker because the trailer carries exact size.
            lzma.enableRelaxedEndCondition()
            val destPath = destZip.toPath()
            Files.deleteIfExists(destPath)
            out = BufferedOutputStream(
                Files.newOutputStream(destPath, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE),
                STREAM_BUF,
            )
            val buf = ByteArray(STREAM_BUF)
            while (written < expectedSize) {
                if (cancelled() || Thread.currentThread().isInterrupted) throw InterruptedException("cancelled")
                val want = minOf(buf.size.toLong(), expectedSize - written).toInt()
                val n = lzma.read(buf, 0, want)
                if (n <= 0) break
                out.write(buf, 0, n)
                crc.update(buf, 0, n)
                written += n
            }
            out.flush()
        } finally {
            runCatching { out?.close() }
            runCatching { lzma?.close() }
            runCatching { fis?.close() }
        }
        return written to crc.value
    }

    internal class Session(
        private val steamRoot: File,
        private val guestHome: File,
        private val packageDir: File,
        private val manifestName: String,
        private val manifestText: String,
        private val manifest: Manifest,
        private val channel: String,
        private val fallbackChannel: Boolean,
        private val cancelled: () -> Boolean,
        private val onBlockExtract: ((Int) -> Unit)? = null,
        memoryBudgetKiB: Int = defaultMemoryBudgetKiB(),
    ) : AutoCloseable {
        private val canonicalRoot: File
        private val canonicalRootPrefix: String
        private val workDir: File
        private val pool: ExecutorService
        private val tempZipSlots: Semaphore
        private val memoryBudget = LzmaMemoryBudget(memoryBudgetKiB)
        private val verifiedDirs = ConcurrentHashMap<String, Boolean>()
        private val submitted = ConcurrentHashMap<Int, Future<LinkedHashMap<String, InstalledRow>>>()
        private val submittedArchives = ConcurrentHashMap<Int, File>()
        private val doneCount = AtomicInteger(0)
        private val aborted = AtomicBoolean(false)
        private val firstFailure = AtomicReference<Throwable?>(null)
        private val sessionCancelled: () -> Boolean = {
            aborted.get() || cancelled() || Thread.currentThread().isInterrupted
        }
        @Volatile private var completed = false

        init {
            steamRoot.mkdirs()
            packageDir.mkdirs()
            canonicalRoot = steamRoot.canonicalFile
            canonicalRootPrefix = canonicalRoot.path + File.separator

            val maxBlockBytes = manifest.blocks.maxOfOrNull { maxOf(it.size, it.preferredSize) } ?: 0L
            val usableSpace = minOf(
                packageDir.usableSpace.takeIf { it > 0L } ?: Long.MAX_VALUE,
                steamRoot.usableSpace.takeIf { it > 0L } ?: Long.MAX_VALUE,
            )
            if (usableSpace != Long.MAX_VALUE && maxBlockBytes > 0L && usableSpace < maxBlockBytes + 32L * 1024 * 1024) {
                throw IOException("insufficient disk space for native Steam preapply (${usableSpace / (1024 * 1024)} MiB free)")
            }

            // Clear stale completion stamps up front so a failed or cancelled run never leaves them over a mixed tree.
            val pkgDir = File(canonicalRoot, "package")
            File(pkgDir, "$manifestName.installed").delete()
            File(pkgDir, "droiddeck-cached").delete()
            File(pkgDir, "droiddeck-installed").delete()
            File(pkgDir, "bannerlator-installed").delete()

            workDir = File(packageDir, ".preapply-tmp").apply {
                deleteRecursively()
                mkdirs()
            }
            val workers = minOf(6, maxOf(2, Runtime.getRuntime().availableProcessors()), manifest.blocks.size.coerceAtLeast(1))
            var maxConcurrentVz = minOf(3, workers)
            if (usableSpace != Long.MAX_VALUE && maxBlockBytes > 0L) {
                while (maxConcurrentVz > 1 && usableSpace < maxBlockBytes * (maxConcurrentVz + 1) + 128L * 1024 * 1024) {
                    maxConcurrentVz--
                }
            }
            tempZipSlots = Semaphore(maxConcurrentVz)
            pool = Executors.newFixedThreadPool(workers) { r ->
                Thread(r, "steam-preapply").apply { isDaemon = true }
            }
        }

        fun submit(idx: Int, archive: File, onBlockDone: (Int, Int) -> Unit = { _, _ -> }) {
            if (submitted.containsKey(idx)) return
            val block = manifest.blocks[idx]
            val isVz = archive.name == block.zipvz
            var taskRef: FutureTask<LinkedHashMap<String, InstalledRow>>? = null
            val task = FutureTask(Callable {
                try {
                    if (sessionCancelled()) throw InterruptedException("cancelled")
                    onBlockExtract?.invoke(idx)
                    val rows = extractOneBlock(
                        block = block,
                        archive = archive,
                        isVz = isVz,
                        canonicalRoot = canonicalRoot,
                        canonicalRootPrefix = canonicalRootPrefix,
                        workDir = workDir,
                        idx = idx,
                        verifiedDirs = verifiedDirs,
                        cancelled = sessionCancelled,
                        tempZipSlots = tempZipSlots,
                        memoryBudget = memoryBudget,
                    )
                    val finished = doneCount.incrementAndGet()
                    onBlockDone(finished, manifest.blocks.size)
                    rows
                } catch (t: Throwable) {
                    if (t !is InterruptedException && t !is CancellationException) {
                        firstFailure.compareAndSet(null, t)
                    }
                    if (aborted.compareAndSet(false, true)) {
                        submitted.values.forEach { if (it !== taskRef) it.cancel(true) }
                    }
                    throw t
                }
            })
            taskRef = task
            if (submitted.putIfAbsent(idx, task) != null) return
            submittedArchives[idx] = archive
            try {
                pool.execute(task)
            } catch (e: RejectedExecutionException) {
                task.cancel(false)
                throw e
            }
        }

        fun finish(onProgress: (Int) -> Unit = {}) {
            val totalBlocks = manifest.blocks.size
            manifest.blocks.mapIndexed { idx, block -> idx to block }
                .filter { (idx, _) -> !submitted.containsKey(idx) }
                .sortedByDescending { it.second.estimatedBytes }
                .forEach { (idx, block) ->
                    val archive = selectArchive(packageDir, block)
                        ?: throw IOException("missing package for ${block.name}")
                    submit(idx, archive) { finished, total ->
                        onProgress((finished * 100 / total).coerceIn(0, 99))
                    }
                }

            val perBlockRows = arrayOfNulls<LinkedHashMap<String, InstalledRow>>(totalBlocks)
            var firstError: Throwable? = null
            var firstCancel: Throwable? = null
            for (idx in 0 until totalBlocks) {
                val future = submitted[idx] ?: throw IOException("missing extraction task for block $idx")
                try {
                    perBlockRows[idx] = future.get()
                } catch (e: InterruptedException) {
                    aborted.set(true)
                    submitted.values.forEach { it.cancel(true) }
                    if (firstCancel == null) firstCancel = e
                } catch (e: CancellationException) {
                    aborted.set(true)
                    submitted.values.forEach { it.cancel(true) }
                    if (firstCancel == null) firstCancel = InterruptedException("cancelled")
                } catch (e: ExecutionException) {
                    val cause = e.cause ?: e
                    aborted.set(true)
                    submitted.values.forEach { it.cancel(true) }
                    if (cause is InterruptedException || cause is CancellationException) {
                        if (firstCancel == null) firstCancel = InterruptedException("cancelled")
                    } else if (firstError == null) {
                        firstError = cause
                    }
                }
            }
            if (cancelled()) throw InterruptedException("cancelled")
            val error = firstError ?: firstFailure.get()
            if (error != null) throw error
            if (firstCancel != null) throw firstCancel

            val merged = LinkedHashMap<String, InstalledRow>(16384)
            val owners = HashMap<String, Int>(16384)
            val overwritten = HashSet<Int>()
            for ((idx, blockRows) in perBlockRows.withIndex()) {
                for ((rel, row) in blockRows!!) {
                    if (row.size != -1L) {
                        val prev = owners.put(rel, idx)
                        if (prev != null && prev != idx) overwritten.add(idx)
                    }
                    merged[rel] = row
                }
            }
            if (overwritten.isNotEmpty()) {
                for (idx in overwritten.sorted()) {
                    if (sessionCancelled()) throw InterruptedException("cancelled")
                    val block = manifest.blocks[idx]
                    val archive = submittedArchives[idx] ?: selectArchive(packageDir, block)!!
                    extractOneBlock(
                        block = block,
                        archive = archive,
                        isVz = archive.name == block.zipvz,
                        canonicalRoot = canonicalRoot,
                        canonicalRootPrefix = canonicalRootPrefix,
                        workDir = workDir,
                        idx = idx,
                        verifiedDirs = verifiedDirs,
                        cancelled = sessionCancelled,
                        tempZipSlots = tempZipSlots,
                        memoryBudget = memoryBudget,
                    )
                }
            }

            if (sessionCancelled()) throw InterruptedException("cancelled")
            val body = StringBuilder(merged.size * 56)
            val sortedEntries = merged.entries.sortedBy { it.key.uppercase(Locale.ROOT) }
            for ((path, row) in sortedEntries) {
                body.append(path).append(',').append(row.size).append(';')
                    .append(row.mtime).append(';').append(row.crc).append('\n')
            }
            body.append("OSVER=").append(OSVER).append('\n')
            body.append("VERSION=3\n")
            val bodyBytes = body.toString().toByteArray(StandardCharsets.UTF_8)
            val sha1 = MessageDigest.getInstance("SHA-1").digest(bodyBytes)
                .joinToString("") { "%02X".format(it.toInt() and 0xFF) }

            val pkgDir = File(canonicalRoot, "package").apply { mkdirs() }
            writeAtomic(File(pkgDir, "$manifestName.installed"), body.append("SHA1=").append(sha1).append('\n').toString())
            writeAtomic(File(pkgDir, "$manifestName.manifest"), manifestText)
            chmodExecTree(File(canonicalRoot, "steamrtarm64"))
            chmodExecTree(File(canonicalRoot, "linuxarm64"))
            writeAtomic(File(pkgDir, "beta"), "$channel\n")
            writeAtomic(File(pkgDir, "droiddeck-cached"), "${manifest.version}\n")
            createSteamLinks(canonicalRoot, guestHome)
            if (fallbackChannel) {
                writeAtomic(File(pkgDir, "droiddeck-channel"), "$channel\n")
            }
            writeAtomic(File(pkgDir, "droiddeck-installed"), "${manifest.version}\n")
            File(pkgDir, "droiddeck-syncing").delete()
            File(pkgDir, "droiddeck-download").deleteRecursively()
            completed = true
            onProgress(100)
        }

        override fun close() {
            aborted.set(true)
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
                if (!completed) {
                    val pkgDir = File(canonicalRoot, "package")
                    File(pkgDir, "$manifestName.installed").delete()
                    File(pkgDir, "droiddeck-cached").delete()
                    File(pkgDir, "droiddeck-installed").delete()
                    File(pkgDir, "bannerlator-installed").delete()
                }
                workDir.deleteRecursively()
            } finally {
                if (wasInterrupted) Thread.currentThread().interrupt()
            }
        }
    }

    fun apply(
        packageDir: File,
        steamRoot: File,
        guestHome: File,
        manifestName: String,
        manifestText: String,
        channel: String,
        fallbackChannel: Boolean = false,
        cancelled: () -> Boolean = { false },
        onProgress: (Int) -> Unit = {},
    ) {
        val manifest = parseManifest(manifestText)
        require(manifest.version.isNotEmpty() && manifest.blocks.isNotEmpty()) { "empty Steam manifest" }
        Session(steamRoot, guestHome, packageDir, manifestName, manifestText, manifest, channel, fallbackChannel, cancelled).use {
            it.finish(onProgress)
        }
    }

    private fun selectArchive(packageDir: File, block: Block): File? {
        block.zipvz?.takeIf { isSafePackageFileName(it) }?.let { vz ->
            val f = File(packageDir, vz)
            if (f.isFile) return f
        }
        if (!isSafePackageFileName(block.file)) return null
        val f = File(packageDir, block.file)
        return if (f.isFile) f else null
    }

    private fun acquireSlot(semaphore: Semaphore, cancelled: () -> Boolean) {
        while (!semaphore.tryAcquire(100, TimeUnit.MILLISECONDS)) {
            if (cancelled()) throw InterruptedException("cancelled")
        }
        if (cancelled()) {
            semaphore.release()
            throw InterruptedException("cancelled")
        }
    }

    private fun extractOneBlock(
        block: Block,
        archive: File,
        isVz: Boolean,
        canonicalRoot: File,
        canonicalRootPrefix: String,
        workDir: File,
        idx: Int,
        verifiedDirs: ConcurrentHashMap<String, Boolean>,
        cancelled: () -> Boolean,
        tempZipSlots: Semaphore,
        memoryBudget: LzmaMemoryBudget,
    ): LinkedHashMap<String, InstalledRow> {
        val tempZip = if (isVz) File(workDir, "b-$idx.zip") else archive
        var slotAcquired = false
        try {
            if (isVz) {
                acquireSlot(tempZipSlots, cancelled)
                slotAcquired = true
                decompressVZip(archive, tempZip, cancelled, memoryBudget)
            }
            val cdDosTimes = readCentralDirectoryDosTimes(tempZip)
            return extractZipEntries(
                block = block,
                tempZip = tempZip,
                cdDosTimes = cdDosTimes,
                canonicalRoot = canonicalRoot,
                canonicalRootPrefix = canonicalRootPrefix,
                idx = idx,
                verifiedDirs = verifiedDirs,
                cancelled = cancelled,
            )
        } finally {
            if (isVz) tempZip.delete()
            if (slotAcquired) tempZipSlots.release()
        }
    }

    private fun extractZipEntries(
        block: Block,
        tempZip: File,
        cdDosTimes: IntArray,
        canonicalRoot: File,
        canonicalRootPrefix: String,
        idx: Int,
        verifiedDirs: ConcurrentHashMap<String, Boolean>,
        cancelled: () -> Boolean,
    ): LinkedHashMap<String, InstalledRow> {
        val rows = LinkedHashMap<String, InstalledRow>()
        val buf = ByteArray(STREAM_BUF)
        val zip = ZipFile.builder().setFile(tempZip).setCharset("Cp437").get()
        try {
            val entries = zip.entries
            var entryIdx = 0
            while (entries.hasMoreElements()) {
                if (cancelled() || Thread.currentThread().isInterrupted) throw InterruptedException("cancelled")
                val entry = entries.nextElement()
                if (entryIdx >= cdDosTimes.size) {
                    throw IOException("central directory entry count mismatch in ${block.name}")
                }
                val packedDos = cdDosTimes[entryIdx++]
                val mtime = dosDateTimeToMtime(packedDos and 0xFFFF, (packedDos ushr 16) and 0xFFFF)

                val rel = entry.name.replace('\\', '/')
                if (rel.startsWith("/") || rel.split('/').any { it == ".." }) {
                    throw IOException("unsafe path in ${block.name}: $rel")
                }
                val dest = File(canonicalRoot, rel)
                val parent = dest.parentFile ?: canonicalRoot

                // Read external attributes directly: commons-compress returns 0 from unixMode for non-Unix zip entries.
                val mode = ((entry.externalAttributes ushr 16) and 0xFFFFL).toInt()
                val isLink = (mode and 0xF000) == 0xA000

                if (rel.endsWith("/")) {
                    ensureDirInsideRoot(dest, canonicalRoot, canonicalRootPrefix, block.name, rel, verifiedDirs)
                    rows[rel] = InstalledRow(-1L, mtime, 0L)
                    continue
                }

                ensureDirInsideRoot(parent, canonicalRoot, canonicalRootPrefix, block.name, rel, verifiedDirs)

                if (isLink) {
                    writeZipSymlink(zip, entry, dest, parent, idx, buf, verifiedDirs, cancelled)
                    rows[rel] = InstalledRow(-2L, mtime, entry.crc and 0xFFFFFFFFL)
                } else {
                    writeZipRegularFile(zip, entry, dest, parent, idx, mode, buf, cancelled)
                    rows[rel] = InstalledRow(entry.size, mtime, entry.crc and 0xFFFFFFFFL)
                }
            }
        } finally {
            zip.close()
        }
        return rows
    }

    private fun writeZipSymlink(
        zip: ZipFile,
        entry: org.apache.commons.compress.archivers.zip.ZipArchiveEntry,
        dest: File,
        parent: File,
        idx: Int,
        buf: ByteArray,
        verifiedDirs: ConcurrentHashMap<String, Boolean>,
        cancelled: () -> Boolean,
    ) {
        val targetBytes = zip.getInputStream(entry).let { input ->
            try { readAllBytesCancellable(input, buf, cancelled) } finally { input.close() }
        }
        val target = targetBytes.toString(StandardCharsets.UTF_8)
        val destPath = dest.toPath()
        val destKey = destPath.normalize().toAbsolutePath().toString()
        val destPrefix = destKey + File.separator
        verifiedDirs.keys.removeIf { it == destKey || it.startsWith(destPrefix) }

        val tmpLink = File(parent, "${dest.name}.dd-tmp-$idx").toPath()
        Files.deleteIfExists(tmpLink)
        var moved = false
        try {
            Files.createSymbolicLink(tmpLink, Paths.get(target))
            Files.move(tmpLink, destPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            moved = true
        } finally {
            if (!moved) Files.deleteIfExists(tmpLink)
        }
    }

    private fun writeZipRegularFile(
        zip: ZipFile,
        entry: org.apache.commons.compress.archivers.zip.ZipArchiveEntry,
        dest: File,
        parent: File,
        idx: Int,
        mode: Int,
        buf: ByteArray,
        cancelled: () -> Boolean,
    ) {
        val tmp = File(parent, "${dest.name}.dd-tmp-$idx")
        val tmpPath = tmp.toPath()
        Files.deleteIfExists(tmpPath)
        var moved = false
        try {
            var input: InputStream? = null
            var output: OutputStream? = null
            try {
                input = zip.getInputStream(entry)
                output = Files.newOutputStream(tmpPath, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
                copyWithBuf(input, output, buf, cancelled)
            } finally {
                runCatching { output?.close() }
                runCatching { input?.close() }
            }
            chmodFile(tmp, if (mode != 0) (mode and 0x1FF) or 0x1A4 else 0x1A4)
            Files.move(tmpPath, dest.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            moved = true
        } finally {
            if (!moved) Files.deleteIfExists(tmpPath)
        }
    }

    private fun ensureDirInsideRoot(
        dir: File,
        canonicalRoot: File,
        canonicalRootPrefix: String,
        blockName: String,
        rel: String,
        verifiedDirs: ConcurrentHashMap<String, Boolean>,
    ) {
        val normalized = dir.toPath().normalize().toAbsolutePath().toString()
        if (normalized != canonicalRoot.path && !normalized.startsWith(canonicalRootPrefix)) {
            throw IOException("path leaves the Steam root in $blockName: $rel")
        }
        if (verifiedDirs[normalized] == true && dir.isDirectory && !Files.isSymbolicLink(dir.toPath())) {
            return
        }
        var existing: File? = dir
        while (existing != null && !Files.exists(existing.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            existing = existing.parentFile
        }
        if (existing != null) {
            val realExisting = existing.canonicalPath
            if (realExisting != canonicalRoot.path && !realExisting.startsWith(canonicalRootPrefix)) {
                throw IOException("symlinked parent leaves Steam root in $blockName: $rel")
            }
        }
        mkdirsSafe(dir)
        val realDir = dir.canonicalPath
        if (realDir != canonicalRoot.path && !realDir.startsWith(canonicalRootPrefix)) {
            throw IOException("path leaves the Steam root in $blockName: $rel")
        }
        if (!Files.isSymbolicLink(dir.toPath())) {
            verifiedDirs[normalized] = true
        }
    }

    // Reads raw DOS time/date directly from the zip Central Directory in UTC, ignoring Info-ZIP UT/NTFS extra fields and JVM DST rules to match Python zipfile.
    internal fun readCentralDirectoryDosTimes(zipFile: File): IntArray {
        RandomAccessFile(zipFile, "r").use { raf ->
            val fileLen = raf.length()
            if (fileLen < 22L) throw IOException("not a zip file: ${zipFile.name}")
            val searchLen = minOf(fileLen, 65535L + 22L).toInt()
            val tailOffset = fileLen - searchLen
            val tail = ByteArray(searchLen)
            raf.seek(tailOffset)
            raf.readFully(tail)
            val tailBuf = ByteBuffer.wrap(tail).order(ByteOrder.LITTLE_ENDIAN)

            var eocdLocal = -1
            for (pos in searchLen - 22 downTo 0) {
                if (tailBuf.getInt(pos) == EOCD_SIG) {
                    val commentLen = tailBuf.getShort(pos + 20).toInt() and 0xFFFF
                    if (pos + 22 + commentLen == searchLen) {
                        eocdLocal = pos
                        break
                    }
                }
            }
            if (eocdLocal < 0) throw IOException("zip EOCD not found: ${zipFile.name}")

            val eocdPos = tailOffset + eocdLocal
            var cdSize = tailBuf.getInt(eocdLocal + 12).toLong() and 0xFFFFFFFFL
            var cdOffset = tailBuf.getInt(eocdLocal + 16).toLong() and 0xFFFFFFFFL
            var cdEndRef = eocdPos

            if (eocdPos >= 20L && (cdSize == 0xFFFFFFFFL || cdOffset == 0xFFFFFFFFL)) {
                val loc = ByteArray(20)
                raf.seek(eocdPos - 20L)
                raf.readFully(loc)
                val locBuf = ByteBuffer.wrap(loc).order(ByteOrder.LITTLE_ENDIAN)
                if (locBuf.getInt(0) == ZIP64_LOCATOR_SIG) {
                    val zip64Offset = locBuf.getLong(8)
                    val z64 = ByteArray(56)
                    raf.seek(zip64Offset)
                    raf.readFully(z64)
                    val z64Buf = ByteBuffer.wrap(z64).order(ByteOrder.LITTLE_ENDIAN)
                    if (z64Buf.getInt(0) != ZIP64_EOCD_SIG) {
                        throw IOException("invalid Zip64 EOCD: ${zipFile.name}")
                    }
                    cdSize = z64Buf.getLong(40)
                    cdOffset = z64Buf.getLong(48)
                    cdEndRef = zip64Offset
                }
            }

            if (cdSize == 0L) return IntArray(0)
            if (cdOffset + cdSize < cdEndRef) {
                raf.seek(cdOffset)
                val probe = ByteArray(4)
                raf.readFully(probe)
                if (ByteBuffer.wrap(probe).order(ByteOrder.LITTLE_ENDIAN).int != CD_ENTRY_SIG) {
                    cdOffset += cdEndRef - (cdOffset + cdSize)
                }
            }
            if (cdOffset < 0L || cdSize < 0L || cdOffset + cdSize > fileLen || cdSize > Int.MAX_VALUE) {
                throw IOException("invalid central directory bounds in ${zipFile.name}")
            }

            val cd = ByteArray(cdSize.toInt())
            raf.seek(cdOffset)
            raf.readFully(cd)
            val cdBuf = ByteBuffer.wrap(cd).order(ByteOrder.LITTLE_ENDIAN)

            val times = ArrayList<Int>(maxOf(16, cd.size / 64))
            var pos = 0
            while (pos + 46 <= cd.size) {
                if (cdBuf.getInt(pos) != CD_ENTRY_SIG) {
                    throw IOException("bad central directory signature at $pos in ${zipFile.name}")
                }
                val dosTime = cdBuf.getShort(pos + 12).toInt() and 0xFFFF
                val dosDate = cdBuf.getShort(pos + 14).toInt() and 0xFFFF
                val nameLen = cdBuf.getShort(pos + 28).toInt() and 0xFFFF
                val extraLen = cdBuf.getShort(pos + 30).toInt() and 0xFFFF
                val commentLen = cdBuf.getShort(pos + 32).toInt() and 0xFFFF
                times.add((dosDate shl 16) or dosTime)
                pos += 46 + nameLen + extraLen + commentLen
            }
            return IntArray(times.size) { times[it] }
        }
    }

    internal fun dosDateTimeToMtime(dosTime: Int, dosDate: Int): Long {
        val year = (dosDate ushr 9) + 1980
        val month = (dosDate ushr 5) and 0xF
        val day = dosDate and 0x1F
        val hour = dosTime ushr 11
        val minute = (dosTime ushr 5) and 0x3F
        val second = (dosTime and 0x1F) * 2
        val epochSec = try {
            LocalDateTime.of(year, month, day, hour, minute, second).toEpochSecond(ZoneOffset.UTC)
        } catch (_: DateTimeException) {
            val cal = GregorianCalendar(UTC).apply {
                gregorianChange = Date(Long.MIN_VALUE)
                clear()
                set(year, month - 1, day, hour, minute, second)
            }
            cal.timeInMillis / 1000L
        }
        return epochSec + MTIME_OFFSET
    }

    private fun copyWithBuf(input: InputStream, output: OutputStream, buf: ByteArray, cancelled: () -> Boolean) {
        while (true) {
            if (cancelled() || Thread.currentThread().isInterrupted) throw InterruptedException("cancelled")
            val n = input.read(buf)
            if (n < 0) break
            output.write(buf, 0, n)
        }
    }

    private fun readAllBytesCancellable(input: InputStream, buf: ByteArray, cancelled: () -> Boolean): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        copyWithBuf(input, out, buf, cancelled)
        return out.toByteArray()
    }

    private fun mkdirsSafe(dir: File) {
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) {
            throw IOException("could not create directory $dir")
        }
    }

    private fun chmodFile(file: File, mode: Int) {
        try {
            Files.setPosixFilePermissions(file.toPath(), toPosixPermissions(mode))
            return
        } catch (_: Throwable) {
        }
        try {
            Os.chmod(file.path, mode)
        } catch (_: Throwable) {
            if ((mode and 0x49) != 0) file.setExecutable(true, false)
        }
    }

    private fun toPosixPermissions(mode: Int): Set<PosixFilePermission> {
        val perms = HashSet<PosixFilePermission>(9)
        if ((mode and 0x100) != 0) perms.add(PosixFilePermission.OWNER_READ)
        if ((mode and 0x080) != 0) perms.add(PosixFilePermission.OWNER_WRITE)
        if ((mode and 0x040) != 0) perms.add(PosixFilePermission.OWNER_EXECUTE)
        if ((mode and 0x020) != 0) perms.add(PosixFilePermission.GROUP_READ)
        if ((mode and 0x010) != 0) perms.add(PosixFilePermission.GROUP_WRITE)
        if ((mode and 0x008) != 0) perms.add(PosixFilePermission.GROUP_EXECUTE)
        if ((mode and 0x004) != 0) perms.add(PosixFilePermission.OTHERS_READ)
        if ((mode and 0x002) != 0) perms.add(PosixFilePermission.OTHERS_WRITE)
        if ((mode and 0x001) != 0) perms.add(PosixFilePermission.OTHERS_EXECUTE)
        return perms
    }

    private fun chmodExecTree(root: File) {
        if (!root.isDirectory) return
        root.walkTopDown().onEnter { !Files.isSymbolicLink(it.toPath()) }.forEach { file ->
            if (!Files.isSymbolicLink(file.toPath())) {
                file.setExecutable(true, false)
            }
        }
    }

    private fun createSteamLinks(steamRoot: File, guestHome: File) {
        val guestSteam = "/root/.local/share/Steam"
        replaceSymlink(File(steamRoot, "steamrtarm32"), "$guestSteam/steamrtarm64")
        val dotSteam = File(guestHome, ".steam").apply { mkdirs() }
        replaceSymlink(File(dotSteam, "root"), guestSteam)
        replaceSymlink(File(dotSteam, "steam"), guestSteam)
        replaceSymlink(File(dotSteam, "bin64"), "$guestSteam/steamrtarm64")
        replaceSymlink(File(dotSteam, "sdk64"), "$guestSteam/linux64")
        replaceSymlink(File(dotSteam, "sdkarm64"), "$guestSteam/linuxarm64")
        replaceSymlink(File(dotSteam, "binarm64"), "$guestSteam/steamrtarm64")
        replaceSymlink(File(dotSteam, "sdk32"), "$guestSteam/linux32")
    }

    internal fun replaceSymlink(link: File, target: String): Boolean {
        val path = link.toPath()
        return try {
            if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                // Files.delete unlinks symlinks, files, and empty dirs without following symlinks, and refuses non-empty dirs like ln -sfn.
                Files.delete(path)
            }
            Files.createSymbolicLink(path, Paths.get(target))
            true
        } catch (e: Exception) {
            Log.w(TAG, "symlink $link -> $target", e)
            false
        }
    }

    private fun writeAtomic(dest: File, content: String) {
        dest.parentFile?.mkdirs()
        val tmpPath = File(dest.parentFile, "${dest.name}.dd-tmp").toPath()
        Files.deleteIfExists(tmpPath)
        var moved = false
        try {
            Files.newOutputStream(tmpPath, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { out ->
                out.write(content.toByteArray(StandardCharsets.UTF_8))
            }
            Files.move(tmpPath, dest.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            moved = true
        } finally {
            if (!moved) Files.deleteIfExists(tmpPath)
        }
    }

    private class BoundedInputStream(private val delegate: InputStream, private var remaining: Long) : InputStream() {
        override fun read(): Int {
            if (remaining <= 0) return -1
            val b = delegate.read()
            if (b >= 0) remaining--
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0) return -1
            val n = delegate.read(b, off, minOf(len.toLong(), remaining).toInt())
            if (n > 0) remaining -= n
            return n
        }
    }
}
