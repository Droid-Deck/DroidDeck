package com.droiddeck.launcher.files

import android.content.Context
import android.os.Build
import com.droiddeck.launcher.core.WirelessAdbFix
import com.droiddeck.launcher.power.PowerWriter
import com.droiddeck.launcher.power.PowerWriters
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CancellationException

/**
 * Other apps' folders under Android/data and Android/obb. Since Android 11 no app may open them, not even with access to
 * all files, but the shell may: through the device's own service, root the user has allowed, or the saved ADB pairing.
 */
internal object ProtectedFiles {
    private const val STAGING = "files-shell"
    private const val WAIT_STEP_MS = 100L
    private const val START_NS = 5_000_000_000L
    private const val SILENT_NS = 30_000_000_000L
    private const val STOP_NS = 5_000_000_000L
    private const val NAMES_TRIED = 20
    private const val GUARDED = -2L
    private val PATH = Regex("^(/storage/emulated/\\d+|/storage/[^/]+|/sdcard)/Android/(data|obb)(/([^/]+).*)?$")
    private val LISTED = Regex("^([^|]*)\\|(\\d+)\\|(-?\\d+)\\|(.*)$")

    @Volatile private var ownPackage = "com.droiddeck.launcher"
    @Volatile private var writer: PowerWriter? = null
    @Volatile private var looked = false
    private var swept = false

    fun covers(file: File): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && isGuarded(file.absolutePath, ownPackage)

    internal fun isGuarded(path: String, own: String): Boolean {
        val match = PATH.find(path) ?: return false
        val app = match.groupValues[4]
        return app != own
    }

    /** Whether a shell is set up at all. It can still turn out to be unreachable. */
    fun ready(context: Context): Boolean {
        ownPackage = context.packageName
        return service(context) != null || WirelessAdbFix.hasSavedPairing(context)
    }

    private fun service(context: Context): PowerWriter? {
        if (!looked) {
            writer = PowerWriters.pick(context)
            looked = true
        }
        return writer
    }

    fun forget() {
        looked = false
        writer = null
    }

    fun list(context: Context, dir: File): List<FileEntry>? {
        if (!ready(context)) return null
        val text = run(context, "cd ${quote(dir.path)} || exit 3\nfind . -mindepth 1 -maxdepth 1 -exec stat -c '%F|%s|%Y|%n' {} +")
        return text.lineSequence().mapNotNull { parse(dir, it) }.toList()
    }

    class Tree(val entries: List<FileEntry>, val unread: List<File>)

    /** Everything below [dir], in one go: starting the shell for each folder would take minutes. */
    fun tree(context: Context, dir: File, cancelled: () -> Boolean): Tree? = if (ready(context)) tree(dir, run(context, treeOf(dir), cancelled)) else null

    /** The folders the shell itself cannot read come first, marked with "!". */
    internal fun treeOf(dir: File): String = "cd ${quote(dir.invariantSeparatorsPath)} || exit 3\n" +
        "find . -type d -exec sh -c 'for d; do [ -r \"\$d\" ] && [ -x \"\$d\" ] || echo \"!|0|0|\$d\"; done' sh {} + 2>/dev/null\n" +
        "find . -mindepth 1 -exec stat -c '%F|%s|%Y|%n' {} + 2>/dev/null\n:"

    internal fun tree(dir: File, text: String): Tree {
        val (shut, open) = text.lineSequence().filter { it.isNotEmpty() }.partition { it.startsWith("!|") }
        return Tree(open.mapNotNull { parse(dir, it) }, shut.map { it.removePrefix("!|0|0|.").trimStart('/') }.map { if (it.isEmpty()) dir else File(dir, it) })
    }

    internal fun parse(dir: File, line: String): FileEntry? {
        val (type, size, modified, path) = LISTED.find(line)?.destructured ?: return null
        val name = path.removePrefix("./")
        // A name with a line break in it can pass for an entry of its own.
        if (name.isEmpty() || name == "." || name.split('/').any { it == ".." }) return null
        return File(dir, name).let { FileEntry(it, it.name, type == "directory", size.toLong(), modified.toLong() * 1000) }
    }

    fun exists(context: Context, file: File): Boolean =
        if (covers(file)) run(context, presence(file)).trim() == "yes" else FileNames.exists(file)

