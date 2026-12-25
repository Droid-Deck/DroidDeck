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
    private const val NAMES_TRIED = 20
    private const val GUARDED = -2L
    private val PATH = Regex("^(/storage/emulated/\\d+|/storage/[^/]+|/sdcard)/Android/(data|obb)(/([^/]+).*)?$")
    private val LISTED = Regex("^([^|]*)\\|(\\d+)\\|(-?\\d+)\\|(.*)$")

    @Volatile private var ownPackage = "com.droiddeck.launcher"
    @Volatile private var writer: PowerWriter? = null
    @Volatile private var looked = false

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

    /** Everything below [dir], in one go: starting the shell for each folder would take minutes. */
    fun tree(context: Context, dir: File, cancelled: () -> Boolean): List<FileEntry>? {
        if (!ready(context)) return null
        val text = run(context, "cd ${quote(dir.path)} || exit 3\nfind . -mindepth 1 -exec stat -c '%F|%s|%Y|%n' {} + 2>/dev/null\n:", cancelled)
        return text.lineSequence().mapNotNull { parse(dir, it) }.toList()
    }

    internal fun parse(dir: File, line: String): FileEntry? {
        val (type, size, modified, path) = LISTED.find(line)?.destructured ?: return null
        val name = path.removePrefix("./")
        if (name.isEmpty() || name == ".") return null
        return File(dir, name).let { FileEntry(it, it.name, type == "directory", size.toLong(), modified.toLong() * 1000) }
    }

    fun exists(context: Context, file: File): Boolean =
        if (covers(file)) run(context, quote(file.path).let { "{ [ -e $it ] || [ -L $it ]; } && echo yes || echo no" }).trim() == "yes" else FileNames.exists(file)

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
        val same = mark?.let { "[ \"\$(${marking(file)})\" = ${quote(it.id.orEmpty())} ] || { echo ${FileFault.CHANGED}; exit 1; }\n" }.orEmpty()
        run(context, same + "rm -rf ${quote(file.path)}", cancelled)
    }

    /** A folder counts with all that is in it, because deleting it here is final. */
    fun mark(context: Context, file: File): FileMark = FileMark(run(context, marking(file)).trim(), GUARDED, 0)

    internal fun marking(file: File): String {
        // A FAT card makes up new inode numbers whenever it is read again.
        val facts = if (FileMark.lasting(file)) "%i|%s|%Y|%n" else "%s|%Y|%n"
        return "cd ${quote(file.parentFile!!.invariantSeparatorsPath)} && find ${quote("./" + file.name)} -exec stat -c '$facts' {} + | sort | cksum"
    }

    fun size(context: Context, file: File): Long =
        run(context, "du -sk ${quote(file.path)}").trim().substringBefore('\t').substringBefore(' ').toLongOrNull()?.times(1024) ?: 0L

    /**
     * Puts a copy of [from] at [to], or at the next free name, and returns where it went. It is whole before it gets that
     * name, and nothing that has the name is replaced. The original of a move goes last.
     *
     * The app's private side is closed to the shell, so files going there or coming from there pass through the app's shared cache.
     */
    fun transfer(context: Context, from: File, to: File, move: Boolean, cancelled: () -> Boolean = { false }): Pair<File, FileMark> {
        if (to != from && isWithin(to, from)) throw FileFaultException(FileFault.ITSELF)
        val id = UUID.randomUUID().toString()
        val staging = File(cache(context), id)
        val holder = File(to.absoluteFile.parentFile, ".droiddeck-$id.part")
        var held = false
        fun stop() { if (cancelled()) throw CancellationException() }
        try {
            stop()
            if (move && sameApp(from, to)) {
                try {
                    return to to FileMark(run(context, commit(from, to)).trim().lines().last(), GUARDED, 0)
                } catch (e: FileFaultException) {
                    if (e.fault != FileFault.EXISTS) throw e
                }
            }
            var source = from
            if (!covers(from) && isPrivate(from)) {
                source = File(staging, "in")
                staging.mkdirs()
                if (!FileOps.copyWithProgress(from, source, null, cancelled)) { stop(); throw FileFaultException(FileFault.NO_ACCESS, from.path) }
                stop()
            }
            val placed = if (!covers(to) && isPrivate(to)) {
                val item = File(staging, "out")
                run(context, copy(source, item), cancelled)
                stop()
                if (!FileOps.moveWithProgress(item, holder, null, cancelled)) { stop(); throw FileFaultException(FileFault.NO_ACCESS, to.path) }
                stop()
                FileNames.put(holder, to, over = false).let { it to (FileMark.of(it) ?: throw FileFaultException(FileFault.MISSING, it.path)) }
            } else {
                held = true
                val item = File(holder, "item")
                run(context, copy(source, item), cancelled)
                stop()
                publish(context, item, to).also { held = false }
            }
            // From here the copy is whole and the original is only taken away, so stopping would leave half of it behind.
            if (move) {
                if (covers(from)) delete(context, from) else if (!FileOps.delete(from)) throw FileFaultException(FileFault.NO_ACCESS, from.path)
            }
            return placed
        } finally {
            if (held) runCatching { run(context, "rm -rf ${quote(holder.path)}") }
            FileOps.delete(staging)
            if (!covers(to) && isPrivate(to)) FileOps.delete(holder)
        }
    }

    private fun publish(context: Context, item: File, wanted: File): Pair<File, FileMark> {
        repeat(NAMES_TRIED) {
            val target = FileNames.free(wanted) { exists(context, it) }
            try {
                val mark = run(context, commit(item, target, held = true)).trim().lines().last()
                return target to if (covers(target)) FileMark(mark, GUARDED, 0) else FileMark.of(target) ?: throw FileFaultException(FileFault.MISSING, target.path)
            } catch (e: FileFaultException) {
                if (e.fault != FileFault.EXISTS) throw e
            }
        }
        throw FileFaultException(FileFault.EXISTS, wanted.path)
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
        "touch -r \"\$s\" \"\$i\" 2>/dev/null\n:"

    /**
     * Gives [item] its name and prints its mark. A folder cannot be renamed onto one with something in it. A file could
     * replace another, so an empty one is created first, which fails if the name is taken. [held] is for an item in a folder of its own.
     */
    internal fun commit(item: File, target: File, held: Boolean = false): String = "i=${quote(item.invariantSeparatorsPath)}\n" +
        "t=${quote(target.invariantSeparatorsPath)}\n" +
        "n=\${t##*/}\n" +
        "taken() { [ -e \"\$t\" ] || [ -L \"\$t\" ]; }\n" +
        "mkdir -p \"\${t%/*}\" || exit 1\n" +
        "if taken; then echo ${FileFault.EXISTS}; exit 1; fi\n" +
        "if [ -d \"\$i\" ] && [ ! -L \"\$i\" ]; then\n" +
        (if (held) "  mv \"\$i\" \"\${i%/*}/\$n\" || exit 1\n" else "  [ \"\${i##*/}\" = \"\$n\" ] || { echo ${FileFault.EXISTS}; exit 1; }\n") +
        "  mv \"\${i%/*}/\$n\" \"\${t%/*}/\" || { " + (if (held) "mv \"\${i%/*}/\$n\" \"\$i\"; " else "") + "taken && echo ${FileFault.EXISTS}; exit 1; }\n" +
        "else\n" +
        "  (set -C; : >\"\$t\") 2>/dev/null || { if taken; then echo ${FileFault.EXISTS}; else echo ${FileFault.NO_ACCESS}; fi; exit 1; }\n" +
        "  mv -f \"\$i\" \"\$t\" || { [ -s \"\$t\" ] || rm -f \"\$t\"; exit 1; }\n" +
        "fi\n" +
        (if (held) "rmdir \"\${i%/*}\"\n" else "") +
        marking(target)

    /** A copy the app may open. */
    fun fetch(context: Context, file: File): File {
        val copy = File(OpenedCopies.folder(File(cache(context), "opened")), file.name)
        // Reading a pipe or a device can wait forever.
        run(context, "[ -f ${quote(file.path)} ] || { [ -e ${quote(file.path)} ] && echo ${FileFault.UNSUPPORTED} || echo ${FileFault.MISSING}; exit 1; }\ncp ${quote(file.path)} ${quote(copy.path)}")
        if (!copy.isFile) throw FileFaultException(FileFault.NO_ACCESS, file.path)
        return copy
    }

    private fun isPrivate(file: File) = file.absolutePath.startsWith("/data/")

    private fun cache(context: Context): File = File(context.externalCacheDir ?: throw FileFaultException(FileFault.NO_ACCESS), STAGING).apply { mkdirs() }

    internal fun quote(path: String): String = "'" + path.replace("'", "'\\''") + "'"

    /**
     * Runs "run" on its own, so that neither the device service nor an ADB connection has to last as long as the work. The
     * watcher counts in "beat" for as long as any of its processes is left, and ends them once there is a "stop" or this
     * script itself is gone. The exit code goes to "done", after a stop only when nothing is running any more.
     */
    internal const val RUNNER = "mkdir started 2>/dev/null || exit\n" +
        "[ -e stop ] && { echo 1 >done; exit; }\n" +
        "setsid sh run >out 2>&1 &\n" +
        "p=\$!\n" +
        "(n=0; k=TERM\n" +
        "while kill -0 -\$p || kill -0 \$p; do\n" +
        "  n=\$((n+1)); echo \$n >beat\n" +
        "  if [ -e stop ] || ! kill -0 \$\$; then kill -\$k -\$p || kill -\$k \$p; k=KILL; fi\n" +
        "  sleep 0.5\n" +
        "done) >/dev/null 2>&1 &\n" +
        "w=\$!\n" +
        "wait \$p\n" +
        "c=\$?\n" +
        "[ -e stop ] && wait \$w\n" +
        "echo \$c >part\n" +
        "mv part done\n"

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

    private fun run(context: Context, script: String, cancelled: (() -> Boolean)? = null): String {
        val folder = File(cache(context), UUID.randomUUID().toString().take(8)).apply { mkdirs() }
        try {
            File(folder, "run").writeText(script + "\n")
            File(folder, "go").writeText(RUNNER)
            val done = File(folder, "done")
            val beat = File(folder, "beat")
            start(context, folder)
            var beats = ""
            var heard = System.nanoTime()
            var stopping = false
            while (!done.exists()) {
                Thread.sleep(WAIT_STEP_MS)
                if (!stopping && cancelled?.invoke() == true) {
                    File(folder, "stop").createNewFile()
                    stopping = true
                }
                val now = runCatching { beat.readText() }.getOrDefault("")
                if (now != beats) {
                    beats = now
                    heard = System.nanoTime()
                } else if (System.nanoTime() - heard > (if (beats.isEmpty()) START_NS else SILENT_NS)) {
                    if (stopping) throw CancellationException()
                    throw FileFaultException(FileFault.NO_ACCESS)
                }
            }
            val text = File(folder, "out").takeIf { it.exists() }?.readText().orEmpty()
            if (done.readText().trim() != "0") {
                if (stopping) throw CancellationException()
                val last = text.lineSequence().lastOrNull { it.isNotBlank() }?.trim() ?: ""
                FileFault.entries.firstOrNull { it.name == last }?.let { throw FileFaultException(it) }
                val error = IOException(last)
                throw FileFaultException(FileFault.of(error).takeIf { it != FileFault.OTHER } ?: FileFault.NO_ACCESS, error.message)
            }
            return text
        } finally {
            FileOps.delete(folder)
        }
    }
}
