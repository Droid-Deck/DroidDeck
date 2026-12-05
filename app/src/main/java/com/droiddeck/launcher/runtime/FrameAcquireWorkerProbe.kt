package com.droiddeck.launcher.runtime

import android.content.Context
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.util.Log
import com.droiddeck.launcher.session.NoSteamLaunch
import com.droiddeck.launcher.wayland.WaylandCompositor
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.MessageDigest

/** One app-issued Steam session and one attested Gamescope worker. This is not an
 * isolation boundary against arbitrary code already running as the Android app UID. */
internal object FrameAcquireWorkerProbe {
    private const val SESSION_SCRIPT = "/usr/local/bin/droiddeck-session"
    private const val PATH = "/usr/local/bin/gamescope"
    private const val CAPABILITY = "linuxfs/usr/local/share/droiddeck/gamescope-producer-acquire-v1"
    internal const val GAMESCOPE_ENABLE = "GAMESCOPE_DROIDDECK_PRODUCER_ACQUIRE=1"
    internal const val GAME_ENABLE = "DROIDDECK_GAME_DROIDDECK_GAME_FRAME_ACQUIRE=1"
    private const val MAX_BINARY_BYTES = 32L * 1024L * 1024L
    internal const val RECEIPT_TAG = 0x44445046
    internal const val RECEIPT_BYTES = Int.SIZE_BYTES + Long.SIZE_BYTES
    private const val TTL_MS = 90_000L

    internal data class Ticket(
        val owner: Int, val root: File, val configuredRoot: File, val binary: File,
        val expected: ByteArray, val expires: Long, val command: List<String>,
    )
    internal data class Qualified(val ticket: Ticket, val dev: Long, val ino: Long, val mtime: Long, val ctime: Long)
    private var intent: Ticket? = null
    private var nativeOwner = 0
    private var nativePid = 0

    private enum class Stage { ARM, MATCH, PUBLISH }
    private enum class Reason {
        ENABLED, MATCH_ACK, MATCH_OWNER, MATCH_EXPIRED, MATCH_PATH, MATCH_ROOT,
        MATCH_ARGV, MATCH_FILE, MATCH_DIGEST, QUALIFIED, PUBLISH_TICKET, PUBLISH_RESTAT,
        PUBLISH_NATIVE, PUBLISH_RECEIPT, RESERVED
    }
    private val reported = mutableSetOf<Stage>()
    @Synchronized private fun breadcrumb(stage: Stage, reason: Reason) {
        if (reported.add(stage)) Log.i("FrameAcquireWorkerProbe", "worker_admission=" + reason.name)
    }

    internal fun validEnvironment(agentEnvironment: List<String>, customEnvironment: List<String>): Boolean {
        // AgentEnv supplies a replacement PATH whenever any executable override is staged.
        // Custom env is user-editable, including names not known to this build; it is not a trust root.
        return agentEnvironment.isEmpty() && customEnvironment.isEmpty()
    }

    fun available(context: Context): Boolean =
        android.os.Build.VERSION.SDK_INT >= 30 && com.droiddeck.launcher.core.DeviceSupport.adreno() &&
            runCatching { context.assets.open(CAPABILITY).use { it.readBytes().decodeToString() } }
                .getOrNull() == "droiddeck-producer-acquire-v1\n"

    private fun digest(input: InputStream, maxBytes: Long): ByteArray {
        val out = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        var size = 0L
        while (true) {
            val n = input.read(buffer)
            if (n == -1) break
            require(n > 0)
            size += n
            require(size <= maxBytes)
            out.update(buffer, 0, n)
        }
        require(size > 0)
        return out.digest()
    }

    // Compute asset identity outside SessionService's stop lock and before a worker
    // exists. The resulting ticket still has to be assigned to that exact owner.
    private const val STEAM_RUN_PREFIX = "steam://rungameid/"

    internal fun permittedLaunch(url: String?, frontendGame: Boolean): Boolean =
        if (url == null) !frontendGame else frontendGame && url.startsWith(STEAM_RUN_PREFIX) &&
            com.droiddeck.launcher.frontend.GameLaunchLink.validId(url.removePrefix(STEAM_RUN_PREFIX))

    internal fun directProtonCommand(gameId: String?, program: String?, args: List<String>): List<String>? {
        if (program != NoSteamLaunch.PROTON_RUN ||
            gameId?.toUIntOrNull()?.let { it != 0U && it.toString() == gameId } != true ||
            args.getOrNull(0) != "--app" || args.getOrNull(1) != gameId) return null
        if (args.size != 2) {
            if ((args.size != 6 && args.size != 8) || args[2] != "--dir" || !args[3].startsWith('/') ||
                (args.size == 8 && args[4] != "--options") || args[args.lastIndex - 1] != "--" ||
                !args.last().startsWith('/') || !args.last().endsWith(".exe", ignoreCase = true)) return null
        }
        return listOf("run", NoSteamLaunch.PROTON_RUN) + args
    }