    private fun presence(file: File): String = quote(file.invariantSeparatorsPath).let { "{ [ -e $it ] || [ -L $it ]; } && echo yes || echo no" }

    fun makeFolder(context: Context, dir: File) {
        run(context, "mkdir -p ${quote(dir.path)}")
    }

    fun makeFile(context: Context, file: File) {
        run(context, newFile(file.path))
    }

    /** With -C the shell creates a file only if nothing has the name, and does both in one step. */
    internal fun newFile(path: String): String = quote(path).let { "{ [ ! -e $it ] && [ ! -L $it ]; } || { echo 'File exists'; exit 1; }\nset -C\n: > $it" }

    /** With [mark], only what still is as it was then. */
    fun delete(context: Context, file: File, mark: FileMark? = null, cancelled: () -> Boolean = { false }) {
        check(covers(file))
        run(context, mark?.let { unchanged(file, it.id.orEmpty()) }.orEmpty() + removal(file), cancelled)
    }

    private fun removal(file: File): String = "rm -rf ${quote(file.invariantSeparatorsPath)}"

    private fun unchanged(file: File, was: String, full: Boolean = false): String =
        "[ \"\$(${marking(file, full)})\" = ${quote(was)} ] || { echo ${FileFault.CHANGED}; exit 1; }\n"

    /** A folder counts with all that is in it, because deleting it here is final. */
    fun mark(context: Context, file: File): FileMark = FileMark(run(context, marking(file)).trim(), GUARDED, 0)

    /** On a card a file is told by its two ends, or with [full] by all of it, whatever its date says. */
    internal fun marking(file: File, full: Boolean = false): String {
        val item = quote("./" + file.name)
        // A FAT card makes up new inode numbers whenever it is read again, and keeps times to two seconds.
        val sum = if (full) "cksum <\"\$f\"" else "{ head -c 65536 \"\$f\"; tail -c 65536 \"\$f\"; } | cksum"
        val facts = if (FileMark.lasting(file)) "find $item -exec stat -c '%i|%s|%y|%z|%n' {} +"
            else "{ find $item -exec stat -c '%s|${if (full) "" else "%Y"}|%n' {} +; find $item -type f -exec sh -c 'for f; do echo \"\$($sum) \$f\"; done' sh {} +; }"
        return "cd ${quote(file.parentFile!!.invariantSeparatorsPath)} && $facts | sort | cksum"
    }

    fun size(context: Context, file: File): Long =
        run(context, "du -sk ${quote(file.path)}").trim().substringBefore('\t').substringBefore(' ').toLongOrNull()?.times(1024) ?: 0L

    /** [left] is why the original of a move could not be taken away. */
    class Transferred(val file: File, val mark: FileMark, val left: Throwable? = null, internal val seal: String = "")

    /** Runs a script and gives back what it printed. */
    internal fun interface Shell { fun run(script: String, cancelled: () -> Boolean): String }

    fun transfer(context: Context, from: File, to: File, move: Boolean, was: FileMark? = null, cancelled: () -> Boolean = { false }): Transferred =
        transfer({ script, stop -> run(context, script, stop) }, ::covers, cache(context), from, to, move, cancelled, was)

