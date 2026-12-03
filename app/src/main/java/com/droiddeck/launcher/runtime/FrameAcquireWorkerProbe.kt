package com.droiddeck.launcher.runtime

import android.content.Context
import android.os.SystemClock
import android.system.Os
import android.util.Log
import com.droiddeck.launcher.wayland.WaylandCompositor
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.MessageDigest

/** Local paired fixture only, not a boundary against arbitrary code in the app's UID. */
internal object FrameAcquireWorkerProbe {
    private const val SESSION_SCRIPT = "/usr/local/bin/droiddeck-session"
    private const val PATH = "/opt/droiddeck-agent/bin/gamescope"
    private const val TEST_INTENT = "DD_THOR_WORKER_ACQUIRE_TEST=1"
    private const val SHA = "09a56e234ac7605cae25ea0b69d02e2b04bc815bbb1a32bd5a61b64c11e88fdf"
    private const val SIZE = 4272072L
    internal const val RECEIPT_TAG = 0x44445046
    internal const val RECEIPT_BYTES = Int.SIZE_BYTES + Long.SIZE_BYTES
    private const val TTL_MS = 600_000L

    internal data class Ticket(val owner: Int, val root: File, val configuredRoot: File, val binary: File, val expires: Long)
    internal data class Qualified(val ticket: Ticket, val dev: Long, val ino: Long, val mtime: Long, val ctime: Long)
    private var intent: Ticket? = null
    private var nativeOwner = 0
    private var nativePid = 0

    private enum class Stage { ARM, MATCH, PUBLISH }
    private enum class Reason {
        ENABLED, ARM_FILE, MATCH_ACK, MATCH_OWNER, MATCH_EXPIRED, MATCH_PATH, MATCH_ROOT,
        MATCH_ARGV, MATCH_FILE, MATCH_DIGEST, QUALIFIED, PUBLISH_TICKET, PUBLISH_RESTAT,
        PUBLISH_NATIVE, PUBLISH_RECEIPT, RESERVED
    }
    private val reported = mutableSetOf<Stage>()
    @Synchronized private fun breadcrumb(stage: Stage, reason: Reason) {
        if (reported.add(stage)) Log.i("FrameAcquireWorkerProbe", "worker_admission=" + reason.name)
    }

    @Synchronized fun arm(context: Context, owner: Int, agentEnvironment: List<String>) {
        intent = null
        if (owner <= 0 || TEST_INTENT !in agentEnvironment ||
            !WaylandCompositor.frameWorkerProbeEnabled()) return
        reported.clear()
        intent = runCatching {
            val configuredRoot = LinuxRuntime.rootDir(context).absoluteFile
            val root = configuredRoot.canonicalFile
            val file = File(root.path + PATH)
            require(file.canonicalFile == file && file.isFile && file.length() == SIZE)
            Ticket(owner, root, configuredRoot, file, SystemClock.elapsedRealtime() + TTL_MS)
        }.getOrNull()
        breadcrumb(Stage.ARM, if (intent == null) Reason.ARM_FILE else Reason.ENABLED)
    }

    /** Native shebang handling can give Bash the staged host filename as its $0. */
    internal fun exactSteamScript(token: String, root: File, configuredRoot: File): Boolean {
        if (token != SESSION_SCRIPT && token != root.path + SESSION_SCRIPT &&
            token != configuredRoot.path + SESSION_SCRIPT) return false
        return runCatching {
            val expected = File(root.path + SESSION_SCRIPT)
            val supplied = if (token == SESSION_SCRIPT) expected else File(token)
            // Reject symlinks within the authorized root, including a symlink replacing the script.
            // Android's configured root itself may be an alias of its app-issued canonical root.
            require(configuredRoot.canonicalFile == root && expected.canonicalFile == expected &&
                supplied.canonicalFile == expected &&
                Files.isRegularFile(expected.toPath(), NOFOLLOW_LINKS) &&
                Files.isRegularFile(supplied.toPath(), NOFOLLOW_LINKS))
            Files.isSameFile(supplied.toPath(), expected.toPath())
        }.getOrDefault(false)
    }

    internal fun exactGamescopeArgs(argv: List<String>, script: (String) -> Boolean): Boolean {
        if (argv.firstOrNull() !in listOf("gamescope", PATH)) return false
        val delimiter = argv.indexOf("--")
        if (delimiter < 4 || argv.size != delimiter + 3 || argv[delimiter + 2] != "steam" ||
            !script(argv[delimiter + 1])) return false
        val opts = argv.subList(1, delimiter)
        if (opts.take(4) != listOf("--backend", "wayland", "--expose-wayland", "-f")) return false
        val dimensions = setOf("-W", "-H", "-w", "-h")
        val seen = mutableSetOf<String>()
        var i = 4
        while (i < opts.size) {
            val option = opts[i++]
            if (!seen.add(option)) return false
            when (option) {
                "-e", "--hdr-enabled", "--mangoapp" -> Unit
                "-S" -> if (opts.getOrNull(i++) != "stretch") return false
                "--default-touch-mode" -> if (opts.getOrNull(i++) != "4") return false
                "-W", "-H", "-w", "-h", "-r", "--xwayland-count" -> {
                    val value = opts.getOrNull(i++) ?: return false
                    if (value.length !in 1..6 || value.any { it !in '0'..'9' } ||
                        value.toIntOrNull()?.let { it > 0 } != true) return false
                }
                else -> return false
            }
        }
        return seen.containsAll(dimensions)
    }

