package com.droiddeck.launcher.runtime

import android.app.ActivityManager
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Process
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.util.Log
import org.json.JSONObject
import java.io.DataInputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A guest program run as the main process of its own Android process.
 *
 * Android counts the processes in an app process's cgroup against its child-process limit, but not
 * the app processes themselves. The worker execs the program in place; its binder fd stays open
 * across the exec, so the system keeps the process as a live service process. The program's own
 * children are still counted. See docs/phantom-processes.md.
 */
open class GuestWorker : Service() {
    private val binder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == QUIT && Binder.getCallingUid() == Process.myUid()) {
                Process.killProcess(Process.myPid())
                return true
            }
            if (code == PLACED && Binder.getCallingUid() == Process.myUid()) {
                reply?.writeInt(if (awaitPlacement()) 1 else 0)
                return true
            }
            if (code != RUN) return super.onTransact(code, data, reply, flags)
            val argv = data.createStringArray() ?: return false
            val env = data.createStringArray() ?: return false
            val fds = List(data.readInt()) { data.readFileDescriptor() }
            val targets = data.createIntArray() ?: IntArray(fds.size) { it }
            val fillBinderFd = data.readInt() != 0
            val go = data.readFileDescriptor()
            val (nice, affinity) = readRunScheduling(data)
            val pid = Process.myPid()
            reply?.writeInt(pid)
            // Optional fixed-size receipt, on the exact local, non-exported worker's Binder.
            // Nothing in the guest socket request populates these fields.
            if (reply != null &&
                Binder.getCallingUid() == Process.myUid() &&
                data.dataAvail() == Int.SIZE_BYTES && data.readInt() == FrameAcquireWorkerProbe.RECEIPT_TAG) {
                reply.writeInt(pid)
                reply.writeLong(FrameAcquireWorkerProbe.selfStartTicks(pid))
            }
            Handler(Looper.getMainLooper()).post {
                // The app writes a byte once it has the reply and has taken the launch on: an exec
                // before then would end this process with the reply undelivered, and with none (the
                // app gave up and starts the program another way) the program must not run here.
                var why = ""
                // poll() with a timeout counts as network I/O to StrictMode on the main thread
                android.os.StrictMode.setThreadPolicy(android.os.StrictMode.ThreadPolicy.LAX)
                val committed = runCatching {
                    fun byte(timeout: Int): Int {
                        val poll = StructPollfd().apply { fd = go.fileDescriptor; events = OsConstants.POLLIN.toShort() }
                        val ready = Os.poll(arrayOf(poll), timeout)
                        return (if (ready > 0) Os.read(go.fileDescriptor, ByteArray(1), 0, 1) else -1)
                            .also { why = "poll $ready revents ${poll.revents} read $it" }
                    }
                    // The commit, an answer, and the app's word that it has the answer: the app may
                    // have stopped waiting for it (and started the program another way) meanwhile.
                    // That last word comes, or the app closes its end (a byte or EOF): no timeout,
                    // which could drop a launch the app has already reported as started.
                    byte(GO_TIMEOUT_MS) == 1 && Os.write(go.fileDescriptor, byteArrayOf(1), 0, 1) == 1 && byte(-1) == 1
                }.getOrElse { why = it.toString(); false }
                go.close()
                if (committed) exec(argv, env, fds, targets, fillBinderFd, nice, affinity)
                else {
                    Log.w(TAG, "launch not committed ($why): not running ${argv.firstOrNull()}")
                    Process.killProcess(Process.myPid())
                }
            }
            return true
        }
    }

    override fun onBind(intent: Intent): IBinder {
        runCatching { com.droiddeck.launcher.session.ThreadSignals.prepare() }
        return binder
    }

    private fun exec(argv: Array<String>, env: Array<String>, fds: List<ParcelFileDescriptor?>, targets: IntArray, fillBinderFd: Boolean,
                     nice: Int, affinity: ByteArray?) {
        try {
            val top = targets.maxOrNull() ?: 2
            val (binderTop, binderFd, liveBinderFds) = keepBinderOpen(maxOf(BINDER_FDS, top + 1))
            // Out of the way first, so that placing one fd cannot overwrite another not yet placed.
            val above = maxOf(MOVED_FDS, top + 1, binderTop + 1)
            val moved = fds.map { pfd -> pfd?.let { Os.fcntlInt(it.fileDescriptor, OsConstants.F_DUPFD, above) } }
            // A guest handoff's shell places every fd (PLACE_FDS): between the dup2 below and the
            // exec, another thread of the app can close a low number (Wine's server socket at 5).
            val deferAll = env.any { it.startsWith("$DEFER_FDS_VAR=") }
            val deferred = ArrayList<String>()
            // The exit report table is found by the number DDH_TABLE names, before the spawn shell runs
            // (hook/handoff.c closes other tables): when it cannot be placed, DDH_TABLE names where it is.
            val tableSpec = env.firstOrNull { it.startsWith("DDH_TABLE=") }
            val tableTarget = tableSpec?.removePrefix("DDH_TABLE=")?.substringBefore(':')?.toIntOrNull()
            var tableAt: Int? = null
            moved.forEachIndexed { i, fd ->
                if (fd == null || i >= targets.size) return@forEachIndexed
                val source = ParcelFileDescriptor.adoptFd(fd).also { kept.add(it) }.fileDescriptor
                // A guest's shell places its fds after the exec: replacing one libbinder's threads use
                // wakes them onto the program's fd, and libbinder aborts the process before the exec.
                if (!fillBinderFd && (deferAll || targets[i] in liveBinderFds)) {
                    if (targets[i] == tableTarget) tableAt = fd else deferred.add("${targets[i]}:$fd")
                    return@forEachIndexed
                }
                Os.dup2(source, targets[i])
                Os.fcntlInt(source, OsConstants.F_SETFD, OsConstants.FD_CLOEXEC)
            }
            val moves = if (deferred.isEmpty()) emptyList() else listOf("$FD_MOVES_VAR=${deferred.joinToString(" ")}")
            // A session of its own: in zygote's process group, a program signalling its group
            // (kill(0, sig)) would reach every process of the app.
            runCatching { Os.setsid() }
            // The native hook closes the binder fds in every other process (hook/handoff.c). Only an
            // app launch asks for the number (a whole argument or variable value), never a guest's.
            val fill = { arg: String ->
                if (!fillBinderFd) arg
                else if (arg == BINDER_FD_TOKEN) binderFd.toString()
                else if (arg.endsWith("=$BINDER_FD_TOKEN")) arg.removeSuffix(BINDER_FD_TOKEN) + binderFd
                else arg
            }
            // This thread blocks SIGQUIT, SIGUSR1 and SIGPIPE (Android's runtime), and an exec keeps
            // that: the program's hook sets DDH_SIGMASK instead (none blocked, unless the request says).
            val mask = if (env.any { it.startsWith("DDH_SIGMASK=") }) emptyList() else listOf("DDH_SIGMASK=0")
            // Android raised this thread to THREAD_PRIORITY_TOP_APP_BOOST (a service the top app binds with
            // BIND_IMPORTANT is scheduled as the top app); the program and its threads would keep it and
            // run ahead of the game. They get the asker's priority instead, as a forked child would.
            runCatching { Process.setThreadPriority(nice) }
            // Keep the asker's CPU affinity across handoff, as a forked child would inherit it.
            if (affinity != null && affinity.isNotEmpty()) {
                runCatching { com.droiddeck.launcher.session.ThreadSignals.setAffinity(affinity) }
            }
            // Workers fork from Android's zygote with signal 36 (Android's platform profiler signal)
            // caught, which execve resets to SIG_DFL. Ignore it before execve so the launch shell,
            // BASH_ENV, PLACE_FDS, and the exec'd guest program all inherit SIG_IGN.
            runCatching { com.droiddeck.launcher.session.ThreadSignals.ignoreSignal(ANDROID_PROFILER_SIGNAL) }
            val table = tableAt?.let { at -> "DDH_TABLE=$at:" + tableSpec!!.removePrefix("DDH_TABLE=").substringAfter(':') }
            // bash reads BASH_ENV before the spawn shell's first step: with fds still to place, the shell gets it
            // under another name and reads it once they are in place.
            val startup = { v: String -> if (deferred.isNotEmpty() && v.startsWith("BASH_ENV=")) "$BASH_ENV_VAR=" + v.removePrefix("BASH_ENV=") else v }
            Os.execve(argv[0], argv.map(fill).toTypedArray(),
                env.filterNot {
                    it.startsWith("DDH_WORKER_PID=") || it.startsWith("$DEFER_FDS_VAR=") ||
                        (table != null && it.startsWith("DDH_TABLE="))
                }
                    .map(fill).map(startup).toTypedArray() + listOfNotNull(table) + mask + moves +
                    "DDH_WORKER_PID=${Process.myPid()}")
        } catch (e: ErrnoException) {
            Log.e(TAG, "could not exec ${argv.firstOrNull()}", e)
        }
        Process.killProcess(Process.myPid())
    }

    /**
     * Binder fds stay open across the exec, at [from] or above, where no fd of the program goes.
     * Returns the highest fd used, the one on /dev/binder, whose closing Android takes for
     * the death of this process, and the numbers of the binder fds copied.
     */
    private fun keepBinderOpen(from: Int): Triple<Int, Int, Set<Int>> {
        var highest = from - 1
        var binder = -1
        val live = HashSet<Int>()
        File("/proc/self/fd").listFiles()?.forEach { link ->
            val target = runCatching { Os.readlink(link.path) }.getOrNull() ?: return@forEach
            if (target !in BINDER_DEVICES && !target.startsWith("/dev/binderfs/")) return@forEach
            // A copy, not adoptFd(): some of these fds are owned (fdsan) by a ParcelFileDescriptor.
            val copy = runCatching { ParcelFileDescriptor.fromFd(link.name.toIntOrNull() ?: return@forEach) }.getOrNull()
                ?: return@forEach
            val kept = Os.fcntlInt(copy.fileDescriptor, OsConstants.F_DUPFD, from)
            highest = maxOf(highest, kept)
            if (target.substringAfterLast('/') == "binder") binder = kept
            live.add(link.name.toInt())
            copy.close()
        }
        return Triple(highest, binder, live)
    }

    companion object {
        const val RUN = IBinder.FIRST_CALL_TRANSACTION
        /** Ends a worker that was given no program: only unbound, Android keeps it as a cached process. */
        const val QUIT = IBinder.FIRST_CALL_TRANSACTION + 1
        /** Answers 1 when a program run here gets the top app's share of the CPU ([misplaced]). */
        const val PLACED = IBinder.FIRST_CALL_TRANSACTION + 2
        // A new worker is usually moved within 90 ms
        private const val PLACEMENT_MS = 150L
        private const val PLACEMENT_STEP_MS = 5L
        /** An argument, or a variable's whole value, in an app launch: replaced by the number of its kept binder fd. */
        const val BINDER_FD_TOKEN = "@DDH_WORKER_BINDER_FD@"
        /** "target:fd ...": fds a guest's spawn shell moves into place after the exec. */
        const val FD_MOVES_VAR = "DDH_FD_MOVES"
        /** BASH_ENV, held back from the spawn shell until its fds are in place. */
        const val BASH_ENV_VAR = "DDH_BASH_ENV"
        /** A guest handoff whose shell places every fd, not the worker before its exec. */
        const val DEFER_FDS_VAR = "DDH_DEFER_FDS"
        // Longer than the app may wait for the hook's "go" (GuestWorkers.ACK_TIMEOUT_MS) before it commits
        private const val GO_TIMEOUT_MS = 15000
        private val BINDER_DEVICES = setOf("/dev/binder", "/dev/hwbinder", "/dev/vndbinder")
        private const val BINDER_FDS = 900
        private const val MOVED_FDS = 1200
        private const val ANDROID_PROFILER_SIGNAL = 36
        private const val TAG = "GuestWorker"
        private val kept = ArrayList<ParcelFileDescriptor>()

        fun isWorkerProcess(context: Context, process: String?): Boolean =
            process != null && process.startsWith(context.packageName + ":g") &&
                process.substring(context.packageName.length + 2).all { it.isDigit() }

        /**
         * Whether a thread with this /proc cgroup file is the top app's by its cores but not by its CPU group.
         * Android moves a new process to the top app's groups while the process, still starting, puts itself in the
         * foreground CPU group. When its own move comes last it stays there, with all it starts, and the scheduler
         * keeps the fastest core from it.
         */
        internal fun misplaced(cgroup: String): Boolean {
            val groups = cgroup.lines().map { it.split(':', limit = 3) }.filter { it.size == 3 }
            fun group(controller: String) = groups.firstOrNull { controller in it[1].split(',') }?.get(2)
            return group("cpuset") == "/top-app" && (group("cpu") == "/foreground" || group("schedtune") == "/foreground")
        }

        /** False when this process's main thread, which becomes the program, is still [misplaced] after a moment. */
        private fun awaitPlacement(): Boolean {
            val pid = Process.myPid()
            val end = android.os.SystemClock.elapsedRealtime() + PLACEMENT_MS
            while (true) {
                val cgroup = runCatching { File("/proc/self/task/$pid/cgroup").readText() }.getOrNull() ?: return true
                if (!misplaced(cgroup)) return true
                if (android.os.SystemClock.elapsedRealtime() >= end) return false
                Thread.sleep(PLACEMENT_STEP_MS)
            }
        }

        internal fun writeRunScheduling(data: Parcel, nice: Int, affinity: ByteArray?) {
            data.writeInt(nice)
            data.writeByteArray(affinity)
        }

        internal fun readRunScheduling(data: Parcel): Pair<Int, ByteArray?> =
            data.readInt() to data.createByteArray()
    }
}

