package com.droiddeck.launcher.session

import android.content.Context
import android.util.Log
import com.droiddeck.launcher.runtime.LinuxRuntime
import com.droiddeck.launcher.runtime.NativeGuest
import com.droiddeck.launcher.runtime.SessionMounts
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Whole Steam sessions saved to storage (tools/snapshot, docs/development/session-snapshots.md): every
 * guest process with its memory, open files and GPU state. Each freeze of a new session gets a slot of its
 * own, kept until the user discards it; a thawed session frozen again takes the place of the slot it came
 * from.
 */
object SessionSnapshots {
    private const val TAG = "SessionSnapshots"
    /** Where snapshots live, as the guest sees it (ddsnap takes guest paths). */
    const val GUEST_DIR = "/var/lib/droiddeck-snapshots"
    private const val DUMP_TIMEOUT_MS = 10 * 60_000L
    private const val PROGRESS = "ddsnap: progress "
    private const val FRAME = "frame.jpg"

    /**
     * Where the Vulkan shim of each process keeps the GPU memory it copied: the running session's programs
     * were started with this path. A frozen session's copy is kept in its slot, and this is a link to it
     * while that session is thawed.
     */
    private const val STAGE = "vk"
    private val lock = Any()

    /**
     * The slot the running session was thawed from. Its files are read while the session comes up, and its
     * staged GPU memory is where the session's programs write at the next freeze: it cannot be discarded.
     */
    @Volatile var held: String? = null
        set(value) {
            synchronized(lock) {
                field = value
                cancelledThaw = null
                replacedWhileHeld = null
                thawGen++
            }
        }

    // Counts the thaws and the slots put in place: a mark made for an earlier one is not made.
    @Volatile private var thawGen = 0

    /** What a mark for the slot held now is made for; read where its first frame is seen. */
    fun thawGeneration(): Int = thawGen

    // The held slot whose thaw was cancelled: a frame that arrives afterwards does not consume it.
    @Volatile private var cancelledThaw: String? = null

    // The held slot a freeze of the session that was thawed from it has put new files in: a first frame seen
    // before that, and reported after, does not mark the new snapshot.
    @Volatile private var replacedWhileHeld: String? = null

    // The slot a save is writing, from the start of its dump until it is in place or has failed.
    @Volatile private var saving: String? = null
    // The stage a new session's start moved out of its way while a save still had to take it (under lock).
    private var stageAside: File? = null
    // Set when that move failed and the stage was deleted before the save could take it (under lock).
    private var stageLost = false
    private var stageReplaced = false
    private var stagedBefore = emptyMap<String, Long>()
    internal var rename: (File, File) -> Boolean = { from, to -> from.renameTo(to) }

    data class Saved(
        val id: String, val savedAt: Long, val spawnSession: Int, val gameId: String?, val gameTitle: String?,
        val bytes: Long, val frame: File?, val keyboardLayout: String? = null,
    )

    /** The session's last picture (JPEG), set before a save is asked for; the save keeps it beside the snapshot. */
    @Volatile var pendingFrame: ByteArray? = null

    fun hostDir(context: Context): File = File(LinuxRuntime.rootDir(context), GUEST_DIR.removePrefix("/"))

    fun guestPath(id: String): String = "$GUEST_DIR/$id"

    // Staged only from an APK that carries them (SessionFiles' optional assets).
    private val TOOLS = listOf(
        "usr/local/bin/ddsnap", "usr/local/bin/ddwlrelay",
        "usr/local/lib/droiddeck-snapshot/libvkshim.so", "usr/local/lib/droiddeck-snapshot/vkshim_icd.json",
    )

    /** Whether the guest has what a save and a thaw run: without them a session cannot be frozen. */
    fun toolsStaged(context: Context): Boolean = LinuxRuntime.rootDir(context).let { root -> TOOLS.all { File(root, it).isFile } }

    /** Marked by the session script when the Wayland relay did not start: a thaw of the session could not show it. */
    const val NO_RELAY = "wlrelay-failed"

