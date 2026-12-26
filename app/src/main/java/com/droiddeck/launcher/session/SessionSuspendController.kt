package com.droiddeck.launcher.session

import android.os.Process
import com.droiddeck.launcher.core.SteamSleep
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

internal class SessionSuspendController(
    private val sessionRoot: () -> Int,
    private val helperRoots: () -> List<Int>,
    private val suspendAudio: () -> Unit,
    private val resumeAudio: () -> Unit,
    private val procRoot: File = File("/proc"),
    private val signal: (Int, Int) -> Unit = Process::sendSignal,
    private val threadSignal: (Int, Int, Int) -> Unit = { pid, tid, signal -> ThreadSignals.tgkill(pid, tid, signal) },
    private val sleep: (Long) -> Unit = Thread::sleep,
    private val nowMillis: () -> Long = { System.nanoTime() / 1_000_000 },
    private val executor: ExecutorService = Executors.newSingleThreadExecutor(),
    private val zramControl: File? = null,
    private val clockControl: File? = null,
    private val mapClockControl: (File) -> Unit = {},
    private val nowNanos: () -> Long = System::nanoTime,
    private val pagedOut: (processes: Int, unacknowledged: Int, residentKb: Long, swapKb: Long, swapBeforeKb: Long, millis: Long) -> Unit =
        { _, _, _, _, _, _ -> },
    private val pagedIn: (processes: Int, swapKb: Long, swapBeforeKb: Long, availableKb: Long, millis: Long) -> Unit =
        { _, _, _, _, _ -> },
    private val spilled: (processes: Int, spilledKb: Long, residentKb: Long, millis: Long) -> Unit = { _, _, _, _ -> },
    private val restored: (processes: Int, unacknowledged: Int, residentKb: Long, millis: Long) -> Unit = { _, _, _, _ -> },
) {
    private enum class Role { SESSION_ROOT, SESSION_CHILD, HELPER_ROOT, HELPER_CHILD }

    private data class ProcessRecord(
        val pid: Int,
        val started: Long,
        val role: Role,
    )

    private data class ProcessInfo(
        val pid: Int,
        val parent: Int,
        val started: Long,
        val state: Char,
        val tracer: Int,
    )

    private data class TaskIdentity(val process: ProcessRecord, val tid: Int, val started: Long)

    @Volatile private var closing = false
    @Volatile private var cancelled = false
    private var frozen = emptyList<ProcessRecord>()
    private var frozenSince: Long? = null
    private var pagedOutTargets = emptyList<ProcessRecord>()
    private var spilledTargets = emptyList<ProcessRecord>()
    // Asked to spill and not yet released by a resume count they saw: acknowledged or not, each may park its process.
    private var spillAsked = emptyList<ProcessRecord>()
    private var counterUnpublished = false
    // Spilled targets whose positive answer was taken (and its acknowledgement removed).
    private var spillWritten = emptyList<ProcessRecord>()
    // Taken into the restore wait by this resume: alive then, so one that ends without its memory back is lost.
    private var adopted = emptyList<ProcessRecord>()
    // Released by this attempt on a late answer of 0 or a cancellation: not lost if they end afterwards.
    private var answeredLate = emptyList<ProcessRecord>()
    // The resume count each target's latest spill was asked under.
    private val spillCount = HashMap<ProcessRecord, Long>()
    // Guests a resume or rollback attempt found alive and not yet settled: a later attempt still counts one that
    // ended without its memory back, even when the earlier attempt never reached its loss check.
    private var lossWatch = emptyList<ProcessRecord>()

    // A spilled process ended without its memory back since the last suspend began: retrying cannot bring it
    // back, so no later resume of this suspension reports success.
    @Volatile var guestLost = false
        private set

    // Spilled processes still reading back, which a later resume waits for again.
    @Volatile var restoreOutstanding = false
        private set

    // A failed freeze that could not return every process to running: only a resume releases them.
    @Volatile var rollbackPending = false
        private set

    fun freeze(
        pageOut: Boolean = false, spill: Boolean = false, resumeAudioOnFailure: Boolean = true,
        completion: (Boolean) -> Unit,
    ) {
        cancelled = false
        submit({
            guestLost = false
            lossWatch = emptyList()
            // Held web helpers stay held: they stand still already, and their memory is what the app in front now
            // needs. Only a move to storage of the whole session has to ask them itself.
            if (spill || !steamHeld()) zramControl?.let { SteamSleep.wake(STEAM_WAKE_MS) }
            val records = frozen.associateByTo(LinkedHashMap()) { it.pid to it.started }
            var complete = false
            var interrupted = false
            try {
                val root = records.values.firstOrNull { it.role == Role.SESSION_ROOT }
                    ?: readProcess(sessionRoot())?.takeIf { it.pid > 1 }?.let {
                        ProcessRecord(it.pid, it.started, Role.SESSION_ROOT)
                    } ?: throw IOException("Session root is unavailable")
                records[root.pid to root.started] = root
                runAudio(suspendAudio)
                val helpers = helperRoots().filter { it > 1 && it != root.pid }.distinct()
                for (helper in helpers) {
                    if (records.values.any { it.pid == helper && it.role == Role.HELPER_ROOT }) continue
                    readProcess(helper)?.let {
                        records[it.pid to it.started] = ProcessRecord(it.pid, it.started, Role.HELPER_ROOT)
                    }
                }
                if (pageOut) pageOut(records, root.pid, helpers, spill)
                val deadline = nowMillis() + FREEZE_TIMEOUT_MS
                var previous: Map<TaskIdentity, Long>? = null
                for (pass in 0 until FREEZE_MAX_PASSES) {
                    if (closing || cancelled || nowMillis() >= deadline) break
                    try {
                        if (readProcess(root.pid)?.started != root.started) break
                        addSnapshot(records, root.pid, helpers)
                        if (readProcess(root.pid)?.started != root.started) break
                        stop(records.values.toList())
                        sleep(if (pass == 0) 70L else 35L)
                        if (closing || cancelled || nowMillis() >= deadline) break
                        val current = stoppedSnapshot(records.values.toList(), root)
                        if (current != null && current == previous) {
                            complete = true
                            break
                        }
                        previous = current
                    } catch (_: IOException) {
                        previous = null
                        sleep(35L)
                    }
                }
            } catch (_: InterruptedException) {
                interrupted = true
                Thread.interrupted()
            } catch (_: Exception) {
            } finally {
                frozen = records.values.toList()
                if (complete && frozenSince == null) frozenSince = nowNanos()
                if (!complete) {
                    // A spilled process is back only once its helper has read it back: until then a resume retries.
                    adopted = emptyList()
                    answeredLate = emptyList()
                    val running = watchLosses()
                    if (restoreSafely(frozen) && awaitRestored(running)) frozen = emptyList()
                    if (resumeAudioOnFailure) runAudio(resumeAudio)
                }
                rollbackPending = !complete && frozen.isNotEmpty()
                if (interrupted) Thread.currentThread().interrupt()
            }
            completion(complete)
            if (!complete && frozen.isEmpty() && !interrupted && resumeAudioOnFailure) readBack()
        }, { completion(false) })
    }

    fun cancelFreeze() {
        cancelled = true
    }

    fun resume(readBack: Boolean = true, resumeAudioOnWake: Boolean = true, completion: (Boolean) -> Unit) {
        submit({
            val records = frozen
            val advancedTo = advanceClock()
            adopted = emptyList()
            answeredLate = emptyList()
            val running = watchLosses()
            if (resumeAudioOnWake) runAudio(resumeAudio)
            val resumed = restoreSafely(records)
            if (resumed) {
                frozen = emptyList()
                rollbackPending = false
            }
            // nothing was continued: the guest clock owes the time from here to the next attempt
            if (!resumed && counterUnpublished && advancedTo != null) frozenSince = advancedTo
            // a spilled process runs again only once its helper has read its memory back
            val restoredAll = resumed && awaitRestored(running)
            restoreOutstanding = frozen.isNotEmpty() || spilledTargets.isNotEmpty()
            completion(restoredAll && !guestLost)
            if (resumed && readBack) readBack(waitForRestore = false)
        }, { completion(false) })
    }

    fun closeAndResume(completion: () -> Unit) {
        closing = true
        submit({
            advanceClock()
            val running = startedAlive()
            if (restoreSafely(frozen)) frozen = emptyList()
            // the teardown asks the guests to exit, which a process still reading back cannot answer
            if (frozen.isEmpty()) awaitRestored(running, whileClosing = true)
            completion()
            executor.shutdown()
        }, completion)
    }

    private fun submit(task: () -> Unit, rejected: () -> Unit) {
        try {
            executor.execute(task)
        } catch (_: RejectedExecutionException) {
            rejected()
        }
    }

    // Returns the moment the guest clock now accounts for, or null when no frozen interval was open.
    private fun advanceClock(): Long? {
        val since = frozenSince ?: return null
        frozenSince = null
        val now = nowNanos()
        val control = clockControl?.takeIf { it.isFile && it.length() >= Long.SIZE_BYTES } ?: return now
        try {
            mapClockControl(control)
            RandomAccessFile(control, "rw").use { file ->
                val bytes = ByteArray(Long.SIZE_BYTES)
                file.readFully(bytes)
                val shift = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).long.coerceAtLeast(0L) +
                    (now - since).coerceAtLeast(0L)
                file.seek(0L)
                file.write(ByteBuffer.allocate(Long.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN).putLong(shift).array())
            }
        } catch (_: IOException) {
        }
        return now
    }

    private fun runAudio(action: () -> Unit) {
        try {
            action()
        } catch (_: Exception) {
        }
    }

    private fun addSnapshot(
        records: MutableMap<Pair<Int, Long>, ProcessRecord>,
        root: Int,
        helpers: List<Int>,
    ) {
        val processes = readProcesses()
        val byPid = processes.associateBy { it.pid }
        val rootRecord = records.values.first { it.role == Role.SESSION_ROOT }
        if (byPid[root]?.started != rootRecord.started) throw IOException("Session root exited or changed")
        val liveHelpers = helpers.filter { pid ->
            records.values.any { it.pid == pid && it.role == Role.HELPER_ROOT && it.started == byPid[pid]?.started }
        }
        for (process in descendants(root, processes, byPid) + processes.filter { it.tracer == root }) {
            records.putIfAbsent(process.pid to process.started, ProcessRecord(process.pid, process.started, Role.SESSION_CHILD))
        }
        for (helper in liveHelpers) {
            for (process in descendants(helper, processes, byPid)) {
                records.putIfAbsent(process.pid to process.started, ProcessRecord(process.pid, process.started, Role.HELPER_CHILD))
            }
        }
        byPid[root]?.let { records[it.pid to it.started] = ProcessRecord(it.pid, it.started, Role.SESSION_ROOT) }
        for (helper in liveHelpers) {
            byPid[helper]?.let { records[it.pid to it.started] = ProcessRecord(it.pid, it.started, Role.HELPER_ROOT) }
        }
    }

    private fun descendants(root: Int, processes: List<ProcessInfo>, byPid: Map<Int, ProcessInfo>): List<ProcessInfo> {
        if (root !in byPid) return emptyList()
        val children = HashMap<Int, MutableList<ProcessInfo>>()
        for (process in processes) children.getOrPut(process.parent) { ArrayList() }.add(process)
        val excluded = Process.myPid()
        val found = ArrayList<ProcessInfo>()
        val seen = HashSet<Int>()
        val queue = ArrayDeque<Int>().apply { add(root) }
        while (queue.isNotEmpty()) {
            val parent = queue.removeFirst()
            for (child in children[parent].orEmpty()) {
                if (child.pid <= 1 || child.pid == excluded || !seen.add(child.pid)) continue
                found.add(child)
                queue.add(child.pid)
            }
        }
        return found
    }

    private fun readProcesses(): List<ProcessInfo> =
        (procRoot.listFiles() ?: throw IOException("Cannot enumerate processes")).mapNotNull { entry ->
            val pid = entry.name.toIntOrNull() ?: return@mapNotNull null
            try { readProcess(pid) } catch (_: IOException) { null }
        }

    private fun readProcess(pid: Int): ProcessInfo? {
        val base = File(procRoot, pid.toString())
        try {
            val fields = readStat(File(base, "stat"))
            val tracer = File(base, "status").useLines { lines ->
                lines.firstOrNull { it.startsWith("TracerPid:") }?.substringAfter(':')?.trim()?.toIntOrNull() ?: 0
            }
            return ProcessInfo(pid, fields[1].toInt(), fields[19].toLong(), fields[0].first(), tracer)
        } catch (error: IOException) {
            if (procRoot.list()?.contains(pid.toString()) == false) return null
            throw error
        }
    }

    private fun readStat(file: File): List<String> {
        val stat = file.readText()
        val close = stat.lastIndexOf(')')
        if (close < 0 || close + 2 >= stat.length) throw IOException("Invalid process stat: $file")
        val fields = stat.substring(close + 2).trim().split(Regex("\\s+"))
        if (fields.size < 20) throw IOException("Incomplete process stat: $file")
        return fields
    }

    private fun stoppedSnapshot(records: List<ProcessRecord>, root: ProcessRecord): Map<TaskIdentity, Long>? {
        val tasks = LinkedHashMap<TaskIdentity, Long>()
        var stopped = true
        for (record in records) {
            val current = readProcess(record.pid)
            if (current == null || current.started != record.started) {
                if (record == root) throw IOException("Session root exited or changed")
                continue
            }
            val entries = File(procRoot, "${record.pid}/task").listFiles()
                ?: throw IOException("Cannot enumerate threads: ${record.pid}")
            if (entries.none { it.name.toIntOrNull() != null }) throw IOException("Empty thread inventory: ${record.pid}")
            var liveRoot = false
            for (entry in entries) {
                val tid = entry.name.toIntOrNull() ?: continue
                val fields = readStat(File(entry, "stat"))
                val state = fields[0].first()
                if (state != 'Z' && state != 'X') liveRoot = true
                if (state != 'T' && state != 't' && state != 'Z' && state != 'X') stopped = false
                tasks[TaskIdentity(record, tid, fields[19].toLong())] = fields[11].toLong() + fields[12].toLong()
            }
            if (record == root && !liveRoot) throw IOException("Session root has no live threads")
            if (readProcess(record.pid)?.started != record.started) throw IOException("Process changed during inspection")
        }
        return tasks.takeIf { stopped && it.isNotEmpty() }
    }

    private fun pageOut(records: MutableMap<Pair<Int, Long>, ProcessRecord>, root: Int, helpers: List<Int>, spill: Boolean) {
        val control = zramControl?.takeIf { it.isFile } ?: return
        val hold = holdFile(control)
        try {
            // A spill names the resume count it was asked under: any later count releases the helper, however
            // late it starts reading.
            hold.writeText(if (spill) "$SPILL_REQUEST ${resumeCount(control)}" else PAGE_OUT_REQUEST)
            sleep(PAGE_OUT_POLL_MS)
            if (spill) spill(control, records, root, helpers) else pageOut(control, records, root, helpers)
        } catch (_: IOException) {
        } finally {
            endRequest(control)
        }
    }

    private fun endRequest(control: File) {
        val hold = holdFile(control)
        if (write(control, NO_REQUEST)) hold.delete() else write(hold, NO_REQUEST)
    }

    private fun endScopedRequests(requests: List<File>) = requests.forEach {
        write(it, "")
        it.delete()
    }

    private fun write(file: File, request: String) = try {
        file.writeText(request)
        true
    } catch (_: IOException) {
        false
    }

    private fun holdFile(control: File) = File(control.parentFile, "${control.name}.hold")

    private fun ackFile(control: File, kind: String, record: ProcessRecord) =
        File(control.parentFile, "${control.name}.$kind.${record.pid}")

    // A spill helper shares its owner's mappings but is not a guest: it is never asked to spill or tracked.
    private fun preloaded(records: Collection<ProcessRecord>) = records.filter { record ->
        try {
            !isSpillHelper(record) &&
                File(procRoot, "${record.pid}/maps").useLines { lines -> lines.any { it.endsWith("/libddsession.so") } }
        } catch (_: IOException) {
            false
        }
    }

    private fun steamHeld() = zramControl != null && SteamSleep.holds()

    // By its tracer: the session may know the process by another pid.
    private fun isHeldSteam(record: ProcessRecord): Boolean {
        val tracer = try { readProcess(record.pid)?.tracer ?: 0 } catch (_: IOException) { 0 }
        return tracer > 0 && isSpillHelper(tracer) && steamHeld()
    }

    private fun isSpillHelper(record: ProcessRecord) = isSpillHelper(record.pid)

    private fun isSpillHelper(pid: Int) = try {
        File(procRoot, "$pid/comm").readText().trim() == SPILL_HELPER_NAME
    } catch (_: IOException) {
        false
    }

    private fun readAck(ack: File): Long? = try {
        ack.readText().trim().toLongOrNull()
    } catch (_: IOException) {
        null
    }

    // A restore marker names the resume count its spill was asked under, so one from an earlier spill that lands
    // late does not complete this one.
    private fun restoredMarker(control: File, record: ProcessRecord): Boolean {
        val marker = readAck(ackFile(control, "restored", record)) ?: return false
        return spillCount[record]?.let { it == marker } ?: true
    }

    // Each process parks its threads, writes its private memory to an unlinked file and stays parked until
    // the resume counter changes; its acknowledgement is the kB it wrote, 0 when it paged out to zram instead.
    private fun spill(control: File, records: MutableMap<Pair<Int, Long>, ProcessRecord>, root: Int, helpers: List<Int>) {
        addSnapshot(records, root, helpers)
        // A restore that finished after the last resume stopped waiting is counted before its marker goes; one
        // still reading is not asked to spill again.
        val (done, still) = spilledTargets.partition { settled(control, it) }
        release(control, done)
        spilledTargets = still
        val targets = preloaded(records.values).filterNot { it in spilledTargets }
        if (targets.isEmpty()) return
        targets.forEach { ackFile(control, "ack", it).delete(); ackFile(control, "restored", it).delete() }
        val askedUnder = resumeCount(control)
        targets.forEach { spillCount[it] = askedUnder }
        val start = nowMillis()
        spillAsked = (spillAsked + targets).distinct()
        for (record in targets) send(record, SIGURG)
        val waiting = targets.toMutableList()
        while (!closing && !cancelled && nowMillis() - start < SPILL_TIMEOUT_MS) {
            val started = nowMillis() - start >= PAGE_OUT_START_MS
            waiting.removeAll { val ack = ackFile(control, "ack", it); readAck(ack) != null || (started && !ack.exists()) || isGone(it) }
            if (waiting.isEmpty()) break
            sleep(PAGE_OUT_POLL_MS)
        }
        var total = 0L
        val acks = targets.associateWith { readAck(ackFile(control, "ack", it)) }
        val written = targets.filter { record ->
            val kb = acks[record]?.coerceAtLeast(0L) ?: 0L
            total += kb
            kb > 0L
        }
        // A process that answered 0 paged out to zram instead and has no spill to release. One whose handler
        // started (its acknowledgement is there, still empty) may still be writing: it is waited for like a
        // spilled one, its acknowledgement kept. One with no acknowledgement may have no handler, or one that has
        // not got that far: it is not waited for, but stays asked, so a resume count that cannot be written still
        // fails (a late spill waits for any count other than the one it was asked with).
        val unanswered = targets.filter { acks[it] == null && ackFile(control, "ack", it).exists() && !isGone(it) }
        spillAsked = spillAsked.filterNot { acks[it] == 0L || acks[it] == SPILL_CANCELLED }
        spilledTargets = (spilledTargets + written + unanswered).distinct()
        spillWritten = (spillWritten + written).distinct()
        pagedOutTargets = (pagedOutTargets + targets.filter { acks[it] == 0L }).distinct()
        // Only answers are cleared: a start acknowledgement written after the read above stays for adoption.
        targets.filter { acks[it] != null }.forEach { ackFile(control, "ack", it).delete() }
        spilled(written.size, total, memoryKb(targets).first, nowMillis() - start)
    }

    // Its memory is back, it paged out to zram after all (an answer of 0 that came late), a resume cancelled
    // it before it wrote anything, or it is gone.
    private fun settled(control: File, record: ProcessRecord): Boolean {
        val ack = readAck(ackFile(control, "ack", record))
        return restoredMarker(control, record) || ack == 0L || ack == SPILL_CANCELLED ||
            ended(record)
    }

    // Gone, or every thread has exited and only an unreaped zombie is left.
    private fun ended(record: ProcessRecord): Boolean {
        if (isGone(record)) return true
        val tasks = File(procRoot, "${record.pid}/task").listFiles()?.filter { it.name.toIntOrNull() != null } ?: return false
        return tasks.all { entry ->
            try { readStat(File(entry, "stat"))[0].first().let { it == 'Z' || it == 'X' } } catch (_: IOException) { false }
        }
    }

    // Settled targets stop being tracked; one that fell back to zram late is read back like any paged-out one.
    private fun release(control: File, settledTargets: List<ProcessRecord>) {
        val lateZram = settledTargets.filter { readAck(ackFile(control, "ack", it)) == 0L && !isGone(it) }
        pagedOutTargets = (pagedOutTargets + lateZram).distinct()
        spillAsked = spillAsked.filterNot { it in settledTargets }
        spillWritten = spillWritten.filterNot { it in settledTargets }
        settledTargets.forEach {
            ackFile(control, "restored", it).delete()
            ackFile(control, "ack", it).delete()
        }
    }

    private fun resumeFile(control: File) = File(control.parentFile, "${control.name}.resume")

    private fun resumeCount(control: File): Long = try {
        resumeFile(control).takeIf { it.isFile }?.readText()?.trim()?.toLongOrNull() ?: 0L
    } catch (_: IOException) {
        0L
    }

    // False when a process asked to spill may not have seen the new count: it would stay stopped. The count is
    // put in place whole, so a failed write leaves the one before.
    private fun bumpResume(): Boolean {
        val control = zramControl?.takeIf { it.isFile } ?: return spillAsked.isEmpty()
        // Nobody waits for the count but Steam's held web helpers, which the game coming back must not wake.
        if (spillAsked.isEmpty() && steamHeld()) return true
        // A late answer of 0 or a cancellation already let its process go: it needs no count.
        val answered = spillAsked.filter {
            val ack = readAck(ackFile(control, "ack", it))
            ack == 0L || ack == SPILL_CANCELLED
        }
        if (answered.isNotEmpty()) {
            answeredLate = (answeredLate + answered).distinct()
            lossWatch = lossWatch.filterNot { it in answered }
            spilledTargets = spilledTargets.filterNot { it in answered }
            release(control, answered)
        }
        // A guest that is gone has no handler left to wait for the count; a loss it was watched for stays counted.
        val gone = spillAsked.filter { ended(it) }
        if (gone.isNotEmpty()) spillAsked = spillAsked.filterNot { it in gone }
        val counter = resumeFile(control)
        val ok = try {
            // An unreadable counter is no counter: writing 1 over a count the helpers wait on could stay put.
            val current = resumeFile(control).takeIf { it.isFile }?.let { it.readText().trim().toLongOrNull() ?: throw IOException("unreadable resume count") } ?: 0L
            val next = current + 1
            val fresh = File(counter.parentFile, "${counter.name}.new")
            fresh.writeText(next.toString())
            java.nio.file.Files.move(fresh.toPath(), counter.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE)
            resumeCount(control) == next
        } catch (_: IOException) {
            false
        }
        if (ok) spillAsked = emptyList()
        return ok || spillAsked.isEmpty()
    }

    // True when every spilled process has its memory back (or was gone already). Ones still reading stay
    // tracked, so a later resume waits for them again. One of [running] that ends without its memory back fails
    // this resume.
    private fun awaitRestored(running: Collection<ProcessRecord> = emptyList(), whileClosing: Boolean = false): Boolean {
        val control = zramControl ?: return true
        val targets = spilledTargets
        val start = nowMillis()
        val waiting = targets.toMutableList()
        val untraced = HashMap<ProcessRecord, Long>()
        val releasedWithoutMarker = HashSet<ProcessRecord>()
        try {
            while (targets.isNotEmpty() && (whileClosing || !closing) && nowMillis() - start < RESTORE_TIMEOUT_MS) {
                waiting.removeAll {
                    settled(control, it) || detached(control, it, untraced).also { done -> if (done) releasedWithoutMarker += it }
                }
                if (waiting.isEmpty()) break
                sleep(PAGE_OUT_POLL_MS)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        val lost = (running + adopted).distinct().filterNot { it in answeredLate || it in releasedWithoutMarker }.filter { record ->
            val ack = readAck(ackFile(control, "ack", record))
            ended(record) && !restoredMarker(control, record) && ack != 0L && ack != SPILL_CANCELLED
        }
        // A watched guest stays watched until it has a result: its memory back, an answer of 0 or a
        // cancellation, or a loss.
        val finished = lost + targets.filterNot { it in waiting } + answeredLate + releasedWithoutMarker
        lossWatch = lossWatch.filterNot { record ->
            val ack = readAck(ackFile(control, "ack", record))
            record in finished || ack == 0L || ack == SPILL_CANCELLED || restoredMarker(control, record)
        }
        adopted = emptyList()
        answeredLate = emptyList()
        if (lost.isNotEmpty()) guestLost = true
        if (targets.isNotEmpty()) {
            release(control, targets.filterNot { it in waiting })
            spilledTargets = waiting.toList()
            restored(targets.size, waiting.size, memoryKb(targets).first, nowMillis() - start)
        }
        return waiting.isEmpty() && lost.isEmpty()
    }

    // A process that wrote its spill is traced by its helper until the read-back ends; one that stays untraced
    // and alive for a while has its memory back even if the helper could not write its marker (a helper that
    // dies first has its owner killed).
    private fun detached(control: File, record: ProcessRecord, untraced: MutableMap<ProcessRecord, Long>): Boolean {
        if (record !in spillWritten && (readAck(ackFile(control, "ack", record)) ?: 0L) <= 0L) return false
        // The helper detaches thread by thread, so every live thread must be out of its trace.
        val current = try { readProcess(record.pid) } catch (_: IOException) { null }
        if (current == null || current.started != record.started || ended(record) || anyThreadTraced(record)) {
            untraced.remove(record)
            return false
        }
        return nowMillis() - untraced.getOrPut(record) { nowMillis() } >= MARKER_GRACE_MS
    }

    private fun anyThreadTraced(record: ProcessRecord): Boolean {
        val tasks = File(procRoot, "${record.pid}/task").listFiles() ?: return true
        return tasks.any { entry ->
            entry.name.toIntOrNull() != null && try {
                File(entry, "status").useLines { lines ->
                    lines.firstOrNull { it.startsWith("TracerPid:") }?.substringAfter(':')?.trim()?.toIntOrNull() != 0
                }
            } catch (_: IOException) {
                File(entry, "stat").exists()
            }
        }
    }

    // Asked, started or written spills of processes alive now: one that ends without its memory back (or a 0 or
    // cancelled answer) is lost.
    private fun watchLosses(): List<ProcessRecord> {
        lossWatch = (lossWatch + startedAlive()).distinct()
        return lossWatch
    }

    private fun startedAlive(): List<ProcessRecord> {
        val control = zramControl ?: return emptyList()
        return (spilledTargets + spillAsked).distinct().filter {
            val ack = readAck(ackFile(control, "ack", it))
            ack != 0L && ack != SPILL_CANCELLED && !ended(it)
        }
    }

    private fun pageOut(control: File, records: MutableMap<Pair<Int, Long>, ProcessRecord>, root: Int, helpers: List<Int>) {
        addSnapshot(records, root, helpers)
        val targets = preloaded(records.values).filterNot(::isHeldSteam)
        if (targets.isEmpty()) return
        pagedOutTargets = (pagedOutTargets + targets).distinct()
        val acks = targets.associateWith { File(control.parentFile, "${control.name}.ack.${it.pid}") }
        acks.values.forEach { it.delete() }
        val start = nowMillis()
        val before = memoryKb(targets)
        for (record in targets) send(record, SIGURG)
        val waiting = targets.toMutableList()
        while (!closing && !cancelled && nowMillis() - start < PAGE_OUT_TIMEOUT_MS) {
            val started = nowMillis() - start >= PAGE_OUT_START_MS
            waiting.removeAll { val ack = acks.getValue(it); pagedOut(ack) || (started && !ack.exists()) || isGone(it) }
            if (waiting.isEmpty()) break
            sleep(PAGE_OUT_POLL_MS)
        }
        val unacknowledged = targets.count { !pagedOut(acks.getValue(it)) && !isGone(it) }
        acks.values.forEach { it.delete() }
        val after = memoryKb(targets)
        pagedOut(targets.size, unacknowledged, after.first, after.second, before.second, nowMillis() - start)
    }

    private fun pagedOut(ack: File): Boolean = try {
        ack.readText().trim() == PAGE_OUT_ACK
    } catch (_: IOException) {
        false
    }

    private fun readBack(waitForRestore: Boolean = true) {
        if (waitForRestore) awaitRestored()
        val targets = pagedOutTargets.filterNot { isGone(it) }
        pagedOutTargets = emptyList()
        val control = zramControl?.takeIf { it.isFile } ?: return
        if (targets.isEmpty() || closing) return
        val swapKb = targets.associateWith { memoryKb(listOf(it)).second }
        val before = swapKb.values.sum()
        val (total, available) = meminfoKb()
        val chosen = readBackTargets(swapKb, total, available)
        if (chosen.isEmpty()) {
            pagedIn(0, before, before, available, 0)
            return
        }
        val hold = holdFile(control)
        val requests = chosen.map { File(control.parentFile, "${hold.name}.${it.pid}") }
        try {
            hold.writeText(NO_REQUEST)
            requests.forEach { it.writeText("$READ_BACK_REQUEST ${total / READ_BACK_FREE_SHARE}") }
        } catch (_: IOException) {
            endScopedRequests(requests)
            endRequest(control)
            return
        }
        val start = nowMillis()
        try {
            // The largest one, the game, gets the free memory first, for at most half of the time.
            for ((index, group) in listOf(chosen.take(1), chosen.drop(1)).withIndex()) {
                val end = start + READ_BACK_TIMEOUT_MS * (index + 1) / 2
                for (record in group) send(record, SIGURG)
                var swap = memoryKb(group).second
                var unchanged = 0
                while (group.isNotEmpty() && !closing && nowMillis() < end) {
                    sleep(READ_BACK_POLL_MS)
                    val current = memoryKb(group).second
                    unchanged = if (current == swap) unchanged + 1 else 0
                    swap = current
                    if (swap == 0L || unchanged >= READ_BACK_STABLE_POLLS) break
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            endScopedRequests(requests)
            endRequest(control)
        }
        pagedIn(chosen.size, memoryKb(targets).second, before, available, nowMillis() - start)
    }

    private fun readBackTargets(swapKb: Map<ProcessRecord, Long>, totalKb: Long, availableKb: Long): List<ProcessRecord> {
        var budget = minOf(
            availableKb / READ_BACK_AVAILABLE_FACTOR,
            availableKb - maxOf(READ_BACK_HEADROOM_KB, totalKb / READ_BACK_TOTAL_SHARE),
        )
        val chosen = ArrayList<ProcessRecord>()
        for ((record, swap) in swapKb.entries.sortedByDescending { it.value }) {
            if (swap > budget) continue
            chosen += record
            budget -= swap
        }
        return chosen
    }

    private fun meminfoKb(): Pair<Long, Long> = try {
        val values = HashMap<String, Long>()
        File(procRoot, "meminfo").forEachLine { line ->
            val name = line.substringBefore(':')
            if (name == "MemTotal" || name == "MemAvailable") {
                line.substringAfter(':').trim().substringBefore(' ').toLongOrNull()?.let { values[name] = it }
            }
        }
        (values["MemTotal"] ?: 0L) to (values["MemAvailable"] ?: 0L)
    } catch (_: IOException) {
        0L to 0L
    }

    private fun isGone(record: ProcessRecord): Boolean =
        try { readProcess(record.pid)?.started != record.started } catch (_: Exception) { false }

    private fun memoryKb(records: List<ProcessRecord>): Pair<Long, Long> {
        var resident = 0L
        var swap = 0L
        for (record in records) {
            try {
                File(procRoot, "${record.pid}/status").useLines { lines ->
                    for (line in lines) {
                        val kb = line.substringAfter(':').trim().substringBefore(' ').toLongOrNull() ?: continue
                        if (line.startsWith("VmRSS:")) resident += kb else if (line.startsWith("VmSwap:")) swap += kb
                    }
                }
            } catch (_: IOException) {
            }
        }
        return resident to swap
    }

    private fun stop(records: List<ProcessRecord>) {
        for (record in records.filter { it.role == Role.SESSION_ROOT }) send(record, SIGSTOP)
        for (record in records.filter { it.role == Role.HELPER_ROOT }) send(record, SIGSTOP)
        for (record in records.filter { it.role == Role.SESSION_CHILD || it.role == Role.HELPER_CHILD }) {
            stopThreads(record)
        }
    }

    private fun stopThreads(record: ProcessRecord) {
        val current = try { readProcess(record.pid) } catch (_: Exception) { return }
        if (current == null || current.started != record.started) return
        // A spill helper's tracing stop ends when it detaches after reading back: the pending SIGSTOP holds then.
        val helperHeld = record in spilledTargets
        for (entry in File(procRoot, "${record.pid}/task").listFiles().orEmpty()) {
            val tid = entry.name.toIntOrNull() ?: continue
            val state = try { readStat(File(entry, "stat"))[0].first() } catch (_: IOException) { continue }
            if (state == 'T' || (state == 't' && !helperHeld) || state == 'Z' || state == 'X') continue
            try {
                threadSignal(record.pid, tid, SIGSTOP)
            } catch (_: Throwable) {
            }
        }
    }

    private fun restore(records: List<ProcessRecord>): Boolean {
        val ordered = records.sortedBy {
            when (it.role) {
                Role.SESSION_ROOT -> 0
                Role.HELPER_ROOT -> 1
                Role.SESSION_CHILD -> 2
                Role.HELPER_CHILD -> 3
            }
        }
        val asked = spillAsked
        counterUnpublished = !bumpResume()
        if (counterUnpublished) return false
        adoptStartedSpills(asked)
        for (record in ordered) send(record, SIGCONT)
        val waiting = ordered.toMutableList()
        repeat(RESTORE_CHECKS) { check ->
            sleep(25L)
            waiting.removeAll { isRunningOrGone(it) }
            if (waiting.isEmpty()) return true
            if (check % 8 == 7) for (record in waiting) send(record, SIGCONT)
        }
        return false
    }

    // A handler that started after the spill wait ended parks its process until it has read back, like one
    // that answered in time.
    private fun adoptStartedSpills(asked: List<ProcessRecord>) {
        val control = zramControl ?: return
        val started = asked.filter { it !in spilledTargets && ackFile(control, "ack", it).exists() && !ended(it) }
        if (started.isNotEmpty()) spilledTargets = spilledTargets + started
        adopted = started
    }

    private fun restoreSafely(records: List<ProcessRecord>): Boolean = try {
        restore(records)
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        false
    } catch (_: Exception) {
        false
    }

    private fun send(record: ProcessRecord, signal: Int) {
        val current = try { readProcess(record.pid) } catch (_: Exception) { return }
        if (current == null || current.started != record.started) return
        try {
            this.signal(record.pid, signal)
        } catch (_: Throwable) {
        }
    }

    // A spilled process's threads stay in a tracing stop until its helper has read its memory back.
    private fun isRunningOrGone(record: ProcessRecord): Boolean {
        val current = try { readProcess(record.pid) } catch (_: Exception) { return false }
        if (current == null || current.started != record.started) return true
        val spilled = record in spilledTargets || isHeldSteam(record)
        if (current.state == 'T' || (current.state == 't' && !spilled)) return false
        return File(procRoot, "${record.pid}/task").listFiles().orEmpty().none { entry ->
            entry.name.toIntOrNull() != null &&
                try { readStat(File(entry, "stat"))[0].first() == 'T' } catch (_: IOException) { false }
        }
    }

    private companion object {
        const val SIGSTOP = 19
        const val SIGCONT = 18
        const val SIGURG = 23
        const val PAGE_OUT_ACK = "1"
        const val PAGE_OUT_REQUEST = "1"
        const val READ_BACK_REQUEST = "0"
        const val NO_REQUEST = "2 0"
        const val SPILL_REQUEST = "4"
        const val SPILL_CANCELLED = -2L
        const val SPILL_HELPER_NAME = "zr-spill"
        private const val STEAM_WAKE_MS = 3_000L
        const val SPILL_TIMEOUT_MS = 30_000L
        const val RESTORE_TIMEOUT_MS = 30_000L
        const val MARKER_GRACE_MS = 1_000L
        const val PAGE_OUT_POLL_MS = 100L
        const val PAGE_OUT_START_MS = 2_000L
        const val PAGE_OUT_TIMEOUT_MS = 12_000L
        const val READ_BACK_POLL_MS = 100L
        const val READ_BACK_STABLE_POLLS = 5
        const val READ_BACK_TIMEOUT_MS = 5_000L
        const val READ_BACK_HEADROOM_KB = 1_048_576L
        const val READ_BACK_AVAILABLE_FACTOR = 2L
        const val READ_BACK_TOTAL_SHARE = 10L
        const val READ_BACK_FREE_SHARE = 8L
        const val RESTORE_CHECKS = 80
        const val FREEZE_TIMEOUT_MS = 8_000L
        const val FREEZE_MAX_PASSES = 256
    }
}