    /**
     * Puts a copy of [from] at [to], or at the next free name. It is whole before it gets that name, and nothing that has the
     * name is replaced. The original of a move goes last, and only if it is still what was copied, and what [was] says.
     *
     * The app's private side is closed to the shell, so files going there or coming from there pass through [cache].
     */
    internal fun transfer(shell: Shell, guarded: (File) -> Boolean, cache: File, from: File, to: File, move: Boolean, cancelled: () -> Boolean, was: FileMark? = null, isPrivate: (File) -> Boolean = { it.absolutePath.startsWith("/data/") }): Transferred {
        if (to != from && isWithin(to, from)) throw FileFaultException(FileFault.ITSELF)
        val never = { false }
        val id = UUID.randomUUID().toString()
        val staging = File(cache, id)
        val holder = File(to.absoluteFile.parentFile, ".droiddeck-$id.part")
        var held = false
        fun stop() { if (cancelled()) throw CancellationException() }
        fun erase(file: File) { if (!FileOps.delete(file)) throw FileFaultException(FileFault.NO_ACCESS, file.path) }
        fun hidden(file: File) = !guarded(file) && isPrivate(file)
        /** Any write to the copy since it got its name counts, because one of the two is about to go. Empty where the shell cannot look. */
        fun intact(copy: Transferred): String {
            if (!hidden(copy.file)) return unchanged(copy.file, copy.seal, full = true)
            if (FileMark.exact(copy.file) != copy.seal) throw FileFaultException(FileFault.CHANGED)
            return ""
        }
        fun takeBack(copy: Transferred) {
            val check = intact(copy)
            if (guarded(copy.file)) shell.run(check + removal(copy.file), never)
            else {
                if (check.isNotEmpty()) shell.run(check, never)
                erase(copy.file)
            }
        }
        /** The original may have been another for as long as it was read. What only the app can open is compared with what was put [between]. */
        fun compare(between: File?, copy: Transferred) {
            val source = if (hidden(from)) between!! else from
            val put = if (hidden(copy.file)) between!! else copy.file
            if (source != from && !FileTransfer.alike(from, source) || put != copy.file && !FileTransfer.alike(put, copy.file)) throw FileFaultException(FileFault.CHANGED)
            if (source != put) shell.run(alike(source, put), never)
        }
        /** Only while both the original is still what was copied and so is the copy. */
        fun takeOriginal(was: String, copy: Transferred) {
            val check = intact(copy)
            if (guarded(from)) {
                shell.run(unchanged(from, was, full = true) + check + removal(from), never)
                return
            }
            if (check.isNotEmpty()) shell.run(check, never)
            if (FileMark.exact(from) != was) throw FileFaultException(FileFault.CHANGED)
            erase(from)
        }
        fun publish(item: File): Transferred {
            repeat(NAMES_TRIED) {
                val target = FileNames.free(to) { if (guarded(it)) shell.run(presence(it), never).trim() == "yes" else FileNames.exists(it) }
                try {
                    val script = commit(item, target, held = true) + if (move) "\n" + marking(target, full = true) else ""
                    val lines = shell.run(script, never).trim().lines()
                    val mark = if (guarded(target)) FileMark(lines[lines.size - if (move) 2 else 1], GUARDED, 0) else FileMark.whole(target) ?: throw FileFaultException(FileFault.MISSING, target.path)
                    return Transferred(target, mark, seal = if (move) lines.last() else "")
                } catch (e: FileFaultException) {
                    if (e.fault != FileFault.EXISTS) throw e
                }
            }
            throw FileFaultException(FileFault.EXISTS, to.path)
        }
        try {
            stop()
            val expected = if (move && was != null && guarded(from)) unchanged(from, was.id.orEmpty()) else ""
            if (move && sameApp(from, to)) {
                try {
                    return Transferred(to, FileMark(shell.run(expected + commit(from, to), never).trim().lines().last(), GUARDED, 0))
                } catch (e: FileFaultException) {
                    if (e.fault != FileFault.EXISTS) throw e
                }
            }
            // First what is there, then whether that is what was meant, so that nothing can come in between.
            val original = if (!move) null else if (guarded(from)) shell.run(marking(from, full = true) + "\n" + expected, cancelled).trim()
                else FileMark.exact(from, cancelled) ?: throw FileFaultException(if (FileNames.exists(from)) FileFault.NO_ACCESS else FileFault.MISSING, from.path)
            if (move && was != null && !guarded(from) && !was.holds(from)) throw FileFaultException(FileFault.CHANGED, from.path)
            stop()
            var source = from
            var between: File? = null
            if (!guarded(from) && isPrivate(from)) {
                source = File(staging, "in")
                staging.mkdirs()
                between = source
                if (!FileOps.copyWithProgress(from, source, null, cancelled)) { stop(); throw FileFaultException(FileFault.NO_ACCESS, from.path) }
                keepDates(from, source)
                stop()
            }
            val placed = if (!guarded(to) && isPrivate(to)) {
                val item = File(staging, "out")
                shell.run(copy(source, item), cancelled)
                stop()
                between = item
                if (!FileOps.copyWithProgress(item, holder, null, cancelled)) { stop(); throw FileFaultException(FileFault.NO_ACCESS, to.path) }
                keepDates(item, holder)
                stop()
                FileNames.naming {
                    val target = FileNames.put(holder, to, over = false)
                    fun gone() = FileFaultException(FileFault.MISSING, target.path)
                    val seal = if (move) FileMark.exact(target) ?: throw gone() else ""
                    Transferred(target, FileMark.whole(target) ?: throw gone(), seal = seal)
                }
            } else {
                held = true
                val item = File(holder, "item")
                shell.run(copy(source, item), cancelled)
                stop()
                publish(item).also { held = false }
            }
            if (original == null) return placed
            // From here the copy is whole and the original is only taken away, so stopping would leave half of it behind.
            return try {
                shell.run("sync", never)
                compare(between, placed)
                takeOriginal(original, placed)
                placed
            } catch (e: FileFaultException) {
                // The original is untouched, so nothing has moved.
                if (e.fault == FileFault.CHANGED) {
                    runCatching { takeBack(placed) }
                    throw e
                }
                Transferred(placed.file, placed.mark, e)
            }
        } finally {
            if (held) runCatching { shell.run("rm -rf ${quote(holder.invariantSeparatorsPath)}", never) }
            FileOps.delete(staging)
            if (!guarded(to) && isPrivate(to)) FileOps.delete(holder)
        }
    }

