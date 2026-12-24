package com.droiddeck.launcher.session

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.droiddeck.launcher.core.KernelFile
import com.droiddeck.launcher.core.ProcBytes
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.BlockingQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.function.BooleanSupplier

internal object PageCacheTrim {
    private const val TAG = "PageCacheTrim"
    internal const val MIN_FILE_BYTES = 8L shl 20
    private const val POLL_MS = 500L
    internal const val RESCAN_MS = 120_000L
    internal const val WORK_NS = 2_000_000L
    internal const val REST_PER_WORK = 9
    internal const val MAX_REST_NS = 100_000_000L
    private val generation = AtomicLong()
    private val watchOwner = AtomicReference<CardWatch>()
    private val library = RecentScan()

    data class Mem(val freeKb: Long, val fileKb: Long)
    internal enum class Coverage { COMPLETE, PARTIAL }
    internal class Scan(
        val root: File, val at: Long, val files: List<ByteArray>, val coverage: Coverage = Coverage.COMPLETE, val paced: Boolean = false,
    ) {
        // A write through a hard link created outside the watched directories can be invisible.
        fun canTrustWatch(dir: File, now: Long) =
            coverage == Coverage.COMPLETE && dir == root && now - at in 0L until 2 * RESCAN_MS
    }

    internal class RecentScan {
      private var last: Scan? = null

      @Synchronized fun lookup(root: File, now: Long): Scan? {
        expire(now)
        return last?.takeIf { it.root == root }
      }

      @Synchronized fun publish(scan: Scan, active: BooleanSupplier): Boolean {
        if (!active.asBoolean) return false
        last = scan
        return true
      }

      @Synchronized fun expire(now: Long) {
        if (last?.let { stale(it.at, now) } == true) last = null
      }
    }

    private val MEM_FREE = "MemFree:".toByteArray()
    private val ACTIVE_FILE = "Active(file):".toByteArray()
    private val INACTIVE_FILE = "Inactive(file):".toByteArray()

    fun parse(meminfo: String): Mem? = meminfo.toByteArray().let { parse(it, it.size) }

    internal fun parse(meminfo: ByteArray, size: Int): Mem? {
        var free = -1L
        var active = -1L
        var inactive = -1L
        var line = 0
        while (line < size && (free < 0 || active < 0 || inactive < 0)) {
            val end = ProcBytes.lineEnd(meminfo, line, size)
            fun value(key: ByteArray) =
                if (ProcBytes.startsWith(meminfo, line, end, key)) ProcBytes.kbValue(meminfo, line + key.size, end) else -1L
            if (free < 0) free = value(MEM_FREE)
            if (active < 0) active = value(ACTIVE_FILE)
            if (inactive < 0) inactive = value(INACTIVE_FILE)
            line = end + 1
        }
        return if (free < 0 || active < 0 || inactive < 0) null else Mem(free, active + inactive)
    }

    // On some Qualcomm devices file pages live only in the Normal zone and lmkd judges free memory by
    // that zone alone, so every MB of cache read after a trim uses up the headroom the trim made
    // there, while MemFree still counts the Movable zone's gigabytes. A game's load reads 1 GB/s.
    fun shouldTrim(mem: Mem, baselineFileKb: Long): Boolean {
        val built = mem.fileKb - baselineFileKb
        return built >= 256 * 1024 || (mem.freeKb < 1024 * 1024 && built >= 128 * 1024)
    }

    internal fun stale(listedAt: Long, now: Long) = now - listedAt >= RESCAN_MS

    private fun pathKey(path: ByteArray) = String(path, Charsets.ISO_8859_1)

    internal fun unadvised(
      old: List<ByteArray>?, new: List<ByteArray>, missed: Boolean, failed: Set<String> = emptySet(),
    ): List<ByteArray> {
        if (missed) return new
        if (old == null) return emptyList()
        val known = old.mapTo(HashSet(), ::pathKey)
        known.removeAll(failed)
        return new.filter { pathKey(it) !in known }
    }

    internal class Advice(val scan: Scan, val files: List<ByteArray> = scan.files)

    internal class Lists(private val localRoot: File, private val recent: RecentScan) {
        private val scans = HashMap<File, Scan>()
        private val missed = HashSet<File>()
        private val failed = HashMap<File, MutableSet<String>>()
        private val late = ArrayList<Advice>()

