package com.droiddeck.launcher.ports

import android.os.Environment
import java.io.File
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

// Copies (or moves) a PC game's files from where a store installed them to where its Android port reads them.
object PortData {
    enum class Shape { FOLDER, ZIP }

    // What to copy: the whole game folder, or the one file the port asks for.
    // [only]: the files and folders to take, each placed at the top of the target (as instructions such as "copy
    // `main.pak` and `properties`" mean); empty takes the whole game folder.
    // [record]: where this copy notes which source file each output came from (in DroidDeck's own storage, since some
    // ports check their folder's file list); a stopped copy reuses only outputs it can prove are the same file.
    // [move]: each source file is removed once its output is in place (renamed when both sit on one volume), so the
    // game never takes twice its size; folders it leaves empty are removed too. [keep]: source paths a move leaves
    // where they are (a store's install record, which its uninstall removes with the rest).
    // [oneFile]: [only] is a single file (decided when planned, since a move takes it out of the source).
    class Plan(val source: File, val target: File, val shape: Shape, val only: List<File> = emptyList(), val record: File? = null,
               val move: Boolean = false, val keep: Set<String> = emptySet(), val oneFile: Boolean = only.size == 1 && only[0].isFile) {
        val onlyFile: File? = only.singleOrNull()?.takeIf { oneFile }
        val zipFile: File get() = if (target.name.endsWith(".zip", ignoreCase = true)) target else File(target.parentFile, target.name + ".zip")
        val result: File get() = if (shape == Shape.ZIP) zipFile else onlyFile?.let { File(target, it.name) } ?: target
    }

    internal fun openSa2UsesZip(apk: PortCatalog.Apk?): Boolean =
        apk?.pkg == "com.sa2recomp.app" && apk.repo.equals("kittycache9/OpenSA2", ignoreCase = true)

    internal fun allowsZip(need: PortCatalog.DataNeed?, apk: PortCatalog.Apk?): Boolean =
        need?.zipOk != false || (need.fileName == null && openSa2UsesZip(apk))

    internal fun acceptsDelivery(path: String, need: PortCatalog.DataNeed?, apk: PortCatalog.Apk?): Boolean =
        File(path).isDirectory || !path.endsWith(".zip", ignoreCase = true) || allowsZip(need, apk) ||
            need?.fileName?.substringAfterLast('/')?.equals(File(path).name, ignoreCase = true) == true

    internal data class OpenSa2Input(val file: File, val isZip: Boolean)

    internal fun sameZipTransfer(staged: File, source: File?, target: File?, shape: Shape): Boolean =
        shape == Shape.ZIP && source == staged && target == staged

    private const val OPEN_SA2_EXE = "sonic2app.exe"
    private const val OPEN_SA2_RESOURCES = "resource"
    private fun openSa2Asset(path: String, size: Long): Boolean =
        size > 0 && path.startsWith("$OPEN_SA2_RESOURCES/")

    internal fun openSa2Input(files: List<File>): OpenSa2Input? {
        val archive = files.firstOrNull { file ->
            file.isFile && file.extension.equals("zip", ignoreCase = true) && runCatching {
                ZipFile(file).use { zip ->
                    (zip.getEntry(OPEN_SA2_EXE)?.size ?: 0) > 0 && zip.entries().asSequence().any {
                        !it.isDirectory && openSa2Asset(it.name, it.size)
                    }
                }
            }.getOrDefault(false)
        }
        if (archive != null) return OpenSa2Input(archive, isZip = true)
        return files.firstOrNull { file ->
            file.isDirectory && file.resolve(OPEN_SA2_EXE).let { it.isFile && it.length() > 0 } &&
                openSa2ResourcesPresent(File(file, OPEN_SA2_RESOURCES))
        }?.let { OpenSa2Input(it, isZip = false) }
    }

    private fun openSa2ResourcesPresent(dir: File): Boolean = runCatching {
        Files.walk(dir.toPath()).use { files ->
            files.anyMatch { Files.isRegularFile(it, java.nio.file.LinkOption.NOFOLLOW_LINKS) && Files.size(it) > 0 }
        }
    }.getOrDefault(false)