    private fun keepDates(from: File, to: File) {
        if (FileOps.isSymlink(from)) return
        from.listFiles()?.forEach { keepDates(it, File(to, it.name)) }
        to.setLastModified(from.lastModified())
    }

    /** Only there is a move always a rename. Anywhere else "mv" may copy, and it then deletes the original bit by bit. */
    internal fun sameApp(a: File, b: File): Boolean {
        val one = PATH.find(a.absolutePath)?.groupValues ?: return false
        val other = PATH.find(b.absolutePath)?.groupValues ?: return false
        return one[4].isNotEmpty() && one[4] == other[4] && one[1] == other[1] && one[2] == other[2]
    }

    /** Copies into a folder of its own, and compares every size with the original's. */
    internal fun copy(source: File, item: File): String = "s=${quote(source.invariantSeparatorsPath)}\n" +
        "i=${quote(item.invariantSeparatorsPath)}\n" +
        "mkdir -p \"\${i%/*}\" && cp -R \"\$s\" \"\$i\" || exit 1\n" +
        "sizes() { if [ -d \"\$1\" ]; then (cd \"\$1\" && find . ! -type d -exec stat -c '%s|%n' {} + | sort); else stat -c %s \"\$1\"; fi | cksum; }\n" +
        "[ \"\$(sizes \"\$s\")\" = \"\$(sizes \"\$i\")\" ] || { echo ${FileFault.CHANGED}; exit 1; }\n" +
        "dates() { if [ -d \"\$s\" ]; then (cd \"\$s\" && find . ! -type l -exec sh -c 'd=\$0; for f; do touch -r \"\$f\" \"\$d/\$f\"; done' \"\$i\" {} +); else touch -r \"\$s\" \"\$i\"; fi; }\n" +
        "dates 2>/dev/null\n:"

    /** Fails unless both hold the same names, contents and links. */
    internal fun alike(a: File, b: File): String = "a=${quote(a.invariantSeparatorsPath)}\n" +
        "b=${quote(b.invariantSeparatorsPath)}\n" +
        "names() { (cd \"\$1\" && find . | sort | cksum); }\n" +
        "one() { if [ -L \"\$1\" ] || [ -L \"\$2\" ]; then [ \"\$(readlink \"\$1\")\" = \"\$(readlink \"\$2\")\" ]; else cmp -s \"\$1\" \"\$2\"; fi; }\n" +
        "if [ -d \"\$a\" ] && [ ! -L \"\$a\" ]; then\n" +
        "  [ \"\$(names \"\$a\")\" = \"\$(names \"\$b\")\" ] && [ -z \"\$(cd \"\$a\" && find . ! -type d -exec sh -c 'd=\$0; for f; do if [ -L \"\$f\" ]; then [ \"\$(readlink \"\$f\")\" = \"\$(readlink \"\$d/\$f\")\" ]; elif [ -f \"\$f\" ]; then cmp -s \"\$f\" \"\$d/\$f\"; fi || echo x; done' \"\$b\" {} +)\" ]\n" +
        "else one \"\$a\" \"\$b\"; fi || { echo ${FileFault.CHANGED}; exit 1; }"

