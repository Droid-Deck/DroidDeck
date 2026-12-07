package com.droiddeck.launcher.session

import android.content.Context
import android.util.Log
import com.droiddeck.launcher.runtime.LinuxRuntime
import com.droiddeck.launcher.runtime.NativeGuest
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * A whole Steam session saved to storage (tools/snapshot, docs/development/session-snapshots.md): every
 * guest process with its memory, open files and GPU state. One snapshot is kept; the next session either
 * restores it or deletes it.
 */
object SessionSnapshots {
    private const val TAG = "SessionSnapshots"
    /** Where snapshots live, as the guest sees it (ddsnap takes guest paths). */
    const val GUEST_DIR = "/var/lib/droiddeck-snapshots"
    private const val NAME = "session"
    private const val DUMP_TIMEOUT_MS = 10 * 60_000L
    private const val PROGRESS = "ddsnap: progress "
    private const val FRAME = "frame.jpg"

    /** Where the Vulkan shim of each process keeps the GPU memory it copied for the saved session. */
    private const val STAGE = "vk"

    data class Saved(val savedAt: Long, val spawnSession: Int, val gameId: String?, val gameTitle: String?, val bytes: Long, val frame: File?)

    /** The session's last picture (JPEG), set before a save is asked for; the save keeps it beside the snapshot. */
    @Volatile var pendingFrame: ByteArray? = null

    fun hostDir(context: Context): File = File(LinuxRuntime.rootDir(context), GUEST_DIR.removePrefix("/"))

    fun guestPath(): String = "$GUEST_DIR/$NAME"

    /** The saved session, or null when there is none or it is incomplete. */
    fun saved(context: Context): Saved? {
        val dir = File(hostDir(context), NAME)
        val meta = File(dir, "meta.json")
        if (!meta.isFile || !File(dir, "set").isFile) return null
        return runCatching {
            val o = JSONObject(meta.readText())
            // Saved processes map the guest's and the app's libraries as they were: another build of the
            // app stages others.
            if (o.optString("build") != com.droiddeck.launcher.BuildConfig.SOURCE_COMMIT) return null
            Saved(
                o.getLong("savedAt"), o.optInt("spawnSession", 0),
                o.optString("gameId").takeIf { it.isNotEmpty() }, o.optString("gameTitle").takeIf { it.isNotEmpty() },
                o.optLong("bytes", 0L), File(dir, FRAME).takeIf { it.isFile },
            )
        }.getOrNull()
    }

    /** Deletes the saved session (starting fresh, or after a restore that failed). */
    fun purge(context: Context) {
        val dir = hostDir(context)
        File(dir, NAME).deleteRecursively()
        File(dir, "$NAME.new").deleteRecursively()
        File(dir, STAGE).deleteRecursively()
        Log.i(TAG, "saved session deleted")
    }

    /**
     * Saves the running session and ends its processes. [root] is the pid the session was started as,
     * [spawnSession] the number its programs name when they ask the app for workers. Returns null on
     * success, else why it failed (the session is then still running, or partly ended).
     */
    fun save(context: Context, root: Int, spawnSession: Int, gameId: String?, gameTitle: String?, onProgress: (Float) -> Unit = {}): String? {
        val rootfs = LinuxRuntime.rootDir(context)
        if (!NativeGuest.available(rootfs)) return "the native userland is not available"
        val base = hostDir(context).apply { mkdirs() }
        val fresh = File(base, "$NAME.new").apply { deleteRecursively() }
        val argv = mutableListOf("/usr/local/bin/ddsnap", "dump", "$GUEST_DIR/$NAME.new", "--kill", "--session")
        if (root > 0) argv += listOf("--root", root.toString())
        val started = System.nanoTime()
        val startedAt = System.currentTimeMillis()
        val process = try {
            NativeGuest.builder(rootfs, "/", argv, linkedMapOf("DDSNAP_VERBOSE" to "1"), emptyList())
                .redirectErrorStream(true).start()
        } catch (e: Exception) {
            return "ddsnap did not start: ${e.message}"
        }
        val output = StringBuilder()
        val reader = Thread {
            process.inputStream.bufferedReader().forEachLine { line ->
                if (line.startsWith(PROGRESS)) {
                    val counts = line.removePrefix(PROGRESS).trim().split(' ').mapNotNull { it.toIntOrNull() }
                    if (counts.size == 2 && counts[1] > 0) onProgress(counts[0].toFloat() / counts[1])
                } else if (output.length < 64 * 1024) output.append(line).append('\n')
            }
        }.apply { isDaemon = true; start() }
        val finished = process.waitFor(DUMP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        if (!finished) process.destroyForcibly().waitFor()
        reader.join(2000)
        val ms = (System.nanoTime() - started) / 1_000_000
        output.lines().filter { it.startsWith("ddsnap:") || it.contains("GPU state") }.forEach { Log.i(TAG, it) }
        runCatching { File(base, "dump.log").writeText(output.toString()) }
        if (!finished || process.exitValue() != 0) {
            fresh.deleteRecursively()
            val why = output.lines().lastOrNull { it.startsWith("ddsnap:") } ?: "exit ${if (finished) process.exitValue() else "timeout"}"
            Log.w(TAG, "saving the session failed after $ms ms: $why")
            return why
        }
        val bytes = fresh.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        File(fresh, "meta.json").writeText(
            JSONObject()
                .put("build", com.droiddeck.launcher.BuildConfig.SOURCE_COMMIT)
                .put("savedAt", System.currentTimeMillis())
                .put("spawnSession", spawnSession)
                .put("gameId", gameId ?: "")
                .put("gameTitle", gameTitle ?: "")
                .put("bytes", bytes)
                .toString(),
        )
        pendingFrame?.let { runCatching { File(fresh, FRAME).writeBytes(it) } }
        pendingFrame = null
        val current = File(base, NAME)
        current.deleteRecursively()
        if (!fresh.renameTo(current)) return "the snapshot could not be put in place"
        File(base, STAGE).listFiles()?.filter { it.lastModified() < startedAt - 60_000 }?.forEach { it.delete() }
        Log.i(TAG, "session saved in $ms ms: ${bytes / (1024 * 1024)} MiB")
        return null
    }
}
