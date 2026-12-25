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
    private const val CHECK_NS = 5_000_000_000L
    private val PATH = Regex("^(/storage/emulated/\\d+|/storage/[^/]+|/sdcard)/Android/(data|obb)(/([^/]+).*)?$")
    private val LISTED = Regex("^([^|]*)\\|(\\d+)\\|(\\d+)\\|(.*)$")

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

    internal fun parse(dir: File, line: String): FileEntry? {
        val (type, size, modified, path) = LISTED.find(line)?.destructured ?: return null
        val name = path.removePrefix("./")
        if (name.isEmpty() || name == ".") return null
        return FileEntry(File(dir, name), name, type == "directory", size.toLong(), modified.toLong() * 1000)
    }

    fun exists(context: Context, file: File): Boolean =
        if (covers(file)) run(context, "[ -e ${quote(file.path)} ] && echo yes || echo no").trim() == "yes" else FileNames.exists(file)

    fun makeFolder(context: Context, dir: File) {
        run(context, "mkdir -p ${quote(dir.path)}")
    }

    fun makeFile(context: Context, file: File) {
        run(context, "[ ! -e ${quote(file.path)} ] || { echo 'File exists'; exit 1; }\n: > ${quote(file.path)}")
    }

    fun delete(context: Context, file: File, cancelled: () -> Boolean = { false }) {
        check(covers(file))
        run(context, "rm -rf ${quote(file.path)}", cancelled)
    }

    fun size(context: Context, file: File): Long =
        run(context, "du -sk ${quote(file.path)}").trim().substringBefore('\t').substringBefore(' ').toLongOrNull()?.times(1024) ?: 0L

    /** The app's private side is closed to the shell, so files going there or coming from there pass through the app's shared cache. */
    fun transfer(context: Context, from: File, to: File, move: Boolean, cancelled: () -> Boolean = { false }) {
        val staging = File(cache(context), UUID.randomUUID().toString())
        try {
            var source = from
            if (!covers(from) && isPrivate(from)) {
                source = File(staging, to.name)
                staging.mkdirs()
                if (!FileOps.copyWithProgress(from, source, null)) throw FileFaultException(FileFault.NO_ACCESS, from.path)
            }
            val target = if (!covers(to) && isPrivate(to)) File(staging, to.name).also { staging.mkdirs() } else to
            // With a stop on the way, the original stays until the last step has worked.
            val direct = move && source == from && target == to
            try {
                run(context, "mkdir -p ${quote(target.parentFile!!.path)} && ${if (direct) "mv" else "cp -R"} ${quote(source.path)} ${quote(target.path)}" +
                    if (direct) "" else " && touch -r ${quote(source.path)} ${quote(target.path)}", cancelled)
            } catch (e: CancellationException) {
                if (!direct) runCatching { if (covers(target)) delete(context, target) else FileOps.delete(target) }
                throw e
            }
            if (target != to && !FileOps.moveWithProgress(target, to, null)) throw FileFaultException(FileFault.NO_ACCESS, to.path)
            if (move && !direct) {
                if (covers(from)) delete(context, from) else if (!FileOps.delete(from)) throw FileFaultException(FileFault.NO_ACCESS, from.path)
            }
        } finally {
            FileOps.delete(staging)
        }
    }

    /** A copy the app may open. */
    fun fetch(context: Context, file: File): File {
        val copy = File(OpenedCopies.folder(File(cache(context), "opened")), file.name)
        run(context, "cp ${quote(file.path)} ${quote(copy.path)}")
        if (!copy.isFile) throw FileFaultException(FileFault.NO_ACCESS, file.path)
        return copy
    }

    private fun isPrivate(file: File) = file.absolutePath.startsWith("/data/")

    private fun cache(context: Context): File = File(context.externalCacheDir ?: throw FileFaultException(FileFault.NO_ACCESS), STAGING).apply { mkdirs() }

    internal fun quote(path: String): String = "'" + path.replace("'", "'\\''") + "'"

    /**
     * The device service takes 240 characters, answers with one line and gives up after five seconds, so the work goes in a
     * script that runs on its own and leaves its output and exit code in files.
     */
    private fun run(context: Context, script: String, cancelled: () -> Boolean = { false }): String {
        val service = service(context)
        if (service == null) return try {
            WirelessAdbFix.shell(context, script)
        } catch (e: Exception) {
            throw FileFaultException(FileFault.of(e).takeIf { it != FileFault.OTHER } ?: FileFault.NO_ACCESS, e.message)
        }
        val folder = File(cache(context), UUID.randomUUID().toString().take(8)).apply { mkdirs() }
        try {
            val file = File(folder, "run").apply { writeText(script + "\n") }
            val out = File(folder, "out")
            val done = File(folder, "done")
            val pid = File(folder, "pid")
            File(folder, "go").writeText("sh ${file.name} >out 2>&1 &\necho $! >pid\nwait $!\necho $? >part\nmv part done\n")
            service.exec("cd ${quote(folder.path)} && sh go >/dev/null 2>&1 &") ?: throw FileFaultException(FileFault.NO_ACCESS)
            fun process() = runCatching { pid.readText().trim().toInt() }.getOrNull()
            var asked = System.nanoTime()
            while (!done.exists()) {
                Thread.sleep(WAIT_STEP_MS)
                if (cancelled()) {
                    process()?.let { service.exec("pkill -P $it; kill $it") }
                    throw CancellationException()
                }
                if (System.nanoTime() - asked < CHECK_NS) continue
                // A long copy says nothing while it runs, so what is asked is whether it still does.
                val running = process()?.let { service.exec("kill -0 $it && echo up || echo gone") }
                if (!out.exists() || process() == null || running?.contains("gone") == true) {
                    Thread.sleep(WAIT_STEP_MS * 5)
                    if (!done.exists()) throw FileFaultException(FileFault.NO_ACCESS)
                }
                asked = System.nanoTime()
            }
            val text = out.readText()
            if (done.readText().trim() != "0") {
                val error = IOException(text.lineSequence().lastOrNull { it.isNotBlank() } ?: "")
                throw FileFaultException(FileFault.of(error).takeIf { it != FileFault.OTHER } ?: FileFault.NO_ACCESS, error.message)
            }
            return text
        } finally {
            FileOps.delete(folder)
        }
    }
}