        private fun current(root: File, now: Long): Scan? {
          if (root == localRoot) return scans[root]
          return scans[root] ?: recent.lookup(root, now)?.also { scans[root] = it }
        }

        @Synchronized fun needsScan(root: File, now: Long) = current(root, now).let { it == null || stale(it.at, now) }

        // A card without a list is walked at full speed, because no trim can reach its files yet.
        @Synchronized fun canPace(root: File, now: Long) = root != localRoot && current(root, now)?.files?.isNotEmpty() == true

        @Synchronized fun publish(scan: Scan, active: BooleanSupplier): Boolean {
            val root = scan.root
            // What a paced walk saw first can be minutes old when it ends, too old to hand to the next session.
            if (root == localRoot || scan.coverage == Coverage.PARTIAL || scan.paced) {
              if (!active.asBoolean) return false
            } else if (!recent.publish(scan, active)) return false
            val old = scans.put(root, scan)?.files
            enqueue(scan, unadvised(old, scan.files, missed.remove(root), failed.remove(root).orEmpty()))
            return true
        }

        private fun enqueue(scan: Scan, paths: List<ByteArray>) {
          if (paths.isNotEmpty()) late += Advice(scan, paths)
        }

        @Synchronized fun forTrim(root: File, now: Long): Advice? =
          current(root, now)?.let { Advice(it) } ?: null.also { missed += root }

        @Synchronized fun takeLate(): List<Advice> = ArrayList(late).also { late.clear() }

        @Synchronized fun finish(batch: Advice, errors: List<ByteArray>) {
          val root = batch.scan.root
          val current = scans.getValue(root)
          if (current === batch.scan) {
            if (batch.files === current.files) failed.remove(root)
            else failed[root]?.let { previous -> batch.files.forEach { previous.remove(pathKey(it)) } }
            if (errors.isNotEmpty()) errors.mapTo(failed.getOrPut(root) { HashSet() }, ::pathKey)
            return
          }
          if (errors.isEmpty()) return
          // Publication can already have queued the same path while the trim was in flight.
          val names = errors.mapTo(HashSet(), ::pathKey)
          for (queued in late) {
            if (queued.scan === current) queued.files.forEach { names.remove(pathKey(it)) }
          }
          if (names.isNotEmpty()) enqueue(current, current.files.filter { names.remove(pathKey(it)) })
        }
    }

    internal fun untilCancelled(alive: () -> Boolean): BooleanSupplier {
      var active = true
      return BooleanSupplier {
        active = active && alive()
        active
      }
    }

    // Android's storage service does most of a card walk's work, at its own priority and not at the walking thread's.
    internal class Paced(
      private val active: BooleanSupplier, private val clock: () -> Long = System::nanoTime, private val rest: (Long) -> Unit,
    ) : BooleanSupplier {
      private var resumed = clock()
      private var spare = 0L

      override fun getAsBoolean(): Boolean {
        val stopped = clock()
        val worked = stopped - resumed
        if (worked >= WORK_NS && active.asBoolean) {
          val due = minOf(minOf(worked * REST_PER_WORK, MAX_REST_NS) - spare, MAX_REST_NS)
          if (due > 0) rest(due)
          resumed = clock()
          // Android can wake a background thread 40 ms late, and a trim cuts a rest short.
          spare = (resumed - stopped - due).coerceIn(-MAX_REST_NS, MAX_REST_NS)
        }
        return active.asBoolean
      }
    }

