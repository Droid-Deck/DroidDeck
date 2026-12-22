package com.droiddeck.launcher.runtime

import android.content.Context
import android.graphics.BitmapFactory
import android.os.Build
import android.os.StatFs
import android.os.SystemClock
import android.system.Os
import android.util.Log
import androidx.annotation.StringRes
import com.droiddeck.launcher.R
import com.droiddeck.launcher.core.FileUtils
import com.droiddeck.launcher.session.SessionPhase
import com.droiddeck.launcher.session.SessionSnapshots
import com.droiddeck.launcher.session.SessionState
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.UUID
import org.json.JSONObject

object AppImageManager {
    private const val TAG = "AppImageManager"
    const val GUEST_DIR = "/opt/appimages/user"
    const val LAUNCHER = "/usr/local/bin/droiddeck-appimage-run"
    const val IMAGE = "image.AppImage"
    private const val INSTALLED = "image.installed"
    private const val IMAGE_STATE = ".droiddeck-image"
    private const val STOP_WAIT_MS = 60_000L
    private const val PENDING = ".pending"
    private const val WORK_PREFIX = ".import-"
    private const val INSTANCE = ".instance"
    private const val PROGRAMS = ".droiddeck-programs"
    private const val LOCK = ".lock"
    private const val REMOVED = ".removed"
    private const val IMPORT_LINK_PREFIX = ".import-of-"
    private const val NEW_LINK = ".app.new"
    private const val UNPACK_PREFIX = ".unpack."
    private val VERSION = Regex("app-[A-Za-z0-9-]+")
    private val lock = Any()
    // taken last and only for as long as INSTANCE is read and written: the main thread waits for it
    private val instanceLock = Any()
    // the imports and work folders that threads of this process are filling
    private val making = mutableSetOf<String>()
    private const val SHARP_ICON = 128

    class Item(val id: String, val name: String, val icon: File?, val comment: String?, val instance: String?) {
        val guestDir: String get() = "$GUEST_DIR/$id"
    }

    internal class Problem(@StringRes val text: Int, vararg val args: Any) {
        fun describe(context: Context): String = context.getString(text, *args)
    }

    private fun root(context: Context) = File(LinuxRuntime.rootDir(context), GUEST_DIR.substring(1))

    /** The new image was not put in place: the app put another there since it was looked at. */
    internal class ImageChanged : Exception()

    /*
     * Each unpacked version is a folder app-*, and "app" a link to the current one, which changes in one step. Links and
     * folders change under .lock, here and in droiddeck-appimage-run, which holds a shared lock on the version it runs from
     * until nothing of the app is left; versions are deleted here only, and not while a frozen session may need them.
     */

    fun list(context: Context): List<Item> {
        val root = root(context)
        val dirs = root.listFiles() ?: return emptyList()
        dirs.forEach { if (it.name.startsWith(REMOVED)) FileUtils.delete(it) else tidy(context, it) }
        return dirs.filter { !it.name.startsWith(".") && isShown(it) }.map { dir ->
            Item(
                dir.name,
                FileUtils.readString(File(dir, "name"))?.trim()?.takeIf { it.isNotEmpty() } ?: dir.name,
                File(dir, "icon.png").takeIf { it.isFile },
                FileUtils.readString(File(dir, "comment"))?.trim()?.takeIf { it.isNotEmpty() },
                instance(dir),
            )
        }.sortedBy { it.name.lowercase() }
    }

    private fun isShown(dir: File) = !isRemoved(dir) && isUnpacked(dir)

    private fun isRemoved(dir: File) = File(dir, REMOVED).let { it.exists() || Files.isLink(it) }

    /**
     * Marks [dir], whose .lock is held, as removed. An earlier DroidDeck knows no mark, and has what it starts taken away
     * in the same step: what becomes the mark is the link to the version, or the AppRun of an app from before versions.
     * False when a frozen session needs that AppRun, or it could not be done.
     */
    private fun retire(context: Context, dir: File): Boolean {
        val mark = File(dir, REMOVED)
        val app = File(dir, "app")
        val run = File(app, "AppRun")
        val retired = when {
            Files.isLink(app) -> app.renameTo(mark)
            run.exists() || Files.isLink(run) -> SessionSnapshots.unlessNeeded(context) { run.renameTo(mark) } == true
            else -> isRemoved(dir) || FileUtils.replaceString(mark, "")
        }
        // Steam shortcuts to other programs of the app go through these (droiddeck-steam-shortcuts)
        if (retired) dir.listFiles { f -> f.name.startsWith(IMPORT_LINK_PREFIX) && Files.isLink(f) }?.forEach { it.delete() }
        return retired
    }

    /** Whether there is a version to run. While a folder from before versions becomes one, only the link to be has it. */
    private fun isUnpacked(dir: File) = listOf("app", NEW_LINK, "app").any { name ->
        File(dir, "$name/AppRun").let { it.exists() || Files.isLink(it) }
    }