    /** Marked by the session script when Vulkan runs without the snapshot shim: its GPU state could not be saved. */
    const val NO_VKSHIM = "vkshim-failed"

    /** A slot for a session that was not thawed from one. */
    fun newSlot(): String = "f" + System.currentTimeMillis().toString(36)

    private const val USED = ".used"

    /**
     * A thawed game writes its GPU memory into its slot's own staging directory, so once it has run the slot is
     * no longer what was frozen. Freezing again replaces the slot and ending the session deletes it; this mark
     * is what remains if the app is killed in between, and the slot is then gone at the next start.
     */
    fun markUsed(context: Context, generation: Int = thawGen) {
        synchronized(lock) {
            val id = held ?: return
            if (generation != thawGen || cancelledThaw == id || replacedWhileHeld == id) return
            val base = hostDir(context)
            val marked = runCatching { File(base, "$id$USED").let { mark ->
                (mark.exists() || createMark(mark)).also { if (it) mark.writeText(read(File(base, id))?.savedAt?.toString().orEmpty()) }
            } }.getOrDefault(false)
            if (marked) return
            // Without the mark the slot would outlive a kill with its staged memory changed: take it out of
            // use the other way, by putting aside what says it can be thawed (a cancel puts it back).
            val invalidated = runCatching { File(base, "$id/meta.json").renameTo(File(base, "$id/$ASIDE")) }.getOrDefault(false)
            Log.w(TAG, "slot $id could not be marked as used; ${if (invalidated) "invalidated instead" else "left as it is"}")
        }
    }

    private const val ASIDE = "meta.json.aside"
    private const val REPLACED = ".old"
    private const val FRESH = ".new"

    private fun slotId(name: String) = name.removeSuffix(REPLACED).removeSuffix(FRESH)

    private fun isSlot(name: String) = name != STAGE && name == slotId(name)

    /** Makes the mark file; replaced where a test needs the write to fail. */
    internal var createMark: (File) -> Boolean = { it.createNewFile() }

    /** The thaw of the held slot was cancelled: it stays whole, and a mark an earlier first frame made is taken back. */
    fun thawCancelled(context: Context) {
        synchronized(lock) {
            val id = held ?: return
            cancelledThaw = id
            val base = hostDir(context)
            File(base, "$id$USED").delete()
            // what a failed mark put aside comes back: an accepted cancel leaves the slot whole
            File(base, "$id/$ASIDE").takeIf { it.exists() }?.renameTo(File(base, "$id/meta.json"))
        }
    }

    private fun usedUp(dir: File, savedAt: Long): Boolean {
        val mark = File(dir.parentFile, "${slotId(dir.name)}$USED")
        return mark.exists() && mark.readText().toLongOrNull().let { it == null || it == savedAt }
    }

    private fun read(dir: File, evenHeld: Boolean = false): Saved? {
        val meta = File(dir, "meta.json")
        if (!meta.isFile || !File(dir, "set").isFile) return null
        return runCatching {
            val o = JSONObject(meta.readText())
            // Saved processes map the guest's and the app's libraries as they were: another build of the
            // app stages others.
            if (o.optString("build") != com.droiddeck.launcher.BuildConfig.SOURCE_COMMIT) return null
            val savedAt = o.getLong("savedAt")
            if ((evenHeld || dir.name != held) && usedUp(dir, savedAt)) return null
            Saved(
                dir.name, savedAt, o.optInt("spawnSession", 0),
                o.optString("gameId").takeIf { it.isNotEmpty() }, o.optString("gameTitle").takeIf { it.isNotEmpty() },
                o.optLong("bytes", 0L), File(dir, FRAME).takeIf { it.isFile },
                o.optString("keyboardLayout").takeIf { it.isNotEmpty() },
            )
        }.getOrNull()
    }

    /** The frozen sessions that can be thawed, newest first. */
    fun all(context: Context): List<Saved> =
        (hostDir(context).listFiles() ?: emptyArray()).filter { it.isDirectory && isSlot(it.name) }
            .mapNotNull { read(it) }.sortedByDescending { it.savedAt }

