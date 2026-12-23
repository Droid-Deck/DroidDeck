package com.droiddeck.launcher.runtime

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Process
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.UnknownHostException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileLock
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Answers glibc's local host lookup requests using Android's resolver, without a listener on
 * port 53 (unavailable to an ordinary Android app). Android chooses the network, VPN and
 * Private DNS policy. We keep no query log or cache of our own.
 */
internal object GuestNameService {
    private const val TAG = "GuestNameService"
    internal const val DIR = "run/nscd"
    private const val TIMEOUT_MS = 1500
    private const val RACY_MTIME_MS = 50L
    private val servers = mutableMapOf<String, Listener>()
    private val hostsLock = Any()
    private var cachedHosts: CachedHosts? = null

    private data class CachedHosts(
        val path: String,
        val lastModified: FileTime,
        val size: Long,
        val fileKey: Any?,
        val entries: Map<String, List<ByteArray>>,
    )
    private val workers = ThreadPoolExecutor(4, 4, 30, TimeUnit.SECONDS, ArrayBlockingQueue(16),
        { task -> Thread(task, "guest-name-lookup").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy()).apply { allowCoreThreadTimeOut(true) }

    private data class SocketIdentity(val device: Long, val inode: Long)

    private fun identity(file: File): SocketIdentity? = runCatching {
        val stat = Os.lstat(file.absolutePath)
        if (OsConstants.S_ISSOCK(stat.st_mode)) SocketIdentity(stat.st_dev, stat.st_ino) else null
    }.getOrNull()

    private class Listener(
        val identity: SocketIdentity,
        val bound: LocalSocket,
        val server: LocalServerSocket,
        val owner: RandomAccessFile,
        val lock: FileLock,
    ) {
        @Volatile var closed = false
            private set

        // Caller holds the service monitor. Shutdown wakes the accepting thread even when an older
        // Android wraps a descriptor whose owner is this LocalSocket, not the LocalServerSocket.
        fun close() {
            if (closed) return
            closed = true
            runCatching { Os.shutdown(bound.fileDescriptor, OsConstants.SHUT_RDWR) }
            runCatching { server.close() }
            runCatching { bound.close() }
            runCatching { lock.release() }
            runCatching { owner.close() }
        }
    }

    @Synchronized
    fun ensureStarted(root: File) {
        val dir = root.resolve(DIR)
        val socketPath = dir.resolve("socket")
        val path = socketPath.absolutePath
        val existing = servers[path]
        if (existing != null) {
            if (!existing.closed && identity(socketPath) == existing.identity) return
            // Runtime repair can replace the entire root while the app is still running.
            servers.remove(path)
            existing.close()
        }
        var owner: RandomAccessFile? = null
        var bound: LocalSocket? = null
        var lock: FileLock? = null
        try {
            // Linux AF_UNIX allows at most 107 path bytes before its terminating NUL.
            if (path.toByteArray().size > 107) throw IOException("Guest resolver path is too long")
            if (!dir.mkdirs() && !dir.isDirectory) throw IOException("Guest resolver directory is unavailable")
            owner = RandomAccessFile(dir.resolve(".droiddeck-name-service"), "rw")
            lock = owner.channel.tryLock() ?: return // Another process in this app already serves it.
            if (socketPath.exists() && !socketPath.delete()) throw IOException("Could not clear the old guest resolver socket")
            val socket = LocalSocket(LocalSocket.SOCKET_STREAM)
            bound = socket
            socket.bind(LocalSocketAddress(path, LocalSocketAddress.Namespace.FILESYSTEM))
            val socketIdentity = identity(socketPath) ?: throw IOException("Guest resolver socket disappeared")
            val listener = Listener(socketIdentity, socket, LocalServerSocket(socket.fileDescriptor), owner, lock)
            servers[path] = listener
            Thread({ accept(root, path, listener) }, "guest-name-service").apply { isDaemon = true; start() }
            owner = null
            bound = null
            lock = null
        } catch (e: Exception) {
            Log.w(TAG, "Android name service is unavailable for the Linux guest", e)
        } finally {
            runCatching { bound?.close() }
            runCatching { lock?.release() }
            runCatching { owner?.close() }
        }
    }

    private fun accept(root: File, path: String, listener: Listener) {
        var retryMs = 50L
        try {
            while (!listener.closed) {
                val client = try {
                    listener.server.accept()
                } catch (e: IOException) {
                    if (listener.closed || listener.bound.fileDescriptor?.valid() != true) break
                    if (retryMs == 50L) Log.w(TAG, "Linux guest name service will retry accepting", e)
                    Thread.sleep(retryMs)
                    retryMs = (retryMs * 2).coerceAtMost(1000)
                    continue
                }
                retryMs = 50L
                try {
                    workers.execute { client.use { serve(root, it) } }
                } catch (_: java.util.concurrent.RejectedExecutionException) {
                    runCatching { client.close() }
                }
            }
        } finally {
            synchronized(this) {
                // If a repaired root has already started another listener, leave that one alone.
                if (servers[path] === listener) servers.remove(path)
                listener.close()
            }
        }
    }

    private fun serve(root: File, socket: LocalSocket) {
        try {
            if (socket.peerCredentials.uid != Process.myUid()) return
            socket.soTimeout = TIMEOUT_MS
            val response = GuestNameProtocol.respond(DataInputStream(socket.inputStream)) { name, addressSize ->
                localAddresses(root.resolve("etc/hosts"), name, addressSize) ?: try {
                    InetAddress.getAllByName(name).map { it.address }
                } catch (error: UnknownHostException) {
                    if (isDefinitiveAndroidMiss(error)) emptyList() else null
                }
            } ?: return
            socket.outputStream.write(response)
        } catch (_: IOException) {
            // Clients may close early. Do not log names or addresses.
        }
    }

    // GaiException is a hidden Android API. The public exception's cause carries the
    // stable POSIX error name on AOSP. Its negative cache drops that cause and keeps the
    // Bionic message. Treat unknown failures as retryable rather than caching a false miss.
    internal fun isDefinitiveAndroidMiss(error: UnknownHostException): Boolean {
        val cause = error.cause
        if (cause != null) {
            val code = cause.message?.substringAfter(" failed: ", "")?.substringBefore(' ')
            return code == "EAI_NONAME" || code == "EAI_NODATA"
        }
        val detail = error.message?.substringAfterLast("\": ")
        return detail == "No address associated with hostname" || detail == "Name or service not known"
    }

    internal fun localAddresses(file: File, name: String, addressSize: Int): List<ByteArray>? =
        localAddresses(file, name, addressSize, System.currentTimeMillis(), ::parseHostsAddress)

    internal fun localAddresses(
        file: File,
        name: String,
        addressSize: Int,
        nowMs: Long,
        parseAddress: (String) -> ByteArray?,
        onRead: (() -> Unit)? = null,
    ): List<ByteArray>? {
        val entries = loadHosts(file, nowMs, parseAddress, onRead) ?: return null
        val addresses = entries[name.trimEnd('.').lowercase(Locale.ROOT)] ?: return null
        return GuestNameProtocol.addressesForReply(addresses.asSequence(), addressSize)
    }

    internal fun clearHostsCache() {
        synchronized(hostsLock) { cachedHosts = null }
    }

    private fun loadHosts(
        file: File,
        nowMs: Long,
        parseAddress: (String) -> ByteArray?,
        onRead: (() -> Unit)?,
    ): Map<String, List<ByteArray>>? {
        val attrs = statRegularFile(file)
        if (attrs == null) {
            synchronized(hostsLock) {
                if (cachedHosts?.path == file.path) cachedHosts = null
            }
            return null
        }
        val mtime = attrs.lastModifiedTime()
        val size = attrs.size()
        val key = attrs.fileKey()
        if (abs(nowMs - mtime.toMillis()) >= RACY_MTIME_MS) {
            synchronized(hostsLock) {
                cachedHosts?.let { cached ->
                    if (cached.path == file.path
                        && cached.lastModified == mtime
                        && cached.size == size
                        && cached.fileKey == key
                    ) {
                        return cached.entries
                    }
                }
            }
        }
        onRead?.invoke()
        val parsed = try {
            parseHostsFile(file, parseAddress)
        } catch (_: IOException) {
            return null
        }
        val after = statRegularFile(file)
        if (after != null
            && after.lastModifiedTime() == mtime
            && after.size() == size
            && after.fileKey() == key
        ) {
            synchronized(hostsLock) {
                cachedHosts = CachedHosts(file.path, mtime, size, key, parsed)
            }
        }
        return parsed
    }

    private fun parseHostsFile(
        file: File,
        parseAddress: (String) -> ByteArray?,
    ): Map<String, List<ByteArray>> {
        val entries = HashMap<String, MutableList<ByteArray>>()
        val lineNames = HashSet<String>()
        file.useLines { lines ->
            for (rawLine in lines) {
                val hash = rawLine.indexOf('#')
                val end = if (hash >= 0) hash else rawLine.length
                var pos = 0
                while (pos < end && rawLine[pos].isWhitespace()) pos++
                if (pos >= end) continue
                val addrStart = pos
                while (pos < end && !rawLine[pos].isWhitespace()) pos++
                val addrToken = rawLine.substring(addrStart, pos)
                var hasHost = false
                var addr: ByteArray? = null
                lineNames.clear()
                while (pos < end) {
                    while (pos < end && rawLine[pos].isWhitespace()) pos++
                    if (pos >= end) break
                    val hostStart = pos
                    while (pos < end && !rawLine[pos].isWhitespace()) pos++
                    if (!hasHost) {
                        hasHost = true
                        addr = parseAddress(addrToken) ?: break
                    }
                    val hostKey = rawLine.substring(hostStart, pos).lowercase(Locale.ROOT)
                    if (lineNames.add(hostKey)) {
                        entries.getOrPut(hostKey) { ArrayList(2) }.add(addr!!)
                    }
                }
            }
        }
        return entries
    }

    private fun parseHostsAddress(literal: String): ByteArray? =
        (Os.inet_pton(OsConstants.AF_INET, literal) ?: Os.inet_pton(OsConstants.AF_INET6, literal))?.address

    private fun statRegularFile(file: File): BasicFileAttributes? = try {
        Files.readAttributes(file.toPath(), BasicFileAttributes::class.java).takeIf { it.isRegularFile }
    } catch (_: Exception) {
        null
    }
}

/** glibc nscd protocol v2, as used by getaddrinfo/gethostbyname on all three guest ABIs. */
internal object GuestNameProtocol {
    private const val VERSION = 2
    private const val HOST4 = 4
    private const val HOST6 = 5
    private const val ADDRINFO = 14
    private const val AF_INET = 2
    private const val AF_INET6 = 10
    private const val HOST_NOT_FOUND = 1
    private const val TRY_AGAIN = 2
    private const val MAX_ADDRESSES = 32