    /** Completes what was stopped in [dir] and deletes what is no longer used, unless the launcher works there now. */
    private fun tidy(context: Context, dir: File) = synchronized(lock) {
        if (dir.path in making || !dir.isDirectory) return@synchronized
        FileLock.take(File(dir, LOCK))?.use {
            if (isRemoved(dir)) {
                deleteUnused(context, dir)
                return@synchronized
            }
            settleUnused(context, dir)
            if (!File(dir, PENDING).exists()) {
                if (!mayRun() && !isUnpacked(dir) && !File(dir, IMAGE).exists() && dir.list().orEmpty().all { it.startsWith(".") || VERSION.matches(it) }) {
                    // a first import that was stopped before its image was in place
                    delete(dir)
                    return@synchronized
                }
                dropUnusedVersions(context, dir)
            }
            finishImport(context, dir)
        }
    }

    private fun versions(dir: File) = dir.listFiles { f -> VERSION.matches(f.name) && f.isDirectory && !Files.isLink(f) }.orEmpty().toList()

    private fun dropUnusedVersions(context: Context, dir: File) {
        if (mayRun()) return
        val current = linkOf(File(dir, "app"))
        // without a link there is nothing to tell which one is used
        if (current != null) versions(dir).filter { it.name != current }.forEach { version ->
            FileLock.take(version)?.use {
                whileNoSession {
                    val aside = File(dir, "$UNPACK_PREFIX${UUID.randomUUID()}")
                    if (!SessionSnapshots.needsFiles(context) && keepPrograms(dir, version) && version.renameTo(aside)) linkDeleted(dir)
                }
            }
        }
        if (current != null) linkDeleted(dir)
        dir.listFiles { f ->
            f.name.startsWith(UNPACK_PREFIX) || f.name.startsWith(WORK_PREFIX) && f.path !in making || f.name.startsWith(".") && f.name.endsWith(".part")
        }?.forEach(FileUtils::delete)
    }

    /** A Steam shortcut names the version its program is in, and gets the current one's once that is deleted. */
    private fun linkDeleted(dir: File) {
        File(dir, ".programs").list()?.filter { VERSION.matches(it) }?.map { File(dir, it).toPath() }?.forEach { gone ->
            if (java.nio.file.Files.notExists(gone, java.nio.file.LinkOption.NOFOLLOW_LINKS)) try {
                java.nio.file.Files.createSymbolicLink(gone, java.nio.file.Paths.get("app"))
            } catch (e: java.io.IOException) {
                Log.w(TAG, "$gone to the current version", e)
            }
        }
    }

    /** Runs [work], during which no session starts, which waits for it: null, without running it, when there is one. */
    private fun <T> whileNoSession(work: () -> T): T? = synchronized(SessionState.startLock) { if (mayRun()) null else work() }

    /** Keeps the list of what [version] starts as itself, which a Steam shortcut to one of its files is judged by. */
    private fun keepPrograms(dir: File, version: File): Boolean {
        val list = File(version, PROGRAMS).takeIf { it.isFile } ?: return true
        return list.renameTo(File(File(dir, ".programs").apply { mkdirs() }, version.name))
    }

    private fun linkOf(file: File) = if (Files.isLink(file)) java.nio.file.Files.readSymbolicLink(file.toPath()).toString() else null

    /** Runs [work] while no program runs from [dir], whose .lock is held; false, without running it, when one does or may. */
    private fun whileUnused(dir: File, work: () -> Unit): Boolean = whileNoSession { whileNoneRuns(dir, work) } == true

    private fun whileNoneRuns(dir: File, work: () -> Unit): Boolean {
        val held = mutableListOf<java.io.Closeable>()
        try {
            for (version in versions(dir) + listOfNotNull(File(dir, "app").takeIf { it.isDirectory && !Files.isLink(it) })) {
                held += FileLock.take(version) ?: return false
            }
            work()
            return true
        } finally {
            held.forEach { it.close() }
        }
    }

    private fun deleteUnused(context: Context, dir: File) {
        menuEntry(context, dir.name).delete()
        retire(context, dir)
        var aside: File? = null
        whileUnused(dir) { if (!SessionSnapshots.needsFiles(context)) aside = setAside(dir) }
        aside?.let(FileUtils::delete)
    }

    /** Takes the name away first: a deletion that is stopped does not leave half an app. */
    private fun delete(dir: File) {
        setAside(dir)?.let(FileUtils::delete)
    }

    private fun setAside(dir: File): File? {
        val aside = File(dir.parentFile, "$REMOVED-${UUID.randomUUID()}")
        if (dir.renameTo(aside)) return aside
        Log.e(TAG, "$dir could not be removed")
        return null
    }

    /** Waits until the launcher, which unpacks an image the app put there, is done in [dir]. */
    private fun <T> locked(dir: File, work: () -> T): T? {
        val until = SystemClock.elapsedRealtime() + STOP_WAIT_MS
        while (true) {
            FileLock.take(File(dir, LOCK))?.use { return synchronized(lock) { work() } }
            if (!dir.isDirectory || SystemClock.elapsedRealtime() > until) return null
            Thread.sleep(200)
        }
    }