    internal class Lister(
      private val localRoot: File, private val lists: Lists, private val watch: CardWatch, private val refresh: BlockingQueue<Unit>,
      private val active: BooleanSupplier, private val clock: () -> Long = SystemClock::elapsedRealtime,
      private val walk: (File, BooleanSupplier, IntArray?, Boolean) -> Scan = PageCacheTrim::scan,
    ) {
      fun list(root: File): Boolean {
        val began = clock()
        if (!lists.needsScan(root, began)) return true
        val card = root != localRoot
        if (card && watch.unchanged(root, began)) return true
        val collecting = untilCancelled { active.asBoolean }
        var asked = false
        val paced = if (!lists.canPace(root, began)) null else Paced(collecting) { ns ->
          if (refresh.poll(ns, TimeUnit.NANOSECONDS) != null) {
            asked = true
            list(localRoot)
          }
        }
        val found = try {
          walk(root, paced ?: collecting, if (card) watch.reset() else null, paced != null)
        } finally {
          // The guest list can be old again by now, or the library's folder another one.
          if (asked) refresh.offer(Unit)
        }
        // Publishing asks with the lists locked, so it must not be given the check that rests.
        if (!lists.publish(found, collecting)) return false
        if (card) watch.finish(found)
        if (card && found.coverage == Coverage.COMPLETE) {
          Handler(Looper.getMainLooper()).postDelayed({
            library.expire(SystemClock.elapsedRealtime())
          }, RESCAN_MS)
        }
        Log.i(TAG, "scan: ${found.files.size} files, ${found.at - began} ms${if (found.paced) ", paced" else ""}")
        return true
      }
    }

    // Nothing is listed again until a trim asks, because only a trim reads the lists.
    internal fun awaitTrim(refresh: BlockingQueue<Unit>, active: BooleanSupplier, idle: () -> Unit) {
      do {
        idle()
      } while (active.asBoolean && refresh.poll(1, TimeUnit.SECONDS) == null)
    }