    internal fun addressesForReply(addresses: Sequence<ByteArray>, addressSize: Int): List<ByteArray> {
        val selected = ArrayList<ByteArray>(MAX_ADDRESSES)
        var families = 0
        for (address in addresses) {
            val family = when (address.size) {
                4 -> 1
                16 -> 2
                else -> continue
            }
            if (addressSize != 0 && address.size != addressSize) continue
            if (selected.size == MAX_ADDRESSES) {
                if ((families and family) != 0) continue
                selected[MAX_ADDRESSES - 1] = address
                break
            }
            selected += address
            families = families or family
            if (selected.size == MAX_ADDRESSES && (addressSize != 0 || families == 3)) break
        }
        return selected
    }

    // A null lookup result indicates a temporary failure, not an authoritative miss.
    fun respond(input: DataInputStream, lookup: (String, Int) -> List<ByteArray>?): ByteArray? {
        val header = ByteBuffer.wrap(ByteArray(12).also(input::readFully)).order(ByteOrder.LITTLE_ENDIAN)
        val version = header.int
        val type = header.int
        val size = header.int
        if (version != VERSION || type !in listOf(HOST4, HOST6, ADDRINFO) || size !in 2..1024) return null
        val key = ByteArray(size).also(input::readFully)
        val valid = key.last() == 0.toByte() && (0 until key.lastIndex).none {
            key[it].toInt() in 0..32 || key[it].toInt() == 127
        }
        val expectedSize = when (type) {
            HOST4 -> 4
            HOST6 -> 16
            else -> 0
        }
        val resolved = if (valid) lookup(key.decodeToString(0, size - 1), expectedSize) else emptyList()
        val addresses = addressesForReply(resolved.orEmpty().asSequence(), expectedSize)
        val found = if (addresses.isEmpty()) 0 else 1
        val bytes = addresses.sumOf { it.size }
        val error = when {
            resolved == null -> TRY_AGAIN
            found == 0 -> HOST_NOT_FOUND
            else -> 0
        }
        if (type == ADDRINFO) {
            return ByteBuffer.allocate(24 + bytes + addresses.size).order(ByteOrder.LITTLE_ENDIAN).apply {
                putInt(VERSION); putInt(found); putInt(addresses.size); putInt(bytes); putInt(0); putInt(error)
                for (address in addresses) put(address)
                for (address in addresses) put((if (address.size == 4) AF_INET else AF_INET6).toByte())
            }.array()
        }
        return ByteBuffer.allocate(32 + found * key.size + bytes).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(VERSION); putInt(found); putInt(found * key.size); putInt(0)
            putInt(if (type == HOST4) AF_INET else AF_INET6); putInt(expectedSize); putInt(addresses.size); putInt(error)
            if (found == 1) put(key)
            for (address in addresses) put(address)
        }.array()
    }
}