    private fun newLink(dir: File, version: String): File? {
        val link = File(dir, NEW_LINK)
        link.delete()
        return try {
            java.nio.file.Files.createSymbolicLink(link.toPath(), java.nio.file.Paths.get(version))
            link
        } catch (e: java.io.IOException) {
            Log.e(TAG, "$link to $version", e)
            null
        }
    }

    private fun link(dir: File, version: String): Boolean = newLink(dir, version)?.renameTo(File(dir, "app")) == true

    /** Whether the app was unpacked before versions had folders of their own. */
    private fun isUnversioned(dir: File) = File(dir, "app").let { it.isDirectory && !Files.isLink(it) }

    /** Makes a version of an unversioned app, for another to take its place; [settle] completes one that was stopped. */
    private fun convert(dir: File) {
        if (!isUnversioned(dir)) return
        val version = File(dir, "app-${UUID.randomUUID()}")
        // what a conversion that was stopped left
        dir.listFiles { f -> VERSION.matches(f.name) && linkOf(f) == f.name }?.forEach { it.delete() }
        // in one step where Android has it: an earlier DroidDeck starts app/AppRun, and completes nothing
        try {
            java.nio.file.Files.createSymbolicLink(version.toPath(), java.nio.file.Paths.get(version.name))
            if (FileExchange.exchange(File(dir, "app"), version) || !isUnversioned(dir)) return
            version.delete()
        } catch (e: java.io.IOException) {
            Log.w(TAG, "$version for the app in $dir", e)
        }
        val link = newLink(dir, version.name) ?: return
        if (File(dir, "app").renameTo(version)) link.renameTo(File(dir, "app"))
    }

    /** What an import that was stopped still lacks: its icon, menu entry and, written last, its name. */
    private fun finishImport(context: Context, dir: File) {
        if (File(dir, "name").exists() || File(dir, PENDING).exists() || !File(dir, IMAGE).isFile || !File(dir, "app").isDirectory) return
        val name = describe(dir, dir.name)
        if (!writeMenuEntry(context, dir, name)) return
        FileUtils.replaceString(File(dir, "name"), name)
    }

    internal fun problem(file: File): Problem? {
        if (!file.isFile) return Problem(R.string.user_apps_file_gone)
        val head = ByteArray(20)
        try {
            RandomAccessFile(file, "r").use { if (it.read(head) < head.size) return Problem(R.string.appimg_too_small) }
        } catch (e: Exception) {
            return Problem(R.string.appimg_unreadable, e.message.toString())
        }
        if (head[0] != 0x7f.toByte() || head[1] != 'E'.code.toByte() || head[2] != 'L'.code.toByte() || head[3] != 'F'.code.toByte()) {
            return Problem(R.string.appimg_not_linux)
        }
        val machine = (head[18].toInt() and 0xff) or ((head[19].toInt() and 0xff) shl 8)
        return when {
            machine != LinuxFex.ELF_AARCH64 && !LinuxFex.isX86(machine) -> Problem(R.string.appimg_wrong_arch)
            head[8] != 'A'.code.toByte() || head[9] != 'I'.code.toByte() -> Problem(R.string.appimg_not_appimage)
            head[10].toInt() != 2 -> Problem(R.string.appimg_wrong_type, head[10].toInt())
            else -> null
        }
    }

    internal fun idFor(fileName: String, taken: Set<String>): String {
        val base = fileName.removeSuffix(".AppImage").removeSuffix(".appimage").lowercase()
            .replace(Regex("[^a-z0-9]+"), "-").trim('-').take(48).ifEmpty { "appimage" }
        var id = base
        var n = 2
        while (id in taken) id = "$base-${n++}"
        return id
    }

    /** Whether [id] can be that of an import: what comes from a link may be anything. */
    internal fun isId(id: String) = id.isNotEmpty() && '/' !in id && !id.startsWith(".")

    fun dir(context: Context, id: String) = File(root(context), id)

    /** What tells this import from a later one given the same id; one is made for an import from before they were kept. */
    internal fun instance(dir: File): String? = synchronized(instanceLock) {
        recordedInstance(dir)
            ?: UUID.randomUUID().toString().takeIf { dir.isDirectory && FileUtils.replaceString(File(dir, INSTANCE), it) }
    }

    private fun recordedInstance(dir: File): String? = FileUtils.readString(File(dir, INSTANCE))?.trim()?.takeIf { it.isNotEmpty() }

    private fun isInstance(dir: File, instance: String?) = instance != null && recordedInstance(dir) == instance

    /** Runs [work] while [instance] is the import in [dir]; null when it no longer is. */
    internal fun <T> change(dir: File, instance: String?, work: () -> T): T? =
        synchronized(lock) { if (isInstance(dir, instance) && !isRemoved(dir)) work() else null }

    /** Writes [name] in [dir] while [instance] is still the import there. */
    internal fun mark(dir: File, instance: String?, name: String): Boolean =
        change(dir, instance) { FileUtils.replaceString(File(dir, name), "") } == true