    fun storageRoot(): File = Environment.getExternalStorageDirectory()

    // The folder the catalog names, or a folder of DroidDeck's own under Download that the port's file picker can open.
    fun defaultTarget(port: PortCatalog.Port, need: PortCatalog.DataNeed?, root: File = storageRoot()): File =
        need?.path?.let { PortCatalog.safePath(it) }?.let { File(root, it) }?.takeIf { inside(it, root) } ?: staging(port, root)

    // Download/DroidDeckPorts/<game>, unless that resolves (through a link) somewhere else; then the first numbered
    // name that doesn't. A name that doesn't exist yet always resolves inside, so this never settles on a link out.
    internal fun staging(port: PortCatalog.Port, root: File): File {
        val ports = File(root, "Download/DroidDeckPorts")
        val name = safeName(port.game.ifBlank { port.name })
        return (sequenceOf(name, "$name (DroidDeck)") + (2..1000).asSequence().map { "$name (DroidDeck $it)" })
            .map { File(ports, it) }.firstOrNull { inside(it, ports) }
            ?: throw java.io.IOException("no folder under $ports for $name")
    }

    // Whether [file] resolves (links included) to somewhere under [root].
    internal fun inside(file: File, root: File): Boolean = runCatching {
        file.canonicalPath.startsWith(root.canonicalPath.trimEnd('/') + "/")
    }.getOrDefault(false)