class GuestWorker0 : GuestWorker()
class GuestWorker1 : GuestWorker()
class GuestWorker2 : GuestWorker()
class GuestWorker3 : GuestWorker()
class GuestWorker4 : GuestWorker()
class GuestWorker5 : GuestWorker()
class GuestWorker6 : GuestWorker()
class GuestWorker7 : GuestWorker()
class GuestWorker8 : GuestWorker()
class GuestWorker9 : GuestWorker()
class GuestWorker10 : GuestWorker()
class GuestWorker11 : GuestWorker()
class GuestWorker12 : GuestWorker()
class GuestWorker13 : GuestWorker()
class GuestWorker14 : GuestWorker()
class GuestWorker15 : GuestWorker()
class GuestWorker16 : GuestWorker()
class GuestWorker17 : GuestWorker()
class GuestWorker18 : GuestWorker()
class GuestWorker19 : GuestWorker()
class GuestWorker20 : GuestWorker()
class GuestWorker21 : GuestWorker()
class GuestWorker22 : GuestWorker()
class GuestWorker23 : GuestWorker()
class GuestWorker24 : GuestWorker()
class GuestWorker25 : GuestWorker()
class GuestWorker26 : GuestWorker()
class GuestWorker27 : GuestWorker()
class GuestWorker28 : GuestWorker()
class GuestWorker29 : GuestWorker()
class GuestWorker30 : GuestWorker()
class GuestWorker31 : GuestWorker()
class GuestWorker32 : GuestWorker()
class GuestWorker33 : GuestWorker()
class GuestWorker34 : GuestWorker()
class GuestWorker35 : GuestWorker()
class GuestWorker36 : GuestWorker()
class GuestWorker37 : GuestWorker()
class GuestWorker38 : GuestWorker()
class GuestWorker39 : GuestWorker()
class GuestWorker40 : GuestWorker()
class GuestWorker41 : GuestWorker()
class GuestWorker42 : GuestWorker()
class GuestWorker43 : GuestWorker()
class GuestWorker44 : GuestWorker()
class GuestWorker45 : GuestWorker()
class GuestWorker46 : GuestWorker()
class GuestWorker47 : GuestWorker()
class GuestWorker48 : GuestWorker()
class GuestWorker49 : GuestWorker()
class GuestWorker50 : GuestWorker()
class GuestWorker51 : GuestWorker()
class GuestWorker52 : GuestWorker()
class GuestWorker53 : GuestWorker()
class GuestWorker54 : GuestWorker()
class GuestWorker55 : GuestWorker()
class GuestWorker56 : GuestWorker()
class GuestWorker57 : GuestWorker()
class GuestWorker58 : GuestWorker()
class GuestWorker59 : GuestWorker()
class GuestWorker60 : GuestWorker()
class GuestWorker61 : GuestWorker()
class GuestWorker62 : GuestWorker()
class GuestWorker63 : GuestWorker()
class GuestWorker64 : GuestWorker()
class GuestWorker65 : GuestWorker()
class GuestWorker66 : GuestWorker()
class GuestWorker67 : GuestWorker()
class GuestWorker68 : GuestWorker()
class GuestWorker69 : GuestWorker()
class GuestWorker70 : GuestWorker()
class GuestWorker71 : GuestWorker()
class GuestWorker72 : GuestWorker()
class GuestWorker73 : GuestWorker()
class GuestWorker74 : GuestWorker()
class GuestWorker75 : GuestWorker()
class GuestWorker76 : GuestWorker()
class GuestWorker77 : GuestWorker()
class GuestWorker78 : GuestWorker()
class GuestWorker79 : GuestWorker()
class GuestWorker80 : GuestWorker()
class GuestWorker81 : GuestWorker()
class GuestWorker82 : GuestWorker()
class GuestWorker83 : GuestWorker()
class GuestWorker84 : GuestWorker()
class GuestWorker85 : GuestWorker()
class GuestWorker86 : GuestWorker()
class GuestWorker87 : GuestWorker()
class GuestWorker88 : GuestWorker()
class GuestWorker89 : GuestWorker()
class GuestWorker90 : GuestWorker()
class GuestWorker91 : GuestWorker()
class GuestWorker92 : GuestWorker()
class GuestWorker93 : GuestWorker()
class GuestWorker94 : GuestWorker()
class GuestWorker95 : GuestWorker()
class GuestWorker96 : GuestWorker()
class GuestWorker97 : GuestWorker()
class GuestWorker98 : GuestWorker()
class GuestWorker99 : GuestWorker()
class GuestWorker100 : GuestWorker()
class GuestWorker101 : GuestWorker()
class GuestWorker102 : GuestWorker()
class GuestWorker103 : GuestWorker()
class GuestWorker104 : GuestWorker()
class GuestWorker105 : GuestWorker()
class GuestWorker106 : GuestWorker()
class GuestWorker107 : GuestWorker()
class GuestWorker108 : GuestWorker()
class GuestWorker109 : GuestWorker()
class GuestWorker110 : GuestWorker()
class GuestWorker111 : GuestWorker()
class GuestWorker112 : GuestWorker()
class GuestWorker113 : GuestWorker()
class GuestWorker114 : GuestWorker()
class GuestWorker115 : GuestWorker()
class GuestWorker116 : GuestWorker()
class GuestWorker117 : GuestWorker()
class GuestWorker118 : GuestWorker()
class GuestWorker119 : GuestWorker()
class GuestWorker120 : GuestWorker()
class GuestWorker121 : GuestWorker()
class GuestWorker122 : GuestWorker()
class GuestWorker123 : GuestWorker()
class GuestWorker124 : GuestWorker()
class GuestWorker125 : GuestWorker()
class GuestWorker126 : GuestWorker()
class GuestWorker127 : GuestWorker()