    fun import(
        context: Context, file: File, name: String?, icon: File?, meta: Map<String, String> = emptyMap(), onProgress: (String) -> Unit,
    ): String? {
        if (!LinuxRuntime.isInstalled(context)) return context.getString(R.string.user_apps_runtime_required)
        problem(file)?.let { return it.describe(context) }
        val base = root(context).apply { mkdirs() }
        if (StatFs(base.path).availableBytes < file.length() * 3) {
            return context.getString(R.string.appimg_no_space_import, FileUtils.sizeToString(file.length() * 3))
        }
        val instance = UUID.randomUUID().toString()
        val dir = synchronized(lock) {
            File(base, idFor(name ?: file.name, base.list()?.toSet() ?: emptySet())).also {
                val recorded = synchronized(instanceLock) {
                    it.mkdirs()
                    FileUtils.replaceString(File(it, INSTANCE), instance)
                }
                if (!recorded) {
                    FileUtils.delete(it)
                    return context.getString(R.string.appimg_import_failed)
                }
                making += it.path
            }
        }
        fun discard() = synchronized(lock) { if (isInstance(dir, instance)) delete(dir) }
        try {
            extract(context, dir, instance, file, meta, null, null, onProgress)?.let { discard(); return it }
            synchronized(lock) {
                if (!isInstance(dir, instance) || isRemoved(dir)) return context.getString(R.string.appimg_gone)
                val title = describe(dir, file.name.substringBeforeLast('.')).let { name ?: it }
                if (icon != null && !UserApps.saveIcon(icon, File(dir, "icon.png"))) Log.w(TAG, "icon ${icon.path} could not be read")
                if (!writeMenuEntry(context, dir, title) || !FileUtils.replaceString(File(dir, "name"), title)) {
                    menuEntry(context, dir.name).delete()
                    discard()
                    return context.getString(R.string.appimg_import_failed)
                }
            }
            return null
        } catch (e: Exception) {
            Log.e(TAG, "import ${file.name}", e)
            discard()
            return e.message ?: context.getString(R.string.appimg_import_failed)
        } finally {
            synchronized(lock) { making -= dir.path }
        }
    }