    internal fun safeName(name: String): String = name.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), " ").replace(Regex("\\s+"), " ").trim()
        .takeIf { it.isNotEmpty() && it.any { c -> c != '.' } } ?: "Game"

    // Android keeps other apps' Android/data and Android/obb folders from every app but the owner since Android 11.
    fun isPrivateAppFolder(path: String?): Boolean {
        val p = path?.trim('/')?.lowercase() ?: return false
        return p.startsWith("android/data/") || p.startsWith("android/obb/") || p == "android/data" || p == "android/obb"
    }

    fun packageOfPrivateFolder(path: String?): String? =
        path?.trim('/')?.split('/')?.takeIf { it.size >= 3 && isPrivateAppFolder(path) }?.get(2)

    // Where a catalog folder sits, which decides whether DroidDeck may make and fill it:
    // PUBLIC: anywhere else on shared storage. Writable with all-files access; created when the copy runs (like
    //   mkdir -p), before or after the port is installed, and kept if the port is uninstalled.
    // APP_MEDIA: Android/media/<package>. Also writable with all-files access, and MediaProvider gives files there to
    //   <package> by their path, so the port can read them whoever wrote them.
    // APP_PRIVATE: Android/data or Android/obb/<package>. From Android 11 no other app may write there, all-files access
    //   included; before that only once <package> is installed, so the folder isn't made before Android knows its
    //   owner. Android deletes it with the app.
    enum class Kind { PUBLIC, APP_MEDIA, APP_PRIVATE }

    fun kindOf(path: String?): Kind {
        val p = path?.trim('/')?.lowercase() ?: return Kind.PUBLIC
        return when {
            isPrivateAppFolder(p) -> Kind.APP_PRIVATE
            p.startsWith("android/media/") -> Kind.APP_MEDIA
            else -> Kind.PUBLIC
        }
    }

    fun packageOfFolder(path: String?): String? =
        path?.trim('/')?.split('/')?.takeIf { it.size >= 3 && it[0].equals("Android", ignoreCase = true) && kindOf(path) != Kind.PUBLIC }?.get(2)

    fun canWrite(dir: File, root: File = storageRoot(), sdk: Int = android.os.Build.VERSION.SDK_INT, ownerInstalled: Boolean = false): Boolean {
        val rel = dir.absolutePath.removePrefix(root.absolutePath).trim('/')
        if (kindOf(rel) == Kind.APP_PRIVATE && (sdk >= 30 || !ownerInstalled)) return false
        var d: File? = dir
        while (d != null && !d.exists()) d = d.parentFile
        return d != null && d.isDirectory && d.canWrite()
    }

    class MissingFile(val name: String) : IOException("$name is not in the chosen folder")

    class Overlap : IOException("the target is inside the source or the source inside the target")

    fun plan(port: PortCatalog.Port, need: PortCatalog.DataNeed?, source: File, target: File, shape: Shape, named: List<String> = emptyList(),
             record: File? = null, move: Boolean = false, keep: Set<String> = emptySet()): Plan {
        if (need?.wholeFolder == true) {
            require(shape == Shape.FOLDER && named.isEmpty()) { "This port requires the complete game folder." }
        }
        // A stopped move already took what is gone from the source and sits in the target: it stays in the plan, as a
        // path that no longer exists, so the plan keeps its shape and the rest is still taken.
        fun find(name: String): File = PortMatch.locate(source, name)
            ?: if (move && shape == Shape.FOLDER && PortMatch.locate(target, name) != null) File(source, File(name).name) else throw MissingFile(name)
        need?.fileName?.let { name ->
            val only = find(name).takeIf { it.isFile || !it.exists() } ?: throw MissingFile(name)
            return Plan(source, target, shape, listOf(only), record, move, keep, oneFile = true)
        }
        // Every name picked must still be there; an empty list here would otherwise mean the whole folder.
        return Plan(source, target, shape, named.map { find(it) }.distinct(), record, move, keep)
    }

    // Which of the names a port's instructions mention this copy of the game has, so the page can offer them alone.
    fun present(source: File, names: List<String>): List<String> = names.filter { PortMatch.locate(source, it) != null }

    class Item(val file: File, val rel: String, val size: Long)

    // One attribute read per entry: shared storage and SD cards go through FUSE, where each stat costs milliseconds.
    fun files(plan: Plan): List<Item> {
        val roots = plan.only.ifEmpty { null }
        val out = mutableListOf<Item>()
        if (roots == null) walk(plan.source, plan.source, out)
        else roots.forEach { r -> if (r.isFile) out += Item(r, r.name, r.length()) else if (r.exists()) walk(r, r.parentFile ?: r, out) }
        return out.distinctBy { it.rel }.sortedBy { it.rel }
    }

    private fun walk(dir: File, base: File, out: MutableList<Item>) {
        val root = base.toPath()
        java.nio.file.Files.walkFileTree(dir.toPath(), object : java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
            override fun visitFile(file: java.nio.file.Path, attrs: java.nio.file.attribute.BasicFileAttributes): java.nio.file.FileVisitResult {
                if (attrs.isRegularFile) out += Item(file.toFile(), root.relativize(file).toString().replace('\\', '/'), attrs.size())
                return java.nio.file.FileVisitResult.CONTINUE
            }

            // A file that can't be read would make the copy incomplete, so the copy stops instead of skipping it.
            override fun visitFileFailed(file: java.nio.file.Path, exc: IOException): java.nio.file.FileVisitResult = throw exc
        })
    }

    class Progress(val done: Long, val total: Long, val file: String)

    // Writing into the tree being read would overwrite files before they are read.
    internal fun overlaps(a: File, b: File): Boolean {
        val x = a.canonicalPath.trimEnd('/') + "/"
        val y = b.canonicalPath.trimEnd('/') + "/"
        return x.startsWith(y) || y.startsWith(x)
    }

    // The source file's identity as well as its path, size and time: a file replaced at the same path is a new file.
    internal fun sourceKey(item: Item): String {
        val id = runCatching {
            java.nio.file.Files.readAttributes(item.file.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java).fileKey()?.toString()
        }.getOrNull().orEmpty()
        return "${item.file.absolutePath}|${item.size}|${item.file.lastModified()}|$id"
    }

    // An output this copy (or a stopped one into the same folder) wrote from this very source file, still whole.
    internal fun alreadyCopied(dest: File, item: Item, record: Map<String, String>): Boolean =
        record[item.rel] == sourceKey(item) && dest.isFile && dest.length() == item.size && item.file.length() == item.size

    private fun readRecord(file: File?): MutableMap<String, String> = runCatching {
        val json = org.json.JSONObject(file!!.readText())
        json.keys().asSequence().associateWith { json.getString(it) }.toMutableMap()
    }.getOrDefault(HashMap())

    private fun writeRecord(file: File?, record: Map<String, String>) {
        file ?: return
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(org.json.JSONObject(record).toString())
            java.nio.file.Files.move(tmp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun pathId(file: File): String = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)

    internal fun destKey(file: File): String {
        val attrs = runCatching {
            Files.readAttributes(file.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java, java.nio.file.LinkOption.NOFOLLOW_LINKS)
        }.getOrNull() ?: return ""
        if (!attrs.isRegularFile) return ""
        val id = attrs.fileKey()?.toString().orEmpty()
        return "${attrs.size()}|${attrs.lastModifiedTime().toMillis()}|$id"
    }

    internal fun repairedFile(record: File?): File? = record?.let { File(it.parentFile, it.name + ".repaired") }

    private fun readRepaired(record: File?, source: File, target: File): Pair<Boolean, MutableMap<String, String>> {
        val file = repairedFile(record) ?: return false to HashMap()
        if (!file.isFile) return false to HashMap()
        return runCatching {
            val lines = file.readLines()
            val header = lines.firstOrNull { it.isNotBlank() }?.let { org.json.JSONObject(it) } ?: return false to HashMap()
            if (header.optString("source") != pathId(source) || header.optString("target") != pathId(target)) return false to HashMap()
            val raw = LinkedHashMap<String, String>()
            for (line in lines.drop(1)) {
                if (line.isBlank()) continue
                val entry = runCatching { org.json.JSONObject(line) }.getOrNull() ?: continue
                val rel = entry.optString("rel").replace('\\', '/')
                val key = entry.optString("key")
                val parts = rel.split('/').filter { it.isNotEmpty() && it != "." }
                if (key.isEmpty() || parts.isEmpty() || parts.any { it == ".." }) continue
                raw[parts.joinToString("/")] = key
            }
            val valid = HashMap<String, String>(raw.size)
            for ((rel, savedKey) in raw) {
                val dest = rel.split('/').fold(target.absoluteFile) { acc, part -> File(acc, part) }
                if (inside(dest, target) && destKey(dest) == savedKey) valid[rel] = savedKey
            }
            true to valid
        }.getOrDefault(false to HashMap())
    }

    // Append-only journal next to [plan.record] so every moved file is recorded before source removal
    // and survives process death without rewriting the whole list per file.
    private class RepairedJournal(
        private val file: File?,
        private val source: File,
        private val target: File,
        private val existingHeader: Boolean,
        private val entries: MutableMap<String, String>,
    ) {
        private var out: java.io.FileOutputStream? = null
        private var headerWritten = existingHeader
        private var dirty = false

        fun record(rel: String, key: String): Boolean {
            if (key.isEmpty()) return false
            entries[rel] = key
            if (file == null) return true
            if (!appendEntry(rel, key)) {
                dirty = true
                closeStream()
                return false
            }
            return true
        }

        fun flushPending() {
            if (!dirty || file == null) return
            if (rewriteAll()) dirty = false
        }

        fun close() {
            flushPending()
            closeStream()
        }

        private fun appendEntry(rel: String, key: String): Boolean = runCatching {
            val targetFile = file ?: return false
            if (!headerWritten) {
                if (!rewriteAll()) return false
                headerWritten = true
                dirty = false
                return true
            }
            if (dirty) {
                if (!rewriteAll()) return false
                dirty = false
                return true
            }
            val stream = out ?: openAppend(targetFile).also { out = it }
            val line = org.json.JSONObject().put("rel", rel).put("key", key).toString() + "\n"
            stream.write(line.toByteArray(Charsets.UTF_8))
            stream.flush()
            true
        }.getOrDefault(false)

        private fun openAppend(targetFile: File): java.io.FileOutputStream {
            targetFile.parentFile?.mkdirs()
            if (targetFile.isFile && targetFile.length() > 0) {
                java.io.RandomAccessFile(targetFile, "rw").use { raf ->
                    raf.seek(targetFile.length() - 1)
                    if (raf.read() != '\n'.code) {
                        raf.seek(targetFile.length())
                        raf.write('\n'.code)
                    }
                }
            }
            return java.io.FileOutputStream(targetFile, true)
        }

        private fun rewriteAll(): Boolean = runCatching {
            val targetFile = file ?: return false
            closeStream()
            targetFile.parentFile?.mkdirs()
            val tmp = File(targetFile.parentFile, targetFile.name + ".tmp")
            val sb = StringBuilder()
            sb.append(org.json.JSONObject().put("source", pathId(source)).put("target", pathId(target)).toString()).append('\n')
            for ((rel, key) in entries.toSortedMap()) {
                sb.append(org.json.JSONObject().put("rel", rel).put("key", key).toString()).append('\n')
            }
            tmp.writeText(sb.toString())
            Files.move(tmp.toPath(), targetFile.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            true
        }.getOrDefault(false)

        private fun closeStream() {
            runCatching { out?.close() }
            out = null
        }
    }

    internal fun clearRepaired(record: File?) {
        val file = repairedFile(record) ?: return
        runCatching {
            file.delete()
            File(file.parentFile, file.name + ".tmp").delete()
        }
    }

    private fun reserveZipName(dest: File): File {
        for (index in 1..1000) {
            val candidate = if (index == 1) dest else File(dest.parentFile, "${dest.nameWithoutExtension} ($index).zip")
            try {
                Files.createFile(candidate.toPath())
                return candidate
            } catch (_: FileAlreadyExistsException) {
                // Try the next name, including when a file appeared while the ZIP was being written.
            }
        }
        throw IOException("no available ZIP name beside $dest")
    }

    // The complete file is renamed from a temporary sibling. A new ZIP replaces only its own exclusive reservation.
    private inline fun publish(dest: File, keepExistingZip: Boolean = false, write: (File) -> Unit): File {
        val dir = dest.parentFile ?: throw IOException("no folder for $dest")
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("could not create $dir")
        val part = File.createTempFile(".dd-", ".part", dir)
        try {
            write(part)
            val output = if (keepExistingZip) reserveZipName(dest) else dest
            try {
                Files.move(part.toPath(), output.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE)
            } catch (e: Exception) {
                if (keepExistingZip) output.delete()
                throw e
            }
            return output
        } finally {
            part.delete()
        }
    }

    fun copy(plan: Plan, cancelled: () -> Boolean = { false }, starting: () -> Unit = {},
             keepExistingZip: Boolean = false, onRepaired: (Set<String>) -> Unit = {}, progress: (Progress) -> Unit = {}): File {
        // A move must be able to find the same published archive when cleanup resumes.
        require(!keepExistingZip || (plan.shape == Shape.ZIP && !plan.move))
        val out = if (plan.shape == Shape.ZIP) plan.zipFile else plan.target
        if (overlaps(plan.source, out)) throw Overlap()
        val trackRepaired = plan.shape == Shape.FOLDER && plan.only.isEmpty()
        val (matchedJournal, savedRepaired) = if (trackRepaired) readRepaired(plan.record, plan.source, plan.target) else (false to HashMap())
        val list = if (plan.move && plan.only.isEmpty() && !plan.source.exists()) emptyList() else files(plan)
        // A stopped move may already have taken every file; what it left in the target is the result.
        if (list.isEmpty()) {
            if (plan.move && plan.result.exists()) {
                if (trackRepaired) onRepaired(savedRepaired.keys)
                return plan.result
            }
            throw IOException("no files in ${plan.source}")
        }
        // OpenSA2's non-destructive ZIP path: validate the exact planned entries, including selected-only copies.
        if (keepExistingZip) {
            if (list.none { it.rel == OPEN_SA2_EXE && it.size > 0 }) throw MissingFile(OPEN_SA2_EXE)
            if (list.none { openSa2Asset(it.rel, it.size) }) throw MissingFile(OPEN_SA2_RESOURCES)
        }
        val total = list.sumOf { it.size }
        var done = 0L
        val buf = ByteArray(1 shl 20)
        fun pump(from: File, to: java.io.OutputStream, rel: String) = from.inputStream().use { input ->
            while (true) {
                val n = input.read(buf); if (n < 0) break
                to.write(buf, 0, n); done += n
                progress(Progress(done, total, rel))
                if (cancelled()) throw InterruptedException()
            }
        }
        if (plan.shape == Shape.ZIP) {
            val zip = plan.zipFile
            // A move whose archive was published but whose clean-up stopped: rebuilding it from what is left would drop
            // the files already taken, so the archive stays and only the clean-up is finished.
            if (plan.move && zip.isFile && zipHolds(zip, list)) {
                list.forEach { if (it.rel !in plan.keep) remove(it.file) }; pruneEmpty(plan)
                return zip
            }
            val published = publish(zip, keepExistingZip) { part ->
                ZipOutputStream(part.outputStream().buffered(1 shl 20)).use { z ->
                    z.setLevel(Deflater.BEST_SPEED)
                    for (item in list) {
                        if (cancelled()) throw InterruptedException()
                        val before = sourceKey(item)
                        z.putNextEntry(ZipEntry(item.rel).apply { time = item.file.lastModified() })
                        pump(item.file, z, item.rel)
                        z.closeEntry()
                        // A source that changed while it was read fails the archive before it replaces the old one.
                        if (sourceKey(item) != before || item.file.length() != item.size) throw IOException("${item.rel} changed while it was copied; copy again")
                    }
                }
                if (cancelled()) throw InterruptedException()
            }
            // The archive is complete before anything is taken from the source.
            if (plan.move) { list.forEach { if (it.rel !in plan.keep) remove(it.file) }; pruneEmpty(plan) }
            return published
        }
        if (cancelled()) throw InterruptedException()
        starting()
        if (!plan.target.isDirectory && !plan.target.mkdirs()) throw IOException("could not create ${plan.target}")
        val record = readRecord(plan.record)
        val repaired = if (trackRepaired) savedRepaired.keys.toMutableSet() else mutableSetOf()
        if (trackRepaired && !matchedJournal) clearRepaired(plan.record)
        val journal = if (trackRepaired && plan.move && plan.record != null) {
            RepairedJournal(repairedFile(plan.record), plan.source, plan.target, matchedJournal, savedRepaired)
        } else null
        var unsaved = 0
        try {
            for (item in list) {
                if (cancelled()) throw InterruptedException()
                val dest = File(plan.target, item.rel)
                // A link already in the target must not carry a file out of it.
                // The nearest folder that exists decides where missing ones would be created.
                var folder: File = dest.parentFile ?: plan.target
                while (!folder.exists() && folder.parentFile != null) folder = folder.parentFile!!
                if (!inside(folder, plan.target) && folder.canonicalPath != plan.target.canonicalPath) {
                    throw IOException("${item.rel} would be written outside ${plan.target}")
                }
                val taken = plan.move && item.rel !in plan.keep
                // Before a source is deleted or a whole-folder output is reported repaired, its output must hold the same bytes.
                if (alreadyCopied(dest, item, record) && ((!taken && !trackRepaired) || sameBytes(item.file, dest, cancelled))) {
                    if (taken && journal != null && !journal.record(item.rel, destKey(dest))) {
                        throw IOException("could not record repaired move path for ${item.rel}")
                    }
                    if (taken) remove(item.file)
                    if (trackRepaired) repaired += item.rel
                    done += item.size; progress(Progress(done, total, item.rel)); continue
                }
                // Forget the old output before replacing it, so a stop between the two can't vouch for the new bytes.
                if (record.remove(item.rel) != null) writeRecord(plan.record, record)
                // On one volume a move is a rename: instant, and the file is never in two places.
                if (taken) {
                    val beforeKey = if (journal != null) destKey(item.file) else ""
                    if (journal != null && (beforeKey.isEmpty() || !journal.record(item.rel, beforeKey))) {
                        throw IOException("could not record repaired move path for ${item.rel}")
                    }
                    if (rename(item.file, dest)) {
                        if (trackRepaired) {
                            repaired += item.rel
                            val afterKey = destKey(dest)
                            if (afterKey.isNotEmpty() && afterKey != beforeKey) journal?.record(item.rel, afterKey)
                        }
                        done += item.size; progress(Progress(done, total, item.rel))
                        if (cancelled()) throw InterruptedException()
                        continue
                    }
                }
                // The source's revision before reading. One that changed while it was read is never published, so the
                // existing file stays as it was and the next copy tries again.
                val before = sourceKey(item)
                publish(dest) { part ->
                    part.outputStream().use { pump(item.file, it, item.rel) }
                    if (sourceKey(item) != before) throw IOException("${item.rel} changed while it was copied; copy again")
                }
                dest.setLastModified(item.file.lastModified())
                record[item.rel] = before
                if (++unsaved >= 50) { writeRecord(plan.record, record); unsaved = 0 }
                if (taken && journal != null && !journal.record(item.rel, destKey(dest))) {
                    throw IOException("could not record repaired move path for ${item.rel}")
                }
                // Taken from the source only once its copy is in place, so a stop never loses a file.
                if (taken) remove(item.file)
                if (trackRepaired) repaired += item.rel
            }
        } finally {
            writeRecord(plan.record, record)
            journal?.close()
        }
        if (plan.move) pruneEmpty(plan)
        if (trackRepaired) onRepaired(repaired)
        return plan.result
    }

    // Whether every file is in [zip] with the same size and CRC, so the archive already holds them.
    internal fun zipHolds(zip: File, list: List<Item>): Boolean = runCatching {
        java.util.zip.ZipFile(zip).use { z ->
            list.all { item ->
                val entry = z.getEntry(item.rel) ?: return@all false
                entry.size == item.size && entry.crc == crc(item.file)
            }
        }
    }.getOrDefault(false)

    private fun crc(file: File): Long {
        val c = java.util.zip.CRC32()
        val buf = ByteArray(1 shl 20)
        file.inputStream().use { input -> while (true) { val n = input.read(buf); if (n < 0) break; c.update(buf, 0, n) } }
        return c.value
    }

    internal fun sameBytes(a: File, b: File, cancelled: () -> Boolean = { false }): Boolean {
        if (cancelled()) throw InterruptedException()
        if (a.length() != b.length()) return false
        val x = ByteArray(1 shl 20)
        val y = ByteArray(1 shl 20)
        return try {
            a.inputStream().use { ia ->
                b.inputStream().use { ib ->
                    while (true) {
                        if (cancelled()) throw InterruptedException()
                        val n = fill(ia, x)
                        if (fill(ib, y) != n) return false
                        if (n == 0) return true
                        for (i in 0 until n) if (x[i] != y[i]) return false
                    }
                    @Suppress("UNREACHABLE_CODE") false
                }
            }
        } catch (e: InterruptedException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    // Reads until [buf] is full or the stream ends; the count read.
    private fun fill(input: java.io.InputStream, buf: ByteArray): Int {
        var n = 0
        while (n < buf.size) { val r = input.read(buf, n, buf.size - n); if (r < 0) break; n += r }
        return n
    }

    // A rename over [dest]; false when the two are on different volumes (or the rename is refused), so the file is copied.
    internal fun rename(from: File, dest: File): Boolean {
        val dir = dest.parentFile ?: return false
        if (!dir.isDirectory && !dir.mkdirs()) return false
        return try {
            java.nio.file.Files.move(from.toPath(), dest.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            true
        } catch (e: IOException) {
            false
        } catch (e: UnsupportedOperationException) {
            false
        }
    }

    private fun remove(file: File) {
        if (!file.delete() && file.exists()) throw IOException("could not remove ${file.path} after copying it")
    }

    // The folders a move emptied, deepest first; a folder with anything left in it (a kept file) stays.
    private fun pruneEmpty(plan: Plan) {
        val roots = plan.only.filter { it.isDirectory }.ifEmpty { if (plan.only.isEmpty()) listOf(plan.source) else emptyList() }
        roots.forEach { root ->
            root.walkBottomUp().onEnter { !java.nio.file.Files.isSymbolicLink(it.toPath()) }
                .filter { !java.nio.file.Files.isSymbolicLink(it.toPath()) && it.isDirectory && it.list()?.isEmpty() == true }.forEach { it.delete() }
        }
    }
}