    /**
     * Gives [item] its name and prints its mark. The shell has no rename that refuses to replace, and shared storage no hard
     * links, so an empty file or folder takes the name first, which fails if there is one. A folder can then only replace an
     * empty one, and a file only goes over what is still empty. That one gets the item's date first, because shared storage
     * shows the date of what was replaced. [held] is for an item in a folder of its own.
     */
    internal fun commit(item: File, target: File, held: Boolean = false): String = "i=${quote(item.invariantSeparatorsPath)}\n" +
        "t=${quote(target.invariantSeparatorsPath)}\n" +
        "n=\${t##*/}\n" +
        "taken() { [ -e \"\$t\" ] || [ -L \"\$t\" ]; }\n" +
        "mkdir -p \"\${t%/*}\" || exit 1\n" +
        "if taken; then echo ${FileFault.EXISTS}; exit 1; fi\n" +
        "lost() { if taken; then echo ${FileFault.EXISTS}; else echo ${FileFault.NO_ACCESS}; fi; exit 1; }\n" +
        "if [ -d \"\$i\" ] && [ ! -L \"\$i\" ]; then\n" +
        "  h=\${i%/*}/\$n\n" +
        (if (held) "  [ \"\$h\" = \"\$i\" ] || mv \"\$i\" \"\$h\" || exit 1\n" else "  [ \"\$h\" = \"\$i\" ] || { echo ${FileFault.EXISTS}; exit 1; }\n") +
        "  { mkdir \"\$t\" && { mv \"\$h\" \"\${t%/*}/\" || { rmdir \"\$t\"; false; }; }; } 2>/dev/null || { [ \"\$h\" = \"\$i\" ] || mv \"\$h\" \"\$i\"; lost; }\n" +
        "else\n" +
        "  (set -C; : >\"\$t\") 2>/dev/null || lost\n" +
        "  [ ! -s \"\$t\" ] && [ ! -L \"\$t\" ] || lost\n" +
        "  [ -L \"\$i\" ] || touch -r \"\$i\" \"\$t\" 2>/dev/null\n" +
        "  mv -f \"\$i\" \"\$t\" || { [ -s \"\$t\" ] || rm -f \"\$t\"; exit 1; }\n" +
        "fi\n" +
        (if (held) "rmdir \"\${i%/*}\"\n" else "") +
        marking(target)

    /** A copy the app may open. */
    fun fetch(context: Context, file: File): File {
        val copy = File(OpenedCopies.folder(File(cache(context), OpenedCopies.HOME)), file.name)
        // Reading a pipe or a device can wait forever.
        run(context, "[ -f ${quote(file.path)} ] || { [ -e ${quote(file.path)} ] && echo ${FileFault.UNSUPPORTED} || echo ${FileFault.MISSING}; exit 1; }\ncp ${quote(file.path)} ${quote(copy.path)}")
        if (!copy.isFile) throw FileFaultException(FileFault.NO_ACCESS, file.path)
        return copy
    }

    /** A folder of its own that both the app and the shell can use. */
    fun staging(context: Context): File = File(cache(context), UUID.randomUUID().toString()).apply { mkdirs() }

    private fun cache(context: Context): File = File(context.externalCacheDir ?: throw FileFaultException(FileFault.NO_ACCESS), STAGING).apply {
        mkdirs()
        synchronized(this@ProtectedFiles) {
            if (!swept) sweep(this)
            swept = true
        }
    }

    /** What was left when this app was killed. Work that is still being stopped keeps its folder until the next time. */
    internal fun sweep(home: File) {
        home.listFiles()?.filter { it.name != OpenedCopies.HOME && System.currentTimeMillis() - File(it, "beat").lastModified() > 60_000 }?.forEach { FileOps.delete(it) }
    }

    internal fun quote(path: String): String = "'" + path.replace("'", "'\\''") + "'"

