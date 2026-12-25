package com.droiddeck.launcher.files

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.ParcelFileDescriptor
import com.droiddeck.launcher.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** A folder that is kept open. [at] leads to it whatever happens to its name. */
internal class HeldFolder(val at: File, private val release: () -> Unit = {}) : java.io.Closeable {
    override fun close() = release()
}

/** One folder, offered to browsers on the same network behind a PIN for as long as it is switched on. */
internal object LanShare {
    data class Session(val root: File, val address: String, val pin: String, val id: Long = 0)

    private const val PORT = 8642
    private const val IDLE_MS = 30 * 60_000L
    private val state = MutableStateFlow<Session?>(null)
    val session: StateFlow<Session?> = state.asStateFlow()
    private var server: ShareServer? = null
    private var count = 0L
    private var unwatch: (() -> Unit)? = null

    @Synchronized
    fun start(context: Context, root: File): Boolean {
        stop()
        val address = localAddress() ?: return false
        val pin = "%06d".format(Locale.ROOT, SecureRandom().nextInt(1_000_000))
        val app = context.applicationContext
        val held = try { hold(root) } catch (_: IOException) { return false }
        val made = try {
            ShareServer(held.at.canonicalFile, address, PORT, pin, { app.resources.openRawResource(R.raw.share_page).use { it.readBytes() } }, labels(app), IDLE_MS, { FileTasks.touched() }, ::ended, at = held.at, release = held::close, hold = ::hold)
        } catch (_: IOException) {
            held.close()
            return false
        }
        server = made
        state.value = Session(root, "http://" + address.hostAddress + ":" + made.port, pin, ++count)
        // Without the service, Android would end the sharing at any moment and nothing would show that it is on.
        if (FileTaskService.hold(app)) {
            watch(app, root)
            return true
        }
        stop()
        return false
    }

    /** Android ends an app that still has a file open on a card that is being taken out. */
    private fun watch(app: Context, root: File) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val volume = intent.data?.path ?: return
                if (root.path == volume || root.path.startsWith("$volume/")) stop()
            }
        }
        val filter = IntentFilter(Intent.ACTION_MEDIA_EJECT).apply {
            addAction(Intent.ACTION_MEDIA_UNMOUNTED)
            addAction(Intent.ACTION_MEDIA_BAD_REMOVAL)
            addDataScheme("file")
        }
        if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED) else app.registerReceiver(receiver, filter)
        unwatch = { runCatching { app.unregisterReceiver(receiver) } }
    }

    private fun hold(dir: File): HeldFolder {
        val open = ParcelFileDescriptor.open(dir, ParcelFileDescriptor.MODE_READ_ONLY)
        return HeldFolder(File("/proc/self/fd/" + open.fd)) { runCatching { open.close() } }
    }

    /** For a button that may be pressed late: only the sharing it was made for. */
    @Synchronized
    fun stop(id: Long) { if (state.value?.id == id) stop() }

    @Synchronized
    fun stop() {
        unwatch?.invoke()
        unwatch = null
        server?.close()
        server = null
        state.value = null
    }

    @Synchronized
    private fun ended(closed: ShareServer) {
        if (server === closed) stop()
    }

    /** Only a home network's address will do: a phone network or a VPN would show the folder to strangers. */
    private fun localAddress(): InetAddress? = runCatching {
        NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback && !it.isPointToPoint && !it.name.startsWith("rmnet") }
            .sortedBy { if (it.name.startsWith("wlan") || it.name.startsWith("eth")) 0 else 1 }
            .flatMap { it.inetAddresses.toList() }.firstOrNull { it is Inet4Address && it.isSiteLocalAddress }
    }.getOrNull()

    private fun labels(context: Context): JSONObject = JSONObject()
        .put("pin", context.getString(R.string.fx_share_pin)).put("open", context.getString(R.string.fm_edit_open)).put("upload", context.getString(R.string.fx_share_upload))
        .put("folder", context.getString(R.string.fm_new_folder)).put("empty", context.getString(R.string.fm_empty_directory)).put("zip", context.getString(R.string.common_download))
        .put("failed", context.getString(R.string.fx_share_failed))
        .put("wrong", context.getString(R.string.fx_share_wrong))
        .put("faults", JSONObject().apply { for (fault in listOf(FileFault.EXISTS, FileFault.BAD_NAME, FileFault.NO_ACCESS)) put(fault.name, context.getString(fault.text)) })
}