/** The pool of [GuestWorker] processes, and the socket guests ask it through (`droiddeck-spawn`). */
object GuestWorkers {
    private const val TAG = "GuestWorkers"
    private val classes: List<Class<out GuestWorker>> = listOf(
        GuestWorker0::class.java, GuestWorker1::class.java, GuestWorker2::class.java,
        GuestWorker3::class.java, GuestWorker4::class.java, GuestWorker5::class.java,
        GuestWorker6::class.java, GuestWorker7::class.java, GuestWorker8::class.java,
        GuestWorker9::class.java, GuestWorker10::class.java, GuestWorker11::class.java,
        GuestWorker12::class.java, GuestWorker13::class.java, GuestWorker14::class.java,
        GuestWorker15::class.java, GuestWorker16::class.java, GuestWorker17::class.java,
        GuestWorker18::class.java, GuestWorker19::class.java, GuestWorker20::class.java,
        GuestWorker21::class.java, GuestWorker22::class.java, GuestWorker23::class.java,
        GuestWorker24::class.java, GuestWorker25::class.java, GuestWorker26::class.java,
        GuestWorker27::class.java, GuestWorker28::class.java, GuestWorker29::class.java,
        GuestWorker30::class.java, GuestWorker31::class.java, GuestWorker32::class.java,
        GuestWorker33::class.java, GuestWorker34::class.java, GuestWorker35::class.java,
        GuestWorker36::class.java, GuestWorker37::class.java, GuestWorker38::class.java,
        GuestWorker39::class.java, GuestWorker40::class.java, GuestWorker41::class.java,
        GuestWorker42::class.java, GuestWorker43::class.java, GuestWorker44::class.java,
        GuestWorker45::class.java, GuestWorker46::class.java, GuestWorker47::class.java,
        GuestWorker48::class.java, GuestWorker49::class.java, GuestWorker50::class.java,
        GuestWorker51::class.java, GuestWorker52::class.java, GuestWorker53::class.java,
        GuestWorker54::class.java, GuestWorker55::class.java, GuestWorker56::class.java,
        GuestWorker57::class.java, GuestWorker58::class.java, GuestWorker59::class.java,
        GuestWorker60::class.java, GuestWorker61::class.java, GuestWorker62::class.java,
        GuestWorker63::class.java, GuestWorker64::class.java, GuestWorker65::class.java,
        GuestWorker66::class.java, GuestWorker67::class.java, GuestWorker68::class.java,
        GuestWorker69::class.java, GuestWorker70::class.java, GuestWorker71::class.java,
        GuestWorker72::class.java, GuestWorker73::class.java, GuestWorker74::class.java,
        GuestWorker75::class.java, GuestWorker76::class.java, GuestWorker77::class.java,
        GuestWorker78::class.java, GuestWorker79::class.java, GuestWorker80::class.java,
        GuestWorker81::class.java, GuestWorker82::class.java, GuestWorker83::class.java,
        GuestWorker84::class.java, GuestWorker85::class.java, GuestWorker86::class.java,
        GuestWorker87::class.java, GuestWorker88::class.java, GuestWorker89::class.java,
        GuestWorker90::class.java, GuestWorker91::class.java, GuestWorker92::class.java,
        GuestWorker93::class.java, GuestWorker94::class.java, GuestWorker95::class.java,
        GuestWorker96::class.java, GuestWorker97::class.java, GuestWorker98::class.java,
        GuestWorker99::class.java, GuestWorker100::class.java, GuestWorker101::class.java,
        GuestWorker102::class.java, GuestWorker103::class.java, GuestWorker104::class.java,
        GuestWorker105::class.java, GuestWorker106::class.java, GuestWorker107::class.java,
        GuestWorker108::class.java, GuestWorker109::class.java, GuestWorker110::class.java,
        GuestWorker111::class.java, GuestWorker112::class.java, GuestWorker113::class.java,
        GuestWorker114::class.java, GuestWorker115::class.java, GuestWorker116::class.java,
        GuestWorker117::class.java, GuestWorker118::class.java, GuestWorker119::class.java,
        GuestWorker120::class.java, GuestWorker121::class.java, GuestWorker122::class.java,
        GuestWorker123::class.java, GuestWorker124::class.java, GuestWorker125::class.java,
        GuestWorker126::class.java, GuestWorker127::class.java,
    )

    private class Slot(val index: Int) {
        lateinit var connection: ServiceConnection
        val connected = CountDownLatch(1)
        @Volatile var service: IBinder? = null
        @Volatile var pid = -1
        @Volatile var guest = false
        /** The session it runs a program for ([serve]'s number). */
        @Volatile var session = 0
        @Volatile var onExit: ((Int) -> Unit)? = null
        /** The priority it runs its program at: the asker's (a guest, or the app thread that started it). */
        @Volatile var nice = 0
        /** Set once its program was handed over: only then does its end count as the program's. */
        @Volatile var started = false
        /** Between the pid and the last word of a launch (under the slots lock): its end is held back. */
        var launching = false
        /** It ended while launching: reported once the launch turns out to have run, never otherwise. */
        var endedLaunching = false
    }