    /** The frozen session in slot [id], or the newest one. A slot a save is replacing is not there to thaw. */
    fun saved(context: Context, id: String? = null): Saved? =
        if (id == null) all(context).firstOrNull { it.id != saving } else if (id == saving || !isSlot(id)) null else read(File(hostDir(context), id))

    /**
     * [saved], and the slot held in the same step: a Discard that runs between choosing a slot and holding it
     * would delete what the thaw is about to read. If the discard came first the slot is not there, and the
     * discard that comes after is refused.
     */
    fun reserve(context: Context, id: String? = null): Saved? = synchronized(lock) {
        saved(context, id).also { held = it?.id }
    }

    fun any(context: Context): Boolean = all(context).isNotEmpty()

    /**
     * Deletes the frozen session in slot [id] (discarded, moved on from, or thawed and not frozen again).
     * False when the slot is in use: the running session was thawed from it, or a save is writing it.
     */
    fun purge(context: Context, id: String): Boolean {
        synchronized(lock) {
            if (id == held || id == saving) {
                Log.i(TAG, "frozen session $id is in use and stays")
                return false
            }
            val base = hostDir(context)
            val stage = File(base, STAGE)
            if (runCatching { stage.canonicalFile == File(base, "$id/$STAGE").canonicalFile }.getOrDefault(false)) stage.delete()
            val spareGone = listOf(FRESH, REPLACED).map { File(base, "$id$it").deleteRecursively() }.all { it }
            val gone = File(base, id).deleteRecursively()
            // the marker is what keeps a half-deleted slot from being offered again
            if (!gone || !spareGone) {
                Log.w(TAG, "frozen session $id could not be deleted completely and stays hidden")
                return false
            }
            File(base, "$id$USED").delete()
            SessionMounts.forget(context, id)
            Log.i(TAG, "frozen session $id deleted")
            return true
        }
    }

    /**
     * Deletes the frozen sessions of [gameId], a game that was just started afresh: it changes caches in the
     * game's Wine prefix that the frozen processes have mapped, and their restore fails on the missing files.
     * The slot a running session was thawed from and one being saved stay. The ids deleted.
     */
    fun discardForGame(context: Context, gameId: String, generation: Int = thawGen): List<String> = synchronized(lock) {
        // under the lock that ending the session (held = null) takes: a deletion for a session that has ended
        // since, or for an earlier one, is refused whole
        if (generation != thawGen) return emptyList()
        val spare = hostDir(context).listFiles().orEmpty().filter { it.isDirectory && !isSlot(it.name) && it.name != STAGE }.mapNotNull { read(it) }
        val gone = (all(context) + spare).filter { it.gameId == gameId }.map { slotId(it.id) }.distinct()
            .filter { it != held && it != saving && purge(context, it) }
        if (gone.isNotEmpty()) Log.i(TAG, "game $gameId started again: frozen sessions $gone deleted")
        gone
    }

    /** Deletes what this build of the app cannot thaw: slots of other builds and saves that never finished. */
    fun sweep(context: Context) = synchronized(lock) {
        val waiting = settle(context)
        val kept = all(context).associate { it.id to it.savedAt }
        val busy = saving
        val aside = stageAside?.name
        (hostDir(context).listFiles() ?: emptyArray()).filter {
            it.isDirectory && it.name != STAGE && it.name !in kept && it.name !in waiting && it.name != held && it.name != aside &&
                (busy == null || (it.name != busy && it.name != "$busy.new" && it.name != "$busy$INPUT_SUFFIX")) &&
                !(it.name.endsWith(REPLACED) && !File(it.parentFile, it.name.removeSuffix(REPLACED)).exists())
        }.forEach {
            it.deleteRecursively()
            Log.i(TAG, "leftover ${it.name} deleted")
        }
        val pending = hostDir(context).listFiles().orEmpty().filter { it.isDirectory && !isSlot(it.name) }
            .mapTo(mutableSetOf()) { slotId(it.name) }
        SessionMounts.prune(context, kept, pending + listOfNotNull(busy, held))
        // the marks of slots that are gone
        (hostDir(context).listFiles() ?: emptyArray()).filter {
            it.isFile && it.name.endsWith(USED) && it.name.removeSuffix(USED).let { id ->
                !File(it.parentFile, id).exists() && !File(it.parentFile, "$id$REPLACED").exists()
            }
        }.forEach { it.delete() }
    }