/** Plain HTTP/1.1, one request per connection. Everything is opened through [at], which leads to the folder itself and not to whatever has the name [root] by then. */
internal class ShareServer(
    private val root: File, address: InetAddress, wantedPort: Int, private val pin: String, private val page: () -> ByteArray, private val labels: JSONObject,
    private val idleMs: Long, private val onChange: () -> Unit, private val onClosed: (ShareServer) -> Unit, private val setupMs: Long = 15_000,
    private val at: File = root, private val release: () -> Unit = {}, private val hold: (File) -> HeldFolder = { HeldFolder(it) },
    private val free: (File) -> Long = { it.usableSpace },
) {
    /** Until [trusted], everything a visitor sends has to arrive within one deadline, or a few slow ones could hold every place. */
    private class Incoming(private val client: Socket, setupMs: Long) : java.io.FilterInputStream(client.getInputStream()) {
        private val end = System.nanoTime() + setupMs * 1_000_000
        private var trusted = false

        fun trust() {
            trusted = true
            client.soTimeout = READ_MS
        }

        private fun hurry() {
            if (trusted) return
            val left = (end - System.nanoTime()) / 1_000_000
            if (left <= 0) throw java.net.SocketTimeoutException()
            client.soTimeout = left.coerceAtMost(READ_MS.toLong()).toInt()
        }

        override fun read(): Int { hurry(); return super.read() }
        override fun read(b: ByteArray, off: Int, len: Int): Int { hurry(); return super.read(b, off, len) }
    }

    private class Refused(val code: Int) : IOException(code.toString())
    private class Request(val method: String, val path: String, val query: Map<String, String>, val headers: Map<String, String>, val body: InputStream, val trust: () -> Unit) {
        val length: Long get() = headers["content-length"]?.toLongOrNull()?.takeIf { it >= 0 } ?: throw Refused(411)
    }

    private val socket = ServerSocket().apply {
        reuseAddress = true
        try { bind(InetSocketAddress(address, wantedPort)) } catch (e: IOException) { if (wantedPort == 0) throw e else bind(InetSocketAddress(address, 0)) }
        soTimeout = 15_000
    }
    val port: Int = socket.localPort
    private val host = address.hostAddress + ":" + port
    private val token = ByteArray(24).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
    private val approved = FileMark.of(root)
    private val attempts = Any()
    private var wrong = 0
    private val room = Semaphore(MAX_CLIENTS)
    private val busy = AtomicInteger()
    private val pool = Executors.newCachedThreadPool { Thread(it, "file-share").apply { isDaemon = true } }
    private val clients = ConcurrentHashMap.newKeySet<Socket>()
    private val commit = Any()
    /** What uploads under way have yet to write. */
    private val promised = java.util.concurrent.atomic.AtomicLong()
    private var stopped = false
    @Volatile private var lastUse = System.nanoTime()

    init { pool.execute(::accept) }

    /** Once this returns, nothing more is read from the folder's visitors or added to it. */
    fun close() {
        synchronized(commit) { stopped = true }
        runCatching { socket.close() }
        clients.forEach { runCatching { it.close() } }
        pool.shutdownNow()
        // Another folder could get the same number while a visitor is still being answered.
        Thread({ while (!pool.awaitTermination(1, TimeUnit.MINUTES)) Unit; release() }, "file-share-end").apply { isDaemon = true }.start()
    }

    private fun accept() {
        while (!socket.isClosed) {
            val client = try {
                socket.accept()
            } catch (_: java.net.SocketTimeoutException) {
                if (busy.get() == 0 && (System.nanoTime() - lastUse) / 1_000_000 > idleMs) break else continue
            } catch (_: IOException) {
                break
            }
            if (!room.tryAcquire()) { runCatching { client.close() }; continue }
            clients += client
            if (socket.isClosed) runCatching { client.close() }
            try {
                pool.execute { try { client.use(::serve) } finally { clients -= client; room.release() } }
            } catch (_: java.util.concurrent.RejectedExecutionException) {
                runCatching { client.close() }
            }
        }
        onClosed(this)
    }

    private fun serve(client: Socket) {
        val incoming = Incoming(client, setupMs)
        val out = BufferedOutputStream(client.getOutputStream(), 64 * 1024)
        busy.incrementAndGet()
        try {
            val request = read(BufferedInputStream(incoming, 64 * 1024), incoming::trust) ?: return
            try {
                answer(request, out)
            } catch (e: Refused) {
                reply(out, e.code, "text/plain", ByteArray(0))
            } catch (_: RuntimeException) {
                reply(out, 400, "text/plain", ByteArray(0))
            }
            out.flush()
        } catch (_: IOException) {
            // The browser went away.
        } finally {
            busy.decrementAndGet()
            lastUse = System.nanoTime()
        }
    }

    private fun read(input: InputStream, trust: () -> Unit): Request? {
        var left = 32 * 1024
        fun line(): String? {
            val bytes = java.io.ByteArrayOutputStream()
            while (true) {
                val b = input.read()
                if (b < 0) return if (bytes.size() == 0) null else bytes.toString("UTF-8")
                if (left-- <= 0) throw IOException("headers too long")
                if (b == '\n'.code) return bytes.toString("UTF-8").trimEnd('\r')
                bytes.write(b)
            }
        }
        val first = line()?.split(' ') ?: return null
        if (first.size != 3) return null
        val headers = HashMap<String, String>()
        while (true) {
            val next = line() ?: return null
            if (next.isEmpty()) break
            headers[next.substringBefore(':').trim().lowercase()] = next.substringAfter(':', "").trim()
        }
        val query = first[1].substringAfter('?', "").split('&').filter { '=' in it }.associate { decode(it.substringBefore('=')) to decode(it.substringAfter('=')) }
        return Request(first[0], first[1].substringBefore('?'), query, headers, input, trust)
    }

    private fun decode(text: String): String = try { URLDecoder.decode(text, "UTF-8") } catch (_: IllegalArgumentException) { throw IOException("bad address") }

    private fun answer(request: Request, out: OutputStream) {
        // A page elsewhere that points its own name at this address would otherwise be let in as this one.
        if (request.headers["host"] != host) throw Refused(403)
        when (request.method + " " + request.path) {
            "GET /" -> return reply(out, 200, "text/html; charset=utf-8", page(), "Content-Security-Policy: default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; connect-src 'self'")
            "GET /labels" -> return json(out, labels)
            "POST /login" -> return login(request, out)
        }
        val cookie = request.headers["cookie"].orEmpty().split(';').map { it.trim() }.firstOrNull { it.startsWith("files=") }?.substringAfter('=')
        if (cookie == null || !same(cookie, token)) throw Refused(401)
        request.trust()
        if (request.method != "GET" && request.headers["x-files"] != "1") throw Refused(403)
        val target = resolve(request.query["path"].orEmpty())
        when (request.method + " " + request.path) {
            "GET /list" -> list(target, out)
            "GET /file" -> send(target, request.headers["range"], out)
            "GET /zip" -> zip(target, out)
            "PUT /file" -> receive(target, request, out)
            "POST /folder" -> {
                val fault = FileNames.problem(target.name, target.parentFile?.let(::named)) ?: when {
                    committing { target.parentFile?.let { dir -> held(dir).use { File(it.at, target.name).mkdir() } } == true } -> null
                    FileNames.exists(target) -> FileFault.EXISTS
                    else -> FileFault.NO_ACCESS
                }
                if (fault != null) return reply(out, 409, "text/plain", fault.name.toByteArray())
                onChange()
                json(out, JSONObject().put("ok", true))
            }
            else -> throw Refused(404)
        }
    }

    private fun login(request: Request, out: OutputStream) {
        val length = request.length
        if (length > 64) throw Refused(413)
        val typed = String(request.body.readNBytesCompat(length.toInt()), Charsets.UTF_8).trim()
        // A PIN this short is only safe while it cannot be tried many times, nor many at once.
        synchronized(attempts) {
            if (wrong >= MAX_WRONG) throw Refused(403)
            if (!same(typed, pin)) {
                if (++wrong >= MAX_WRONG) runCatching { socket.close() }
                throw Refused(401)
            }
            wrong = 0
        }
        reply(out, 200, "application/json", "{}".toByteArray(), "Set-Cookie: files=$token; HttpOnly; SameSite=Strict; Path=/")
    }

    private fun same(a: String, b: String) = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())

    /** Another folder that has taken the name was never offered. */
    private fun rootStays(): Boolean = approved?.holds(root) == true && (at == root || runCatching { at.canonicalFile == root }.getOrDefault(false))

    /** What the folder calls [file], which goes through [at]. */
    private fun named(file: File) = File(root.path + file.path.removePrefix(at.path))

    private fun checkRoot() {
        if (rootStays()) return
        runCatching { socket.close() }
        throw Refused(403)
    }

    private fun resolve(path: String): File {
        checkRoot()
        if ('\u0000' in path) throw Refused(400)
        val file = File(at, path)
        // The last step may not exist yet, so its folder is what gets checked.
        val real = runCatching { if (file.exists()) file.canonicalFile else File(file.parentFile!!.canonicalFile, file.name) }.getOrElse { throw Refused(404) }
        if (real != root && !real.path.startsWith(root.path.trimEnd(File.separatorChar) + File.separator) || real.name == "..") throw Refused(403)
        // What is in the trash says where it goes back to, which is not for a visitor to write.
        if (real.path.removePrefix(root.path).split(File.separatorChar).any { it.equals(FileTrash.FOLDER, ignoreCase = true) }) throw Refused(403)
        return if (real == root) at else File(at, real.path.removePrefix(root.path))
    }

    private fun list(dir: File, out: OutputStream) {
        // A link that leads out of the shared folder would tell the size and date of what it leads to.
        val entries = FileListing.read(dir)?.filter { it.link == null || runCatching { resolve(it.file.path.removePrefix(at.path)) }.isSuccess } ?: throw Refused(404)
        val items = JSONArray()
        FileListing.arrange(entries, ListOptions(showHidden = false)).forEach { items.put(JSONObject().put("name", it.name).put("dir", it.isDirectory).put("size", it.size).put("time", it.modified)) }
        json(out, JSONObject().put("root", root.name.ifEmpty { "/" }).put("items", items))
    }

    private fun send(file: File, range: String?, out: OutputStream) {
        if (!file.isFile) throw Refused(404)
        val length = file.length()
        val asked = range?.let { Regex("bytes=([0-9]*)-([0-9]*)").matchEntire(it) }?.destructured?.let { (a, b) ->
            if (a.isEmpty()) (length - (b.toLongOrNull() ?: 0)).coerceAtLeast(0)..length - 1 else a.toLong()..minOf(b.toLongOrNull() ?: Long.MAX_VALUE, length - 1)
        }
        if (asked != null && (asked.first >= length || asked.isEmpty())) return reply(out, 416, "text/plain", ByteArray(0), "Content-Range: bytes */$length")
        val part = asked ?: 0L until length
        val size = part.last - part.first + 1
        head(out, if (asked != null) 206 else 200, "application/octet-stream", size, listOfNotNull(
            "Content-Disposition: attachment; filename*=UTF-8''" + quote(file.name), "Accept-Ranges: bytes", if (asked != null) "Content-Range: bytes ${part.first}-${part.last}/$length" else null))
        RandomAccessFile(file, "r").use { input ->
            input.seek(part.first)
            val buffer = ByteArray(256 * 1024)
            var left = size
            while (left > 0) {
                val read = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                if (read < 0) break
                out.write(buffer, 0, read)
                left -= read
            }
        }
    }

    private fun zip(dir: File, out: OutputStream) {
        if (!dir.isDirectory) throw Refused(404)
        head(out, 200, "application/zip", -1, listOf("Content-Disposition: attachment; filename*=UTF-8''" + quote(named(dir).name.ifEmpty { "files" } + ".zip")))
        val zip = ZipOutputStream(out).apply { setLevel(1) }
        fun step(file: File, name: String) {
            // Too late to refuse, so the download breaks off.
            if (!rootStays()) throw IOException("the shared folder is gone")
            if (FileOps.isSymlink(file) || file.name.equals(FileTrash.FOLDER, ignoreCase = true)) return
            if (file.isDirectory) {
                zip.putNextEntry(ZipEntry("$name/"))
                zip.closeEntry()
                file.listFiles().orEmpty().forEach { step(it, name + "/" + it.name) }
            } else if (file.isFile && file.canRead()) {
                zip.putNextEntry(ZipEntry(name).apply { time = file.lastModified() })
                file.inputStream().use { it.copyTo(zip, 256 * 1024) }
                zip.closeEntry()
            }
        }
        dir.listFiles().orEmpty().forEach { step(it, it.name) }
        zip.finish()
    }

    private fun receive(target: File, request: Request, out: OutputStream) {
        val parent = target.parentFile ?: throw Refused(400)
        val length = request.length
        if (target == at || FileNames.problem(target.name, named(parent)) != null) throw Refused(400)
        // Files from before 1970 have a negative date, which a file here cannot be given.
        val modified = request.query["time"]?.toLongOrNull()?.takeIf { it >= 0 }
        // The folder can get another name meanwhile, and what is left of the upload still has to go.
        val folder = held(parent)
        folder.use {
            var left = length
            synchronized(promised) {
                if (length > free(parent) - FileGate.SPARE - promised.get()) throw Refused(507)
                promised.addAndGet(length)
            }
            var part: File? = null
            try {
                val made = File.createTempFile(".droiddeck-", ".part", folder.at).also { part = it }
                made.outputStream().use { file ->
                    val buffer = ByteArray(256 * 1024)
                    var unchecked = 0L
                    while (left > 0) {
                        val read = request.body.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                        if (read < 0) throw IOException("cut off")
                        file.write(buffer, 0, read)
                        left -= read
                        promised.addAndGet(-read.toLong())
                        unchecked += read
                        if (unchecked >= FileGate.CHECKED) {
                            if (free(folder.at) < FileGate.SPARE) throw IOException("the storage is filling up")
                            unchecked = 0
                        }
                    }
                    file.fd.sync()
                }
                modified?.let { made.setLastModified(it) }
                val placed = committing { place(made, File(folder.at, target.name)) }
                onChange()
                json(out, JSONObject().put("name", placed.name))
            } finally {
                promised.addAndGet(-left)
                part?.delete()
            }
        }
    }

    /** Whatever takes the folder's name from here on is not what gets written to. */
    private fun held(dir: File): HeldFolder = try { hold(dir) } catch (_: IOException) { throw Refused(404) }

    private inline fun <T> committing(block: () -> T): T = synchronized(commit) {
        if (stopped) throw IOException("sharing has stopped")
        checkRoot()
        block()
    }

    /** Creating the name first fails when another app has just taken it. This app's own files wait their turn. */
    private fun place(part: File, wanted: File): File {
        while (true) FileNames.naming {
            val free = FileNames.free(wanted)
            if (free.createNewFile()) {
                try {
                    Files.move(part.toPath(), free.toPath(), StandardCopyOption.ATOMIC_MOVE)
                } catch (e: IOException) {
                    free.delete()
                    throw e
                }
                return free
            }
        }
    }

    private fun json(out: OutputStream, body: JSONObject) = reply(out, 200, "application/json", body.toString().toByteArray())

    private fun reply(out: OutputStream, code: Int, type: String, body: ByteArray, vararg more: String) {
        head(out, code, type, body.size.toLong(), more.toList())
        out.write(body)
    }

    private fun head(out: OutputStream, code: Int, type: String, length: Long, more: List<String>) {
        val lines = listOf("HTTP/1.1 $code " + (if (code < 300) "OK" else "Refused"), "Content-Type: $type", "Connection: close", "X-Content-Type-Options: nosniff", "Referrer-Policy: no-referrer", "Cache-Control: no-store") +
            listOfNotNull(if (length >= 0) "Content-Length: $length" else null) + more
        out.write((lines.joinToString("\r\n") + "\r\n\r\n").toByteArray())
    }

    private fun quote(name: String) = URLEncoder.encode(name, "UTF-8").replace("+", "%20")

    private fun InputStream.readNBytesCompat(count: Int): ByteArray {
        val bytes = ByteArray(count)
        var at = 0
        while (at < count) {
            val read = read(bytes, at, count - at)
            if (read < 0) throw IOException("cut off")
            at += read
        }
        return bytes
    }

    private companion object {
        const val MAX_CLIENTS = 12
        private const val READ_MS = 30_000
        const val MAX_WRONG = 8
    }
}