    private val slots = arrayOfNulls<Slot>(classes.size)
    // Workers bound ahead of need while a session runs: a zygote fork and the bind take about
    // 60-100 ms, which every program the session starts would otherwise wait for.
    private val warm = ArrayDeque<Slot>()
    @Volatile private var warmTarget = 0
    // Numbers the sessions: an old session's teardown can still be running when the next one starts.
    @Volatile private var session = 0
    // The latest session whose teardown has begun
    @Volatile private var stopped = 0
    // A session restored from a snapshot: its programs still name the number of the session they were
    // saved from, which may be stopped, or not yet reached, in this run of the app. Kept once that
    // session stops, so that its late requests resolve to a stopped owner; serve() never hands out a key.
    private val aliases = java.util.concurrent.ConcurrentHashMap<Int, Int>()
    // An alias whose number an older session of this run still owns: taken up once that one's teardown ends
    private val pendingAliases = java.util.concurrent.ConcurrentHashMap<Int, Int>()
    // The numbers serve() handed out in this run (it skips alias keys)
    private val issued = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()
    // The sessions of this run whose teardown (stopGuests) has ended
    private val retired = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()
    // Held for a launch's last word, for marking a session stopped, and for registering an alias
    private val authorizing = Any()

    /** Treats requests naming [old] (a restored session's number when it was saved) as [current]'s. */
    fun alias(old: Int, current: Int) {
        if (old <= 0 || old == current) return
        synchronized(authorizing) {
            // a startup that was stopped before it got here must not take the alias from the next one
            if (current <= stopped) return
            synchronized(slots) {
                if (old in issued && old !in retired) {
                    // That older session has stopped running but may still be sending requests: they are refused
                    // from now on, and the alias waits until its teardown has ended its programs.
                    stopped = maxOf(stopped, old)
                    pendingAliases[old] = current
                } else aliases[old] = current
            }
        }
    }

    internal fun ownerOf(named: Int): Int = aliases[named] ?: named

    /** The next session's number: never one a restored session's requests name. */
    internal fun nextSession(): Int = synchronized(slots) {
        do ++session while (aliases.containsKey(session))
        issued += session
        session
    }
    internal data class MemoryHeadroom(val availBytes: Long, val thresholdBytes: Long, val lowMemory: Boolean)

    private val warming = java.util.concurrent.atomic.AtomicBoolean(false)
    private const val WARM_WORKERS = 2
    // A game's start hands off a burst of programs (Wine's services, the agent's checks) within a few
    // seconds: bound ahead while the client starts it, not forked while the game draws its first frames.
    private const val LAUNCH_WORKERS = 16
    internal const val WORKER_HEADROOM_FLOOR_BYTES = 1L shl 30
    internal const val WORKER_HEADROOM_STEP_BYTES = 384L shl 20
    private const val LAUNCH_MS = 20_000L
    @Volatile private var launchUntil = 0L
    private val launches = java.util.concurrent.atomic.AtomicInteger()
    private const val ACK_TIMEOUT_MS = 5000
    private const val ANSWER_TIMEOUT_MS = 5000
    private const val RECEIVE_TIMEOUT_MS = 10000
    // argv and the environment of one exec, with room: Linux caps them at a quarter of the stack
    private const val MAX_REQUEST_BYTES = 8 shl 20
    private const val MAX_RECEIVING = 32
    /** The spawn shell's first step: the fds the worker could not place before its exec (GuestWorker.FD_MOVES_VAR). */
    // Its own names are DDH_ ones, which a request cannot set: the program keeps the environment it asked for.
    private const val PLACE_FDS = "for DDH_FD_MOVE in \${${GuestWorker.FD_MOVES_VAR}-}; do " +
        "eval \"exec \${DDH_FD_MOVE%%:*}<&\${DDH_FD_MOVE#*:} \${DDH_FD_MOVE#*:}<&-\"; done; " +
        "unset ${GuestWorker.FD_MOVES_VAR} DDH_FD_MOVE; " +
        "if [ -n \"\${${GuestWorker.BASH_ENV_VAR}+x}\" ]; then export BASH_ENV=\"\$${GuestWorker.BASH_ENV_VAR}\"; " +
        // as bash's own startup: a file that is not there is skipped, and errexit does not end the shell in it
        "unset ${GuestWorker.BASH_ENV_VAR}; if [ -r \"\$BASH_ENV\" ]; then . \"\$BASH_ENV\" || :; fi; fi;"

    /**
     * A program that clears LD_PRELOAD still gets the hook back on a local exec (hook/env.c); without it
     * the worker's shell resolves guest paths against Android's root and the exec fails with 127.
     */
    internal fun prepareHandoffEnvironment(
        env: MutableMap<String, String>, root: File, file: String, argv: List<String>,
    ) {
        // Bionic's handoff.c moves loader variables into Android env's argv so the worker's glibc shell
        // does not load them or translate the already-host-side program and working directory.
        if (file == "/system/bin/env" && argv.firstOrNull() == file &&
            argv.getOrNull(1)?.let { it.startsWith("LD_PRELOAD=") || it.startsWith("LD_LIBRARY_PATH=") } == true) return
        val current = env["LD_PRELOAD"].orEmpty().split(':', ' ').filter { it.isNotEmpty() }
        val hook = NativeGuest.HOOK.substringAfterLast('/')
        if (current.any { it == hook || it.endsWith("/$hook") }) return
        val session = NativeGuest.sessionEnvironment(root, emptyList(), "/usr/bin/bash", lseEmu = env["LSE_EMU"])
        env["LD_PRELOAD"] = (listOfNotNull(session["LD_PRELOAD"]) + current).joinToString(":")
        session["DDNATV_PRELOAD"]?.let { env.putIfAbsent("DDNATV_PRELOAD", it) }
    }