    private fun settle(context: Context): Set<String> {
        val waiting = mutableSetOf<String>()
        hostDir(context).listFiles().orEmpty().filter { it.isDirectory && !isSlot(it.name) && it.name != STAGE }.map { slotId(it.name) }.distinct()
            .filter { it != saving && it != held }.forEach { id ->
                val slot = File(hostDir(context), id)
                val finished = read(File(slot.path + FRESH))
                if (finished != null && read(slot) == null && !putInPlace(hostDir(context), id)) waiting += finished.id
                val backup = File(slot.path + REPLACED)
                if (!slot.exists() && backup.isDirectory) rename(backup, slot)
            }
        return waiting
    }

    fun sessionEnded(context: Context, ranFrom: Saved?) = synchronized(lock) {
        val waiting = settle(context)
        if (ranFrom == null || ranFrom.id == held || ranFrom.id == saving || "${ranFrom.id}$FRESH" in waiting) return@synchronized
        val now = read(File(hostDir(context), ranFrom.id))
        if (now == null || now.savedAt == ranFrom.savedAt) purge(context, ranFrom.id)
    }

    private fun isLink(file: File): Boolean = java.nio.file.Files.isSymbolicLink(file.toPath())

    /** A new session starts with no GPU memory staged: a frozen session's copy stays in its slot. */
    fun clearStage(context: Context) {
        synchronized(lock) {
            stageReplaced = true
            val stage = File(hostDir(context), STAGE)
            val busy = saving
            if (isLink(stage)) {
                stage.delete()
            } else if (busy != null && stageAside == null && stage.isDirectory) {
                // The session a save is still putting in place staged this, and the save has yet to take it.
                val aside = File(stage.parentFile, "$busy.stage").apply { deleteRecursively() }
                if (rename(stage, aside)) {
                    stageAside = aside
                } else {
                    // the save fails rather than put its slot in place without the GPU memory
                    stageLost = true
                    stage.deleteRecursively()
                }
            } else {
                stage.deleteRecursively()
            }
        }
    }

    fun clearFailedStage(context: Context) {
        synchronized(lock) {
            if (stageReplaced) return
            val base = hostDir(context)
            val stage = File(base, STAGE)
            if (isLink(stage)) {
                runCatching { stage.canonicalFile }.getOrNull()
                    ?.takeIf { it.name == STAGE && it.parentFile?.parentFile == base.canonicalFile }
                    ?.listFiles()?.filter { stagedBefore[it.name] != it.lastModified() }?.forEach { it.delete() }
            }
            clearStage(context)
        }
    }

    /** Puts slot [id]'s staged GPU memory where its programs look for it. */
    fun linkStage(context: Context, id: String): Boolean = synchronized(lock) {
        clearStage(context)
        val base = hostDir(context)
        val kept = File(base, "$id/$STAGE").apply { mkdirs() }
        runCatching { android.system.Os.symlink(kept.path, File(base, STAGE).path) }.isSuccess
    }

    /**
     * A controller a program of the session made (the client's own virtual pad, which games read) is three
     * files in the session's input directory, which a new session clears: the ring its state goes through, the
     * node and its description. The ring has to be there before the first process is loaded: only one that maps it
     * shared makes it again, and a game maps it for reading.
     */
    private const val INPUT = "input"
    private const val INPUT_SUFFIX = ".input"
    private val VIRTUAL_PAD_FILE = Regex("""\.uinput-event\d+(\.uevent)?|event(1[6-9]|[2-9]\d)""")