    private fun prepare(context: Context, command: List<String>): Ticket? {
        if (!available(context) || !WaylandCompositor.frameWorkerProbeEnabled()) return null
        return runCatching {
            val configuredRoot = LinuxRuntime.rootDir(context).absoluteFile
            val root = configuredRoot.canonicalFile
            val file = File(root.path + PATH)
            require(file.canonicalFile == file && Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS))
            val script = File(root.path + SESSION_SCRIPT)
            require(exactSessionScript(SESSION_SCRIPT, root, configuredRoot))
            val stagedScript = script.inputStream().use { digest(it, 1024L * 1024L) }
            val signedScript = context.assets.open("linuxfs" + SESSION_SCRIPT).use { digest(it, 1024L * 1024L) }
            require(MessageDigest.isEqual(stagedScript, signedScript))
            if (command.first() == "run") {
                val launcher = File(root.path + NoSteamLaunch.PROTON_RUN)
                require(launcher.canonicalFile == launcher && Files.isRegularFile(launcher.toPath(), NOFOLLOW_LINKS))
                val staged = launcher.inputStream().use { digest(it, 1024L * 1024L) }
                val signed = context.assets.open("linuxfs" + NoSteamLaunch.PROTON_RUN).use { digest(it, 1024L * 1024L) }
                require(MessageDigest.isEqual(staged, signed))
            }
            val expected = context.assets.open("linuxfs" + PATH).use { digest(it, MAX_BINARY_BYTES) }
            Ticket(0, root, configuredRoot, file, expected, SystemClock.elapsedRealtime() + TTL_MS, command)
        }.getOrNull()
    }

    internal fun prepare(context: Context, steamGameUrl: String?, frontendGame: Boolean): Ticket? =
        if (permittedLaunch(steamGameUrl, frontendGame)) prepare(context, listOf("steam") + listOfNotNull(steamGameUrl)) else null

    internal fun prepareDirect(context: Context, gameId: String?, program: String?, args: List<String>): Ticket? =
        directProtonCommand(gameId, program, args)?.let { prepare(context, it) }

    @Synchronized fun arm(owner: Int, prepared: Ticket): Boolean {
        if (owner <= 0 || SystemClock.elapsedRealtime() >= prepared.expires) return false
        reported.clear()
        intent = prepared.copy(owner = owner)
        breadcrumb(Stage.ARM, Reason.ENABLED)
        return true
    }

    /** Native shebang handling can give Bash the staged host filename as its $0. */
    internal fun exactSessionScript(token: String, root: File, configuredRoot: File): Boolean {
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

    internal fun exactGamescopeArgs(
        argv: List<String>, command: List<String> = listOf("steam"), script: (String) -> Boolean,
    ): Boolean {
        if (argv.firstOrNull() !in listOf("gamescope", PATH)) return false
        val delimiter = argv.indexOf("--")
        if (delimiter < 4 || argv.size != delimiter + 2 + command.size ||
            !script(argv[delimiter + 1]) || argv.subList(delimiter + 2, argv.size) != command) return false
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
            !exactGamescopeArgs(argv, t.command) { exactSessionScript(it, t.root, t.configuredRoot) } -> Reason.MATCH_ARGV
            else -> null
        }
        if (rejection != null) {
            if (candidate) breadcrumb(Stage.MATCH, rejection)
            return null
        }
        // Hash an actual descriptor rather than two pathname opens. Check both the
        // descriptor and pathname identity; a race or substituted executable denies the grant.
        val qualified = runCatching {
            require(t.binary.canonicalFile == t.binary)
            val before = Os.lstat(t.binary.path)
            require(OsConstants.S_ISREG(before.st_mode) && before.st_size in 1..MAX_BINARY_BYTES)
            val fd = Os.open(t.binary.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC, 0)
            val sum = try {
                require(stillSame(before, Os.fstat(fd)))
                android.os.ParcelFileDescriptor.AutoCloseInputStream(android.os.ParcelFileDescriptor.dup(fd)).use {
                    digest(it, MAX_BINARY_BYTES)
                }.also { require(stillSame(before, Os.fstat(fd))) }
            } finally {
                Os.close(fd)
            }
            val after = Os.lstat(t.binary.path)
            require(stillSame(before, after))
            if (!MessageDigest.isEqual(sum, t.expected)) {
                breadcrumb(Stage.MATCH, Reason.MATCH_DIGEST)
                return null
            }
            Qualified(t, after.st_dev, after.st_ino, after.st_mtime, after.st_ctime)
        }.getOrNull()
        breadcrumb(Stage.MATCH, if (qualified == null) Reason.MATCH_FILE else Reason.QUALIFIED)
        return qualified
    }

    private fun stillSame(a: android.system.StructStat, b: android.system.StructStat): Boolean =
        a.st_dev == b.st_dev && a.st_ino == b.st_ino && a.st_size == b.st_size &&
            a.st_mtime == b.st_mtime && a.st_ctime == b.st_ctime &&
            OsConstants.S_ISREG(b.st_mode)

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
            require(OsConstants.S_ISREG(st.st_mode) && st.st_dev == q.dev && st.st_ino == q.ino &&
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