    fun match(owner: Int, root: File, file: String, argv: List<String>, ack: Boolean): Qualified? {
        val t = synchronized(this) { intent } ?: return null
        // Startup's --version worker and unrelated workers must not consume the one diagnostic.
        val candidate = "--version" !in argv && (file.substringAfterLast('/') == "gamescope" ||
            argv.firstOrNull()?.substringAfterLast('/') == "gamescope")
        val rejection = when {
            !ack -> Reason.MATCH_ACK
            t.owner != owner -> Reason.MATCH_OWNER
            SystemClock.elapsedRealtime() >= t.expires -> Reason.MATCH_EXPIRED
            file != PATH -> Reason.MATCH_PATH
            runCatching { root.canonicalFile }.getOrNull() != t.root -> Reason.MATCH_ROOT
            !exactGamescopeArgs(argv) { exactSteamScript(it, t.root, t.configuredRoot) } -> Reason.MATCH_ARGV
            else -> null
        }
        if (rejection != null) {
            if (candidate) breadcrumb(Stage.MATCH, rejection)
            return null
        }
        // Hash outside the worker handshake and authorizing lock.
        val qualified = runCatching {
            require(t.binary.canonicalFile == t.binary)
            val before = Os.stat(t.binary.path)
            require(before.st_size == SIZE)
            val digest = MessageDigest.getInstance("SHA-256")
            t.binary.inputStream().use { file ->
                val bytes = ByteArray(65536)
                while (true) {
                    val n = file.read(bytes)
                    if (n < 0) break
                    digest.update(bytes, 0, n)
                }
            }
            val after = Os.stat(t.binary.path)
            require(before.st_dev == after.st_dev && before.st_ino == after.st_ino &&
                before.st_size == after.st_size && before.st_mtime == after.st_mtime &&
                before.st_ctime == after.st_ctime)
            if (digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) } != SHA) {
                breadcrumb(Stage.MATCH, Reason.MATCH_DIGEST)
                return null
            }
            Qualified(t, after.st_dev, after.st_ino, after.st_mtime, after.st_ctime)
        }.getOrNull()
        breadcrumb(Stage.MATCH, if (qualified == null) Reason.MATCH_FILE else Reason.QUALIFIED)
        return qualified
    }

    internal fun validReceipt(pid: Int, workerPid: Int, ticks: Long, bytes: Int): Long =
        if (pid > 1 && pid == workerPid && ticks > 0 && bytes == RECEIPT_BYTES) ticks else 0L

    internal fun parseSelfStat(stat: String, pid: Int): Long {
        if (pid <= 1 || !stat.startsWith("$pid (")) return 0L
        val comm = stat.lastIndexOf(')')
        if (comm < 3 || stat.getOrNull(comm + 1) != ' ') return 0L
        val fields = stat.substring(comm + 2).split(' ').filter { it.isNotEmpty() }
        if (fields.firstOrNull()?.length != 1 || fields.size < 21) return 0L
        val value = fields[19] // field 22 from field 3 (the single-character task state).
        return value.takeIf { it.isNotEmpty() && it.all { ch -> ch in '0'..'9' } }
            ?.toLongOrNull()?.takeIf { it > 0 } ?: 0L
    }

    internal fun selfStartTicks(pid: Int): Long = runCatching {
        File("/proc/self/stat").inputStream().use { input ->
            val bytes = ByteArray(4096)
            var used = 0
            while (used < bytes.size) {
                val n = input.read(bytes, used, bytes.size - used)
                if (n < 0) break
                if (n == 0) return@runCatching 0L
                used += n
            }
            if (used == bytes.size || used == 0 || bytes[used-1] != '\n'.code.toByte()) 0L
            else parseSelfStat(String(bytes, 0, used, Charsets.US_ASCII), pid)
        }
    }.getOrDefault(0L)

    /** Runs just before the final GO byte. Failure never changes ordinary launch. */
    @Synchronized fun publish(q: Qualified, pid: Int, startTicks: Long) {
        val t = q.ticket
        if (intent !== t || pid <= 1 || SystemClock.elapsedRealtime() >= t.expires) {
            if (intent === t) breadcrumb(Stage.PUBLISH, Reason.PUBLISH_TICKET)
            return
        }
        intent = null // At most one candidate per explicitly armed session.
        if (startTicks <= 0L) {
            breadcrumb(Stage.PUBLISH, Reason.PUBLISH_RECEIPT)
            return
        }
        val status = runCatching {
            val st = Os.lstat(t.binary.path)
            require(st.st_size == SIZE && st.st_dev == q.dev && st.st_ino == q.ino &&
                st.st_mtime == q.mtime && st.st_ctime == q.ctime)
            if (WaylandCompositor.frameWorkerProbeGrant(t.owner, pid, t.expires, t.binary.path, st.st_dev, st.st_ino, startTicks)) {
                nativeOwner = t.owner
                nativePid = pid
                Reason.RESERVED
            } else Reason.PUBLISH_NATIVE
        }.getOrDefault(Reason.PUBLISH_RESTAT)
        breadcrumb(Stage.PUBLISH, status)
    }

    @Synchronized fun revoke(owner: Int, pid: Int = 0) {
        if (owner <= 0) return
        if (pid == 0 && intent?.owner == owner) intent = null
        if (nativeOwner == owner && (pid == 0 || pid == nativePid)) {
            WaylandCompositor.frameWorkerProbeRevoke(owner, pid)
            nativeOwner = 0
            nativePid = 0
        }
    }
}