    /** Copies the virtual pads in [nodes] into [kept]; returns why it could not, else null. */
    internal fun keepInput(kept: File, nodes: File): String? {
        if (!kept.mkdirs() && !kept.isDirectory) return "the controllers could not be saved"
        nodes.listFiles()?.filter { it.isFile && VIRTUAL_PAD_FILE.matches(it.name) }?.forEach { file ->
            try {
                file.copyTo(File(kept, file.name), overwrite = true)
            } catch (e: java.io.IOException) {
                // a pad that went away meanwhile is not one to save
                if (file.exists()) return "controller ${file.name} could not be saved: ${e.message}"
            }
        }
        return null
    }

    /**
     * Brings [kept] to the virtual pads in [nodes] once the session's processes are stopped for good: killed,
     * they leave these files as they were. A pad that cannot be copied keeps its earlier copy.
     */
    private fun refreshInput(kept: File, nodes: File) {
        val now = nodes.listFiles()?.filter { it.isFile && VIRTUAL_PAD_FILE.matches(it.name) } ?: return
        val names = now.mapTo(HashSet()) { it.name }
        kept.listFiles()?.filter { it.name !in names }?.forEach { it.delete() }
        now.forEach { file ->
            val part = File(kept, file.name + ".part")
            runCatching {
                file.copyTo(part, overwrite = true)
                check(part.renameTo(File(kept, file.name))) { "rename failed" }
            }.onFailure {
                part.delete()
                Log.w(TAG, "controller ${file.name} saved as it was before the dump: ${it.message}")
            }
        }
    }

    /** Puts the virtual pads of slot [id] back into [nodes], before its processes are restored; false when one could not be. */
    fun putBackInput(context: Context, id: String, nodes: File): Boolean =
        File(hostDir(context), "$id/$INPUT").listFiles().orEmpty().all { file ->
            runCatching { file.copyTo(File(nodes, file.name), overwrite = true) }
                .onFailure { Log.w(TAG, "controller ${file.name} of slot $id could not be put back", it) }.isSuccess
        }

    /**
     * Why a save failed; [untouched]: it failed before ddsnap ended anything, and the session runs on as it was;
     * [final]: another attempt would be unsafe or cannot help.
     */
    class Failure(val why: String, val untouched: Boolean, val final: Boolean = false)

    // ddsnap's exit status when it gave the save up before it saved or ended anything: the session runs on.
    private const val DDSNAP_UNTOUCHED = 75

    // ... and when it will not save this session however often it is asked.
    private const val DDSNAP_REFUSED = 76

    private const val DDSNAP_INCOMPLETE = 77

    // A slot is the memory of the session's programs: 1.7 to 2.8 GB for the games tried. A save that runs out
    // of storage part way has already stopped the session.
    private const val MIN_FREE_BYTES = 3L shl 30

    internal fun roomToSave(usableBytes: Long): Boolean = usableBytes >= MIN_FREE_BYTES

    internal fun noRoomFailure(usableBytes: Long): Failure =
        Failure("not enough storage to freeze: ${usableBytes shr 20} MB free, ${MIN_FREE_BYTES shr 20} MB needed", untouched = true, final = true)

    /** Why a ddsnap dump that ended with [exit] (null: timed out) failed, from its [output]. */
    internal fun dumpFailure(exit: Int?, output: String, fresh: File? = null): Failure {
        val why = output.lines().lastOrNull { it.startsWith("ddsnap:") } ?: "exit ${exit ?: "timeout"}"
        // ddsnap creates objects.data before it can change a thread's mask or registers for a step.
        val killedDuringDump = (exit == null || exit >= 128) &&
            (fresh == null || !Files.notExists(File(fresh, "objects.data").toPath()))
        return Failure(
            why,
            untouched = exit == DDSNAP_UNTOUCHED || exit == DDSNAP_REFUSED,
            final = killedDuringDump || exit == DDSNAP_INCOMPLETE || exit == DDSNAP_REFUSED,
        )
    }

