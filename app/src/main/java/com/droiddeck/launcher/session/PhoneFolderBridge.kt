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
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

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
    /** What programs reach it by: a restored session's still use the name it had when it was saved. */
    val socketName: String,
) : Closeable {
    class Root(val key: String, val folder: PhoneFolders.Folder, val shadow: File)

    /** A mount of a chosen folder: its shadow tree at [guest]. */
    data class Mount(val shadow: File, val guest: String)

    private val server = LocalServerSocket(socketName)
    private val pool = Executors.newCachedThreadPool()
    private val listed = ConcurrentHashMap<String, Long>()
    private val resolver: ContentResolver = context.contentResolver
    private val watcher = HandlerThread("phone-folders-watch").apply { start() }
    private val observers = ArrayList<ContentObserver>()
    @Volatile private var closed = false

    // guarded by lock: what changing() made, and the names its folders had before it
    private var made: HashSet<String>? = null
    private val namesBefore = HashMap<String, Set<String>>()
    private val fresh = HashSet<String>()
    private val rescuing: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** What the hook is given: the socket, the shadow trees' parent, and where each tree is mounted. */
    fun environment(mounts: List<Mount>): String =
        "DDNATV_PHONE_BRIDGE=$socketName|${shadowBase.path}" + mounts.joinToString("") { "|${it.guest}=${it.shadow.name}" }

    private fun start() {
        PhoneFolderLimits.reset()
        ids = try {
            PhoneFolderIds(File(shadowBase.path + ".ids"))
        } catch (e: Exception) {
            // without it programs would be told old sizes
            server.close()
            watcher.quitSafely()
            pool.shutdown()
            sizes.shutdown()
            throw e
        }
        runCatching { changingAll { finishJournal() } }.onFailure { Log.w(TAG, "phone folder: could not finish the renames left from before", it) }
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
        // after the change that is being made, if any; none begins once it is closed
        changingAll {
            runCatching { retryUnfinished() }
            rescuing.toList().forEach { runCatching { keepAll(File(it)) } }
            runCatching { settleRetired(context) }.onFailure { Log.w(TAG, "phone folder: could not look for what was written late", it) }
            written.values.forEach { it.close() }
            written.clear()
        }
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
            val bytes = readLine(it)
            // open folders the names are in, in the order of the "@" fields
            val folders = runCatching { it.ancillaryFileDescriptors }.getOrNull()?.toList().orEmpty()
            try {
                serve(it, bytes ?: return, folders)
            } finally {
                folders.forEach { fd -> runCatching { Os.close(fd) } }
            }
        }
    }

    private fun serve(it: LocalSocket, bytes: ByteArray, folders: List<FileDescriptor>) {
        // a name Android cannot store as it is: decoded leniently it would become another name
        val line = runCatching {
            Charsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(bytes)).toString()
        }.getOrNull()
        val fields = line?.split('\t') ?: emptyList()
        var file: ParcelFileDescriptor? = null
        val errno = if (line == null) OsConstants.EILSEQ else try {
            answer(fields, folders) { file = it }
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
            if (errno == 0) file?.let { pfd -> it.setFileDescriptorsForSend(arrayOf(pfd.fileDescriptor)) }
            it.outputStream.write("$errno\n".toByteArray())
            it.outputStream.flush()
        } finally {
            file?.close()
        }
    }

    /** Does what [asked] asks, as one step of its own ([lock]), once no rescue is naming a file it is about. */
    private fun answer(asked: List<String>, folders: List<FileDescriptor>, out: (ParcelFileDescriptor) -> Unit): Int {
        val op = asked[0]
        if (op == "UNHOOKED") {
            PhoneFolderLimits.started(context, asked[1])
            return 0
        }
        if (op == "LIST" && unfinished.isEmpty() && listedLately(asked[1])) return 0
        fun about(fields: List<String>) = when (op) {
            "OPEN", "UNLINK", "RMDIR" -> listOf(fields[1])
            "RENAME", "RENAME_NOREPLACE" -> listOf(fields[1], fields[2])
            else -> emptyList()
        }
        val reading = op == "OPEN" && asked[2].toInt() and (OsConstants.O_ACCMODE or OsConstants.O_CREAT) == OsConstants.O_RDONLY
        var shown = true
        while (true) {
            val wait = if (reading && shown && unfinished.isEmpty()) lock.read {
                if (closed) return OsConstants.EIO
                val fields = named(asked, folders)
                // one that is not shown yet is shown first, which takes the lock whole
                if (!isPlaceholder(File(fields[1]))) null else published(about(fields)) ?: return open(fields[1], fields[2].toInt(), out)
            } else changingAll {
                if (closed) return OsConstants.EIO
                retryUnfinished()
                val fields = named(asked, folders)
                published(about(fields)) ?: return when (op) {
                    "OPEN" -> open(fields[1], fields[2].toInt(), out)
                    "LIST" -> list(fields[1])
                    "MKDIR" -> mkdir(fields[1])
                    "UNLINK" -> remove(fields[1], directory = false)
                    "RMDIR" -> remove(fields[1], directory = true)
                    "RENAME" -> rename(fields[1], fields[2], replace = true)
                    "RENAME_NOREPLACE" -> rename(fields[1], fields[2], replace = false)
                    "REFRESH" -> refresh(fields[1])
                    else -> OsConstants.EINVAL
                }
            }
            if (wait == null) shown = false else wait.await()
        }
    }

    /**
     * [asked] with each "@name" as the path it is in the folder that came with it. Under [lock], which every rename in
     * the shadow trees takes: what the folder was called when the program asked may be another folder's name by now.
     */
    private fun named(asked: List<String>, folders: List<FileDescriptor>): List<String> {
        var next = 0
        return asked.mapIndexed { i, field ->
            if (i == 0 || !field.startsWith("@")) return@mapIndexed field
            val fd = folders.getOrNull(next++) ?: throw ErrnoException("folder", OsConstants.EINVAL)
            val opened = Os.fstat(fd)
            val path = ParcelFileDescriptor.dup(fd).use { Os.readlink("/proc/self/fd/${it.fd}") }
            // a removed one's path is no longer it
            val now = Os.lstat(path)
            if (now.st_dev != opened.st_dev || now.st_ino != opened.st_ino) throw ErrnoException("folder", OsConstants.ENOENT)
            val base = listOf(shadowBase.path, shadowBase.canonicalPath).firstOrNull { path.startsWith("$it/") }
                ?: throw ErrnoException("folder", OsConstants.EACCES)
            shadowBase.path + path.removePrefix(base) + "/" + field.substring(1)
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

    /*
     * [lock] is held for writing over each whole change: from what is asked of the phone, through what is done there, to
     * the shadow tree showing it. A file that is only opened to be read holds it for reading. It is all sessions' lock,
     * as one that is ending may still be in a change.
     */
    private inline fun <T> changingAll(block: () -> T): T = lock.write(block)

    /**
     * Runs [block] with the shadow folders from [dir] up open for this app's changes. The programs run as
     * this app's user, so a program could change them too for that moment: the hook sends every change to
     * the app instead, and what a program the hook is not in makes there anyway is found afterwards and put
     * on the phone ([rescue]), not taken away by the next listing.
     */
    private fun <T> changing(dir: File, block: () -> T): T = changingAll {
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
            val made = changingAll {
                if (closed) throw InterruptedException()
                if (query(root, rel)?.directory == true) docUri(root, rel)
                else DocumentsContract.createDocument(resolver, parent, Document.MIME_TYPE_DIR, nameOf(rel)) ?: throw FileNotFoundException(rel)
            }
            val madeRel = DocumentsContract.getDocumentId(made).removePrefix(root.folder.docId).trimStart('/')
            file.listFiles()?.filter { !isPlaceholder(it) }?.forEach { rescueInto(root, made, it) }
            if (madeRel != rel) {
                // what could not go to the phone is kept
                dataIn(file).forEach { keepAside(it) }
                changing(file.parentFile!!) { takeOut(context, root.shadow, root.folder.name, file) { false } }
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
            val dir = changingAll {
                if (closed) throw InterruptedException()
                DocumentsContract.createDocument(resolver, parent, Document.MIME_TYPE_DIR, file.name)
            }
            if (dir == null) {
                keepAside(file)
                return
            }
            file.listFiles()?.filter { !isPlaceholder(it) }?.forEach { rescueInto(root, dir, it) }
            // only an empty one goes
            changing(file.parentFile!!) { runCatching { Os.remove(file.path) } }
            return
        }
        if (!OsConstants.S_ISREG(st.st_mode) || !storable(file.name)) {
            keepAside(file)
            return
        }
        // copied again when a program wrote it meanwhile
        while (!rescueFile(root, parent, file)) Log.i(TAG, "phone folder: ${file.path} changed while it was copied to the phone")
    }

    /**
     * [rescueInto] of a file; false when a program wrote it before the copy was given its name. It gets it only once no
     * program can write the file any more: none has it open for writing, which a lease of the kernel's tells and keeps so
     * ([Lease]), and by its name it can no longer be opened (RESCUED_MODE), but through the bridge, which waits ([publishing]).
     */
    private fun rescueFile(root: Root, parent: Uri, file: File): Boolean {
        val found = runCatching { Os.lstat(file.path) }.getOrNull() ?: return true
        val stopped = found.st_mode and 0xfff == RESCUED_MODE
        val mode = if (stopped) OWNER_RW else found.st_mode and 0xfff
        if (stopped) Os.chmod(file.path, mode)
        val fd = try {
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        } catch (e: FileNotFoundException) {
            Log.w(TAG, "phone folder: could not read ${file.path}", e)
            keepAside(file)
            return true
        }
        return fd.use { rescueOpened(root, parent, file, it, mode, stopped) }
    }

    private fun rescueOpened(root: Root, parent: Uri, file: File, fd: ParcelFileDescriptor, mode: Int, stopped: Boolean): Boolean {
        fun changes() = listOf(Os.fstat(fd.fileDescriptor).st_size) + timesOf(fd)
        val opened = Os.fstat(fd.fileDescriptor)
        // whether it is still the file of that name; null when there is none
        fun named() = runCatching { Os.lstat(file.path) }.getOrNull()?.let { it.st_dev == opened.st_dev && it.st_ino == opened.st_ino }
        // the program may still be writing it: copied once no process has it open and it is not changing
        var last = changes()
        while (true) {
            Thread.sleep(RESCUE_TICK_MS)
            if (closed) throw InterruptedException()
            if (!(named() ?: return true)) return false
            val seen = changes()
            if (seen == last && !openElsewhere(opened)) break
            last = seen
        }
        val folder = DocumentsContract.getDocumentId(parent).removePrefix(root.folder.docId).trimStart('/')
        val done = java.util.concurrent.CountDownLatch(1)
        var entry: String? = null
        var made: Uri? = null
        fun drop() {
            made?.let { runCatching { deleteOnPhone(root, it) } }
            settle(entry)
        }
        try {
            changingAll {
                if (closed) throw InterruptedException()
                publishing[file.path] = done
            }
            // the app was stopped after the copy got its name: it is that one
            val same = if (stopped) sameOnPhone(root, folder, file.name, fd) else null
            if (same == null) {
                // it has its name once it is whole; until then the journal says it is only a part
                val part = stagingName()
                entry = journal(root, "RESCUING", part, folder, folder, file.name, file.name)
                made = DocumentsContract.createDocument(resolver, parent, mimeOf(part), part) ?: throw FileNotFoundException(file.path)
                resolver.openFileDescriptor(made!!, "wt")?.use { out ->
                    readAgain(fd).copyTo(java.io.FileOutputStream(out.fileDescriptor))
                    Os.fsync(out.fileDescriptor)
                } ?: throw FileNotFoundException(file.path)
            }
            Lease(fd).use { lease ->
                if (!lease.taken || named() != true || changes() != last) {
                    drop()
                    return false
                }
                Os.fchmod(fd.fileDescriptor, RESCUED_MODE)
                var replaced = false
                try {
                    // a program that was opening it when its mode changed is mostly at the lease by then: one that
                    // comes later writes to what [retire] keeps
                    Thread.sleep(OPENING_MS)
                    changingAll {
                        if (closed) throw InterruptedException()
                        if (!lease.kept() || named() != true) {
                            drop()
                            return false
                        }
                        // never over a file of the phone's: the provider gives a name it does not have yet
                        val doc = same ?: renameOnPhone(root, made!!, file.name) ?: throw FileNotFoundException(file.path)
                        made = null
                        settle(entry)
                        val savedAs = DocumentsContract.getDocumentId(doc).removePrefix(root.folder.docId).trimStart('/')
                        val rel = file.path.removePrefix(root.shadow.path + "/")
                        Log.i(TAG, "phone folder: put ${file.path} that a program made on the phone as $savedAs")
                        if (nameOf(savedAs) != file.name) notice(root, rel, savedAs)
                        val there = if (savedAs == rel) query(root, rel) else null
                        changing(file.parentFile!!) { retire(root, rel, file, fd, there) }
                        replaced = true
                    }
                } finally {
                    if (!replaced) runCatching { Os.fchmod(fd.fileDescriptor, mode) }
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
            publishing.remove(file.path)
            done.countDown()
        }
        return true
    }

    /** [file] from its start; closing it is the caller's. */
    private fun readAgain(file: ParcelFileDescriptor): java.io.InputStream {
        Os.lseek(file.fileDescriptor, 0, OsConstants.SEEK_SET)
        return java.io.FileInputStream(file.fileDescriptor)
    }

    /** The document in [folder] that a rescue of [file] made, by its [name] and all of its contents; null when there is none. */
    private fun sameOnPhone(root: Root, folder: String, name: String, file: ParcelFileDescriptor): Uri? = runCatching {
        val stem = name.substringBeforeLast('.')
        val size = Os.fstat(file.fileDescriptor).st_size
        children(root, folder).filter { !it.directory && it.size == size && it.name.startsWith(stem) }
            .map { docUri(root, if (folder.isEmpty()) it.name else "$folder/${it.name}") }
            .firstOrNull { doc ->
                resolver.openInputStream(doc)?.buffered()?.use { a ->
                    val b = readAgain(file).buffered()
                    var same = true
                    while (same) {
                        val x = a.read()
                        same = x == b.read()
                        if (x < 0) break
                    }
                    same
                } == true
            }
    }.getOrNull()

    /** A kernel lease on [file]: taken only while no one has it open for writing; who opens it so then waits. */
    private class Lease(private val file: ParcelFileDescriptor) : Closeable {
        val taken: Boolean

        init {
            val error = NativeFiles.take(file.fd)
            if (error != 0 && error != OsConstants.EAGAIN) throw ErrnoException("lease", error)
            taken = error == 0
        }

        /** Whether no one has come to open it for writing since. */
        fun kept() = NativeFiles.kept(file.fd)

        override fun close() { if (taken) NativeFiles.release(file.fd) }
    }

    /**
     * Takes [file], which is on the phone now, out of the shadow tree, with the placeholder of [there] in its place. It is
     * kept until the session's programs have ended: one that had begun to open it may still write to it ([settleRetired]).
     */
    private fun retire(root: Root, rel: String, file: File, fd: ParcelFileDescriptor, there: Entry?) {
        val st = Os.fstat(fd.fileDescriptor)
        val dir = File(retiredDir(context), UUID.randomUUID().toString()).apply { mkdirs() }
        val times = timesOf(fd)
        writeWhole(File(dir, "info"), listOf(st.st_size, times[0], times[1], root.folder.name, rel).joinToString("\t"))
        ours(file)
        val old = File(file.parentFile, ".dd-part-" + UUID.randomUUID())
        ours(old)
        if (there == null) Os.rename(file.path, old.path)
        else {
            val placeholder = Os.open(old.path, OsConstants.O_CREAT or OsConstants.O_EXCL or OsConstants.O_WRONLY or OsConstants.O_CLOEXEC, 0)
            try {
                Os.ftruncate(placeholder, there.size)
                if (there.modified > 0) old.setLastModified(there.modified)
                if (!NativeFiles.swap(old, file)) throw FileNotFoundException(file.path)
            } catch (e: Exception) {
                Os.close(placeholder)
                old.delete()
                throw e
            }
            keep(file, placeholder)
        }
        val out = Os.lstat(old.path)
        if (out.st_dev == st.st_dev && out.st_ino == st.st_ino) Os.rename(old.path, File(dir, "file").path)
        // a program put another file at the name in that moment
        else if (!placeholder(out)) moveToRecovery(context, root.shadow, root.folder.name, old, rel)
        else old.delete()
    }

    // the files whose copy is being made and given its name: what is asked of them waits for it
    private val publishing = ConcurrentHashMap<String, java.util.concurrent.CountDownLatch>()

    /** What to wait for before anything is done with [hosts]; null when no rescue is naming one of them, or a file in one. */
    private fun published(hosts: List<String>): java.util.concurrent.CountDownLatch? =
        publishing.entries.firstOrNull { (p, _) -> hosts.any { p == it || p.startsWith("$it/") } }?.value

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
        val root = roots.values.first { file.path.startsWith(it.shadow.path + "/") }
        return takeOut(context, root.shadow, root.folder.name, file, ::rescued)
    }

    /** Writes [e] into the shadow tree at [file]: a directory, or a file of its size and time that no one may open. */
    private fun mirror(file: File, e: Entry) = changing(file.parentFile!!) {
        makeFolderOf(file)
        mirrorIn(file, e)
    }

    /** The shadow folder of [file], which is on the phone but may not have been listed yet. In [changing]. */
    private fun makeFolderOf(file: File) {
        val dir = file.parentFile!!
        if (dir.isDirectory) return
        ours(dir)
        dir.mkdirs()
        if (dir.isDirectory) Os.chmod(dir.path, OPEN_DIR_MODE)
    }

    /** Whether placeholder [file] has the time of [e]: some Androids tell it in whole seconds only. */
    private fun sameTime(file: File, st: android.system.StructStat, e: Entry) =
        st.st_mtime == e.modified / 1000 && (e.modified % 1000 == 0L || file.lastModified().let { it % 1000 == 0L || it == e.modified })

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
                st.st_size == e.size && (e.modified <= 0 || sameTime(file, st, e))) return
            // a program's file under the name: kept, not replaced
            if (st != null && !placeholder(st) && !wipe(file)) return
            // the placeholder that is there, changed through the descriptor it was made with: one inode
            // all the while, which descriptors of the file already show (PhoneFolderIds.opened)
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

    /**
     * A file Linux opened for writing in this session. Nothing tells for certain when the last program that can write it
     * has let go of it, so its size is asked for ([refresh]) until the session ends. While it is being written it is
     * open here too ([file], not the programs' own: that would keep their locks), with its placeholder in [shadow].
     */
    private class Written(val root: Root, val rel: String) {
        var file: ParcelFileDescriptor? = null
        var shadow: FileDescriptor? = null
        var size = -1L
        var modified = emptyList<Long>()
        var still = 0

        fun close() {
            file?.let { runCatching { it.close() } }
            shadow?.let { runCatching { Os.close(it) } }
            file = null
            shadow = null
            still = 0
        }
    }

    // guarded by lock, with the descriptors in it: one closed while it is used could be another file's by then
    private val written = HashMap<String, Written>()
    private val sizes = Executors.newSingleThreadScheduledExecutor()

    /** Follows a file Linux opened for writing as [pfd]: before it has it, its placeholder is marked as written ([ids]). */
    private fun follow(root: Root, rel: String, pfd: ParcelFileDescriptor) {
        val key = root.key + "/" + rel
        val st = Os.fstat(pfd.fileDescriptor)
        val w = Written(root, rel)
        written.put(key, w)?.close()
        w.shadow = placeholder(shadowOf(root, rel), st.st_size, st.st_mtime * 1000)
        val shown = Os.fstat(w.shadow!!)
        if (ids?.written(shown.st_ino, shown.st_dev) != true) throw ErrnoException("follow", OsConstants.ENFILE)
        watch(w, st)
    }

    /** Has [w] open to be read: [st] is the file it must be. Without it the phone is asked for its size. */
    private fun watch(w: Written, st: android.system.StructStat? = null) {
        w.file = runCatching { resolver.openFileDescriptor(docUri(w.root, w.rel), "r") }.getOrNull()?.let { fd ->
            val own = runCatching { Os.fstat(fd.fileDescriptor) }.getOrNull()
            if (own != null && (st == null || own.st_dev == st.st_dev && own.st_ino == st.st_ino)) fd
            else { runCatching { fd.close() }; null }
        }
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
        written[keyOf(file)]?.shadow?.let { fd ->
            val open = runCatching { Os.fstat(fd) }.getOrNull()
            if (open != null && named != null && open.st_dev == named.st_dev && open.st_ino == named.st_ino) return fd
        }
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
        val own = Os.fstat(fd)
        if (ids?.renew(own.st_ino) == false) Log.w(TAG, "phone folder: ${file.path} has the number of an earlier file")
        // closed: the session is over, and its table with it
        if (keyOf(file) in written && ids?.written(own.st_ino, own.st_dev) == false && !closed) throw ErrnoException("placeholder", OsConstants.ENFILE)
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
                        if (ids?.replaced(before.st_ino, inode, before.st_dev) == false) throw ErrnoException("placeholder", OsConstants.ENFILE)
                    } else Log.w(TAG, "phone folder: too many placeholders replaced; ${file.path} is shown as another file from now on")
                }
            } catch (e: Exception) {
                Log.w(TAG, "phone folder: ${file.path} is shown as another file from now on", e)
            }
            if (!kept) runCatching { Os.close(old) }
        }
        // what a program put there since it was looked at is not lost to it
        if (NativeFiles.swapIn(part, file) && !isPlaceholder(part)) {
            val root = roots.values.first { file.path.startsWith(it.shadow.path + "/") }
            moveToRecovery(context, root.shadow, root.folder.name, part, file.path.removePrefix(root.shadow.path + "/"))
        } else part.delete()
    }

    // guarded by keptFds: the placeholders [putInPlace] replaced, and by inode those it put in their place
    private val held = ArrayList<FileDescriptor>()
    private val pinned = HashMap<Long, ParcelFileDescriptor>()
    private var ids: PhoneFolderIds? = null
    private val maxHeld: Int by lazy {
        val files = runCatching { File("/proc/self/limits").readLines().first { it.startsWith("Max open files") }.split(Regex("\\s{2,}"))[1].toInt() }
        files.getOrDefault(1024) / 2
    }

    private fun keyOf(shadow: File) = shadow.path.removePrefix(shadowBase.path + "/")

    /** A kept descriptor follows its placeholder to its new name. */
    private fun keptMoved(from: File, to: File) = synchronized(keptFds) {
        keptFds.remove(from.path)?.let { fd -> keptFds.put(to.path, fd)?.let { runCatching { Os.close(it) } } }
    }

    private fun newPlaceholder(file: File, size: Long, modified: Long): FileDescriptor = changing(file.parentFile!!) {
        makeFolderOf(file)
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

    /** The shadow of written file [w] at the size and time the phone has for its name now; false when it is not there. */
    private fun refreshWritten(w: Written): Boolean {
        val e = query(w.root, w.rel)?.takeIf { !it.directory }
        if (e == null) {
            written.remove(w.root.key + "/" + w.rel)?.close()
            runCatching { list(w.root, parentOf(w.rel)) }
            return false
        }
        val shadow = shadowOf(w.root, w.rel)
        val before = runCatching { Os.lstat(shadow.path) }.getOrNull()
        if (w.file == null && (before == null || before.st_size != e.size || !sameTime(shadow, before, e))) watch(w)
        val fd = keptFd(shadow)
        if (fd == null || before?.st_size != e.size) {
            if (fd == null) mirror(shadow, e) else Os.ftruncate(fd, e.size)
        }
        // the phone tells its time less exactly than the file does, which programs compare it with. Another app may
        // have put another file in its place.
        val file = w.file
        val st = file?.let { runCatching { Os.fstat(it.fileDescriptor) }.getOrNull() }
        val exact = st != null && st.st_size == e.size && st.st_mtime == e.modified / 1000
        val to = keptFd(shadow)
        if (exact && to != null) {
            val error = ParcelFileDescriptor.dup(to).use { NativeFiles.copyTimes(file!!.fd, it.fd) }
            if (error != 0) throw ErrnoException("times", error)
        } else if (e.modified > 0 && before?.let { sameTime(shadow, it, e) } != true) shadow.setLastModified(e.modified)
        return true
    }

    private fun followWritten() = changingAll {
        if (closed) return
        for (w in written.values.filter { it.file != null }) runCatching {
            val size = Os.fstat(w.file!!.fileDescriptor).st_size
            val modified = timesOf(w.file!!).take(2)
            if (size == w.size && modified == w.modified) {
                if (++w.still > FOLLOW_TICKS) w.close()
                return@runCatching
            }
            if (refreshWritten(w)) {
                w.size = size
                w.modified = modified
                w.still = 0
            }
        }.onFailure { Log.w(TAG, "phone folder: could not follow ${w.rel}", it) }
    }

    private fun listedLately(host: String): Boolean {
        val (root, rel) = locate(host) ?: return false
        val last = listed[root.key + if (rel.isEmpty()) "" else "/$rel"] ?: return false
        return System.currentTimeMillis() - last < RELIST_MS
    }

    private fun list(host: String): Int {
        val (root, rel) = located(host)
        list(root, rel)
        return 0
    }

    /**
     * Lists the phone folder and makes the shadow folder like it in one step: what is put on the phone is shown in the
     * shadow tree after it is there and under the same lock, so no listing from before can take it away again.
     */
    private fun list(root: Root, rel: String): Unit = changingAll {
        if (closed) throw ErrnoException("list", OsConstants.EIO)
        // before it is asked: a change the phone tells of meanwhile makes it old at once
        val key = root.key + if (rel.isEmpty()) "" else "/$rel"
        listed[key] = System.currentTimeMillis()
        try {
            listNow(root, rel)
        } catch (e: Exception) {
            listed.remove(key)
            throw e
        }
    }

    private fun listNow(root: Root, rel: String) {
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
        // again when another app made or removed the file between two steps
        repeat(OPEN_TRIES) { openOnce(host, flags, out)?.let { return it } }
        return OsConstants.EIO
    }

    private fun openOnce(host: String, flags: Int, out: (ParcelFileDescriptor) -> Unit): Int? {
        val (root, rel) = located(host)
        if (rel.isEmpty()) return OsConstants.EISDIR
        val access = flags and OsConstants.O_ACCMODE
        val create = flags and OsConstants.O_CREAT != 0
        val existing = query(root, rel)
        if (existing == null && !create) return OsConstants.ENOENT
        if (existing != null && create && flags and OsConstants.O_EXCL != 0) return OsConstants.EEXIST
        if (existing?.directory == true) return OsConstants.EISDIR
        // before anything is changed for it
        if (access != OsConstants.O_RDONLY && ids?.room() != true) return OsConstants.ENFILE
        val uri = docUri(root, rel)
        if (existing == null) {
            if (!storable(nameOf(rel))) return OsConstants.EINVAL
            val parent = query(root, parentOf(rel)) ?: return OsConstants.ENOENT
            if (!parent.directory) return OsConstants.ENOTDIR
            val made = DocumentsContract.createDocument(resolver, docUri(root, parentOf(rel)), mimeOf(nameOf(rel)), nameOf(rel))
                ?: return OsConstants.EIO
            if (DocumentsContract.getDocumentId(made) != docId(root, rel)) {
                dropMade(root, made)
                // the provider stores the name as another, or an app just took it
                return if (query(root, rel) == null) OsConstants.EINVAL else if (flags and OsConstants.O_EXCL != 0) OsConstants.EEXIST else null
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
                if (create && gone(e) && query(root, rel) == null) return null
                if (i == modes.lastIndex || e is FileNotFoundException && query(root, rel) == null) throw e
                null
            }
            if (pfd != null) break
        }
        if (pfd == null) return OsConstants.EIO
        if (existing == null && runCatching { Os.fstat(pfd.fileDescriptor).st_size }.getOrDefault(1L) != 0L) {
            runCatching { pfd.close() }
            return if (flags and OsConstants.O_EXCL != 0) OsConstants.EEXIST else null
        }
        out(pfd)
        val shadow = shadowOf(root, rel)
        val shown = existing != null && access == OsConstants.O_RDONLY && isPlaceholder(shadow)
        // removed by another app since it was opened: the descriptor stays good, the name is not shown again
        if (!shown && runCatching { query(root, rel) == null }.getOrDefault(false)) return 0
        if (access != OsConstants.O_RDONLY) follow(root, rel, pfd)
        else if (!shown) {
            val st = Os.fstat(pfd.fileDescriptor)
            mirror(shadow, Entry(nameOf(rel), false, st.st_size, st.st_mtime * 1000))
        }
        // before the program has it: the file is its name's, however and by whom it is looked at
        val file = Os.fstat(pfd.fileDescriptor)
        val placeholder = Os.lstat(shadow.path)
        if (ids?.opened(file.st_ino, file.st_dev, placeholder.st_ino) != true) Log.w(TAG, "phone folder: open $rel is shown as another file than its name")
        return 0
    }

    /** Takes [made], which this app just made, off the phone again, unless another app has put something in it. */
    private fun dropMade(root: Root, made: Uri) {
        val rel = DocumentsContract.getDocumentId(made).removePrefix(root.folder.docId).trimStart('/')
        runCatching { takeOff(root, rel) { if (!it.directory && it.size != 0L) OsConstants.EEXIST else 0 } }
            .onFailure { Log.w(TAG, "phone folder: could not remove $rel again", it) }
    }

    private fun refresh(host: String): Int {
        val (root, rel) = located(host)
        written[root.key + "/" + rel]?.let { return if (refreshWritten(it)) 0 else OsConstants.ENOENT }
        mirror(shadowOf(root, rel), query(root, rel) ?: return OsConstants.ENOENT)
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
            dropMade(root, made)
            return if (query(root, rel) == null) OsConstants.EINVAL else OsConstants.EEXIST
        }
        // null when another app removed it again meanwhile
        query(root, rel)?.let { mirror(shadowOf(root, rel), it) }
        return 0
    }

    private fun remove(host: String, directory: Boolean): Int {
        val (root, rel) = located(host)
        if (rel.isEmpty()) return OsConstants.EBUSY
        fun refused(e: Entry) = if (directory && !e.directory) OsConstants.ENOTDIR else if (!directory && e.directory) OsConstants.EISDIR else 0
        val e = query(root, rel) ?: return OsConstants.ENOENT
        refused(e).let { if (it != 0) return it }
        if (directory && children(root, rel).isNotEmpty()) return OsConstants.ENOTEMPTY
        takeOff(root, rel, ::refused).let { if (it != 0) return it }
        written.remove(root.key + "/" + rel)?.close()
        changing(shadowOf(root, parentOf(rel))) { wipe(shadowOf(root, rel)) }
        return 0
    }

    private fun inFolder(parent: String, name: String) = if (parent.isEmpty()) name else "$parent/$name"

    private fun relOf(root: Root, uri: Uri) = DocumentsContract.getDocumentId(uri).removePrefix(root.folder.docId).trimStart('/')

    /*
     * A provider may do what it is asked and then fail the call: Android 8's does when its index of the media has not
     * followed. So after an error the phone itself is asked what became of the document.
     */

    /** Renames [document] in its folder to [name], or to what the provider makes of it when that is taken. */
    private fun renameOnPhone(root: Root, document: Uri, name: String): Uri? {
        val rel = relOf(root, document)
        val before = query(root, rel)
        return try {
            DocumentsContract.renameDocument(resolver, document, name)
        } catch (e: Exception) {
            if (before == null || query(root, rel) != null) throw e
            val same = children(root, parentOf(rel)).filter { sameDocument(it, before) && it.name.startsWith(name.substringBeforeLast('.')) }
            val now = same.firstOrNull { it.name == name } ?: same.singleOrNull() ?: throw e
            Log.w(TAG, "phone folder: $rel was renamed to ${now.name}, although Android says it was not: ${e.message}")
            docUri(root, inFolder(parentOf(rel), now.name))
        }
    }

    private fun moveOnPhone(root: Root, document: Uri, from: Uri, to: Uri): Uri? {
        val rel = relOf(root, document)
        val before = query(root, rel)
        return try {
            DocumentsContract.moveDocument(resolver, document, from, to)
        } catch (e: Exception) {
            val moved = inFolder(relOf(root, to), nameOf(rel))
            if (before == null || query(root, rel) != null || query(root, moved)?.let { sameDocument(it, before) } != true) throw e
            Log.w(TAG, "phone folder: $rel was moved to $moved, although Android says it was not: ${e.message}")
            docUri(root, moved)
        }
    }

    private fun deleteOnPhone(root: Root, document: Uri): Boolean = try {
        DocumentsContract.deleteDocument(resolver, document)
    } catch (e: Exception) {
        if (query(root, relOf(root, document)) != null) throw e
        true
    }

    /**
     * Removes document [rel] from the phone: a folder only while it is empty, and nothing that [refused] has an error for.
     * A provider deletes what is at a name, with all that is in it, so it first gets a name that no other app knows: what
     * is there then is what was looked at when it is deleted. Else it gets its name back.
     */
    private fun takeOff(root: Root, rel: String, refused: (Entry) -> Int): Int {
        val parent = parentOf(rel)
        val stagedRel = inFolder(parent, stagingName())
        val entry = journal(root, "REMOVING", nameOf(stagedRel), parent, parent, nameOf(rel), nameOf(rel))
        var errno = OsConstants.EIO
        try {
            val aside = renameOnPhone(root, docUri(root, rel), nameOf(stagedRel))
            if (aside != null) {
                val e = query(root, stagedRel)
                errno = if (e == null) OsConstants.EIO else refused(e)
                if (errno == 0 && e!!.directory && children(root, stagedRel).isNotEmpty()) errno = OsConstants.ENOTEMPTY
                if (errno == 0) {
                    if (deleteOnPhone(root, aside)) {
                        settleLine(entry)
                        return 0
                    }
                    errno = OsConstants.EIO
                }
            }
        } finally {
            if (errno != 0) {
                recover("put back $rel") { query(root, stagedRel) == null || putBack(root, stagedRel, rel) }
                settle(entry)
            }
        }
        return errno
    }

    /** Gives what was set aside as [staged] its name [rel] back; the user is told when that was taken meanwhile. */
    private fun putBack(root: Root, staged: String, rel: String): Boolean {
        val back = renameOnPhone(root, docUri(root, staged), nameOf(rel)) ?: return false
        val now = DocumentsContract.getDocumentId(back).removePrefix(root.folder.docId).trimStart('/')
        if (now != rel) notice(root, rel, now)
        return true
    }

    /** Removes the destination of a rename to [name] that was set aside as [staged], unless it is a folder with something in it. */
    private fun dropReplaced(root: Root, parent: String, staged: String, name: String): Boolean {
        val rel = inFolder(parent, staged)
        val e = query(root, rel) ?: return true
        if (!e.directory || children(root, rel).isEmpty()) return deleteOnPhone(root, docUri(root, rel))
        keepReplaced(root, parent, staged, name)
        return true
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
            renameOnPhone(root, docUri(root, to), asideName) ?: run { settle(entry); return OsConstants.EIO }
        val asideRel = inFolder(parentOf(to), asideName)
        val putBack = { if (aside != null) recover("put back $to") { query(root, asideRel) == null || putBack(root, asideRel, to) } }
        if (aside != null) {
            // looked at again now that no other app can put anything in its place or in it
            val errno = try {
                val e = query(root, asideRel)
                if (e == null) OsConstants.EIO
                else if (e.directory != moving.directory) if (e.directory) OsConstants.EISDIR else OsConstants.ENOTDIR
                else if (e.directory && children(root, asideRel).isNotEmpty()) OsConstants.ENOTEMPTY
                else 0
            } catch (e: Exception) {
                putBack()
                settle(entry)
                throw e
            }
            if (errno != 0) {
                putBack()
                settle(entry)
                return errno
            }
        }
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
        if (aside != null) recover("remove the replaced $to") { dropReplaced(root, parentOf(to), asideName, nameOf(to)) }
        settle(entry)
        // the files that are written in a folder go with it
        for (key in written.keys.filter { it == root.key + "/" + from || it.startsWith(root.key + "/" + from + "/") }) {
            val w = written.remove(key)!!
            val rel = to + w.rel.removePrefix(from)
            val now = Written(root, rel).also { it.file = w.file; it.shadow = w.shadow; it.size = w.size; it.modified = w.modified }
            written.put(root.key + "/" + rel, now)?.close()
        }
        val shadowTo = shadowOf(root, to)
        val shadowFrom = shadowOf(root, from)
        val moved = changing(shadowTo.parentFile!!) {
            changing(shadowFrom.parentFile!!) {
                val clear = wipe(shadowTo)
                ours(shadowTo)
                shadowTo.parentFile?.mkdirs()
                (clear && NativeFiles.renameNew(shadowFrom, shadowTo) == 0).also { if (it) keptMoved(shadowFrom, shadowTo); wipe(shadowFrom) }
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
        if (parentOf(from) == parentOf(to)) return renameOnPhone(root, source, nameOf(to))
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
        val staged = if (!staging) source else renameOnPhone(root, source, stagedName) ?: return null
        val unstage = { if (staging) recover("rename back $from") { renameOnPhone(root, staged, nameOf(from)) != null } }
        val moved = undoing(unstage) { moveOnPhone(root, staged, fromParent, toParent) } ?: return null
        if (!staging) return moved
        return undoing({
            recover("move back $from") {
                val back = moveOnPhone(root, moved, toParent, fromParent) ?: return@recover false
                recover("rename back $from") { renameOnPhone(root, back, nameOf(from)) != null }
                true
            }
        }) { renameOnPhone(root, moved, nameOf(to)) }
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
     * left in the shadow tree (RESCUING) is removed, as the file is still there and copied again; one set aside to
     * be removed (REMOVING) is put back.
     */
    private val journalFile = File(shadowBase.parentFile, "phonefolders.journal")

    /** Whether [a] and [b] are one document by what renames and moves keep: its kind, size and time. */
    private fun sameDocument(a: Entry, b: Entry) = a.directory == b.directory && a.size == b.size && a.modified == b.modified

    private fun journal(root: Root, kind: String, staged: String, fromParent: String, toParent: String, fromName: String, toName: String): String {
        val line = listOf(root.key, kind, staged, fromParent, toParent, fromName, toName).joinToString("\t")
        note(line)
        return line
    }

    /** Adds [line] to the journal, on storage before what it tells of is begun. */
    private fun note(line: String) = synchronized(journalLock) {
        java.io.FileOutputStream(journalFile, true).use {
            it.write("\n$line\n".toByteArray())
            it.fd.sync()
        }
    }

    /**
     * Records that the document of the REPLACED [entry] took its name. Nothing on the phone tells that later: another
     * app may have put a file like it there. Without it what was set aside is kept.
     */
    private fun placed(entry: String?) {
        val f = entry?.split('\t') ?: return
        runCatching { note((listOf(f[0], "PLACED") + f.drop(2)).joinToString("\t")) }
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
        val lines = synchronized(journalLock) { if (journalFile.exists()) journalFile.readLines() else emptyList() }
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
                staged in placed -> dropReplaced(root, toParent, staged, toName)
                !has(toParent, toName) -> renameOnPhone(root, docUri(root, rel(toParent, staged)), toName)
                else -> keepReplaced(root, toParent, staged, toName)
            }
            // it was not deleted yet
            kind == "REMOVING" && has(toParent, staged) -> putBack(root, rel(toParent, staged), rel(toParent, toName))
            kind == "RESCUING" && has(toParent, staged) -> deleteOnPhone(root, docUri(root, rel(toParent, staged)))
            kind == "MOVING" && has(toParent, staged) ->
                if (!has(toParent, toName)) renameOnPhone(root, docUri(root, rel(toParent, staged)), toName)
                else moveOnPhone(root, docUri(root, rel(toParent, staged)), docUri(root, toParent), docUri(root, fromParent))
                    ?.let { renameOnPhone(root, it, fromName) }
            kind == "MOVING" && has(fromParent, staged) ->
                renameOnPhone(root, docUri(root, rel(fromParent, staged)), fromName)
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
        val kept = renameOnPhone(root, docUri(root, rel), free)
        Log.w(TAG, "phone folder: a rename to $name was cut short; the file it would have replaced is kept as $free")
        if (kept != null) notice(root, if (parent.isEmpty()) name else "$parent/$name", if (parent.isEmpty()) free else "$parent/$free")
    }

    /** Takes [line] out of the journal, and what was noted of the same staging name with it. */
    private fun settleLine(line: String) = synchronized(journalLock) {
        val lines = journalFile.readLines()
        val staged = line.split('\t').getOrNull(2)
        writeWhole(journalFile, lines.filter { it.isNotEmpty() && it != line && (staged == null || it.split('\t').getOrNull(2) != staged) }.joinToString("") { it + "\n" })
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
        private const val SOCKET_PREFIX = "dd-phonefolders-"

        fun isSocketName(name: String) = name.startsWith(SOCKET_PREFIX) && runCatching { UUID.fromString(name.removePrefix(SOCKET_PREFIX)) }.isSuccess

        private const val MAX_REQUEST = 3 * 4096 + 64
        private const val RELIST_MS = 1500L
        private const val TEARDOWN_MS = 60_000L
        private const val FOLLOW_TICKS = 25
        private const val DIR_MODE = 0b1_101_000_000
        private const val OPEN_DIR_MODE = 0b111_000_000
        private const val RESCUE_TICK_MS = 500L
        private const val OPENING_MS = 50L
        private const val OPEN_TRIES = 5
        private const val OWNER_RW = 0b110_000_000
        // not to be opened by its owner, and no placeholder's, which is 0
        private const val RESCUED_MODE = 0b000_000_001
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

        private val lock = ReentrantReadWriteLock(true)

        // a rescue writes to the journal while it copies, without [lock]; nothing else is locked under it
        private val journalLock = Any()

        private fun retiredDir(context: Context) = File(context.filesDir, "phonefolders.retired")

        /** Seconds and nanoseconds of the modification and change times of [file]. */
        private fun timesOf(file: ParcelFileDescriptor) = (NativeFiles.times(file.fd) ?: throw ErrnoException("fstat", OsConstants.EIO)).toList()

        /** Has [file] hold [text]: as it was or as it is then, whenever the app is stopped. */
        private fun writeWhole(file: File, text: String) {
            val part = File(file.path + ".part")
            java.io.FileOutputStream(part).use {
                it.write(text.toByteArray())
                it.fd.sync()
            }
            Os.rename(part.path, file.path)
        }

        /**
         * Ends what [retire] kept, once the session's programs have ended: a file one of them still wrote to goes to the
         * recovery folder, and the others go. One that is still open to be written stays for the next time.
         */
        private fun settleRetired(context: Context) {
            for (dir in retiredDir(context).listFiles() ?: return) {
                val file = File(dir, "file")
                val info = runCatching { File(dir, "info").readText().split('\t', limit = 5) }.getOrNull()
                if (info?.size != 5 || !file.exists()) {
                    // stopped before the file was in it
                    if (!file.exists()) dir.deleteRecursively()
                    continue
                }
                runCatching {
                    Os.chmod(file.path, OWNER_RW)
                    ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                        Lease(fd).use { lease ->
                            if (!lease.taken) return@runCatching
                            val state = listOf(Os.fstat(fd.fileDescriptor).st_size) + timesOf(fd).take(2)
                            if (state.map { it.toString() } == info.take(3) || moveToRecovery(context, dir, info[3], file, info[4])) dir.deleteRecursively()
                        }
                    }
                }.onFailure { Log.w(TAG, "phone folder: could not look at what was written late to ${info[4]}", it) }
            }
        }

        /**
         * Takes [file] out of the shadow tree [tree]. Each file first gets a name no program knows, and is then looked at:
         * a placeholder goes, and what a program made is moved to the recovery folder. False when something is left:
         * what [skipped] has, what could not be moved, or what a program put there meanwhile.
         */
        private fun takeOut(context: Context, tree: File, folderName: String, file: File, skipped: (File) -> Boolean): Boolean {
            val st = runCatching { Os.lstat(file.path) }.getOrNull() ?: return true
            if (skipped(file)) return false
            if (OsConstants.S_ISDIR(st.st_mode)) {
                runCatching { Os.chmod(file.path, OPEN_DIR_MODE) }
                val clear = (file.listFiles() ?: emptyArray()).map { takeOut(context, tree, folderName, it, skipped) }.all { it }
                if (clear && runCatching { Os.remove(file.path) }.isSuccess) return true
                runCatching { Os.chmod(file.path, DIR_MODE) }
                return false
            }
            val taken = File(file.parentFile, ".dd-part-" + UUID.randomUUID())
            if (!file.renameTo(taken)) return false
            if (placeholderStat(Os.lstat(taken.path))) return taken.delete()
            if (moveToRecovery(context, tree, folderName, taken, file.path.removePrefix(tree.path + "/"))) return true
            NativeFiles.renameNew(taken, file)
            return false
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
        private fun moveToRecovery(context: Context, tree: File, folderName: String, file: File, rel: String = file.path.removePrefix(tree.path + "/")): Boolean {
            val st = runCatching { Os.lstat(file.path) }.getOrNull() ?: return true
            if (OsConstants.S_ISREG(st.st_mode) && st.st_mode and 0xfff == RESCUED_MODE) runCatching { Os.chmod(file.path, OWNER_RW) }
            val rootfs = com.droiddeck.launcher.runtime.LinuxRuntime.rootDir(context)
            val folder = File(rootfs, "root/Phone folder recovery/$folderName")
            var target = File(folder, rel)
            var n = 2
            if (file.isDirectory) file.walkTopDown().filter { it.isDirectory }.forEach { runCatching { Os.chmod(it.path, OPEN_DIR_MODE) } }
            var error: Int
            while (true) {
                target.parentFile?.mkdirs()
                error = NativeFiles.renameNew(file, target)
                if (error != OsConstants.EEXIST) break
                target = File(folder, "$rel (${n++})")
            }
            val moved = error == 0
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
        fun start(
            context: Context, folders: List<PhoneFolders.Folder>, socketName: String? = null, current: () -> Boolean,
        ): Pair<PhoneFolderBridge, List<Mount>>? = synchronized(this) {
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
            runCatching { lock.write { settleRetired(context) } }.onFailure { Log.w(TAG, "phone folders: could not look for what was written late", it) }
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
                if (!lock.write { takeOut(context, old, oldNames[old.name] ?: old.name, old) { false } }) Log.w(TAG, "phone folders: ${old.name} still holds what a program left; kept")
            }
            runCatching { writeWhole(namesFile, roots.values.joinToString("") { "${it.key}\t${it.folder.name}\n" }) }
            return runCatching { PhoneFolderBridge(context, base, roots, socketName ?: (SOCKET_PREFIX + UUID.randomUUID())).also { it.start() } }
                .onFailure { Log.w(TAG, "phone folders: could not start", it) }
                .getOrNull()?.also { running = it }?.let { it to mounts }
        }
    }
}