    /** Replaces the image whose state is [seen], and throws [ImageChanged] when the app has put another there since. */
    internal fun replace(
        context: Context, id: String, instance: String?, file: File, meta: Map<String, String>, seen: String?,
        unpack: ((File) -> String?)? = null, onProgress: (String) -> Unit,
    ): String? {
        problem(file)?.let { return it.describe(context) }
        val dir = dir(context, id)
        if (!isShown(dir) || !isInstance(dir, instance)) return context.getString(R.string.appimg_gone)
        if (StatFs(dir.path).availableBytes < file.length() * 3) {
            return context.getString(R.string.appimg_no_space_update, FileUtils.sizeToString(file.length() * 3))
        }
        return try {
            extract(context, dir, instance, file, meta, Seen(seen), unpack, onProgress)
        } catch (e: ImageChanged) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "replace $id", e)
            e.message ?: context.getString(R.string.appimg_update_failed)
        }
    }

    private class Seen(val state: String?)

    /** The state of the image kept in [dir], null when there is none. */
    internal fun imageState(dir: File): String? = guestState(File(dir, IMAGE))

    /**
     * Unpacks [file], the release [meta], beside the import [instance] in [dir], and puts it in its place when that is still the import
     * there: another may have been made under the id while this one was unpacked. [seen] is the image an update replaces.
     */
    private fun extract(
        context: Context, dir: File, instance: String?, file: File, meta: Map<String, String>, seen: Seen?,
        unpack: ((File) -> String?)?, onProgress: (String) -> Unit,
    ): String? {
        val work = File(dir, WORK_PREFIX + UUID.randomUUID())
        val gone = context.getString(R.string.appimg_gone)
        synchronized(lock) {
            if (!work.mkdir()) return gone
            making += work.path
        }
        try {
            (if (unpack != null) unpack(work) else unpackIn(context, dir, work, file, onProgress))?.let { return it }
            if (seen != null && !sessionEnded()) return context.getString(R.string.appimg_in_use)
            var problem: String? = context.getString(R.string.appimg_in_use)
            locked(dir) {
                // one stopped before, whose record this one's would replace
                val settled = settleUnused(context, dir)
                var put = false
                problem = when {
                    !isInstance(dir, instance) || isRemoved(dir) -> gone
                    !settled -> context.getString(R.string.appimg_in_use)
                    File(dir, PENDING).exists() -> context.getString(R.string.appimg_extract_failed)
                    // a frozen session has the paths of its files, which change
                    isUnversioned(dir) && SessionSnapshots.needsFiles(context) -> context.getString(R.string.appimg_in_use)
                    seen == null -> if (putInPlace(work, dir, meta)) null else context.getString(R.string.appimg_extract_failed)
                    !whileUnused(dir) {
                        if (imageState(dir) != seen.state) throw ImageChanged()
                        put = putInPlace(work, dir, meta)
                    } -> context.getString(R.string.appimg_in_use)
                    put && !File(dir, PENDING).exists() -> null
                    // the image is in its place: settle() has the app and its release follow
                    pendingWork(dir) == work.name -> context.getString(R.string.appimg_update_unfinished)
                    else -> context.getString(R.string.appimg_extract_failed)
                }
                if (put && !File(dir, PENDING).exists()) dropUnusedVersions(context, dir)
            }
            return problem
        } finally {
            // settle() still needs it while it is recorded
            synchronized(lock) {
                making -= work.path
                if (pendingWork(dir) != work.name) FileUtils.delete(work)
            }
        }
    }

    private fun unpackIn(context: Context, dir: File, work: File, file: File, onProgress: (String) -> Unit): String? {
        val image = File(work, IMAGE)
        val links = File(work, ".links").apply { mkdirs() }
        onProgress(context.getString(R.string.user_apps_copying, file.name))
        file.inputStream().use { input -> image.outputStream().use { FileUtils.copy(input, it) } }
        image.setExecutable(true, false)
        onProgress(context.getString(R.string.appimg_extracting, file.name))
        val unpack = if (LinuxFex.isX86(LinuxFex.elfMachine(image))) "${LinuxFex.TOOL} extract ./$IMAGE"
            else "./$IMAGE --appimage-extract || { rm -rf squashfs-root AppDir; ${LinuxFex.TOOL} extract ./$IMAGE; }"
        val out = StringBuilder()
        // droiddeck-appimage-run compares the image with this to tell that it changed; it moves together with the tree it is of.
        val status = GuestCommand.run(context, listOf(
            "/bin/bash", "-c",
            "cd \"$1\" && { $unpack; } >/dev/null && " +
                "tree=$(readlink -f squashfs-root) && { [ -x \"\$tree/AppRun\" ] || { echo \"AppRun is missing or cannot run\"; false; }; } && " +
                "mv \"\$tree\" app && chmod u+w app && TZ=UTC0 stat -Lc '%s %y %i' -- $IMAGE > app/$IMAGE_STATE && " +
                "{ /usr/local/bin/droiddeck-steam-shortcuts --programs app > app/$PROGRAMS 2>/dev/null || rm -f app/$PROGRAMS; }",
            "extract", "$GUEST_DIR/${dir.name}/${work.name}",
        ), logName = "appimage-import", linkDir = links) { line -> if (out.length < 2000) out.appendLine(line) }
        if (status != 0 || !File(work, "app").isDirectory) {
            return out.lines().lastOrNull { it.isNotBlank() }?.let { context.getString(R.string.appimg_extract_failed_detail, it) }
                ?: context.getString(R.string.appimg_extract_failed)
        }
        copyLinkedFiles(File(work, "app"), links)
        return null
    }

    /** Programs of a session that is stopping still run from the app's files. */
    private fun mayRun() = SessionState.running || SessionState.phase == SessionPhase.STOPPING

    /** Waits for a session that is stopping; false when it does not end. */
    private fun sessionEnded(): Boolean {
        val until = SystemClock.elapsedRealtime() + STOP_WAIT_MS
        while (SessionState.phase == SessionPhase.STOPPING) {
            if (SystemClock.elapsedRealtime() > until) return false
            Thread.sleep(200)
        }
        return true
    }

    private fun pendingRecord(dir: File) = FileUtils.readString(File(dir, PENDING))?.let { runCatching { JSONObject(it) }.getOrNull() }

    private fun pendingWork(dir: File) = pendingRecord(dir)?.optString("work")

    /** Null when what is recorded now cannot be read, which would be lost if it had to be put back. */
    private fun releaseRecord(dir: File, stamp: String, meta: Map<String, String>): JSONObject? {
        val before = JSONObject()
        for (name in meta.keys) {
            val file = File(dir, name)
            val value = FileUtils.readString(file)
            if (value == null && !file.isDirectory && !java.nio.file.Files.notExists(file.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) return null
            before.put(name, value ?: JSONObject.NULL)
        }
        return JSONObject().put("image", stamp).put("meta", JSONObject(meta)).put("before", before)
    }

    /** What is recorded in [dir] under [names], all of one release: the one before while another is not recorded whole. */
    internal fun recorded(dir: File, vararg names: String): Map<String, String?> = synchronized(lock) {
        val before = pendingRecord(dir)?.optJSONObject("before")
        names.associateWith { name ->
            val value = if (before?.has(name) == true) before.opt(name) as? String else FileUtils.readString(File(dir, name))
            value?.trim()?.takeIf { it.isNotEmpty() }
        }
    }

    /**
     * Puts the image and app unpacked in [work] into [dir], as the release [meta]. The image's move decides: stopped
     * before it, the import is as it was; after it, [settle] completes the rest. False when the image was not moved.
     */
    internal fun putInPlace(work: File, dir: File, meta: Map<String, String> = emptyMap()): Boolean {
        val image = File(work, IMAGE)
        val version = File(dir, "app-${UUID.randomUUID()}")
        val record = releaseRecord(dir, stamp(image) ?: return false, meta)?.put("work", work.name)?.put("version", version.name) ?: return false
        if (!image.isFile || !File(work, "app").renameTo(version)) return false
        if (!FileUtils.replaceString(File(dir, PENDING), record.toString()) || !image.renameTo(File(dir, IMAGE))) {
            File(dir, PENDING).delete()
            FileUtils.delete(version)
            return false
        }
        settle(dir)
        return version.isDirectory && File(dir, "app").canonicalFile == version.canonicalFile
    }

    /** [settle], unless that moves the files of an unversioned app a session may have open: false when it is left for later. */
    private fun settleUnused(context: Context, dir: File): Boolean {
        if (isUnversioned(dir) && File(dir, PENDING).exists()) {
            var settled = false
            whileUnused(dir) {
                if (!SessionSnapshots.needsFiles(context)) {
                    settle(dir)
                    settled = true
                }
            }
            return settled
        }
        settle(dir)
        return true
    }

    /** Completes a [putInPlace] in [dir] that was stopped, or drops what it left when it had not moved the image. */
    internal fun settle(dir: File): Unit = synchronized(lock) {
        if (isRemoved(dir)) return
        if (!File(dir, "app").exists()) File(dir, NEW_LINK).takeIf { it.isDirectory }?.renameTo(File(dir, "app"))
        val pending = File(dir, PENDING)
        val record = pendingRecord(dir) ?: return
        val image = File(dir, IMAGE)
        val app = File(dir, "app")
        val work = File(dir, File(record.optString("work")).name).takeIf { it.name.startsWith(WORK_PREFIX) }
        val version = record.optString("version").takeIf { VERSION.matches(it) && File(dir, it).isDirectory }
        fun isRecorded(file: File) = file.isFile && isStamped(file, record.optString("image"))
        // a first import has nothing before it to go back to: it is completed
        if (work != null && version != null && !app.exists() && !image.exists() && isRecorded(File(work, IMAGE))) File(work, IMAGE).renameTo(image)
        if (isRecorded(image)) {
            if (version != null) convert(dir)
            if (version != null && !link(dir, version)) return
            // when the app is still the one before, droiddeck-appimage-run sees that it is not of this image
            LinuxFex.writeArch(dir, LinuxFex.elfMachine(image))
            val meta = record.optJSONObject("meta") ?: JSONObject()
            val written = meta.keys().asSequence().toList().map { FileUtils.replaceString(File(dir, it), meta.getString(it)) }.all { it }
            // the recorded stamp: the app may have put another image there since it was compared
            if (!written || !FileUtils.replaceString(File(dir, INSTALLED), record.optString("image"))) {
                Log.w(TAG, "the release of $dir is recorded later")
                return
            }
        } else {
            val before = record.optJSONObject("before") ?: JSONObject()
            val restored = before.keys().asSequence().toList().map { name ->
                val file = File(dir, name)
                val value = before.opt(name) as? String
                if (value == null) !file.isFile || file.delete() else FileUtils.readString(file) == value || FileUtils.replaceString(file, value)
            }.all { it }
            if (!restored) return
        }
        pending.delete()
        work?.let(FileUtils::delete)
    }

    /** What tells an image from another put in its place, of the same size and time too; a move within the import keeps it. */
    internal fun stamp(image: File): String? = try {
        listOfNotNull(image.length(), image.lastModified(), fileNumber(image)).joinToString(" ")
    } catch (e: java.io.IOException) {
        null
    }

    private fun fileNumber(file: File): Long? {
        // "(dev=…,ino=…)", of which a restart may change the device
        val key = java.nio.file.Files.readAttributes(file.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java).fileKey()
        return Regex("ino=(\\d+)").find(key?.toString().orEmpty())?.groupValues?.get(1)?.toLongOrNull()
    }

    /** Whether [image] is the one with [stamp], which has no number of the file when it was made before those were kept. */
    private fun isStamped(image: File, stamp: String?): Boolean {
        val now = stamp(image) ?: return false
        return stamp == now || stamp?.count { it == ' ' } == 1 && now.startsWith("$stamp ")
    }

    /** The kept image, when the app has replaced it since DroidDeck installed it. */
    fun replacedImage(dir: File): File? {
        val image = File(dir, IMAGE).takeIf { it.isFile } ?: return null
        return image.takeIf { !isStamped(it, FileUtils.readString(File(dir, INSTALLED))?.trim()) }
    }

    /**
     * Records [meta] as the release of the image the app put in place of the one DroidDeck installed, when [matches]
     * accepts the image's bytes and the guest has unpacked that same file (droiddeck-appimage-run wrote its state).
     * False, with nothing written, when either is not so, the image changed meanwhile, or [instance] is no longer the import there.
     */
    fun adoptImage(dir: File, instance: String?, meta: Map<String, String>, matches: (InputStream) -> Boolean): Boolean {
        val image = File(dir, IMAGE)
        val input = try { FileInputStream(image) } catch (e: java.io.IOException) { return false }
        input.use {
            fun opened() = try { Os.fstat(it.fd) } catch (e: android.system.ErrnoException) { null }
            val opened = opened() ?: return false
            fun same(a: android.system.StructStat?, b: android.system.StructStat) =
                a != null && a.st_dev == b.st_dev && a.st_ino == b.st_ino && a.st_size == b.st_size && a.st_mtime == b.st_mtime
            fun current() = try { Os.stat(image.path) } catch (e: android.system.ErrnoException) { null }
            val state = guestState(image) ?: return false
            val stamp = stamp(image) ?: return false
            if (!same(current(), opened) || isStamped(image, FileUtils.readString(File(dir, INSTALLED))?.trim())) return false
            if (!matches(it.buffered(1 shl 16))) return false
            synchronized(lock) {
                if (!isInstance(dir, instance) || isRemoved(dir)) return false
                if (!same(current(), opened) || !same(opened(), opened) || stamp(image) != stamp || guestState(image) != state) return false
                if (!sameState(FileUtils.readString(File(dir, "app/$IMAGE_STATE"))?.trim(), state)) return false
                return recordRelease(dir, stamp, meta)
            }
        }
    }

    /**
     * Records [meta] as the release of the image with [stamp]. All of it or nothing: [settle] completes one that was
     * stopped, and drops it when the app has put another image there.
     */
    internal fun recordRelease(dir: File, stamp: String, meta: Map<String, String>): Boolean = synchronized(lock) {
        val record = releaseRecord(dir, stamp, meta) ?: return false
        if (File(dir, PENDING).exists() || !FileUtils.replaceString(File(dir, PENDING), record.toString())) return false
        settle(dir)
        FileUtils.readString(File(dir, INSTALLED))?.trim() == stamp
    }

    /**
     * What `TZ=UTC0 stat -Lc '%s %y %i'` prints for [file], as droiddeck-appimage-run records the image it unpacked.
     * From stat() itself: Android's java.nio gives file times in whole seconds.
     */
    internal fun guestState(file: File): String? {
        val st = try { Os.stat(file.path) } catch (e: android.system.ErrnoException) { return null }
        val number = try { fileNumber(file) } catch (e: java.io.IOException) { null } ?: return null
        // Android before 8.1 has the seconds only
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) guestState(st.st_size, st.st_mtim.tv_sec, st.st_mtim.tv_nsec, number)
            else guestState(st.st_size, st.st_mtime, null, number)
    }

    internal fun guestState(size: Long, seconds: Long, nanos: Long?, number: Long): String {
        val time = java.time.Instant.ofEpochSecond(seconds).atOffset(java.time.ZoneOffset.UTC)
            .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", java.util.Locale.ROOT))
        return "%d %s%s +0000 %d".format(java.util.Locale.ROOT, size, time, if (nanos == null) "" else ".%09d".format(java.util.Locale.ROOT, nanos), number)
    }

    /** Whether [a] and [b] are of one image; to the second when either has no more. */
    internal fun sameState(a: String?, b: String?): Boolean {
        val fraction = Regex("\\.\\d+")
        if (a == null || b == null) return false
        return a == b || (fraction !in a || fraction !in b) && a.replace(fraction, "") == b.replace(fraction, "")
    }

    private fun copyLinkedFiles(app: File, links: File) {
        val roots = setOf(links.path + "/", links.canonicalPath + "/")
        app.walkTopDown().onEnter { !Files.isLink(it) }.forEach { f ->
            if (!Files.isLink(f)) return@forEach
            val target = runCatching { Os.readlink(f.path) }.getOrNull() ?: return@forEach
            if (roots.none { target.startsWith(it) }) return@forEach
            val data = f.toPath().toRealPath()
            java.nio.file.Files.delete(f.toPath())
            java.nio.file.Files.copy(data, f.toPath())
            if (java.nio.file.Files.isExecutable(data)) f.setExecutable(true, false)
        }
    }

    /** Writes what the app says of itself, but for its name, which is returned. */
    private fun describe(dir: File, fallback: String): String {
        val app = File(dir, "app")
        val entry = app.listFiles { f -> f.isFile && f.name.endsWith(".desktop") }?.firstOrNull()
        val text = entry?.let { FileUtils.readString(it) }
        fun key(k: String) = text?.let { desktopKey(it, k) }
        key("Comment")?.let { FileUtils.replaceString(File(dir, "comment"), it) }
        key("Categories")?.let { FileUtils.replaceString(File(dir, "categories"), it) }
        if (!File(dir, "icon.png").isFile) restoreIcon(dir)
        return key("Name") ?: fallback
    }

    internal fun restoreIcon(dir: File) {
        val app = File(dir, "app")
        val entry = app.listFiles { f -> f.isFile && f.name.endsWith(".desktop") }?.firstOrNull()
        val iconName = entry?.let { FileUtils.readString(it) }?.let { desktopKey(it, "Icon") }
        val named = iconName?.let { n ->
            app.walkTopDown().maxDepth(8).filter { it.isFile && (it.name == "$n.png" || it.name == "$n.svg") }.toList()
        }.orEmpty()
        val png = named.filter(::isPng).maxByOrNull(::pngSide)
        val svg = named.firstOrNull { it.name.endsWith(".svg") }
        val pick = png?.takeIf { pngSide(it) >= SHARP_ICON } ?: svg ?: png ?: File(app, ".DirIcon").takeIf { it.isFile }
        val icon = File(dir, "icon.png")
        if (pick == null || !UserApps.saveIcon(pick, icon)) icon.delete()
    }

    private fun pngSide(f: File): Int {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.path, bounds)
        return minOf(bounds.outWidth, bounds.outHeight)
    }

    private fun isPng(f: File): Boolean = try {
        f.inputStream().use { val b = ByteArray(4); it.read(b) == 4 && b[1] == 'P'.code.toByte() && b[2] == 'N'.code.toByte() && b[3] == 'G'.code.toByte() }
    } catch (e: Exception) { false }

    internal fun desktopKey(desktop: String, key: String): String? {
        var inMain = false
        for (line in desktop.lineSequence()) {
            val t = line.trim()
            if (t.startsWith("[")) { inMain = t == "[Desktop Entry]"; continue }
            if (inMain && t.startsWith("$key=")) return t.substringAfter('=').trim().takeIf { it.isNotEmpty() }
        }
        return null
    }

    private fun menuEntry(context: Context, id: String) =
        File(LinuxRuntime.rootDir(context), "usr/local/share/applications/droiddeck-appimage-$id.desktop")

    internal fun writeMenuEntry(context: Context, dir: File, name: String = FileUtils.readString(File(dir, "name"))?.trim() ?: dir.name): Boolean {
        val id = dir.name
        val categories = FileUtils.readString(File(dir, "categories"))?.trim()?.takeIf { it.isNotEmpty() } ?: "Utility;"
        val icon = if (File(dir, "icon.png").isFile) "$GUEST_DIR/$id/icon.png" else "application-x-executable"
        val entry = menuEntry(context, id).also { it.parentFile?.mkdirs() }
        return FileUtils.replaceString(entry,
            "[Desktop Entry]\nType=Application\nName=$name\nExec=$LAUNCHER $GUEST_DIR/$id %U\nIcon=$icon\n" +
            "Terminal=false\nCategories=$categories\nX-DroidDeck-AppImage=$id\n")
    }

    /** The key droiddeck-open gives the image [file], which is [path] in the guest, as it is now; null when that cannot be told. */
    internal fun importKey(path: String, file: File): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O_MR1) return null
        val st = try { Os.stat(file.path) } catch (e: android.system.ErrnoException) { return null }
        return importKey(path, st.st_size, st.st_mtim.tv_sec, st.st_mtim.tv_nsec)
    }

    internal fun importKey(path: String, size: Long, seconds: Long, nanos: Long): String {
        val text = "$path\u0000$size\u0000${seconds * 1_000_000_000 + nanos}"
        return java.security.MessageDigest.getInstance("SHA-1").digest(text.toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }.take(16)
    }

    /**
     * The import the desktop made of the image [path] when its key was [key]. Those it made of earlier ones are removed,
     * when that is still the key of [file]: a request that comes late does not remove the import of a later image.
     */
    fun desktopImport(context: Context, key: String, path: String, file: File): String? {
        val (found, earlier) = desktopImports(context, key, path, file) ?: return null
        earlier.forEach { (id, instance) -> remove(context, id, instance) }
        return found
    }

    private fun desktopImports(context: Context, key: String, path: String, file: File): Pair<String, List<Pair<String, String?>>>? = synchronized(lock) {
        val made = root(context).listFiles().orEmpty().filter(::isShown).mapNotNull { dir ->
            FileUtils.readString(File(dir, UserApps.DESKTOP_IMPORT))?.lines()?.takeIf { it.getOrNull(1) == path || it.firstOrNull() == key }?.let { dir to it }
        }
        val found = made.firstOrNull { it.second.firstOrNull() == key }?.first ?: return@synchronized null
        if (importKey(path, file) != key) return@synchronized found.name to emptyList()
        fun age(dir: File) = File(dir, INSTANCE).lastModified()
        found.name to made.filter { (dir, asked) -> asked.firstOrNull() != key && age(dir) < age(found) }
            .map { (dir, _) -> dir.name to FileUtils.readString(File(dir, INSTANCE))?.trim() }
    }

    /**
     * False when it could not be removed. Its files stay while they may be in use, and are deleted by a later [list].
     * [removed] runs when no import has [id] any more, before another may be given it.
     */
    fun remove(context: Context, id: String, instance: String?, removed: () -> Unit = {}): Boolean {
        if (!isId(id)) return false
        val dir = File(root(context), id)
        fun gone() = synchronized(lock) { !dir.isDirectory.also { if (!it) removed() } }
        if (gone()) return true
        return locked(dir) {
            // an import whose instance could not be recorded is still removed; a later one in its place is not
            val current = FileUtils.readString(File(dir, INSTANCE))?.trim()?.takeIf { it.isNotEmpty() }
            if (current != null && current != instance) return@locked true
            if (!retire(context, dir)) return@locked false
            menuEntry(context, id).delete()
            removed()
            deleteUnused(context, dir)
            true
        } ?: gone()
    }

    private object Files {
        fun isLink(f: File) = java.nio.file.Files.isSymbolicLink(f.toPath())
    }
}