    /** How a second attempt after [first] ended: a session the first one partly ended is not left as it was. */
    fun retried(first: Failure, second: Failure?): Failure? =
        if (second != null && second.untouched && !first.untouched) {
            Failure(second.why, untouched = false, final = second.final)
        } else second

    /**
     * Saves the running session into slot [id] and ends its processes. [root] is the pid the session was
     * started as, [spawnSession] the number its programs name when they ask the app for workers. Returns
     * null on success, else why it failed (the session is then still running, or partly ended).
     */
    fun save(
        context: Context, id: String, root: Int, spawnSession: Int, gameId: String?, gameTitle: String?,
        inputDir: File?, onProgress: (Float) -> Unit = {}, frame: ByteArray? = null, keyboardLayout: String? = null,
        again: Boolean = false, deckSession: UUID? = null,
    ): Failure? {
        val base = hostDir(context).apply { mkdirs() }
        val staged = beginSave(base, id, again)
        return try {
            if (synchronized(lock) { again && stageReplaced }) return Failure("another session has started", untouched = true, final = true)
            dump(context, base, staged, id, root, spawnSession, gameId, gameTitle, inputDir, onProgress, frame, keyboardLayout, deckSession)
        } catch (e: Exception) {
            Log.w(TAG, "saving the session failed", e)
            File(base, "$id.new").deleteRecursively()
            Failure("the snapshot could not be written: ${e.message}", untouched = false)
        } finally {
            endSave(base, id)
        }
    }

    /**
     * Marks slot [id] as being saved; returns where the session's programs stage, as it is now: a session
     * started while this save finishes puts its own stage under the name.
     */
    internal fun beginSave(base: File, id: String, again: Boolean = false): File = synchronized(lock) {
        saving = id
        stageLost = false
        if (!again) stageReplaced = false
        val stage = File(base, STAGE)
        val staged = runCatching { stage.canonicalFile }.getOrDefault(stage)
        if (!again) stagedBefore = staged.listFiles().orEmpty().associate { it.name to it.lastModified() }
        staged
    }

    internal fun endSave(base: File, id: String) {
        File(base, "$id$INPUT_SUFFIX").deleteRecursively()
        synchronized(lock) {
            stageAside?.deleteRecursively()
            stageAside = null
            stageLost = false
            saving = null
        }
    }

    private fun dump(
        context: Context, base: File, staged: File, id: String, root: Int, spawnSession: Int, gameId: String?,
        gameTitle: String?, inputDir: File?, onProgress: (Float) -> Unit, frame: ByteArray?, keyboardLayout: String?,
        deckSession: UUID?,
    ): Failure? {
        val rootfs = LinuxRuntime.rootDir(context)
        if (!NativeGuest.available(rootfs)) return Failure("the native userland is not available", untouched = true)
        val fresh = File(base, "$id.new").apply { deleteRecursively() }
        // what the old attempt left counts as free: it was just deleted
        if (!roomToSave(base.usableSpace)) return noRoomFailure(base.usableSpace)
        // Taken while the session still runs, to find out whether the pads can be saved at all: once ddsnap
        // has ended its processes, a save that fails loses it. Brought up to date after the dump.
        val input = File(base, "$id$INPUT_SUFFIX").apply { deleteRecursively() }
        inputDir?.let { keepInput(input, it) }?.let { why ->
            Log.w(TAG, "saving the session failed: $why")
            return Failure(why, untouched = true)
        }
        val argv = mutableListOf("/usr/local/bin/ddsnap", "dump", "$GUEST_DIR/$id.new", "--kill", "--session")
        if (root > 0) argv += listOf("--root", root.toString())
        val started = System.nanoTime()
        val startedAt = System.currentTimeMillis()
        val process = try {
            NativeGuest.builder(rootfs, "/", argv, linkedMapOf("DDSNAP_VERBOSE" to "1"), emptyList())
                .redirectErrorStream(true).start()
        } catch (e: Exception) {
            return Failure("ddsnap did not start: ${e.message}", untouched = true)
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
            val failure = dumpFailure(if (finished) process.exitValue() else null, output.toString(), fresh)
            fresh.deleteRecursively()
            Log.w(TAG, "saving the session failed after $ms ms: ${failure.why}")
            return failure
        }
        if (inputDir != null && input.isDirectory) refreshInput(input, inputDir)
        val failure = place(base, staged, id, startedAt, spawnSession, gameId, gameTitle, input, frame, keyboardLayout) { savedAt ->
            SessionMounts.remember(context, id, savedAt, deckSession)
        }
        if (failure == null) Log.i(TAG, "session saved in $ms ms (slot $id)")
        return failure
    }

