package com.droiddeck.launcher.runtime

import android.content.Context
import android.os.SystemClock
import android.system.Os
import com.droiddeck.launcher.wayland.WaylandCompositor
import java.io.File
import java.security.MessageDigest

/** Local paired fixture only, not a boundary against arbitrary code in the app's UID. */
internal object FrameAcquireWorkerProbe {
    private const val PATH = "/opt/droiddeck-agent/bin/gamescope"
    private const val TEST_INTENT = "DD_THOR_WORKER_ACQUIRE_TEST=1"
    private const val SHA = "09a56e234ac7605cae25ea0b69d02e2b04bc815bbb1a32bd5a61b64c11e88fdf"
    private const val SIZE = 4272072L
    private const val TTL_MS = 600_000L

    internal data class Ticket(val owner: Int, val root: File, val binary: File, val expires: Long)
    internal data class Qualified(val ticket: Ticket, val dev: Long, val ino: Long, val mtime: Long, val ctime: Long)
    private var intent: Ticket? = null
    private var nativeOwner = 0
    private var nativePid = 0

    @Synchronized fun arm(context: Context, owner: Int, agentEnvironment: List<String>) {
        intent = null
        if (owner <= 0 || TEST_INTENT !in agentEnvironment ||
            !WaylandCompositor.frameWorkerProbeEnabled()) return
        intent = runCatching {
            val root = LinuxRuntime.rootDir(context).canonicalFile
            val file = File(root.path + PATH)
            require(file.canonicalFile == file && file.isFile && file.length() == SIZE)
            Ticket(owner, root, file, SystemClock.elapsedRealtime() + TTL_MS)
        }.getOrNull()
    }

    internal fun exactGamescopeArgs(argv: List<String>): Boolean {
        if (argv.firstOrNull() !in listOf("gamescope", PATH)) return false
        val delimiter = argv.indexOf("--")
        if (delimiter < 4 || argv.getOrNull(delimiter + 1) != "/usr/local/bin/droiddeck-session" ||
            argv.getOrNull(delimiter + 2) != "steam") return false
        if (argv.size != delimiter + 3) return false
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
        if (!ack || t.owner != owner || SystemClock.elapsedRealtime() >= t.expires || file != PATH ||
            runCatching { root.canonicalFile }.getOrNull() != t.root) return null
        if (!exactGamescopeArgs(argv)) return null
        // Hash outside the worker handshake and authorizing lock.
        return runCatching {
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
            require(digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) } == SHA)
            Qualified(t, after.st_dev, after.st_ino, after.st_mtime, after.st_ctime)
        }.getOrNull()
    }

    /** Runs just before the final GO byte. Failure never changes ordinary launch. */
    @Synchronized fun publish(q: Qualified, pid: Int) {
        val t = q.ticket
        if (intent !== t || pid <= 1 || SystemClock.elapsedRealtime() >= t.expires) return
        intent = null // At most one candidate per explicitly armed session.
        runCatching {
            val st = Os.lstat(t.binary.path)
            require(st.st_size == SIZE && st.st_dev == q.dev && st.st_ino == q.ino &&
                st.st_mtime == q.mtime && st.st_ctime == q.ctime)
            if (WaylandCompositor.frameWorkerProbeGrant(t.owner, pid, t.expires, t.binary.path, st.st_dev, st.st_ino)) {
                nativeOwner = t.owner
                nativePid = pid
            }
        }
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