    fun start(localRoot: File, libraryRoot: () -> File?, alive: () -> Boolean) {
        fun roots() = listOfNotNull(localRoot, libraryRoot()).filter(File::isDirectory)
        // A new service instance can start while the previous instance is still scanning.
        val id = synchronized(library) {
          library.expire(SystemClock.elapsedRealtime())
          generation.incrementAndGet()
        }
        val active = BooleanSupplier { generation.get() == id && alive() }
        val lists = Lists(localRoot, library)
        val refresh = LinkedBlockingQueue<Unit>(1)
        // Walking the guest tree takes 15 s and more on some devices, longer than a game's load takes to bring
        // on a low-memory kill, so the lists are made on their own thread from the start and a trim never waits.
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            CardWatch().use { watch ->
                val lister = Lister(localRoot, lists, watch, refresh, active)
                while (active.asBoolean) {
                    runCatching {
                        for (root in roots()) {
                            if (!active.asBoolean || !lister.list(root)) return@Thread
                        }
                    }.onFailure {
                        watch.close()
                        Log.w(TAG, "scan failed: $it")
                    }
                    awaitTrim(refresh, active) { watch.expire(SystemClock.elapsedRealtime()) }
                }
            }
        }, "page-cache-list").apply { isDaemon = true }.start()
        Thread({
            var baseline = 0L
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            fun advise(batch: Advice): Int? {
                val errors = ArrayList<ByteArray>()
                for (path in batch.files) {
                    if (!active.asBoolean) return null
                    if (PageCacheNative.fadviseDontNeed(path, MIN_FILE_BYTES) != 0) errors.add(path)
                }
                lists.finish(batch, errors)
                return batch.files.size - errors.size
            }
            var trims = 0
            var failureLogged = false
            val meminfo = KernelFile("/proc/meminfo")
            val text = ByteArray(8192)
            fun readMem(): Mem? {
                val size = meminfo.read(text)
                check(size >= 0) { "/proc/meminfo is unreadable" }
                return parse(text, size)
            }
            try {
                while (active.asBoolean) {
                    runCatching {
                        val late = lists.takeLate()
                        if (late.isNotEmpty()) {
                            val advised = late.sumOf { advise(it) ?: return@Thread }
                            readMem()?.let { baseline = minOf(baseline, it.fileKb) }
                            Log.i(TAG, "advised $advised files listed after a trim needed them")
                        }
                        val mem = readMem()
                        if (mem != null && shouldTrim(mem, baseline)) {
                            val began = System.nanoTime()
                            var count = 0
                            var after: Mem? = mem
                            // Reclaim local files before those behind Android's SD card provider.
                            for (root in roots()) {
                                if (!active.asBoolean) return@Thread
                                if (!shouldTrim(after ?: mem, baseline)) break
                                val batch = lists.forTrim(root, SystemClock.elapsedRealtime()) ?: continue
                                count += advise(batch) ?: return@Thread
                                after = readMem()
                            }
                            baseline = after?.fileKb ?: mem.fileKb
                            trims++
                            Log.i(TAG, "trim #$trims: free ${mem.freeKb / 1024} -> ${after?.freeKb?.div(1024)} MB, file cache ${mem.fileKb / 1024} -> ${after?.fileKb?.div(1024)} MB, $count files, ${(System.nanoTime() - began) / 1_000_000} ms")
                            refresh.offer(Unit)
                        }
                    }.onFailure {
                        if (!failureLogged) Log.w(TAG, "trim failed: $it")
                        failureLogged = true
                    }
                    Thread.sleep(POLL_MS)
                }
            } finally {
                meminfo.close()
            }
        }, "page-cache-trim").apply { isDaemon = true }.start()
    }

    // java.io's directory listing hands raw entry names to JNI NewStringUTF, which aborts the
    // process on names that are not valid UTF-8; NIO decodes them with replacement instead.
    // Without FOLLOW_LINKS, symlinked directories are never descended into, like the old onEnter,
    // except that a starting directory that is itself a link has to be resolved first; a link
    // whose target has vanished yields an empty result instead of an error.
    internal fun bigFiles(root: File, active: BooleanSupplier = BooleanSupplier { true }): List<File> {
        val out = ArrayList<File>()
        val start = root.toPath()
        val real = if (Files.isSymbolicLink(start)) {
            try {
                start.toRealPath()
            } catch (_: IOException) {
                return out
            }
        } else start
        fun next() = if (active.asBoolean) FileVisitResult.CONTINUE else FileVisitResult.TERMINATE
        Files.walkFileTree(real, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult = next()

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (attrs.isRegularFile && attrs.size() >= MIN_FILE_BYTES) out.add(file.toFile())
                return next()
            }

            override fun visitFileFailed(file: Path, error: IOException): FileVisitResult = next()

            override fun postVisitDirectory(dir: Path, error: IOException?): FileVisitResult = FileVisitResult.CONTINUE
        })
        return out
    }

    // Owned by one list worker. A list reused across sessions has no active watch.
    internal class CardWatch : AutoCloseable {
        private val state = intArrayOf(-1, 0, 0)
        var scan: Scan? = null

        fun unchanged(dir: File, now: Long) = scan?.canTrustWatch(dir, now) == true && state[0] >= 0 &&
            PageCacheNative.unchanged(state, dir.absolutePath.toByteArray(), MIN_FILE_BYTES)

        fun reset(): IntArray? {
            close()
            // A cancelled worker can still hold the previous session's watch budget.
            return if (watchOwner.compareAndSet(null, this)) state else null
        }

        fun finish(found: Scan) {
            if (state[0] < 0 || found.coverage != Coverage.COMPLETE) close() else scan = found
        }

        fun expire(now: Long) {
            val last = scan ?: return
            if (!last.canTrustWatch(last.root, now)) close()
        }

        override fun close() {
            scan = null
            if (state[0] >= 0) PageCacheNative.closeWatch(state[0])
            state[0] = -1
            watchOwner.compareAndSet(this, null)
        }
    }

    private fun scan(root: File, active: BooleanSupplier, watch: IntArray?, paced: Boolean): Scan {
        val paths = ArrayList<ByteArray>()
        val status = PageCacheNative.collect(root.absolutePath.toByteArray(), MIN_FILE_BYTES, paths, active, watch, paced)
        val files = if (status == PageCacheNative.FALLBACK) bigFiles(root, active).map { it.path.toByteArray() } else paths
        val coverage = if (status == PageCacheNative.COMPLETE) Coverage.COMPLETE else Coverage.PARTIAL
        return Scan(root, SystemClock.elapsedRealtime(), files, coverage, paced)
    }
}

internal object PageCacheNative {
    const val FALLBACK = 0
    const val COMPLETE = 1
    init {
        System.loadLibrary("sdnative")
    }

    @JvmStatic external fun collect(root: ByteArray, minimum: Long, results: ArrayList<ByteArray>, active: BooleanSupplier, watch: IntArray?, paced: Boolean): Int
    @JvmStatic external fun unchanged(watch: IntArray, root: ByteArray, minimum: Long): Boolean
    @JvmStatic external fun closeWatch(fd: Int)
    @JvmStatic external fun fadviseDontNeed(path: ByteArray, minimum: Long): Int
}