    /**
     * Runs "run" on its own, so that neither the device service nor an ADB connection has to last as long as the work. The
     * watcher touches "beat" for as long as any of its processes is left, and ends them once "keep" or this script itself is
     * gone, or the app has not taken "ask" away for half a minute. The exit code goes to "done", and "alive" goes when nothing
     * is running any more. Both signals take a file away, because on a full disk none can be made. Where not even that works
     * any more, "beat" cannot be touched either.
     */
    internal const val RUNNER = "mkdir started 2>/dev/null || exit\n" +
        "[ -e keep ] || { rm -f alive; exit; }\n" +
        "setsid sh run >out 2>&1 &\n" +
        "p=\$!\n" +
        "(k=TERM\n" +
        "s=\n" +
        "n=0\n" +
        "while kill -0 -\$p || kill -0 \$p; do\n" +
        "  touch beat || s=1\n" +
        "  if [ -e ask ]; then n=\$((n+1)); else n=0; touch ask; fi\n" +
        "  [ -e keep ] && [ \$n -lt 60 ] && kill -0 \$\$ || s=1\n" +
        "  if [ \"\$s\" ]; then kill -\$k -\$p || kill -\$k \$p; k=KILL; fi\n" +
        "  sleep 0.5\n" +
        "done\n" +
        "kill -0 \$\$ || rm -f alive) >/dev/null 2>&1 &\n" +
        "w=\$!\n" +
        "wait \$p\n" +
        "c=\$?\n" +
        "[ \$c -lt 128 ] && [ -e keep ] || wait \$w\n" +
        "echo \$c >done\n" +
        "rm -f alive\n"

    /** The device service takes 240 characters, answers with one line and gives up after five seconds, so it only starts the work. */
    private fun start(context: Context, folder: File) {
        val command = "(cd ${quote(folder.path)} && exec setsid sh go </dev/null >/dev/null 2>&1) &"
        val service = service(context)
        if (service != null) {
            service.exec(command) ?: throw FileFaultException(FileFault.NO_ACCESS)
            return
        }
        try {
            WirelessAdbFix.shell(context, command)
        } catch (e: Exception) {
            throw FileFaultException(FileFault.of(e).takeIf { it != FileFault.OTHER } ?: FileFault.NO_ACCESS, e.message)
        }
    }

    private fun run(context: Context, script: String, cancelled: (() -> Boolean)? = null): String = run(cache(context), script, cancelled) { start(context, it) }

    internal fun run(home: File, script: String, cancelled: (() -> Boolean)?, start: (File) -> Unit): String {
        val folder = File(home, UUID.randomUUID().toString().take(8)).apply { mkdirs() }
        val keep = File(folder, "keep")
        val alive = File(folder, "alive")
        var last = 0L
        try {
            File(folder, "run").writeText(script + "\n")
            File(folder, "go").writeText(RUNNER)
            keep.createNewFile()
            alive.createNewFile()
            val done = File(folder, "done")
            val beat = File(folder, "beat")
            val ask = File(folder, "ask")
            start(folder)
            var heard = System.nanoTime()
            var stopping = false
            while (alive.exists()) {
                Thread.sleep(WAIT_STEP_MS)
                ask.delete()
                if (stopping || cancelled?.invoke() == true) {
                    keep.delete()
                    stopping = true
                }
                val now = beat.lastModified()
                if (now != last) {
                    last = now
                    heard = System.nanoTime()
                } else if (System.nanoTime() - heard > (if (last == 0L) START_NS else SILENT_NS)) {
                    if (stopping) throw CancellationException()
                    throw FileFaultException(FileFault.NO_ACCESS)
                }
            }
            val text = File(folder, "out").takeIf { it.exists() }?.readText().orEmpty()
            if (runCatching { done.readText().trim() }.getOrDefault("") != "0") {
                if (stopping) throw CancellationException()
                throw failure(text)
            }
            return text
        } finally {
            // Whatever ended the wait, the work must have stopped before its folder goes.
            keep.delete()
            val end = System.nanoTime() + STOP_NS
            while (last != 0L && alive.exists() && System.nanoTime() < end) Thread.sleep(WAIT_STEP_MS)
            FileOps.delete(folder)
        }
    }

    /** What went wrong, going by the last line a script printed. */
    internal fun failure(text: String): FileFaultException {
        val last = text.lineSequence().lastOrNull { it.isNotBlank() }?.trim() ?: ""
        FileFault.entries.firstOrNull { it.name == last }?.let { return FileFaultException(it) }
        val error = IOException(last)
        return FileFaultException(FileFault.of(error).takeIf { it != FileFault.OTHER } ?: FileFault.NO_ACCESS, error.message)
    }
}
