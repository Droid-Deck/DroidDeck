package com.droiddeck.launcher.session

import android.content.ContentResolver
import android.content.Context
import android.database.ContentObserver
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.Process
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import android.webkit.MimeTypeMap
import com.droiddeck.launcher.files.PhoneFolders
import java.io.Closeable
import java.io.FileDescriptor
import java.io.File
import java.io.FileNotFoundException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Serves the folders picked for Linux while Android denies their paths: the native hook sends the
 * calls on a shadow tree, which mirrors names, sizes and times with no data and no permissions,
 * and gets back files opened through the folder's document grant.
 *
 * Requests are one line of tab-separated fields (an operation and host paths in the shadow tree);
 * the answer is an errno in decimal and, for OPEN, the file.
 */
class PhoneFolderBridge private constructor(
    private val context: Context,
    private val shadowBase: File,
    private val roots: Map<String, Root>,
) : Closeable {
    class Root(val key: String, val folder: PhoneFolders.Folder, val shadow: File)

    /** A mount of a chosen folder: its shadow tree at [guest]. */
    data class Mount(val shadow: File, val guest: String)

    val socketName = "dd-phonefolders-" + UUID.randomUUID()
    private val server = LocalServerSocket(socketName)
    private val pool = Executors.newCachedThreadPool()
    private val listed = ConcurrentHashMap<String, Long>()
    private val resolver: ContentResolver = context.contentResolver
    private val watcher = HandlerThread("phone-folders-watch").apply { start() }
    private val observers = ArrayList<ContentObserver>()
    @Volatile private var closed = false

    // guarded by shadowLock: what changing() made, and the names its folders had before it
    private var made: HashSet<String>? = null
    private val namesBefore = HashMap<String, Set<String>>()
    private val fresh = HashSet<String>()
    private val rescuing: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** What the hook is given: the socket, the shadow trees' parent, and where each tree is mounted. */
    fun environment(mounts: List<Mount>): String =
        "DDNATV_PHONE_BRIDGE=$socketName|${shadowBase.path}" + mounts.joinToString("") { "|${it.guest}=${it.shadow.name}" }

    private fun start() {
        PhoneFolderLimits.reset()
        ids = runCatching { PhoneFolderIds(File(shadowBase.path + ".ids")) }
            .onFailure { Log.w(TAG, "phone folder: could not make the table of file numbers", it) }.getOrNull()
        runCatching { finishJournal() }.onFailure { Log.w(TAG, "phone folder: could not finish the renames left from before", it) }
        for (root in roots.values) {
            root.shadow.mkdirs()
            closeFolders(root.shadow)
            pool.execute {
                // what a program left there when the app was stopped is put on the phone
                runCatching { leftovers(root).forEach { rescue(it) } }.onFailure { Log.w(TAG, "phone folder: could not look for what programs left", it) }
                runCatching { list(root, "") }
            }
            val observer = object : ContentObserver(Handler(watcher.looper)) {
                override fun onChange(selfChange: Boolean, uri: Uri?) {
                    if (closed) return
                    listed.keys.filter { it == root.key || it.startsWith(root.key + "/") }.forEach { listed.remove(it) }
                    // the pool is shut down when the bridge closes, which may come first
                    runCatching { pool.execute { runCatching { refreshListed(root) } } }
                }
            }
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(root.folder.uri, root.folder.docId)
            runCatching { resolver.registerContentObserver(children, true, observer) }.onSuccess { observers += observer }
        }
        sizes.scheduleWithFixedDelay({ runCatching { followWritten() } }, 200, 200, java.util.concurrent.TimeUnit.MILLISECONDS)
        Thread({
            while (!closed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                if (runCatching { pool.execute { serve(socket) } }.isFailure) runCatching { socket.close() }
            }
        }, "phone-folders").apply { isDaemon = true }.start()
    }

    private val closing = java.util.concurrent.CountDownLatch(1)

    override fun close() = try { shut() } finally { closing.countDown() }

    private fun shut() {
        closed = true
        observers.forEach { runCatching { resolver.unregisterContentObserver(it) } }
        watcher.quitSafely()
        runCatching { server.close() }
        pool.shutdownNow()
        sizes.shutdownNow()
        runCatching { pool.awaitTermination(2, java.util.concurrent.TimeUnit.SECONDS) }
        rescuing.toList().forEach { runCatching { keepAll(File(it)) } }
        synchronized(retired) { while (retired.isNotEmpty()) keepWritten(retired.removeFirst()) }
        written.values.forEach { it.close() }
        written.clear()
        synchronized(keptFds) {
            keptFds.values.forEach { runCatching { Os.close(it) } }
            keptFds.clear()
            held.forEach { runCatching { Os.close(it) } }
            held.clear()
            pinned.values.forEach { runCatching { it.close() } }
            pinned.clear()
            ids?.let { runCatching { it.close() } }
            ids = null
        }
    }

    private fun serve(socket: LocalSocket) {
        socket.use {
            if (runCatching { it.peerCredentials.uid }.getOrNull() != Process.myUid()) return
            val bytes = readLine(it) ?: return
            // a name Android cannot store as it is: decoded leniently it would become another name
            val line = runCatching {
                Charsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(bytes)).toString()
            }.getOrNull()
            val fields = line?.split('\t') ?: emptyList()
            var file: ParcelFileDescriptor? = null
            if (unfinished.isNotEmpty()) synchronized(unfinished) { retryUnfinished() }
            val errno = if (line == null) OsConstants.EILSEQ else try {
                when (fields[0]) {
                    "OPEN", "UNLINK", "RMDIR" -> awaitPublished(fields[1])
                    "RENAME", "RENAME_NOREPLACE" -> { awaitPublished(fields[1]); awaitPublished(fields[2]) }
                }
                when (fields[0]) {
                    "OPEN" -> open(fields[1], fields[2].toInt(), out = { file = it })
                    "LIST" -> list(fields[1])
                    "MKDIR" -> mkdir(fields[1])
                    "UNLINK" -> remove(fields[1], directory = false)
                    "RMDIR" -> remove(fields[1], directory = true)
                    "RENAME" -> rename(fields[1], fields[2], replace = true)
                    "RENAME_NOREPLACE" -> rename(fields[1], fields[2], replace = false)
                    "REFRESH" -> refresh(fields[1])
                    "UNHOOKED" -> { PhoneFolderLimits.started(context, fields[1]); 0 }
                    else -> OsConstants.EINVAL
                }
            } catch (e: FileNotFoundException) {
                OsConstants.ENOENT
            } catch (e: IllegalArgumentException) {
                if (gone(e)) OsConstants.ENOENT else {
                    Log.w(TAG, "phone folder: ${fields[0]} failed", e)
                    OsConstants.EIO
                }
            } catch (e: SecurityException) {
                Log.w(TAG, "phone folder: ${fields[0]} refused: ${e.message}")
                OsConstants.EACCES
            } catch (e: ErrnoException) {
                e.errno
            } catch (e: Exception) {
                Log.w(TAG, "phone folder: ${fields[0]} failed", e)
                OsConstants.EIO
            }
            try {
                file?.let { pfd -> it.setFileDescriptorsForSend(arrayOf(pfd.fileDescriptor)) }
                it.outputStream.write("$errno\n".toByteArray())
                it.outputStream.flush()
            } finally {
                file?.close()
            }
        }
    }

    private fun readLine(socket: LocalSocket): ByteArray? {
        val input = socket.inputStream
        val bytes = java.io.ByteArrayOutputStream()
        while (bytes.size() < MAX_REQUEST) {
            val b = input.read()
            if (b < 0) return null
            if (b == '\n'.code) return bytes.toByteArray()
            bytes.write(b)
        }
        return null
    }

    /** The chosen folder and path inside it of shadow path [host], or null when it is not one. */
    private fun locate(host: String): Pair<Root, String>? {
        val base = shadowBase.path + "/"
        if (!host.startsWith(base)) return null
        val inside = host.substring(base.length)
        val root = roots[inside.substringBefore('/')] ?: return null
        val rel = inside.substringAfter('/', "").trim('/')
        if (rel.split('/').any { it == "." || it == ".." }) return null
        return root to rel
    }

    private fun located(host: String): Pair<Root, String> =
        locate(host) ?: throw ErrnoException("locate", OsConstants.EACCES)

    private fun docId(root: Root, rel: String) = if (rel.isEmpty()) root.folder.docId else root.folder.docId + "/" + rel
    private fun docUri(root: Root, rel: String): Uri = DocumentsContract.buildDocumentUriUsingTree(root.folder.uri, docId(root, rel))
    private fun shadowOf(root: Root, rel: String) = if (rel.isEmpty()) root.shadow else File(root.shadow, rel)
    private fun parentOf(rel: String) = rel.substringBeforeLast('/', "")
    private fun nameOf(rel: String) = rel.substringAfterLast('/')

    private class Entry(val name: String, val directory: Boolean, val size: Long, val modified: Long)

    private val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
        Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED)

    private fun entry(cursor: android.database.Cursor, name: String = cursor.getString(1)) = Entry(
        name, cursor.getString(2) == Document.MIME_TYPE_DIR,
        if (cursor.isNull(3)) 0 else cursor.getLong(3), if (cursor.isNull(4)) 0 else cursor.getLong(4))

    private fun query(root: Root, rel: String): Entry? = try {
        resolver.query(docUri(root, rel), columns, null, null, null)?.use { c ->
            if (c.moveToFirst()) entry(c, if (rel.isEmpty()) root.folder.name else nameOf(rel)) else null
        }
    } catch (e: FileNotFoundException) {
        null
    } catch (e: IllegalArgumentException) {
        null
    }

    private fun children(root: Root, rel: String): List<Entry> {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(root.folder.uri, docId(root, rel))
        val prefix = docId(root, rel) + "/"
        return resolver.query(uri, columns, null, null, null)?.use { c ->
            buildList {
                while (c.moveToNext()) {
                    val id = c.getString(0) ?: continue
                    val name = if (id.startsWith(prefix)) id.substring(prefix.length) else c.getString(1) ?: continue
                    if (name.isEmpty() || '/' in name) continue
                    add(entry(c, name))
                }
            }
        } ?: throw FileNotFoundException(rel)
    }

    private val shadowLock = Any()

    /** Runs [block] with the shadow directories from [dir] up to its root writable, as the guest may not have them. */
    /**
     * Runs [block] with the shadow folders from [dir] up open for this app's changes. The programs run as
     * this app's user, so a program could change them too for that moment: the hook sends every change to
     * the app instead, and what a program the hook is not in makes there anyway is found afterwards and put
     * on the phone ([rescue]), not taken away by the next listing.
     */
    private fun <T> changing(dir: File, block: () -> T): T = synchronized(shadowLock) {
        val chain = generateSequence(dir) { it.parentFile }.takeWhile { it.path.startsWith(shadowBase.path + "/") }.toList()
        val outer = made == null
        if (outer) {
            made = HashSet()
            fresh.clear()
            namesBefore.clear()
        }
        for (d in chain) if (d.path !in namesBefore) namesBefore[d.path] = d.list()?.toHashSet() ?: emptySet()
        chain.filter { it.isDirectory }.forEach { runCatching { Os.chmod(it.path, OPEN_DIR_MODE) } }
        try {
            block()
        } finally {
            // the folders made in the block too: a shadow folder Linux could write in would keep what it wrote
            chain.forEach { d -> d.listFiles()?.filter { it.isDirectory }?.forEach { runCatching { Os.chmod(it.path, DIR_MODE) } } }
            chain.filter { it.isDirectory }.forEach { runCatching { Os.chmod(it.path, DIR_MODE) } }
            if (outer) {
                val ours = made!!
                made = null
                val strays = (namesBefore.flatMap { (d, before) -> File(d).list()?.filter { it !in before }?.map { File(d, it) } ?: emptyList() } +
                    fresh.map(::File).filter { it.isDirectory }.flatMap { d -> d.listFiles()?.toList() ?: emptyList() })
                    .filter { it.path !in ours }.distinctBy { it.path }
                // what is in them stays as it is until it is on the phone
                strays.filter { it.isDirectory }.forEach { d ->
                    d.walkTopDown().filter { it.isDirectory }.forEach { runCatching { Os.chmod(it.path, DIR_MODE) } }
                }
                strays.forEach { rescue(it) }
            }
        }
    }

    /** Records [file], and the folders up to the shadow trees, as made by this app in [changing]. */
    private fun ours(file: File) {
        val set = made ?: return
        generateSequence(file) { it.parentFile }.takeWhile { it.path.startsWith(shadowBase.path + "/") }.forEach {
            if (set.add(it.path) && !it.exists()) fresh += it.path
        }
    }

    /**
     * What a program made in a shadow folder while it was open ([changing]): copied to the phone folder once
     * no process has it open and it has stopped changing, under its name or, when the phone has that name,
     * a free one (the user is told); its shadow is then the phone's file. What cannot be put on the phone
     * is moved to the recovery folder and the user is told: it is never just removed.
     */
    private fun rescue(file: File) {
        // one at a time: of a folder and what is in it, the first has it all
        synchronized(rescuing) {
            if (rescued(file) || rescuing.any { it.startsWith(file.path + "/") }) return
            rescuing.add(file.path)
        }
        val started = runCatching {
            pool.execute {
                try {
                    rescueNow(file)
                } catch (e: InterruptedException) {
                    // the bridge is closing: kept before it is let go
                    keepAll(file)
                } catch (e: Exception) {
                    Log.w(TAG, "phone folder: could not put ${file.path} on the phone", e)
                    keepAll(file)
                } finally {
                    rescueEnded(file)
                }
            }
        }
        if (started.isFailure) {
            keepAll(file)
            rescueEnded(file)
        }
    }

    /** Whether a rescue has [file], or a folder it is in. */
    private fun rescued(file: File): Boolean =
        generateSequence(file) { it.parentFile }.takeWhile { it.path.length > shadowBase.path.length }.any { it.path in rescuing }

    /** Lets [file] go and lists it as the phone has it now; one that could not be kept stays the bridge's, for close() to try again. */
    private fun rescueEnded(file: File) {
        if (dataIn(file).isNotEmpty()) return
        rescuing.remove(file.path)
        if (closed) return
        val root = roots.values.firstOrNull { file.path.startsWith(it.shadow.path + "/") } ?: return
        val rel = file.path.removePrefix(root.shadow.path + "/")
        runCatching { list(root, parentOf(rel)) }
        if (file.isDirectory) runCatching { list(root, rel) }
    }

    /** What programs left in [root]'s tree: each file, or the first folder above it that the phone does not have. */
    private fun leftovers(root: Root): List<File> {
        val there = HashMap<String, Boolean>()
        return dataIn(root.shadow).map { file ->
            val folders = generateSequence(parentOf(file.path.removePrefix(root.shadow.path + "/"))) { parentOf(it) }.takeWhile { it.isNotEmpty() }
            folders.toList().asReversed().firstOrNull { rel -> !there.getOrPut(rel) { query(root, rel)?.directory == true } }
                ?.let { File(root.shadow, it) } ?: file
        }.distinct()
    }

    private fun rescueNow(file: File) {
        val root = roots.values.firstOrNull { file.path.startsWith(it.shadow.path + "/") } ?: return
        val rel = file.path.removePrefix(root.shadow.path + "/")
        val st = runCatching { Os.lstat(file.path) }.getOrNull() ?: return
        if (file.name.startsWith(".dd-part-") || !storable(file.name) ||
            !(OsConstants.S_ISREG(st.st_mode) || OsConstants.S_ISDIR(st.st_mode))) {
            keepAside(file)
            return
        }
        val parent = docUri(root, parentOf(rel))
        if (OsConstants.S_ISDIR(st.st_mode)) {
            val existing = query(root, rel)
            val made = if (existing?.directory == true) docUri(root, rel)
                else DocumentsContract.createDocument(resolver, parent, Document.MIME_TYPE_DIR, nameOf(rel)) ?: throw FileNotFoundException(rel)
            val madeRel = DocumentsContract.getDocumentId(made).removePrefix(root.folder.docId).trimStart('/')
            file.listFiles()?.filter { !isPlaceholder(it) }?.forEach { rescueInto(root, made, it) }
            if (madeRel != rel) {
                // what could not go to the phone is kept
                dataIn(file).forEach { keepAside(it) }
                if (dataIn(file).isEmpty()) changing(file.parentFile!!) { discard(file) }
                notice(root, rel, madeRel)
            }
            return
        }
        rescueInto(root, parent, file)
    }

    /** [rescueNow] of [file] into the phone folder [parent]; what fails is kept by [keepAside]. */
    private fun rescueInto(root: Root, parent: Uri, file: File) {
        val st = runCatching { Os.lstat(file.path) }.getOrNull() ?: return
        if (OsConstants.S_ISDIR(st.st_mode)) {
            val dir = DocumentsContract.createDocument(resolver, parent, Document.MIME_TYPE_DIR, file.name)
            if (dir == null) {
                keepAside(file)
                return
            }
            file.listFiles()?.filter { !isPlaceholder(it) }?.forEach { rescueInto(root, dir, it) }
            if (file.list().isNullOrEmpty()) changing(file.parentFile!!) { discard(file) }
            return
        }
        if (!OsConstants.S_ISREG(st.st_mode) || !storable(file.name)) {
            keepAside(file)
            return
        }
        // copied again when a program wrote it meanwhile, over the copy there is
        val copy = RescueCopy()
        while (!rescueFile(root, parent, file, copy)) Log.i(TAG, "phone folder: ${file.path} changed while it was copied to the phone")
    }

    private class RescueCopy { var doc: Uri? = null }

    private fun writtenState(st: android.system.StructStat) = listOf(st.st_dev, st.st_ino, st.st_size, st.st_mtim.tv_sec, st.st_mtim.tv_nsec)

    /**
     * [rescueInto] of a file; false when a program wrote it before the copy was given its name. It gets it only once no
     * program can write the file any more: none has it open for writing, which a lease of the kernel's tells and keeps so
     * ([Lease]), and by its name it can no longer be opened (RESCUED_MODE), but through the bridge, which waits ([publishing]).
     */
    private fun rescueFile(root: Root, parent: Uri, file: File, copy: RescueCopy): Boolean {
        fun state() = runCatching { Os.lstat(file.path) }.getOrNull()
        fun changes(st: android.system.StructStat) = writtenState(st) + listOf(st.st_ctim.tv_sec, st.st_ctim.tv_nsec)
        val found = state() ?: return true
        val folder = DocumentsContract.getDocumentId(parent).removePrefix(root.folder.docId).trimStart('/')
        val stopped = found.st_mode and 0xfff == RESCUED_MODE
        val mode = if (stopped) OWNER_RW else found.st_mode and 0xfff
        if (stopped) Os.chmod(file.path, mode)
        // the app was stopped after the copy got its name: it is that one
        if (stopped && copy.doc == null) copy.doc = sameOnPhone(root, folder, file)
        // the program may still be writing it: copied once no process has it open and it is not changing
        var last = changes(state() ?: return true)
        while (true) {
            Thread.sleep(RESCUE_TICK_MS)
            if (closed) throw InterruptedException()
            val now = state() ?: return true
            val seen = changes(now)
            if (seen == last && !openElsewhere(now)) break
            last = seen
        }
        val done = java.util.concurrent.CountDownLatch(1)
        publishing[file.path] = done
        var input: FileDescriptor? = null
        var entry: String? = null
        var made: Uri? = null
        fun drop() {
            made?.let { runCatching { DocumentsContract.deleteDocument(resolver, it) } }
            settle(entry)
        }
        try {
            val fd = Os.open(file.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC, 0)
            input = fd
            // it has its name once it is whole; until then the journal says it is only a part
            val part = stagingName()
            val target = copy.doc ?: run {
                entry = journal(root, "RESCUING", part, folder, folder, file.name, file.name)
                (DocumentsContract.createDocument(resolver, parent, mimeOf(part), part) ?: throw FileNotFoundException(file.path)).also { made = it }
            }
            resolver.openFileDescriptor(target, "wt")?.use { out ->
                java.io.FileInputStream(file).use { from -> java.io.FileOutputStream(out.fileDescriptor).use { from.copyTo(it) } }
            } ?: throw FileNotFoundException(file.path)
            Lease(fd).use { lease ->
                if (!lease.taken || changes(Os.fstat(fd)) != last) {
                    drop()
                    return false
                }
                Os.fchmod(fd, RESCUED_MODE)
                var replaced = false
                try {
                    // a program that was opening it when its mode changed is at the lease by then
                    Thread.sleep(OPENING_MS)
                    if (!lease.kept()) {
                        drop()
                        return false
                    }
                    if (copy.doc == null) {
                        // never over a file of the phone's: the provider gives a name it does not have yet
                        copy.doc = DocumentsContract.renameDocument(resolver, target, file.name) ?: throw FileNotFoundException(file.path)
                        made = null
                        settle(entry)
                    }
                    if (!lease.kept()) return false
                    val savedAs = DocumentsContract.getDocumentId(copy.doc).removePrefix(root.folder.docId).trimStart('/')
                    val rel = file.path.removePrefix(root.shadow.path + "/")
                    Log.i(TAG, "phone folder: put ${file.path} that a program made on the phone as $savedAs")
                    if (nameOf(savedAs) != file.name) notice(root, rel, savedAs)
                    val there = if (savedAs == rel) query(root, rel) else null
                    changing(file.parentFile!!) { if (there == null) discard(file) else replaceRescued(file, there) }
                    replaced = true
                    retire(root, rel, fd)
                    input = null
                } finally {
                    if (!replaced) runCatching { Os.fchmod(fd, mode) }
                }
            }
        } catch (e: InterruptedException) {
            drop()
            throw e
        } catch (e: Exception) {
            drop()
            Log.w(TAG, "phone folder: could not copy ${file.path} to the phone", e)
            keepAside(file)
        } finally {
            input?.let { runCatching { Os.close(it) } }
            publishing.remove(file.path)
            done.countDown()
        }
        return true
    }

    /** The placeholder of [e] in the place of the file at [file], which is on the phone now: the name is there all the while. */
    private fun replaceRescued(file: File, e: Entry) {
        val part = File(file.parentFile, ".dd-part-" + UUID.randomUUID())
        ours(part)
        ours(file)
        val fd = Os.open(part.path, OsConstants.O_CREAT or OsConstants.O_EXCL or OsConstants.O_WRONLY or OsConstants.O_CLOEXEC, 0)
        try {
            Os.ftruncate(fd, e.size)
            if (e.modified > 0) part.setLastModified(e.modified)
            putInPlace(part, file, fd)
        } catch (x: Exception) {
            Os.close(fd)
            part.delete()
            throw x
        }
        keep(file, fd)
    }

    /** The document in [folder] that a rescue of [file] made, by its name and all of its contents; null when there is none. */
    private fun sameOnPhone(root: Root, folder: String, file: File): Uri? = runCatching {
        val stem = file.name.substringBeforeLast('.')
        children(root, folder).filter { !it.directory && it.size == file.length() && it.name.startsWith(stem) }
            .map { docUri(root, if (folder.isEmpty()) it.name else "$folder/${it.name}") }
            .firstOrNull { doc ->
                resolver.openInputStream(doc)?.buffered()?.use { a ->
                    file.inputStream().buffered().use { b ->
                        var same = true
                        while (same) {
                            val x = a.read()
                            same = x == b.read()
                            if (x < 0) break
                        }
                        same
                    }
                } == true
            }
    }.getOrNull()

    /** A kernel lease on the file [fd] has open for reading: taken only while no one has it open for writing; who opens it so then waits. */
    private inner class Lease(private val fd: FileDescriptor) : Closeable {
        // null: there are none here
        private val held: Boolean? = if (android.os.Build.VERSION.SDK_INT < 30) null else try {
            // sent when another opens it: SIGIO, its default, would end the app
            Os.fcntlInt(fd, F_SETSIG, SIGURG)
            Os.fcntlInt(fd, F_SETLEASE, F_RDLCK)
            true
        } catch (e: ErrnoException) {
            if (e.errno == OsConstants.EAGAIN) false else null.also { Log.w(TAG, "phone folder: no lease on a file a program left", e) }
        }

        val taken get() = held ?: !openElsewhere(Os.fstat(fd))

        /** Whether no one has come to open it for writing since. */
        fun kept(): Boolean = if (held == true && android.os.Build.VERSION.SDK_INT >= 30) Os.fcntlInt(fd, F_GETLEASE, 0) == F_RDLCK else taken

        override fun close() {
            if (held == true && android.os.Build.VERSION.SDK_INT >= 30) runCatching { Os.fcntlInt(fd, F_SETLEASE, F_UNLCK) }
        }
    }

    private class Retired(val root: Root, val rel: String, val fd: FileDescriptor, val state: List<Long>)

    // files that are on the phone now, until the session's programs have ended: what one still wrote to them is not lost
    private val retired = java.util.ArrayDeque<Retired>()

    private fun retire(root: Root, rel: String, fd: FileDescriptor) = synchronized(retired) {
        retired += Retired(root, rel, fd, writtenState(Os.fstat(fd)))
        if (retired.size > MAX_RETIRED) keepWritten(retired.removeFirst())
    }

    private fun keepWritten(r: Retired) {
        try {
            if (writtenState(Os.fstat(r.fd)) == r.state) return
            val tree = File(shadowBase.parentFile, "phonefolders.late")
            val file = File(tree, r.rel)
            file.parentFile!!.mkdirs()
            Os.lseek(r.fd, 0, OsConstants.SEEK_SET)
            java.io.FileOutputStream(file).use { out -> java.io.FileInputStream(r.fd).copyTo(out) }
            if (moveToRecovery(context, tree, r.root.folder.name, file)) tree.deleteRecursively()
        } catch (e: Exception) {
            Log.w(TAG, "phone folder: could not keep what was written late to ${r.rel}", e)
        } finally {
            runCatching { Os.close(r.fd) }
        }
    }

    // the files whose copy is being made and given its name: what is asked of them waits for it
    private val publishing = ConcurrentHashMap<String, java.util.concurrent.CountDownLatch>()

    private fun awaitPublished(host: String) {
        while (true) {
            val (_, done) = publishing.entries.firstOrNull { (p, _) -> p == host || p.startsWith("$host/") }?.toPair() ?: return
            done.await()
        }
    }

    /** Whether a process other than this one has the file of [st] open (the programs run as this app's user). */
    private fun openElsewhere(st: android.system.StructStat): Boolean {
        val me = Process.myPid().toString()
        for (pid in File("/proc").list() ?: return false) {
            if (pid == me || pid.any { !it.isDigit() }) continue
            for (fd in File("/proc/$pid/fd").list() ?: continue) {
                val target = runCatching { Os.stat("/proc/$pid/fd/$fd") }.getOrNull() ?: continue
                if (target.st_dev == st.st_dev && target.st_ino == st.st_ino) return true
            }
        }
        return false
    }

    /**
     * Moves [file] out of its shadow tree into the recovery folder, and tells the user; it is never just removed.
     * False when it could not be moved: it is still where it was.
     */
    private fun keepAside(file: File): Boolean {
        val root = roots.values.firstOrNull { file.path.startsWith(it.shadow.path + "/") } ?: return false
        return changing(file.parentFile!!) { moveToRecovery(context, root.shadow, root.folder.name, file) }
    }

    /** [keepAside] of what a program made in or as [file], without the placeholders that are in it. */
    private fun keepAll(file: File) {
        fun mixed(f: File): Boolean {
            val st = runCatching { Os.lstat(f.path) }.getOrNull() ?: return false
            return if (OsConstants.S_ISDIR(st.st_mode)) f.listFiles()?.any { mixed(it) } == true else f != file && placeholder(st)
        }
        if (mixed(file)) dataIn(file).forEach { keepAside(it) } else keepAside(file)
    }

    private fun notice(root: Root, rel: String, savedAs: String) {
        Log.i(TAG, "phone folder: $rel that a program made was saved as $savedAs")
        PhoneFolderNotice.savedAs(context, root.folder.name, rel, savedAs)
    }

    private fun placeholder(st: android.system.StructStat) = placeholderStat(st)

    private fun isPlaceholder(file: File) = runCatching { Os.lstat(file.path) }.getOrNull()?.let { placeholder(it) } == true

    private fun dataIn(file: File): List<File> = dataInTree(file)

    /** Whether Android stores [name] as it is: FAT's rule, which its providers apply on any storage. */
    private fun storable(name: String): Boolean =
        name.none { it.code < 0x20 || it.code == 0x7f || it in "\"*/:<>?\\|" }

    /**
     * Takes [file] out of its shadow tree. What a program left in it is no placeholder (one of this app's:
     * a file of mode 0 with no data), and is never just removed: it is moved to the recovery folder, or left for
     * the rescue that has it ([rescuing]). False when something is left at [file], which then may not be replaced:
     * a rescue has it, or it could not be moved.
     */
    private fun wipe(file: File): Boolean {
        val data = dataIn(file)
        val left = HashSet<String>()
        for (f in data) {
            if (rescued(f) || !keepAside(f))
                generateSequence(f) { it.parentFile }.takeWhile { it.path.length >= file.path.length }.forEach { left += it.path }
        }
        if (left.isEmpty()) {
            discard(file)
            return true
        }
        if (file.isDirectory) file.walkBottomUp().forEach {
            if (it.path in left) return@forEach
            if (it.isDirectory) runCatching { Os.chmod(it.path, OPEN_DIR_MODE) }
            it.delete()
        }
        return false
    }

    /** Removes [file] from its shadow tree as it is: a placeholder, or what is on the phone now. */
    private fun discard(file: File) {
        if (file.isDirectory) file.walkBottomUp().forEach { if (it.isDirectory) runCatching { Os.chmod(it.path, OPEN_DIR_MODE) } }
        file.deleteRecursively()
    }

    /** Writes [e] into the shadow tree at [file]: a directory, or a file of its size and time that no one may open. */
    private fun mirror(file: File, e: Entry) = changing(file.parentFile!!) { mirrorIn(file, e) }

    /** [mirror] in a folder the caller opened with [changing]. */
    private fun mirrorIn(file: File, e: Entry) {
        if (closed || rescued(file)) return
        if (e.directory) {
            val st = runCatching { Os.lstat(file.path) }.getOrNull()
            if (st != null && !OsConstants.S_ISDIR(st.st_mode) && !wipe(file)) return
            ours(file)
            file.mkdirs()
            Os.chmod(file.path, DIR_MODE)
        } else {
            if (file.isDirectory && !wipe(file)) return
            val st = runCatching { Os.lstat(file.path) }.getOrNull()
            if (st != null && OsConstants.S_ISREG(st.st_mode) && st.st_mode and 0b111_111_111_111 == 0 &&
                st.st_size == e.size && (e.modified <= 0 || st.st_mtime == e.modified / 1000)) return
            // a program's file under the name: kept, not replaced
            if (st != null && !placeholder(st) && !wipe(file)) return
            // the placeholder that is there, changed through the descriptor it was made with: one inode
            // all the while, which descriptors of the file already show (phone_note_fd)
            if (st != null && placeholder(st)) keptFd(file)?.let { fd ->
                Os.ftruncate(fd, e.size)
                if (e.modified > 0) file.setLastModified(e.modified)
                return
            }
            // Made unreadable from the start and put in place whole: Linux must never read its zeros
            val part = File(file.parentFile, ".dd-part-" + UUID.randomUUID())
            ours(part)
            ours(file)
            val fd = Os.open(part.path, OsConstants.O_CREAT or OsConstants.O_EXCL or OsConstants.O_WRONLY or OsConstants.O_CLOEXEC, 0)
            try {
                Os.ftruncate(fd, e.size)
                if (e.modified > 0) part.setLastModified(e.modified)
                putInPlace(part, file, fd)
            } catch (x: Exception) {
                Os.close(fd)
                part.delete()
                throw x
            }
            keep(file, fd)
            return
        }
        if (e.modified > 0) file.setLastModified(e.modified)
    }

    /** A file Linux opened for writing; [shadow] is its placeholder, kept open to be changed in place. */
    private class Written(val root: Root, val rel: String, val file: ParcelFileDescriptor, val shadow: FileDescriptor?) {
        var size = -1L
        var modified = -1L
        var still = 0

        fun close() {
            runCatching { file.close() }
            shadow?.let { runCatching { Os.close(it) } }
        }
    }

    private val written = ConcurrentHashMap<String, Written>()
    private val sizes = Executors.newSingleThreadScheduledExecutor()

    /**
     * Follows a file Linux opened for writing so that its shadow keeps its size while it is written.
     * The shadow is one inode all the while: the client shows the open file as that inode (phone_note_fd),
     * and a replaced shadow would make the file look replaced. False when no placeholder could be kept.
     */
    private fun follow(root: Root, rel: String, pfd: ParcelFileDescriptor, size: Long, modified: Long): Boolean {
        val key = root.key + "/" + rel
        val copy = runCatching { pfd.dup() }.getOrNull() ?: return false
        val shadow = runCatching { placeholder(shadowOf(root, rel), size, modified) }
            .onFailure { Log.w(TAG, "phone folder: no placeholder for $rel", it) }.getOrNull()
        written.put(key, Written(root, rel, copy, shadow))?.close()
        // close() may have been through these already
        if (closed) written.remove(key)?.close()
        return shadow != null
    }

    /**
     * [mirrorIn]'s placeholder for a file of [size], still open for writing: the shadow that is there, which
     * other descriptors may already show (each Written holds its own descriptor of it), or a new one.
     */
    private fun placeholder(file: File, size: Long, modified: Long): FileDescriptor {
        keptFd(file)?.let { fd ->
            Os.ftruncate(fd, size)
            if (modified > 0) file.setLastModified(modified)
            return Os.dup(fd)
        }
        return newPlaceholder(file, size, modified).also { keep(file, Os.dup(it)) }
    }

    /*
     * The descriptors placeholders were made with, opened for writing before they were made unreadable: a
     * placeholder's size is changed through one, as it never may be opened for writing again (a moment's
     * mode that allowed it would let a program write it). The latest are kept; one whose name now holds
     * another file is let go, and a placeholder without one is replaced when it changes ([putInPlace]).
     */
    private val keptFds = object : LinkedHashMap<String, FileDescriptor>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, FileDescriptor>): Boolean =
            (size > KEPT_FDS).also { if (it) runCatching { Os.close(eldest.value) } }
    }

    private fun keptFd(file: File): FileDescriptor? = synchronized(keptFds) {
        val named = runCatching { Os.lstat(file.path) }.getOrNull()
        keptFds[file.path]?.let { fd ->
            val open = runCatching { Os.fstat(fd) }.getOrNull()
            if (open != null && named != null && open.st_dev == named.st_dev && open.st_ino == named.st_ino) return fd
            keptFds.remove(file.path)
            runCatching { Os.close(fd) }
        }
        named?.let { pinned[it.st_ino]?.fileDescriptor }
    }

    private fun keep(file: File, fd: FileDescriptor) = synchronized(keptFds) {
        if (closed) runCatching { Os.close(fd) }
        else keptFds.put(file.path, fd)?.let { if (it !== fd) runCatching { Os.close(it) } }
    }

    /**
     * Gives the placeholder [part], which [fd] has open for writing, the name [file]. When it replaces one, programs
     * are to see the same file: before it is in place it is given the number of the one it replaces ([ids]), and both
     * are held until the bridge closes, so that no other file gets their numbers. It is not replaced again: its
     * descriptor stays.
     */
    private fun putInPlace(part: File, file: File, fd: FileDescriptor) {
        val old = runCatching { Os.open(file.path, O_PATH or OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC, 0) }.getOrNull()
        if (old != null) {
            val before = runCatching { Os.fstat(old) }.getOrNull()?.takeIf { placeholder(it) }
            var kept = false
            if (before != null) try {
                synchronized(keptFds) {
                    val inode = Os.fstat(fd).st_ino
                    if (closed) Unit  // the session is over, and its table with it
                    else if (held.size + pinned.size + 2 <= maxHeld) {
                        val own = ParcelFileDescriptor.dup(fd)
                        // held even when the rest fails: the table may have its number
                        pinned[inode] = own
                        held += old
                        kept = true
                        if (ids?.put(inode, before.st_ino) != true) Log.w(TAG, "phone folder: ${file.path} is shown as another file from now on")
                    } else Log.w(TAG, "phone folder: too many placeholders replaced; ${file.path} is shown as another file from now on")
                }
            } catch (e: Exception) {
                Log.w(TAG, "phone folder: ${file.path} is shown as another file from now on", e)
            }
            if (!kept) runCatching { Os.close(old) }
        }
        Os.rename(part.path, file.path)
    }

    // guarded by keptFds: the placeholders [putInPlace] replaced, and by inode those it put in their place
    private val held = ArrayList<FileDescriptor>()
    private val pinned = HashMap<Long, ParcelFileDescriptor>()
    private var ids: PhoneFolderIds? = null
    private val maxHeld: Int by lazy {
        val files = runCatching { File("/proc/self/limits").readLines().first { it.startsWith("Max open files") }.split(Regex("\\s{2,}"))[1].toInt() }
        files.getOrDefault(1024) / 2
    }

    /** A kept descriptor follows its placeholder to its new name. */
    private fun keptMoved(from: File, to: File) = synchronized(keptFds) {
        keptFds.remove(from.path)?.let { fd -> keptFds.put(to.path, fd)?.let { runCatching { Os.close(it) } } }
    }

    private fun newPlaceholder(file: File, size: Long, modified: Long): FileDescriptor = changing(file.parentFile!!) {
        val st = runCatching { Os.lstat(file.path) }.getOrNull()
        if (st != null && !placeholder(st) && !wipe(file)) throw ErrnoException("placeholder", OsConstants.EEXIST)
        val part = File(file.parentFile, ".dd-part-" + UUID.randomUUID())
        ours(part)
        ours(file)
        val fd = Os.open(part.path, OsConstants.O_CREAT or OsConstants.O_EXCL or OsConstants.O_WRONLY or OsConstants.O_CLOEXEC, 0)
        try {
            Os.ftruncate(fd, size)
            if (modified > 0) part.setLastModified(modified)
            putInPlace(part, file, fd)
        } catch (e: Exception) {
            Os.close(fd)
            part.delete()
            throw e
        }
        fd
    }

    /** The shadow of followed file [w] at [size] and [modified] (ms). */
    private fun updateFollowed(w: Written, size: Long, modified: Long) {
        val shadow = w.shadow
        if (shadow == null) {
            mirror(shadowOf(w.root, w.rel), Entry(nameOf(w.rel), false, size, modified))
            return
        }
        Os.ftruncate(shadow, size)
        if (modified > 0) shadowOf(w.root, w.rel).setLastModified(modified)
    }

    private fun followWritten() {
        for ((key, w) in written) {
            val st = runCatching { Os.fstat(w.file.fileDescriptor) }.getOrNull()
            if (st == null) { if (written.remove(key, w)) w.close(); continue }
            if (st.st_size != w.size || st.st_mtime != w.modified) {
                w.size = st.st_size
                w.modified = st.st_mtime
                w.still = 0
                runCatching { updateFollowed(w, st.st_size, st.st_mtime * 1000) }
            } else if (++w.still > FOLLOW_TICKS && written.remove(key, w)) {
                w.close()
            }
        }
    }

    private fun list(host: String): Int {
        val (root, rel) = located(host)
        val key = root.key + if (rel.isEmpty()) "" else "/$rel"
        val last = listed[key]
        if (last != null && System.currentTimeMillis() - last < RELIST_MS) return 0
        list(root, rel)
        return 0
    }

    private fun list(root: Root, rel: String) {
        val dir = shadowOf(root, rel)
        // a file's listing: an empty one from Android, and a folder made of its placeholder here
        if (rel.isNotEmpty()) {
            val shadow = runCatching { Os.lstat(dir.path) }.getOrNull()
            val notDir = if (shadow != null) !OsConstants.S_ISDIR(shadow.st_mode) else query(root, rel)?.directory == false
            if (notDir) throw ErrnoException("list", OsConstants.ENOTDIR)
        }
        val found = try {
            children(root, rel)
        } catch (e: Exception) {
            if (!gone(e) && query(root, rel) != null) throw e
            // gone from the phone: so it goes from the shadow, which Linux must not write in its place
            if (rel.isNotEmpty()) changing(dir.parentFile!!) { wipe(dir) }
            throw FileNotFoundException(rel)
        }
        changing(dir) {
            ours(dir)
            dir.mkdirs()
            if (dir.isDirectory) Os.chmod(dir.path, OPEN_DIR_MODE)
            val names = HashSet<String>()
            for (e in found) {
                names += e.name
                if (written.containsKey(root.key + "/" + (if (rel.isEmpty()) e.name else "$rel/${e.name}"))) continue
                val file = File(dir, e.name)
                if (rescuing.any { it.startsWith(file.path + "/") }) continue
                mirrorIn(file, e)
            }
            // only what was there before: a name made while the folder is open is a program's (changing)
            val before = namesBefore[dir.path] ?: emptySet()
            dir.listFiles()?.filter { it.name !in names && it.name in before && !rescued(it) }?.forEach {
                // left by a program earlier (a session that stopped before it was rescued): it goes to the phone
                if (dataIn(it).isNotEmpty()) rescue(it) else wipe(it)
            }
        }
        listed[root.key + if (rel.isEmpty()) "" else "/$rel"] = System.currentTimeMillis()
    }

    private fun refreshListed(root: Root) {
        if (closed) return
        val stack = ArrayDeque(listOf(""))
        while (stack.isNotEmpty()) {
            val rel = stack.removeLast()
            if (runCatching { list(root, rel) }.isFailure) continue
            shadowOf(root, rel).listFiles()?.filter { it.isDirectory }?.forEach { stack += if (rel.isEmpty()) it.name else "$rel/${it.name}" }
        }
    }

    private fun open(host: String, flags: Int, out: (ParcelFileDescriptor) -> Unit): Int {
        val (root, rel) = located(host)
        if (rel.isEmpty()) return OsConstants.EISDIR
        val access = flags and OsConstants.O_ACCMODE
        val create = flags and OsConstants.O_CREAT != 0
        val existing = query(root, rel)
        if (existing == null && !create) return OsConstants.ENOENT
        if (existing != null && create && flags and OsConstants.O_EXCL != 0) return OsConstants.EEXIST
        if (existing?.directory == true) return OsConstants.EISDIR
        val uri = docUri(root, rel)
        if (existing == null) {
            if (!storable(nameOf(rel))) return OsConstants.EINVAL
            val parent = query(root, parentOf(rel)) ?: return OsConstants.ENOENT
            if (!parent.directory) return OsConstants.ENOTDIR
            val made = DocumentsContract.createDocument(resolver, docUri(root, parentOf(rel)), mimeOf(nameOf(rel)), nameOf(rel))
                ?: return OsConstants.EIO
            if (DocumentsContract.getDocumentId(made) != docId(root, rel)) {
                runCatching { DocumentsContract.deleteDocument(resolver, made) }
                return OsConstants.EINVAL
            }
        }
        // A file made here is empty: it is opened without truncating, and must still be empty. The provider
        // opens it by its name, which another writer may have taken meanwhile; that file is left as it is.
        val truncate = existing != null && flags and OsConstants.O_TRUNC != 0 && access != OsConstants.O_RDONLY
        // "w" truncates, so a write-only file that keeps its contents is opened to append, which the
        // client turns off (phone_open); a provider that has no "wa" gives it to read too
        val modes = when (access) {
            OsConstants.O_RDONLY -> listOf("r")
            OsConstants.O_WRONLY -> if (truncate) listOf("wt") else listOf("wa", "rw")
            else -> listOf(if (truncate) "rwt" else "rw")
        }
        var pfd: ParcelFileDescriptor? = null
        for ((i, mode) in modes.withIndex()) {
            pfd = try {
                resolver.openFileDescriptor(uri, mode)
            } catch (e: Exception) {
                if (i == modes.lastIndex || e is FileNotFoundException && query(root, rel) == null) throw e
                null
            }
            if (pfd != null) break
        }
        if (pfd == null) return OsConstants.EIO
        if (existing == null && runCatching { Os.fstat(pfd.fileDescriptor).st_size }.getOrDefault(1L) != 0L) {
            runCatching { pfd.close() }
            return OsConstants.EEXIST
        }
        out(pfd)
        val kept = existing?.takeUnless { truncate }
        val now = System.currentTimeMillis()
        val followed = access != OsConstants.O_RDONLY && follow(root, rel, pfd, kept?.size ?: 0, kept?.modified ?: now)
        if (kept == null && !followed) mirror(shadowOf(root, rel), Entry(nameOf(rel), false, 0, now))
        return 0
    }

    private fun refresh(host: String): Int {
        val (root, rel) = located(host)
        val w = written[root.key + "/" + rel]
        val st = w?.let { runCatching { Os.fstat(it.file.fileDescriptor) }.getOrNull() }
        if (w != null && st != null) {
            w.size = st.st_size
            w.modified = st.st_mtime
            updateFollowed(w, st.st_size, st.st_mtime * 1000)
            return 0
        }
        val e = query(root, rel) ?: return OsConstants.ENOENT
        mirror(shadowOf(root, rel), e)
        return 0
    }

    private fun mkdir(host: String): Int {
        val (root, rel) = located(host)
        if (rel.isEmpty() || query(root, rel) != null) return OsConstants.EEXIST
        if (!storable(nameOf(rel))) return OsConstants.EINVAL
        val parent = query(root, parentOf(rel)) ?: return OsConstants.ENOENT
        if (!parent.directory) return OsConstants.ENOTDIR
        val made = DocumentsContract.createDocument(resolver, docUri(root, parentOf(rel)), Document.MIME_TYPE_DIR, nameOf(rel))
            ?: return OsConstants.EIO
        if (DocumentsContract.getDocumentId(made) != docId(root, rel)) {
            runCatching { DocumentsContract.deleteDocument(resolver, made) }
            return OsConstants.EINVAL
        }
        mirror(shadowOf(root, rel), Entry(nameOf(rel), true, 0, System.currentTimeMillis()))
        return 0
    }

    private fun remove(host: String, directory: Boolean): Int {
        val (root, rel) = located(host)
        if (rel.isEmpty()) return OsConstants.EBUSY
        val e = query(root, rel) ?: return OsConstants.ENOENT
        if (directory && !e.directory) return OsConstants.ENOTDIR
        if (!directory && e.directory) return OsConstants.EISDIR
        if (directory && children(root, rel).isNotEmpty()) return OsConstants.ENOTEMPTY
        if (!DocumentsContract.deleteDocument(resolver, docUri(root, rel))) return OsConstants.EIO
        written.remove(root.key + "/" + rel)?.close()
        changing(shadowOf(root, parentOf(rel))) { wipe(shadowOf(root, rel)) }
        return 0
    }

    private fun rename(fromHost: String, toHost: String, replace: Boolean): Int {
        val (root, from) = located(fromHost)
        val (toRoot, to) = locate(toHost) ?: return OsConstants.EXDEV
        if (toRoot !== root) return OsConstants.EXDEV
        if (from.isEmpty() || to.isEmpty()) return OsConstants.EBUSY
        if (from == to) return if (replace) 0 else OsConstants.EEXIST
        if (to.startsWith("$from/")) return OsConstants.EINVAL
        if (!storable(nameOf(to))) return OsConstants.EINVAL
        val moving = query(root, from) ?: return OsConstants.ENOENT
        // on storage that ignores case, a new name that differs only in case finds the document itself
        val sameDocument = parentOf(from) == parentOf(to) && from.equals(to, ignoreCase = true) &&
            children(root, parentOf(to)).none { it.name == nameOf(to) }
        val replaced = if (sameDocument) null else query(root, to)
        if (replaced != null) {
            if (!replace) {
                runCatching { list(root, parentOf(to)) }
                return OsConstants.EEXIST
            }
            if (replaced.directory != moving.directory) return if (replaced.directory) OsConstants.EISDIR else OsConstants.ENOTDIR
            if (replaced.directory && children(root, to).isNotEmpty()) return OsConstants.ENOTEMPTY
        }
        if (parentOf(from) != parentOf(to)) {
            val target = query(root, parentOf(to)) ?: return OsConstants.ENOENT
            if (!target.directory) return OsConstants.ENOTDIR
        }
        // Providers neither replace nor move and rename in one step: the destination is set aside until
        // the document is in its place, and put back if it cannot be
        val asideName = stagingName()
        val entry = if (replaced == null) null else journal(root, "REPLACED", asideName, parentOf(to), parentOf(to), nameOf(to), nameOf(to))
        val aside = if (replaced == null) null else
            DocumentsContract.renameDocument(resolver, docUri(root, to), asideName) ?: run { settle(entry); return OsConstants.EIO }
        val putBack = { if (aside != null) recover("put back $to") { DocumentsContract.renameDocument(resolver, aside, nameOf(to)) != null } }
        // a provider refuses to move a document to a name another app has just taken
        fun taken() = !replace && runCatching { query(root, to) != null }.getOrDefault(false)
        val uri = try {
            undoing({ putBack(); settle(entry) }) { place(root, from, to) }
        } catch (e: Exception) {
            if (taken()) return OsConstants.EEXIST
            throw e
        } ?: return if (taken()) OsConstants.EEXIST else OsConstants.EIO
        if (DocumentsContract.getDocumentId(uri) != docId(root, to)) {
            // the provider gave it another name: the replaced file comes back, the listings say where it went
            Log.w(TAG, "phone folder: $from became ${DocumentsContract.getDocumentId(uri)}, not $to")
            val landed = DocumentsContract.getDocumentId(uri).removePrefix(root.folder.docId).trimStart('/')
            // so the program's file is where it was: the rename failed. A move tried again later finds the
            // document by the name it was given, which another may take meanwhile: only the same one is moved.
            val landedAs = query(root, landed)
            recover("move $landed back to $from") {
                val now = query(root, landed)
                if (landedAs == null || now == null || !sameDocument(now, landedAs)) {
                    Log.w(TAG, "phone folder: $landed is no longer the file renamed from $from; it stays where it is")
                    notice(root, from, landed)
                    return@recover true
                }
                place(root, landed, from)?.let { DocumentsContract.getDocumentId(it) == docId(root, from) } ?: false
            }
            putBack()
            settle(entry)
            runCatching { list(root, parentOf(from)) }
            runCatching { list(root, parentOf(to)) }
            // another app made the file since it was looked for: the provider kept both
            return if (!replace && query(root, to) != null) OsConstants.EEXIST else OsConstants.EIO
        }
        placed(entry)
        if (aside != null) recover("remove the replaced $to") { DocumentsContract.deleteDocument(resolver, aside) }
        settle(entry)
        written.remove(root.key + "/" + from)?.let { w -> written.put(root.key + "/" + to, Written(root, to, w.file, w.shadow))?.close() }
        val shadowTo = shadowOf(root, to)
        val shadowFrom = shadowOf(root, from)
        val moved = changing(shadowTo.parentFile!!) {
            changing(shadowFrom.parentFile!!) {
                val clear = wipe(shadowTo)
                ours(shadowTo)
                shadowTo.parentFile?.mkdirs()
                (clear && shadowFrom.renameTo(shadowTo)).also { if (it) keptMoved(shadowFrom, shadowTo); wipe(shadowFrom) }
            }
        }
        if (!moved) {
            runCatching { list(root, parentOf(to)) }
            // what a program left at the name would be read in place of the document: it is moved away when it can be
            if (dataIn(shadowTo).isNotEmpty()) unfinished += "clear the old $to" to {
                (dataIn(shadowTo).isEmpty() || changing(shadowTo.parentFile!!) { wipe(shadowTo) }).also { if (it) list(root, parentOf(to)) }
            }
        }
        return 0
    }

    /** Puts document [from] at the free name [to]; null when the provider refused, with [from] back where it was. */
    private fun place(root: Root, from: String, to: String): Uri? {
        val source = docUri(root, from)
        if (parentOf(from) == parentOf(to)) return DocumentsContract.renameDocument(resolver, source, nameOf(to))
        val fromParent = docUri(root, parentOf(from))
        val toParent = docUri(root, parentOf(to))
        // a move keeps the name, which another entry of the destination folder may have
        val staging = nameOf(from) != nameOf(to)
        val stagedName = stagingName()
        val entry = if (!staging) null else journal(root, "MOVING", stagedName, parentOf(from), parentOf(to), nameOf(from), nameOf(to))
        try {
            return placeStaged(root, from, to, source, fromParent, toParent, staging, stagedName)
        } finally {
            settle(entry)
        }
    }

    private fun placeStaged(root: Root, from: String, to: String, source: Uri, fromParent: Uri, toParent: Uri, staging: Boolean, stagedName: String): Uri? {
        val staged = if (!staging) source else DocumentsContract.renameDocument(resolver, source, stagedName) ?: return null
        val unstage = { if (staging) recover("rename back $from") { DocumentsContract.renameDocument(resolver, staged, nameOf(from)) != null } }
        val moved = undoing(unstage) { DocumentsContract.moveDocument(resolver, staged, fromParent, toParent) } ?: return null
        if (!staging) return moved
        return undoing({
            recover("move back $from") {
                val back = DocumentsContract.moveDocument(resolver, moved, toParent, fromParent) ?: return@recover false
                recover("rename back $from") { DocumentsContract.renameDocument(resolver, back, nameOf(from)) != null }
                true
            }
        }) { DocumentsContract.renameDocument(resolver, moved, nameOf(to)) }
    }

    /** [step], running [undo] when it fails. */
    private inline fun undoing(undo: () -> Unit, step: () -> Uri?): Uri? {
        val result = try {
            step()
        } catch (e: Exception) {
            undo()
            throw e
        }
        if (result == null) undo()
        return result
    }

    /**
     * Undoes a step of a rename that failed half way; what cannot be undone now (a document left under
     * its staging name) is tried again before the next requests. Held in memory only: lost when the app stops.
     */
    private fun recover(what: String, step: () -> Boolean) {
        val done = try {
            step()
        } catch (e: Exception) {
            Log.w(TAG, "phone folder: could not $what", e)
            false
        }
        if (!done) unfinished += what to step
    }

    private val unfinished = java.util.concurrent.ConcurrentLinkedQueue<Pair<String, () -> Boolean>>()

    private fun retryUnfinished() {
        repeat(unfinished.size) {
            val (what, step) = unfinished.poll() ?: return
            val done = runCatching(step).getOrDefault(false)
            if (done) Log.i(TAG, "phone folder: did $what at last") else unfinished += what to step
        }
    }

    private fun stagingName() = ".dd-rename-" + UUID.randomUUID()

    /*
     * The renames' staging names, kept in a file until they are gone, so that one the app was stopped in the
     * middle of is finished when it starts again: a destination set aside (REPLACED) is removed only when the
     * journal says the document took its place (PLACED), and else put back, or kept under another name when
     * its own is taken; a document being moved (MOVING) is given the
     * name it was going to, or put back where it was when that name is taken; the part of a file a program
     * left in the shadow tree (RESCUING) is removed, as the file is still there and copied again.
     */
    private val journalFile = File(shadowBase.parentFile, "phonefolders.journal")

    /** Whether [a] and [b] are one document by what renames and moves keep: its kind, size and time. */
    private fun sameDocument(a: Entry, b: Entry) = a.directory == b.directory && a.size == b.size && a.modified == b.modified

    private fun journal(root: Root, kind: String, staged: String, fromParent: String, toParent: String, fromName: String, toName: String): String {
        val line = listOf(root.key, kind, staged, fromParent, toParent, fromName, toName).joinToString("\t")
        synchronized(journalFile) { journalFile.appendText(line + "\n") }
        return line
    }

    /**
     * Records that the document of the REPLACED [entry] took its name. Nothing on the phone tells that later: another
     * app may have put a file like it there. Without it what was set aside is kept.
     */
    private fun placed(entry: String?) {
        val f = entry?.split('\t') ?: return
        runCatching { synchronized(journalFile) { journalFile.appendText((listOf(f[0], "PLACED") + f.drop(2)).joinToString("\t") + "\n") } }
            .onFailure { Log.w(TAG, "phone folder: could not note a finished rename", it) }
    }

    /** Takes [entry] out of the journal when its staging name is gone from the phone. */
    private fun settle(entry: String?) {
        if (entry == null) return
        val f = entry.split('\t')
        val root = roots[f[0]] ?: return
        val left = listOf(f[3], f[4]).distinct().any { parent -> runCatching { children(root, parent).any { it.name == f[2] } }.getOrDefault(true) }
        if (!left) settleLine(entry)
    }

    private fun finishJournal() {
        val lines = synchronized(journalFile) { runCatching { journalFile.readLines() }.getOrDefault(emptyList()) }
        val placed = lines.map { it.split('\t') }.filter { it.size > 2 && it[1] == "PLACED" }.map { it[2] }.toSet()
        // each on its own: a folder that cannot be reached now keeps its entries, and the others go on
        for (line in lines.filter { it.isNotEmpty() }) runCatching { finishEntry(line, placed) }
            .onFailure { Log.w(TAG, "phone folder: could not finish a rename left from before", it) }
    }

    private fun finishEntry(line: String, placed: Set<String>) {
        val f = line.split('\t')
        if (f.size > 1 && f[1] == "PLACED") return
        if (f.size != 7 && f.size != 11) { settleLine(line); return }
        val root = roots[f[0]] ?: return
        val (kind, staged, fromParent, toParent, fromName) = listOf(f[1], f[2], f[3], f[4], f[5])
        val toName = f[6]
        fun rel(parent: String, name: String) = if (parent.isEmpty()) name else "$parent/$name"
        fun has(parent: String, name: String) = children(root, parent).any { it.name == name }
        when {
            kind == "REPLACED" && has(toParent, staged) -> when {
                staged in placed -> DocumentsContract.deleteDocument(resolver, docUri(root, rel(toParent, staged)))
                !has(toParent, toName) -> DocumentsContract.renameDocument(resolver, docUri(root, rel(toParent, staged)), toName)
                else -> keepReplaced(root, toParent, staged, toName)
            }
            kind == "RESCUING" && has(toParent, staged) -> DocumentsContract.deleteDocument(resolver, docUri(root, rel(toParent, staged)))
            kind == "MOVING" && has(toParent, staged) ->
                if (!has(toParent, toName)) DocumentsContract.renameDocument(resolver, docUri(root, rel(toParent, staged)), toName)
                else DocumentsContract.moveDocument(resolver, docUri(root, rel(toParent, staged)), docUri(root, toParent), docUri(root, fromParent))
                    ?.let { DocumentsContract.renameDocument(resolver, it, fromName) }
            kind == "MOVING" && has(fromParent, staged) ->
                DocumentsContract.renameDocument(resolver, docUri(root, rel(fromParent, staged)), fromName)
        }
        Log.i(TAG, "phone folder: finished a rename left from before ($kind $staged)")
        settle(line)
    }

    /** A destination set aside whose rename cannot be told to have finished: kept on the phone under a free name. */
    private fun keepReplaced(root: Root, parent: String, staged: String, name: String) {
        val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
        val names = children(root, parent).map { it.name }.toHashSet()
        var n = 1
        var free: String
        do {
            free = name.substring(0, dot) + " (before rename" + (if (n > 1) " $n" else "") + ")" + name.substring(dot)
            n++
        } while (free in names)
        val rel = if (parent.isEmpty()) staged else "$parent/$staged"
        val kept = DocumentsContract.renameDocument(resolver, docUri(root, rel), free)
        Log.w(TAG, "phone folder: a rename to $name was cut short; the file it would have replaced is kept as $free")
        if (kept != null) notice(root, if (parent.isEmpty()) name else "$parent/$name", if (parent.isEmpty()) free else "$parent/$free")
    }

    /** Takes [line] out of the journal, and what was noted of the same staging name with it. */
    private fun settleLine(line: String) = synchronized(journalFile) {
        val lines = runCatching { journalFile.readLines() }.getOrDefault(emptyList())
        val staged = line.split('\t').getOrNull(2)
        journalFile.writeText(lines.filter { it.isNotEmpty() && it != line && (staged == null || it.split('\t').getOrNull(2) != staged) }.joinToString("") { it + "\n" })
    }

    /** Whether [e] is the document provider saying the document is not there (it wraps that in IllegalArgumentException). */
    private fun gone(e: Throwable?): Boolean {
        var t = e
        while (t != null) {
            if (t is FileNotFoundException) return true
            t = t.cause
        }
        return e is IllegalArgumentException && e.message?.contains("Missing file") == true
    }

    private fun mimeOf(name: String): String =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"

    companion object {
        private const val TAG = "PhoneFolderBridge"
        private const val MAX_REQUEST = 3 * 4096 + 64
        private const val RELIST_MS = 1500L
        private const val TEARDOWN_MS = 60_000L
        private const val FOLLOW_TICKS = 25
        private const val DIR_MODE = 0b1_101_000_000
        private const val OPEN_DIR_MODE = 0b111_000_000
        private const val RESCUE_TICK_MS = 500L
        private const val OPENING_MS = 50L
        private const val MAX_RETIRED = 256
        private const val OWNER_RW = 0b110_000_000
        // not to be opened by its owner, and no placeholder's, which is 0
        private const val RESCUED_MODE = 0b000_000_001
        // fcntl(2); not in OsConstants
        private const val F_SETSIG = 10
        private const val F_SETLEASE = 1024
        private const val F_GETLEASE = 1025
        private const val F_RDLCK = 0
        private const val F_UNLCK = 2
        private const val SIGURG = 23
        private const val KEPT_FDS = 256
        private const val O_PATH = 0x200000 // not in OsConstants

        private fun placeholderStat(st: android.system.StructStat) =
            OsConstants.S_ISREG(st.st_mode) && st.st_mode and 0xfff == 0 && st.st_blocks <= emptyBlocks

        /** The blocks a file with no data has here: Android's security label takes one of its own on ext4. */
        @Volatile private var emptyBlocks = 0L

        private fun measureEmptyBlocks(base: File): Boolean {
            val probe = File(base.parentFile, "phonefolders.probe")
            return runCatching {
                probe.delete()
                val fd = Os.open(probe.path, OsConstants.O_CREAT or OsConstants.O_EXCL or OsConstants.O_WRONLY or OsConstants.O_CLOEXEC, 0)
                emptyBlocks = try { Os.fstat(fd).st_blocks } finally { Os.close(fd) }
                probe.delete()
            }.onFailure { Log.w(TAG, "phone folders: could not start, as placeholders cannot be told from programs' files", it) }.isSuccess
        }

        /** Gives [dir] and the folders in it the mode Linux sees them with, links not followed. */
        private fun closeFolders(dir: File) {
            val st = runCatching { Os.lstat(dir.path) }.getOrNull() ?: return
            if (!OsConstants.S_ISDIR(st.st_mode)) return
            runCatching { Os.chmod(dir.path, DIR_MODE) }
            dir.listFiles()?.forEach { closeFolders(it) }
        }

        /** What a program left in or as [file] in a shadow tree: all but folders and placeholders, links not followed. */
        private fun dataInTree(file: File): List<File> {
            val st = runCatching { Os.lstat(file.path) }.getOrNull() ?: return emptyList()
            if (!OsConstants.S_ISDIR(st.st_mode)) return if (placeholderStat(st)) emptyList() else listOf(file)
            return (file.listFiles() ?: emptyArray()).flatMap { dataInTree(it) }
        }

        /**
         * Moves [file] of the shadow tree [tree] into Linux's home, where the user can find it, and tells them.
         * Its folder must be open for the change.
         */
        private fun moveToRecovery(context: Context, tree: File, folderName: String, file: File): Boolean {
            if (runCatching { Os.lstat(file.path) }.isFailure) return true
            val rootfs = com.droiddeck.launcher.runtime.LinuxRuntime.rootDir(context)
            val rel = file.path.removePrefix(tree.path + "/")
            val folder = File(rootfs, "root/Phone folder recovery/$folderName")
            var target = File(folder, rel)
            var n = 2
            while (target.exists()) target = File(folder, "$rel (${n++})")
            target.parentFile?.mkdirs()
            if (file.isDirectory) file.walkTopDown().filter { it.isDirectory }.forEach { runCatching { Os.chmod(it.path, OPEN_DIR_MODE) } }
            val moved = file.renameTo(target)
            if (moved) {
                Log.w(TAG, "phone folder: $rel could not be put on the phone; kept in $target")
                PhoneFolderNotice.kept(context, folderName, rel, "/" + target.relativeTo(rootfs).path)
            } else {
                Log.w(TAG, "phone folder: $rel could not be put on the phone, nor moved to $target")
            }
            return moved
        }

        // one bridge changes the shadow trees at a time: a stopping session's may not be closed yet
        private var running: PhoneFolderBridge? = null

        /**
         * Starts serving the folders the user chose, or null when there are none. [current] says whether the
         * session starting it is still the one running: a startup that was cancelled leaves the bridge of the
         * session that took its place as it is.
         */
        fun start(context: Context, folders: List<PhoneFolders.Folder>, current: () -> Boolean): Pair<PhoneFolderBridge, List<Mount>>? = synchronized(this) {
            if (folders.isEmpty() || !current()) return null
            running?.let { old ->
                // its session may still be ending, and its programs saving: that session closes it
                val until = android.os.SystemClock.elapsedRealtime() + TEARDOWN_MS
                while (!old.closing.await(100, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    if (!current()) return null
                    if (android.os.SystemClock.elapsedRealtime() < until) continue
                    Log.w(TAG, "phone folders: the session before did not end; closing its folders")
                    old.close()
                }
                // what it is changing in the trees is finished first
                runCatching { old.pool.awaitTermination(2, java.util.concurrent.TimeUnit.SECONDS) }
            }
            running = null
            val base = File(context.filesDir, "phonefolders").apply { mkdirs() }
            if (!measureEmptyBlocks(base)) return null
            val roots = LinkedHashMap<String, Root>()
            val mounts = ArrayList<Mount>()
            val names = HashSet<String>()
            if (folders.size > PhoneFolders.MAX_FOLDERS) Log.w(TAG, "phone folders: only the first ${PhoneFolders.MAX_FOLDERS} of ${folders.size} are mounted")
            for (folder in folders.take(PhoneFolders.MAX_FOLDERS)) {
                val key = MessageDigest.getInstance("SHA-256").digest(folder.docId.toByteArray())
                    .take(8).joinToString("") { "%02x".format(it) }
                if (key in roots) continue
                val root = Root(key, folder, File(base, key))
                roots[key] = root
                mounts += Mount(root.shadow, folder.path)
                var name = folder.name
                var n = 2
                while (!names.add(name)) name = "${folder.name} (${n++})"
                mounts += Mount(root.shadow, "/root/Storage/$name")
            }
            // the folders' names, for what programs left in the trees of folders no longer chosen
            val namesFile = File(base.parentFile, "phonefolders.names")
            val oldNames = runCatching { namesFile.readLines() }.getOrDefault(emptyList())
                .mapNotNull { line -> line.split('\t', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1] } }.toMap()
            base.listFiles()?.filter { it.name !in roots }?.forEach { old ->
                old.walkBottomUp().forEach { if (it.isDirectory) runCatching { Os.chmod(it.path, OPEN_DIR_MODE) } }
                for (f in dataInTree(old)) moveToRecovery(context, old, oldNames[old.name] ?: old.name, f)
                if (dataInTree(old).isEmpty()) old.deleteRecursively()
                else Log.w(TAG, "phone folders: ${old.name} still holds what a program left; kept")
            }
            runCatching { namesFile.writeText(roots.values.joinToString("") { "${it.key}\t${it.folder.name}\n" }) }
            return runCatching { PhoneFolderBridge(context, base, roots).also { it.start() } }
                .onFailure { Log.w(TAG, "phone folders: could not start", it) }
                .getOrNull()?.also { running = it }?.let { it to mounts }
        }
    }
}