    // Belt-and-suspenders alongside GuestWorker.exec ignoring signal 36 before execve; placed
    // before PLACE_FDS so deferred BASH_ENV also runs with signal 36 ignored.
    internal fun spawnArgs(cwd: String, file: String, argv: List<String>): List<String> =
        if (file.isNotEmpty()) {
            listOf("-c", "trap '' 36; $PLACE_FDS unset DDH_WRAPPER; cd -- \"\$1\" 2>/dev/null; a=\$2; f=\$3; shift 3; exec -a \"\$a\" \"\$f\" \"\$@\"",
                "droiddeck-spawn", cwd, argv[0], file) + argv.drop(1)
        } else {
            listOf("-c", "trap '' 36; $PLACE_FDS unset DDH_WRAPPER; cd -- \"\$1\" 2>/dev/null; shift; exec \"\$@\"", "droiddeck-spawn", cwd) + argv
        }
    private val receiving = java.util.concurrent.atomic.AtomicInteger()
    private val connections = java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, "guest-worker-binder").apply { isDaemon = true } }
    @Volatile private var server: Thread? = null
    // Android sets a worker's main thread to THREAD_PRIORITY_TOP_APP_BOOST again each time the app returns to the top
    private const val TOP_APP_BOOST = -10
    private const val PRIORITY_CHECK_MS = 2000L
    private const val MAX_REPLACED = 3
    private const val CONNECT_MS = 10_000L
    private const val REPLACEMENT_CONNECT_MS = 1_000L
    @Volatile private var keeper: Thread? = null

    /** The app, once [attach] or [serve] ran in its main process; null before. */
    @Volatile var context: Context? = null
        private set

    /** Whether the session runs its programs in workers: the native userland, and not turned off. */
    fun enabled(context: Context): Boolean = handoffAllowed(context) && NativeGuest.enabled(context)

    private fun handoffAllowed(context: Context): Boolean =
        android.os.Build.VERSION.SDK_INT >= 30 && com.droiddeck.launcher.session.SessionPrefs.childProcessHandoff(context)

    /** How the running session's root was started: in a worker (true) or counted (false); null with none running. */
    @Volatile var sessionRootUncounted: Boolean? = null

    /**
     * Whether Android's child-process limit is out of the session's way: as the running session
     * started (a proot session, or one whose root fell back to a counted start, is not), else as
     * the next one would start.
     */
    fun limitHandled(context: Context): Boolean =
        sessionRootUncounted ?: (NativeGuest.sessionMode != false && handoffAllowed(context) && NativeGuest.nextSession(context))

    /** Whether pid is a program running in one of the workers. */
    fun runsInWorker(pid: Int): Boolean = pid > 0 && synchronized(slots) { slots.any { it != null && it.started && it.pid == pid } }

    fun socketName(context: Context): String = "droiddeck-spawn." + context.packageName + "." + Process.myUid()

    /**
     * Runs [argv] (a host command line) as the main process of a free worker with [env] and the
     * fds in [stdio] as its 0, 1 and 2. Returns its pid, or -1. Blocks: not for the main thread.
     * [onExit] runs once the process is gone.
     */
    fun start(context: Context, argv: List<String>, env: List<String>, stdio: List<ParcelFileDescriptor>,
              trackInWatchdog: Boolean = true, onExit: (Int) -> Unit): Int =
        start(context, argv, env, stdio, IntArray(stdio.size) { it }, false, onExit, trackInWatchdog = trackInWatchdog)

    /** As [start], with the fds in [fds] placed at the numbers in [targets]. */
    fun start(context: Context, argv: List<String>, env: List<String>, fds: List<ParcelFileDescriptor>, targets: IntArray,
              onExit: (Int) -> Unit): Int = start(context, argv, env, fds, targets, false, onExit)

    /**
     * [guest]: one of the session's guest programs, which [guestPids] lists and [stopGuests] ends.
     * [commit] runs with the pid before the worker may run the program; false, and it does not.
     * [confirmed] runs once the worker has taken it on, just before it is told to run it; false, and it does not.
     * [owner]: the session asking (the one a guest's request names), else the latest.
     */
    private fun start(context: Context, argv: List<String>, env: List<String>, fds: List<ParcelFileDescriptor>, targets: IntArray,
                      guest: Boolean, onExit: (Int) -> Unit, commit: (Int) -> Boolean = { true },
                      confirmed: () -> Boolean = { true }, owner: Int = session,
                      nice: Int = Process.getThreadPriority(Process.myTid()),
                      affinity: ByteArray? = null,
                      testWorker: FrameAcquireWorkerProbe.Qualified? = null,
                      trackInWatchdog: Boolean = true): Int {
        val app = context.applicationContext
        if (guest && owner <= stopped) {
            Log.w(TAG, (if (owner == 0) "a request naming no session" else "session $owner is stopping") +
                ": not starting ${argv.firstOrNull()}")
            return -1
        }
        val slot = placedWorker(app) ?: run {
            Log.w(TAG, "no worker started for ${argv.firstOrNull()}")
            return -1
        }
        slot.guest = guest
        slot.session = owner
        slot.onExit = onExit
        slot.nice = nice
        // during a game's start the pool drains instead: its refill would fork while the game starts
        if (android.os.SystemClock.elapsedRealtime() >= launchUntil) refill(app)
        // The worker execs once a byte comes through this socket: after the reply has reached us, so
        // that its exec does not cut the reply off, and after the slot is marked started. Closed
        // without one, the worker ends without running the program (the caller starts it another way).
        // It answers with a byte of its own: without that it gave up waiting, and nothing runs.
        var go: Array<ParcelFileDescriptor>? = null
        var data: Parcel? = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            go = ParcelFileDescriptor.createSocketPair()
            data!!.writeStringArray(argv.toTypedArray())
            data.writeStringArray(env.toTypedArray())
            data.writeInt(fds.size)
            fds.forEach { data.writeFileDescriptor(it.fileDescriptor) }
            data.writeIntArray(targets)
            data.writeInt(if (guest) 0 else 1)
            data.writeFileDescriptor(go[0].fileDescriptor)
            GuestWorker.writeRunScheduling(data, nice, affinity)
            val service = checkNotNull(slot.service)
            val receipt = testWorker != null || trackInWatchdog
            if (receipt) data.writeInt(FrameAcquireWorkerProbe.RECEIPT_TAG)
            check(service.transact(GuestWorker.RUN, data, reply, 0))
            // The worker has its own copy: with ours closed (and the request's, which holds one too),
            // a worker that gave up leaves no reader
            data.recycle()
            data = null
            go[0].close()
            val pid = reply.readInt()
            val startTicks = if (receipt) {
                val size = reply.dataAvail()
                if (size == FrameAcquireWorkerProbe.RECEIPT_BYTES)
                    FrameAcquireWorkerProbe.validReceipt(pid, reply.readInt(), reply.readLong(), size)
                else 0L
            } else 0L
            // Once a session's teardown has begun (stopGuests), none of its programs may start: it
            // would not find them.
            val stopping = { guest && owner <= stopped }
            if (stopping() || !commit(pid)) {
                Log.w(TAG, "worker ${slot.index}: ${argv.firstOrNull()} was not taken on")
                release(app, slot)
                return -1
            }
            // From the worker itself: /proc hides it from the app until it execs.
            val track = trackInWatchdog && startTicks > 0L
            if (trackInWatchdog && !track) {
                Log.w(TAG, "worker ${slot.index} (pid $pid) sent no start time: watchdog cannot track ${argv.firstOrNull()}")
            }
            // launching, not started yet: an end before the last word is reported only if the launch ran
            val live = synchronized(slots) {
                (slots[slot.index] === slot && !stopping()).also {
                    if (it) {
                        slot.pid = pid
                        slot.launching = true
                        if (track) HostWatchdog.trackWorker(slot.index, pid, startTicks)
                    }
                }
            }
            if (!live) {
                Log.w(TAG, "worker ${slot.index} ended, or its session is stopping, before running ${argv.firstOrNull()}")
                release(app, slot)
                return -1
            }
            Os.write(go[1].fileDescriptor, byteArrayOf(1), 0, 1)
            val answer = StructPollfd().apply { fd = go[1].fileDescriptor; events = OsConstants.POLLIN.toShort() }
            // then the word to run it: given only here, once its answer is in, so that a worker whose
            // answer came too late never runs a program this call reports as not started. [confirmed]
            // goes first: a caller that hears nothing runs the program itself, so it must have heard
            // before the worker may run it (an app dying in between loses the program, not doubles it).
            // The word and a teardown's start exclude each other: a launch is authorized before stopGuests()
            // marks the session stopped, and is then stopped with the pids it takes (guestPids lists a
            // launching slot), or never.
            val answered = Os.poll(arrayOf(answer), ANSWER_TIMEOUT_MS) > 0 && Os.read(go[1].fileDescriptor, ByteArray(1), 0, 1) == 1
            val accepted = answered && synchronized(authorizing) {
                if (stopping() || !confirmed()) false
                else {
                    if (testWorker != null) FrameAcquireWorkerProbe.publish(testWorker, pid,
                        if (slot.service === service) startTicks else 0L)
                    Os.write(go[1].fileDescriptor, byteArrayOf(1), 0, 1) == 1
                }
            }
            val endedRunning = synchronized(slots) {
                slot.launching = false
                if (accepted && !slot.endedLaunching) slot.started = true
                accepted && slot.endedLaunching
            }
            if (!accepted) {
                Log.w(TAG, "worker ${slot.index} did not take ${argv.firstOrNull()} on")
                release(app, slot)
                return -1
            }
            // it ran and was already gone by now: its end, once
            if (endedRunning) reportEnd(app, slot)
        } catch (e: Exception) {
            Log.w(TAG, "worker ${slot.index} refused ${argv.firstOrNull()}", e)
            synchronized(slots) { slot.launching = false }
            release(app, slot)
            return -1
        } finally {
            data?.recycle()
            reply.recycle()
            go?.forEach { runCatching { it.close() } }
        }
        Log.i(TAG, "worker ${slot.index} (pid ${slot.pid}) runs ${argv.lastOrNull { !it.startsWith("-") }}")
        return slot.pid
    }

    /** Binds a free worker; its [Slot.connected] opens once it is up. Null when all are in use. */
    private fun bind(app: Context): Slot? {
        val slot = synchronized(slots) {
            val index = slots.indexOfFirst { it == null }
            if (index < 0) {
                Log.w(TAG, "all ${slots.size} workers are busy")
                return null
            }
            Slot(index).also { slots[index] = it }
        }
        slot.connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                slot.service = binder
                slot.connected.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName) = release(app, slot)

            override fun onBindingDied(name: ComponentName) = release(app, slot)
        }
        // Callbacks off the main thread: start() waits for onServiceConnected, and a caller holding a
        // lock the main thread is waiting for (PulseAudio's launch) would otherwise wait out the timeout.
        val bound = runCatching {
            app.bindService(Intent(app, classes[slot.index]), Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT,
                connections, slot.connection)
        }.onFailure { Log.w(TAG, "worker ${slot.index} could not be bound", it) }.getOrDefault(false)
        if (!bound) {
            release(app, slot)
            return null
        }
        return slot
    }

    private fun freeWorker(app: Context, waitMs: Long): Slot? = takeWarm() ?: bind(app)?.takeIf { fresh ->
        fresh.connected.await(waitMs, TimeUnit.MILLISECONDS).also { if (!it) release(app, fresh) }
    }

    /** A free worker in the top app's CPU group; after [MAX_REPLACED] others, or with none left, as it comes. */
    private fun placedWorker(app: Context): Slot? {
        var slot = freeWorker(app, CONNECT_MS) ?: return null
        repeat(MAX_REPLACED) {
            if (placed(slot.service)) return slot
            val other = freeWorker(app, REPLACEMENT_CONNECT_MS) ?: return slot
            Log.i(TAG, "worker ${slot.index} is not in the top app's CPU group: worker ${other.index} instead")
            dismiss(app, slot)
            slot = other
        }
        return slot
    }

    /** Whether [worker] is where a program should start; true when it cannot say. */
    internal fun placed(worker: IBinder?): Boolean {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            worker?.transact(GuestWorker.PLACED, data, reply, 0) != true || reply.dataAvail() < Int.SIZE_BYTES || reply.readInt() != 0
        } catch (e: android.os.RemoteException) {
            true
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun takeWarm(): Slot? = synchronized(slots) {
        while (warm.isNotEmpty()) {
            val slot = warm.removeFirst()
            if (slots[slot.index] === slot && slot.service?.isBinderAlive == true) return slot
        }
        null
    }

    /** Brings the warm workers back up to [warmTarget], capped by live available memory, off the caller's thread. */
    private fun refill(app: Context) {
        if (warmTarget == 0 || !warming.compareAndSet(false, true)) return
        Thread({
            try {
                while (true) {
                    val headroom = memoryHeadroom(app)
                    var excess = emptyList<Slot>()
                    val missing = synchronized(slots) {
                        val effective = warmCapForHeadroom(headroom, warmTarget)
                        if (warm.size > effective) {
                            excess = List(warm.size - effective) { warm.removeLast() }
                            0
                        } else {
                            effective - warm.size
                        }
                    }
                    if (excess.isNotEmpty()) {
                        excess.forEach { dismiss(app, it) }
                        break
                    }
                    if (missing <= 0) break
                    // all at once: the zygote forks them in parallel
                    val fresh = (1..missing).mapNotNull { bind(app) }
                    if (fresh.isEmpty()) break
                    var keptAny = false
                    for (slot in fresh) {
                        if (!slot.connected.await(10, TimeUnit.SECONDS)) {
                            release(app, slot)
                            continue
                        }
                        val liveHeadroom = memoryHeadroom(app)
                        // decided once, under the lock: kept warm, or released
                        val kept = synchronized(slots) {
                            val cap = warmCapForHeadroom(liveHeadroom, warmTarget)
                            (slots[slot.index] === slot && warmTarget > 0 && warm.size < cap).also { if (it) warm.addLast(slot) }
                        }
                        if (kept) keptAny = true else dismiss(app, slot)
                    }
                    if (!keptAny) break
                }
            } finally {
                warming.set(false)
            }
        }, "guest-worker-warm").apply { isDaemon = true; start() }
    }

    internal fun launchWorkersForHeadroom(headroom: MemoryHeadroom?): Int {
        if (headroom == null) return LAUNCH_WORKERS
        if (headroom.lowMemory) return WARM_WORKERS
        val floor = maxOf(headroom.thresholdBytes, WORKER_HEADROOM_FLOOR_BYTES)
        val spare = (headroom.availBytes - floor).coerceAtLeast(0L)
        return (WARM_WORKERS + (spare / WORKER_HEADROOM_STEP_BYTES).toInt()).coerceIn(WARM_WORKERS, LAUNCH_WORKERS)
    }

    internal fun warmCapForHeadroom(headroom: MemoryHeadroom?, desired: Int): Int {
        if (desired <= 0 || headroom == null) return desired
        if (headroom.lowMemory) return 0
        return minOf(desired, launchWorkersForHeadroom(headroom))
    }

    private fun memoryHeadroom(context: Context): MemoryHeadroom? = runCatching {
        val info = ActivityManager.MemoryInfo()
        val am = context.getSystemService(ActivityManager::class.java) ?: return null
        am.getMemoryInfo(info)
        if (info.availMem <= 0L && info.totalMem <= 0L) null
        else MemoryHeadroom(info.availMem, info.threshold, info.lowMemory)
    }.getOrNull()

    /** A game is about to start: workers bound ahead, back to [WARM_WORKERS] once it is up. */
    fun expectLaunch(context: Context) {
        val app = context.applicationContext
        val target = launchWorkersForHeadroom(memoryHeadroom(app))
        val raised = synchronized(slots) { (warmTarget > 0).also { if (it) warmTarget = target } }
        if (!raised) return
        launchUntil = android.os.SystemClock.elapsedRealtime() + LAUNCH_MS
        val launch = launches.incrementAndGet()
        refill(app)
        Thread({
            try {
                Thread.sleep(LAUNCH_MS)
            } catch (_: InterruptedException) {
                return@Thread
            }
            if (launches.get() != launch) return@Thread
            val extra = synchronized(slots) {
                if (warmTarget <= WARM_WORKERS) emptyList()
                else {
                    warmTarget = WARM_WORKERS
                    List((warm.size - WARM_WORKERS).coerceAtLeast(0)) { warm.removeLast() }
                }
            }
            extra.forEach { dismiss(app, it) }
            refill(app)
        }, "guest-worker-launch").apply { isDaemon = true; start() }
    }

    /** Ends a worker no program was given to. Its death then releases the slot, as a program's end does. */
    private fun dismiss(app: Context, slot: Slot) {
        if (!quit(slot.service)) release(app, slot)
    }

    internal fun quit(worker: IBinder?): Boolean {
        val data = Parcel.obtain()
        return try {
            worker?.transact(GuestWorker.QUIT, data, null, IBinder.FLAG_ONEWAY) == true
        } catch (e: android.os.RemoteException) {
            false
        } finally {
            data.recycle()
        }
    }

    private fun release(app: Context, slot: Slot) {
        var report = false
        val removed = synchronized(slots) {
            warm.remove(slot)
            if (slot.launching) slot.endedLaunching = true else report = slot.started
            (slots[slot.index] === slot).also {
                if (it) {
                    slots[slot.index] = null
                    if (slot.pid > 1) HostWatchdog.clearWorker(slot.index, slot.pid)
                }
            }
        }
        if (!removed) return
        runCatching { app.unbindService(slot.connection) }
        if (report) reportEnd(app, slot)
    }

    private fun reportEnd(app: Context, slot: Slot) {
        val onExit = slot.onExit ?: return
        Thread({
            val status = exitStatus(app, slot.pid)
            Log.i(TAG, "worker ${slot.index} (pid ${slot.pid}) ended: ${endCause(app, slot.pid, status)}")
            onExit(status)
        }, "guest-worker-exit").start()
    }

    // Android's kill reports for a worker (am_kill "empty #1") come after the program is already gone:
    // what ended it is in its exit record (the low-memory killer, a signal, its own exit).
    private fun endCause(app: Context, pid: Int, status: Int): String {
        if (android.os.Build.VERSION.SDK_INT < 30) return endCode(status, false)
        val info = runCatching {
            app.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(app.packageName, pid, 1).firstOrNull()
        }.getOrNull() ?: return endCode(status, false)
        val code = endCode(status, status == OsConstants.SIGKILL && waitStatus(info.reason, info.status) == null)
        val reason = when (info.reason) {
            android.app.ApplicationExitInfo.REASON_EXIT_SELF -> "exited"
            android.app.ApplicationExitInfo.REASON_SIGNALED -> "signaled"
            android.app.ApplicationExitInfo.REASON_LOW_MEMORY -> "low-memory killer"
            android.app.ApplicationExitInfo.REASON_CRASH_NATIVE -> "native crash"
            android.app.ApplicationExitInfo.REASON_OTHER -> "killed by Android"
            else -> "reason ${info.reason}"
        }
        return "$code, $reason" + (info.description?.let { " ($it)" } ?: "")
    }

    internal fun endCode(status: Int, assumedKill: Boolean): String = when {
        status < 0 -> "status unknown"
        assumedKill -> "killed, no signal recorded"
        status and 0x7f == 0 -> "exit ${(status shr 8) and 0xff}"
        else -> "signal ${status and 0x7f}"
    }

    /**
     * A wait status from an exit record, or null while Android may still complete it. Android records
     * the death first and the zygote's status later: as UNKNOWN, 0, or, when the app unbound the worker
     * before Android saw its program exit, as its own kill of an empty process (OTHER, "too many
     * empty", 0), and then EXIT_SELF with the exit code or the signal.
     */
    internal fun waitStatus(reason: Int, status: Int): Int? = when {
        // an exit code only when the process exited itself; a signal number otherwise (a native crash)
        reason == android.app.ApplicationExitInfo.REASON_EXIT_SELF -> (status and 0xff) shl 8
        status in 1..64 -> status and 0x7f
        else -> null
    }

    /** The worker's exit as a wait status (exit code << 8, or the signal), -1 when unknown. */
    private fun exitStatus(app: Context, pid: Int): Int {
        if (pid <= 0 || android.os.Build.VERSION.SDK_INT < 30) return -1
        val am = app.getSystemService(ActivityManager::class.java)
        var recorded = false
        repeat(20) {
            am.getHistoricalProcessExitReasons(app.packageName, pid, 1).firstOrNull()?.let {
                recorded = true
                waitStatus(it.reason, it.status)?.let { status -> return status }
            }
            Thread.sleep(50)
        }
        // killed by Android with no signal recorded, not a clean exit
        return if (recorded) OsConstants.SIGKILL else -1
    }

    /** The pids of session [of]'s guest programs running in workers. */
    fun guestPids(of: Int = session): List<Int> =
        synchronized(slots) { slots.mapNotNull { s -> s?.takeIf { it.guest && it.session == of }?.pid?.takeIf { it > 0 } } }

    /** Ends session [of]'s guest programs at once: asked to end, a Python bundle deletes the files a frozen session still maps. */
    fun killGuests(of: Int = session) {
        // Stopped first: no launch of the session is authorized after this, and one authorized before
        // already has its pid recorded, so the list below has it.
        synchronized(authorizing) { synchronized(slots) { stopped = maxOf(stopped, of) } }
        guestPids(of).forEach { Process.killProcess(it) }
    }

    /** Ends session [of]'s guest programs that are still running, and, for the latest session, the warm workers. */
    fun stopGuests(of: Int = session) {
        // the check and the reset together: a new session's serve() may be under way
        val drained = synchronized(authorizing) {
            synchronized(slots) {
                stopped = maxOf(stopped, of)
                if (of != session) emptyList() else { warmTarget = 0; warm.toList().also { warm.clear() } }
            }
        }
        context?.let { app -> drained.forEach { dismiss(app, it) } }
        FrameAcquireWorkerProbe.revoke(of)
        val pids = guestPids(of)
        if (pids.isNotEmpty()) {
            pids.forEach { Process.sendSignal(it, OsConstants.SIGTERM) }
            Thread.sleep(500)
            pids.forEach { Process.killProcess(it) }
        }
        synchronized(authorizing) {
            retired += of
            pendingAliases.remove(of)?.let { current -> if (current > stopped) aliases[of] = current }
        }
    }

    /** Listens for `droiddeck-spawn` requests from the session's guests. */
    fun attach(context: Context) {
        this.context = context.applicationContext
    }

    /** Puts a running program's main thread back to its asker's priority after Android boosted it (once started, never stops). */
    private fun keepPriorities() {
        synchronized(this) {
            if (keeper != null) return
            keeper = Thread({
                while (true) {
                    try {
                        Thread.sleep(PRIORITY_CHECK_MS)
                    } catch (_: InterruptedException) {
                        return@Thread
                    }
                    val running = synchronized(slots) {
                        slots.filterNotNull().filter { it.started && it.pid > 0 && it.nice != TOP_APP_BOOST }
                    }
                    for (s in running) runCatching {
                        if (Process.getThreadPriority(s.pid) == TOP_APP_BOOST) Process.setThreadPriority(s.pid, s.nice)
                    }
                }
            }, "guest-worker-priority").apply { isDaemon = true; start() }
        }
    }

    /** Starts a session's use of the workers (and the spawn socket, once); returns its number. */
    fun serve(context: Context): Int {
        val app = context.applicationContext
        this.context = app
        val number = synchronized(slots) {
            warmTarget = WARM_WORKERS
            nextSession()
        }
        refill(app)
        keepPriorities()
        synchronized(this) {
            if (server != null) return number
            server = Thread({
                val socket = try {
                    LocalServerSocket(socketName(app))
                } catch (e: Exception) {
                    Log.e(TAG, "no spawn socket", e)
                    synchronized(this) { server = null }
                    return@Thread
                }
                while (true) {
                    val client = runCatching { socket.accept() }.getOrNull()
                    if (client == null) {
                        Thread.sleep(100)  // out of fds, for one: do not spin
                        continue
                    }
                    // A bounded number of requests still coming in: a stalled sender holds a thread
                    if (receiving.incrementAndGet() > MAX_RECEIVING) {
                        receiving.decrementAndGet()
                        Log.w(TAG, "$MAX_RECEIVING spawn requests are still coming in: refusing another")
                        runCatching { client.close() }
                        continue
                    }
                    Thread({
                        try {
                            handle(app, client) { receiving.decrementAndGet() }
                        } catch (e: Throwable) {
                            Log.w(TAG, "spawn request failed", e)
                        }
                    }, "guest-spawn").start()
                }
            }, "guest-spawn-server").apply { isDaemon = true; start() }
        }
        return number
    }

    private fun handle(app: Context, client: LocalSocket, received: () -> Unit) {
        var receiving = true
        val done = { if (receiving) { receiving = false; received() } }
        try {
            handleRequest(app, client, done)
        } finally {
            done()
        }
    }

    private fun handleRequest(app: Context, client: LocalSocket, received: () -> Unit) {
        client.use {
            if (client.peerCredentials.uid != Process.myUid()) return
            // The whole request and its fds within this, however slowly they come (the wait for a
            // program's exit is not): each read gets what is left of it
            val deadline = android.os.SystemClock.elapsedRealtime() + RECEIVE_TIMEOUT_MS
            fun left() {
                val ms = deadline - android.os.SystemClock.elapsedRealtime()
                if (ms <= 0) throw java.net.SocketTimeoutException("spawn request not received in time")
                client.soTimeout = ms.toInt()
            }
            val input = DataInputStream(client.inputStream)
            val fds = ArrayList<ParcelFileDescriptor>()
            fun take() {
                val received = client.ancillaryFileDescriptors.orEmpty()
                try {
                    received.forEach { fds.add(ParcelFileDescriptor.dup(it)) }
                } finally {
                    received.forEach { runCatching { Os.close(it) } }
                }
            }
            // fds can come with any read, the request's own bytes too: each read's are taken at once
            fun fill(bytes: ByteArray) {
                var got = 0
                while (got < bytes.size) {
                    left()
                    val n = input.read(bytes, got, bytes.size - got)
                    take()
                    if (n < 0) throw java.io.EOFException("spawn request ended at $got of ${bytes.size} bytes")
                    got += n
                }
            }
            // Until start() has them: closed on every way out before that, from the first byte on
            var handedOver = false
            try {
            val length = ByteArray(4).also { fill(it) }.let { java.nio.ByteBuffer.wrap(it).int }
            if (length !in 1..MAX_REQUEST_BYTES) {
                Log.w(TAG, "spawn request of $length bytes refused")
                return
            }
            val payload = ByteArray(length).also { fill(it) }
            val request = JSONObject(String(payload))
            if (request.has("fdchunks")) {
                // The hook sends its fds after the request, a chunk with each byte (hook/handoff.c)
                val total = (request.optJSONArray("fds")?.length() ?: 0) + (if (request.has("table")) 1 else 0)
                while (fds.size < total) {
                    left()
                    if (input.read() < 0) throw java.io.EOFException("fds ended at ${fds.size} of $total")
                    take()
                }
            } else {
                take()
            }
            received()
            val argv = request.getJSONArray("argv").let { a -> List(a.length()) { a.getString(it) } }
            val env = LinkedHashMap<String, String>()
            request.optJSONObject("env")?.let { o -> o.keys().forEach { env[it] = o.getString(it) } }
            request.optJSONArray("envlist")?.let { a ->
                for (i in 0 until a.length()) a.getString(i).split('=', limit = 2).let { if (it.size == 2) env[it[0]] = it[1] }
            }
            // What the hook told the program that asked (it may run in a worker itself) is not this one's
            env.keys.removeAll { it.startsWith("DDH_") }
            val cwd = request.optString("cwd", "/")
            val wait = request.optBoolean("wait", false)
            // A path without a slash names a file in the cwd, as execve() takes it, not one on PATH
            val file = request.optString("file", "").let { if (it.isNotEmpty() && '/' !in it) "./$it" else it }
            // The handoff table (the hook's) comes last among the fds; the rest go to these numbers.
            val tableIndex = request.optInt("table", -1)
            val numbers = request.optJSONArray("fds")?.let { a -> IntArray(a.length()) { a.getInt(it) } } ?: IntArray(3) { it }
            val table = fds.getOrNull(tableIndex)?.takeIf { pfd ->
                runCatching { Os.readlink("/proc/self/fd/${pfd.fd}") }.getOrNull()?.contains("ddnatv-handoff") == true
            }
            val slot = request.optInt("slot", -1)
            val parent = request.optInt("parent", -1)
            var programFds = fds.filterIndexed { i, _ -> i != tableIndex }
            var targets = numbers
            if (table != null && slot >= 0) {
                // The program reports its own exit status into the table (hook/handoff.c)
                val tableFd = (numbers.maxOrNull() ?: 2) + 1
                programFds = programFds + table
                targets = numbers + tableFd
                env["DDH_TABLE"] = "$tableFd:$slot:$parent:${request.optInt("child", -1)}"
            }
            val root = env["DDNATV_ROOT"]?.let(::File)
            val out = client.outputStream
            if (root == null || argv.isEmpty()) {
                out.write("error no guest root or program\n".toByteArray())
                return
            }
            prepareHandoffEnvironment(env, root, file, argv)
            val shell = listOf("/usr/bin/bash", "/bin/bash").first { File(root, it.removePrefix("/")).isFile }
            val args = spawnArgs(cwd, file, argv)
            val command = NativeGuest.command(root, shell, args)
            env["DDNATV_REAL_EXE"] = File(root, shell.removePrefix("/")).path
            // The hook restores these in the program (tools/nativeguest/hook/handoff.c).
            if (request.has("sigign")) env["DDH_SIGIGN"] = request.getLong("sigign").toString()
            if (request.has("nofile")) {
                env["DDH_NOFILE"] = request.getLong("nofile").toString() +
                    (if (request.has("nofilemax")) ":" + request.getLong("nofilemax") else "")
            }
            if (request.has("umask")) env["DDH_UMASK"] = request.getLong("umask").toString()
            if (request.has("pgid")) env["DDH_PGID"] = request.getLong("pgid").toString()
            if (request.has("anchor")) env["DDH_ANCHOR"] = request.getLong("anchor").toString()
            if (request.has("pstart")) env["DDH_PSTART"] = request.getLong("pstart").toString()
            if (request.has("astart")) env["DDH_ASTART"] = request.getLong("astart").toString()
            env["DDH_SIGMASK"] = request.optLong("sigmask", 0L).toString()
            // The shell above: the hook restores nothing there (bash changes its own signal mask),
            // only in the program it execs, which no longer has this.
            env["DDH_WRAPPER"] = "1"
            // The worker's shell places the program's fds (PLACE_FDS), not the worker before its exec.
            env[GuestWorker.DEFER_FDS_VAR] = "1"
            val child = request.optInt("child", -1)
            val exited = CountDownLatch(1)
            var status = -1
            var worker = -1
            // The hook answers the pid with "go" (ack): without it (it died, or gave up and runs the
            // program itself) the worker must not run it too.
            val ack = request.optBoolean("ack", false)
            var answered = false
            // the hook's last word, sent once the worker has taken the program on and before it runs it
            var confirmedToHook = false
            // The session whose guest asks, not the latest: a new session can start (serve()) while an
            // older one's guests are still sending, and that older one's teardown must find its programs.
            // A request that names none is refused (start() runs nothing for session 0): the hook and
            // droiddeck-spawn always name it, and which session's it is cannot be told otherwise.
            val owner = ownerOf(request.optInt("session", 0).coerceAtLeast(0))
            // The sender is the forked child (or droiddeck-spawn): its priority and CPU affinity are what the program would inherit.
            val peerPid = client.peerCredentials.pid
            val nice = runCatching { Process.getThreadPriority(peerPid) }.getOrDefault(Process.THREAD_PRIORITY_DEFAULT)
            val affinity = if (peerPid > 0) runCatching { com.droiddeck.launcher.session.ThreadSignals.getAffinity(peerPid) }.getOrNull() else null
            val testWorker = FrameAcquireWorkerProbe.match(owner, root, file, argv, ack)
            val pid = start(app, command, env.map { (k, v) -> "$k=$v" }, programFds, targets, true, owner = owner, nice = nice, affinity = affinity, onExit = { code ->
                if (testWorker != null && worker > 1) FrameAcquireWorkerProbe.revoke(owner, worker)
                status = code
                if (table != null && slot >= 0) reportExit(table, slot, code, parent, child, worker)
                exited.countDown()
            }, confirmed = {
                val confirmed = !ack || runCatching {
                    out.write("ok\n".toByteArray())
                    out.flush()
                    confirmedToHook = true
                }.isSuccess
                confirmed
            }, commit = { started ->
                worker = started
                if (!ack) return@start true
                runCatching {
                    out.write("pid $started\n".toByteArray())
                    out.flush()
                    answered = true
                    client.soTimeout = ACK_TIMEOUT_MS
                    // the whole line: a hook whose write stopped short treats it as failed and runs the program itself
                    val line = StringBuilder()
                    var ended = false
                    while (!ended) {
                        val c = input.read()
                        if (c < 0) break
                        if (c == '\n'.code) ended = true else line.append(c.toChar())
                    }
                    ended && line.toString() == "go"
                }.getOrDefault(false)
            }, testWorker = testWorker)
            if (pid <= 0 && testWorker != null && worker > 1) FrameAcquireWorkerProbe.revoke(owner, worker)
            handedOver = true
            programFds.filter { it !== table }.forEach { runCatching { it.close() } }
            if (pid <= 0) table?.let { runCatching { it.close() } }
            if (!answered) {
                out.write(if (pid > 0) "pid $pid\n".toByteArray() else "error no worker\n".toByteArray())
                out.flush()
            } else if (!confirmedToHook) {
                // nothing runs it in a worker: the hook runs it itself
                runCatching { out.write("error not started\n".toByteArray()); out.flush() }
            }
            if (pid > 0 && wait) {
                exited.await()
                // droiddeck-spawn exits with this: an exit code, or 128 plus the signal
                val code = if (status < 0) 1 else if (status and 0x7f == 0) (status shr 8) and 0xff else 128 + (status and 0x7f)
                out.write("exit $code\n".toByteArray())
                out.flush()
            }
            } finally {
                if (!handedOver) fds.forEach { runCatching { it.close() } }
            }
        }
    }

    // Layout of the hook's table (tools/nativeguest/hook/handoff.c): a 64-byte header, then 64-byte
    // entries of int32 child, real, parent, state, ..., and at 32 the app's report: int32 status, child.
    // The report is one 8-byte write tagged with the child it is for; only the hook changes an
    // entry's state, so a report that lands after the entry went to another child is ignored there.
    private fun reportExit(table: ParcelFileDescriptor, slot: Int, status: Int, parent: Int, child: Int, worker: Int) {
        runCatching {
            val entry = 64L + slot * 64L
            val head = java.nio.ByteBuffer.allocate(16).order(java.nio.ByteOrder.nativeOrder())
            Os.pread(table.fileDescriptor, head, entry)
            val real = head.getInt(4)
            val state = head.getInt(12)
            // Also while the hook holds the entry (TAKEN) or has already guessed its end (EXITED):
            // the report is for this child only, and wins over the timeout's guess (ddh_status)
            if (head.getInt(0) != child || head.getInt(8) != parent || (real != 0 && real != worker) || state !in 1..4)
                return@runCatching
            // An exit Android has no record of is reported as a failure, not as a signal.
            val report = java.nio.ByteBuffer.allocate(8).order(java.nio.ByteOrder.nativeOrder())
                .putInt(0, if (status < 0) 1 shl 8 else status).putInt(4, child)
            Os.pwrite(table.fileDescriptor, report, entry + 32)
            if (parent > 0) Process.sendSignal(parent, OsConstants.SIGCHLD)
        }.onFailure { Log.w(TAG, "could not report an exit to the guest's parent", it) }
        runCatching { table.close() }
    }
}