    private fun putInPlace(base: File, id: String): Boolean {
        val current = File(base, id)
        val replaced = File(base, "$id$REPLACED")
        val kept = current.exists()
        if (kept) replaced.deleteRecursively()
        if ((kept && !rename(current, replaced)) || !rename(File(base, "$id$FRESH"), current)) {
            if (kept && !current.exists()) rename(replaced, current)
            return false
        }
        replaced.deleteRecursively()
        return true
    }

    /** Puts what ddsnap wrote to `[id].new` in place as slot [id], with the staged GPU memory and the pads. */
    internal fun place(
        base: File, staged: File, id: String, startedAt: Long, spawnSession: Int, gameId: String?, gameTitle: String?,
        input: File, frame: ByteArray? = null, keyboardLayout: String? = null,
        beforeMetadata: (Long) -> Unit = {},
    ): Failure? {
        val fresh = File(base, "$id.new")
        synchronized(lock) {
            if (stageLost) {
                fresh.deleteRecursively()
                return Failure("the staged GPU memory was deleted before it could be moved into slot $id", untouched = false)
            }
            // What the shims staged goes into the slot with the rest: the files of this save, not what an
            // earlier save of the same session left.
            val stage = File(base, STAGE)
            val from = stageAside ?: staged
            val linked = isLink(stage) && runCatching { stage.canonicalFile == staged }.getOrDefault(false)
            staged.parentFile?.takeIf { it.canonicalFile != base.canonicalFile }?.let { origin ->
                read(origin)?.let { File(base, "${origin.name}$USED").writeText(it.savedAt.toString()) }
            }
            from.listFiles()?.filter { it.lastModified() < startedAt - 60_000 }?.forEach { it.delete() }
            if (from.isDirectory && !from.renameTo(File(fresh, STAGE))) {
                // Without it the slot would thaw with no GPU memory.
                fresh.deleteRecursively()
                return Failure("the staged GPU memory could not be moved into slot $id", untouched = false)
            }
            stageAside = null
            if (linked) stage.delete()
        }
        if (input.isDirectory && !input.renameTo(File(fresh, INPUT))) {
            fresh.deleteRecursively()
            return Failure("the controllers could not be moved into slot $id", untouched = false)
        }
        val bytes = fresh.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        val savedAt = System.currentTimeMillis()
        beforeMetadata(savedAt)
        File(fresh, "meta.json").writeText(
            JSONObject()
                .put("build", com.droiddeck.launcher.BuildConfig.SOURCE_COMMIT)
                .put("savedAt", savedAt)
                .put("spawnSession", spawnSession)
                .put("gameId", gameId ?: "")
                .put("gameTitle", gameTitle ?: "")
                .put("bytes", bytes)
                .put("keyboardLayout", keyboardLayout ?: "")
                .toString(),
        )
        frame?.let { runCatching { File(fresh, FRAME).writeBytes(it) } }
        synchronized(lock) {
            if (!putInPlace(base, id)) {
                if (read(File(base, id), evenHeld = true) != null) fresh.deleteRecursively()
                return Failure("the snapshot could not be put in place", untouched = false, final = true)
            }
            File(base, "$id$USED").delete()
            thawGen++
            if (held == id) replacedWhileHeld = id
        }
        Log.i(TAG, "slot $id: ${bytes / (1024 * 1024)} MiB")
        return null
    }
}
