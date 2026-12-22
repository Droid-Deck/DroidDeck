package com.droiddeck.launcher.runtime

import android.net.DnsResolver
import android.os.Build
import android.os.CancellationSignal
import android.util.Log
import androidx.annotation.RequiresApi
import java.io.Closeable
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.UnknownHostException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

internal class GuestDnsServer private constructor(
    private val datagrams: List<DatagramSocket>,
    private val streams: List<ServerSocket>,
    private val answer: (ByteArray) -> ByteArray?,
) : Closeable {
    val port: Int = datagrams.first().localPort
    private val clients = ConcurrentHashMap.newKeySet<Socket>()
    private val workers = ThreadPoolExecutor(WORKERS, WORKERS, 30, TimeUnit.SECONDS, ArrayBlockingQueue(QUEUED),
        { task -> Thread(task, "guest-dns-query").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy()).apply { allowCoreThreadTimeOut(true) }
    private val connections = ThreadPoolExecutor(0, CONNECTIONS, 30, TimeUnit.SECONDS, SynchronousQueue(),
        { task -> Thread(task, "guest-dns-connection").apply { isDaemon = true } }, ThreadPoolExecutor.AbortPolicy())
    private val listeners = datagrams.map { socket -> listen("guest-dns-udp") { receive(socket) } } +
        streams.map { socket -> listen("guest-dns-tcp") { accept(socket) } }

    private fun listen(name: String, body: () -> Unit) = Thread({
        try {
            body()
        } catch (_: IOException) {
        } catch (_: InterruptedException) {
        }
    }, name).apply { isDaemon = true; start() }

    private fun receive(socket: DatagramSocket) {
        val buffer = ByteArray(DnsPackets.MAX_UDP)
        while (!socket.isClosed) {
            val packet = DatagramPacket(buffer, buffer.size)
            try {
                socket.receive(packet)
            } catch (e: IOException) {
                if (socket.isClosed) return
                Thread.sleep(RETRY_MS)
                continue
            }
            val query = packet.data.copyOf(packet.length)
            val sender = packet.socketAddress
            fun reply(bytes: ByteArray?) {
                if (bytes == null) return
                val fitted = DnsPackets.fitDatagram(query, bytes)
                try {
                    socket.send(DatagramPacket(fitted, fitted.size, sender))
                } catch (_: IOException) {
                }
            }
            try {
                workers.execute { reply(respond(query)) }
            } catch (_: RejectedExecutionException) {
                if (DnsPackets.isQuery(query)) reply(DnsPackets.error(query, DnsPackets.SERVER_FAILURE))
            }
        }
    }

    private fun accept(socket: ServerSocket) {
        while (!socket.isClosed) {
            val client = try {
                socket.accept()
            } catch (e: IOException) {
                if (socket.isClosed) return
                Thread.sleep(RETRY_MS)
                continue
            }
            clients += client
            try {
                connections.execute { serve(client) }
            } catch (_: RejectedExecutionException) {
                release(client)
            }
        }
    }

    private fun serve(client: Socket) {
        try {
            client.soTimeout = STREAM_IDLE_MS
            val input = DataInputStream(client.getInputStream())
            while (true) {
                val query = ByteArray(input.readUnsignedShort()).also(input::readFully)
                val reply = respond(query) ?: return
                client.getOutputStream().write(byteArrayOf((reply.size shr 8).toByte(), reply.size.toByte()) + reply)
            }
        } catch (_: IOException) {
        } finally {
            release(client)
        }
    }

    private fun release(client: Socket) {
        clients -= client
        runCatching { client.close() }
    }

    private fun respond(query: ByteArray): ByteArray? {
        if (!DnsPackets.isQuery(query)) return null
        DnsPackets.reject(query)?.let { return it }
        val reply = runCatching { answer(query) }.getOrNull()
        return if (reply == null || reply.size !in DnsPackets.HEADER..DnsPackets.MAX_MESSAGE) {
            DnsPackets.error(query, DnsPackets.SERVER_FAILURE)
        } else {
            reply.copyOf().also { query.copyInto(it, 0, 0, 2) }
        }
    }

    override fun close() {
        datagrams.forEach { it.close() }
        streams.forEach { runCatching { it.close() } }
        workers.shutdownNow()
        connections.shutdownNow()
        clients.forEach(::release)
        listeners.forEach { it.interrupt() }
    }

    companion object {
        internal const val PORT_FILE = "${GuestNameService.DIR}/dns-port"
        private const val OWNER_FILE = "${GuestNameService.DIR}/.droiddeck-dns-server"
        private const val TAG = "GuestDnsServer"
        private const val WORKERS = 8
        private const val QUEUED = 64
        internal const val CONNECTIONS = 16
        private const val BIND_ATTEMPTS = 8
        private const val RETRY_MS = 50L
        private const val STREAM_IDLE_MS = 5000
        private const val ANSWER_MS = 4000L

        fun open(answer: (ByteArray) -> ByteArray?): GuestDnsServer {
            var failure: IOException? = null
            repeat(BIND_ATTEMPTS) {
                val opened = ArrayList<Closeable>()
                try {
                    val local = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
                    val datagram = DatagramSocket(InetSocketAddress(local, 0)).also(opened::add)
                    val stream = ServerSocket(datagram.localPort, 16, local).also(opened::add)
                    val datagrams = mutableListOf(datagram)
                    val streams = mutableListOf(stream)
                    if (hasIpv6Loopback()) {
                        datagrams += DatagramSocket(InetSocketAddress(IPV6_LOOPBACK, datagram.localPort)).also(opened::add)
                        streams += ServerSocket(datagram.localPort, 16, IPV6_LOOPBACK).also(opened::add)
                    }
                    return GuestDnsServer(datagrams, streams, answer)
                } catch (e: IOException) {
                    failure = e
                    opened.forEach { runCatching { it.close() } }
                }
            }
            throw failure ?: IOException("No loopback port")
        }

        private val IPV6_LOOPBACK = InetAddress.getByAddress(ByteArray(16).also { it[15] = 1 })

        private fun hasIpv6Loopback() = try {
            DatagramSocket(InetSocketAddress(IPV6_LOOPBACK, 0)).close()
            true
        } catch (_: IOException) {
            false
        }

        private class Shared {
            var users = 0
            var owner: RandomAccessFile? = null
            @Volatile var server: GuestDnsServer? = null
        }

        private val shared = ConcurrentHashMap<String, Shared>()

        fun acquire(root: File): Unit = synchronized(shared) {
            shared.getOrPut(root.absolutePath) { Shared() }.users++
            ensureStarted(root)
        }

        fun isPublished(root: File) = shared[root.absolutePath]?.server != null && root.resolve(PORT_FILE).exists()

        fun ensureStarted(root: File): Unit = synchronized(shared) {
            val entry = shared[root.absolutePath] ?: return
            val file = root.resolve(PORT_FILE)
            try {
                val server = entry.server ?: run {
                    file.parentFile?.mkdirs()
                    val owner = RandomAccessFile(root.resolve(OWNER_FILE), "rw")
                    val opened = try {
                        if (owner.channel.tryLock() == null) null else open(root)
                    } catch (e: IOException) {
                        owner.close()
                        throw e
                    }
                    if (opened == null) {
                        owner.close()
                        return
                    }
                    entry.owner = owner
                    opened.also { entry.server = it }
                }
                if (publishedPort(file) != server.port) LinuxNetworkLinkComponent.replace(file, "${server.port}\n")
            } catch (e: IOException) {
                Log.w(TAG, "DNS packets from the Linux guest cannot be answered", e)
            }
        }

        fun release(root: File): Unit = synchronized(shared) {
            val entry = shared[root.absolutePath] ?: return
            if (--entry.users > 0) return
            shared.remove(root.absolutePath)
            val file = root.resolve(PORT_FILE)
            entry.server?.let { server ->
                if (publishedPort(file) == server.port) file.delete()
                server.close()
            }
            entry.owner?.close()
        }

        private fun publishedPort(file: File) = runCatching { file.readText().trim().toInt() }.getOrNull()

        fun open(root: File): GuestDnsServer = open { androidAnswer(root, it) }

        private fun androidAnswer(root: File, query: ByteArray): ByteArray? {
            val question = DnsPackets.question(query) ?: return null
            if (question.addressSize != 0) {
                GuestNameService.localAddresses(root.resolve("etc/hosts"), question.name, question.addressSize)
                    ?.let { return DnsPackets.addresses(query, question, it) }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) return rawAnswer(query)
            if (question.addressSize == 0) return DnsPackets.error(query, DnsPackets.NOT_IMPLEMENTED)
            return try {
                val found = InetAddress.getAllByName(question.name).map { it.address }
                DnsPackets.addresses(query, question, found.filter { it.size == question.addressSize })
            } catch (error: UnknownHostException) {
                if (GuestNameService.isDefinitiveAndroidMiss(error)) DnsPackets.error(query, DnsPackets.NAME_ERROR) else null
            }
        }

        @RequiresApi(Build.VERSION_CODES.Q)
        private fun rawAnswer(query: ByteArray): ByteArray? {
            val done = CountDownLatch(1)
            val reply = AtomicReference<ByteArray?>()
            val cancel = CancellationSignal()
            DnsResolver.getInstance().rawQuery(null, query, DnsResolver.FLAG_EMPTY, { it.run() }, cancel,
                object : DnsResolver.Callback<ByteArray> {
                    override fun onAnswer(answer: ByteArray, rcode: Int) {
                        reply.set(answer)
                        done.countDown()
                    }

                    override fun onError(error: DnsResolver.DnsException) = done.countDown()
                })
            try {
                if (!done.await(ANSWER_MS, TimeUnit.MILLISECONDS)) cancel.cancel()
            } catch (_: InterruptedException) {
                cancel.cancel()
            }
            return reply.get()
        }
    }
}

internal object DnsPackets {
    const val HEADER = 12
    const val MAX_UDP = 4096
    const val MAX_MESSAGE = 65535
    const val FORMAT_ERROR = 1
    const val SERVER_FAILURE = 2
    const val NAME_ERROR = 3
    const val NOT_IMPLEMENTED = 4
    private const val PLAIN_UDP = 512
    private const val TYPE_A = 1
    private const val TYPE_AAAA = 28
    private const val TYPE_OPT = 41
    private const val CLASS_IN = 1
    private const val TTL_SECONDS = 60

    class Question(val name: String, val type: Int, val dnsClass: Int, val end: Int) {
        val addressSize = when {
            dnsClass != CLASS_IN -> 0
            type == TYPE_A -> 4
            type == TYPE_AAAA -> 16
            else -> 0
        }
    }

    private fun short(packet: ByteArray, at: Int) =
        ((packet[at].toInt() and 0xff) shl 8) or (packet[at + 1].toInt() and 0xff)

    fun question(packet: ByteArray): Question? {
        if (packet.size < HEADER || short(packet, 4) != 1) return null
        val name = StringBuilder()
        var at = HEADER
        while (true) {
            if (at >= packet.size) return null
            val length = packet[at++].toInt() and 0xff
            if (length == 0) break
            if (length > 63 || at + length > packet.size || name.length + length > 254) return null
            if (name.isNotEmpty()) name.append('.')
            name.append(String(packet, at, length, Charsets.ISO_8859_1))
            at += length
        }
        if (at + 4 > packet.size) return null
        return Question(name.toString(), short(packet, at), short(packet, at + 2), at + 4)
    }

    fun isQuery(packet: ByteArray): Boolean = packet.size >= HEADER && (packet[2].toInt() and 0x80) == 0

    fun reject(query: ByteArray): ByteArray? = when {
        (query[2].toInt() and 0x78) != 0 -> error(query, NOT_IMPLEMENTED)
        question(query) == null -> error(query, FORMAT_ERROR)
        else -> null
    }

    private fun header(query: ByteArray, end: Int, flags: Int, answers: Int): ByteArray = query.copyOf(end).apply {
        this[2] = ((query[2].toInt() and 0x79) or 0x80 or (flags shr 8)).toByte()
        this[3] = (0x80 or (flags and 0xff)).toByte()
        this[4] = 0
        this[5] = if (end > HEADER) 1 else 0
        this[6] = (answers shr 8).toByte()
        this[7] = answers.toByte()
        for (i in 8 until HEADER) this[i] = 0
    }

    fun error(query: ByteArray, code: Int): ByteArray {
        return header(query, question(query)?.end ?: HEADER, code, 0)
    }

    fun addresses(query: ByteArray, question: Question, addresses: List<ByteArray>): ByteArray {
        val records = addresses.map { address ->
            byteArrayOf(0xc0.toByte(), HEADER.toByte(), 0, question.type.toByte(), 0, CLASS_IN.toByte(),
                0, 0, 0, TTL_SECONDS.toByte(), 0, address.size.toByte()) + address
        }
        return records.fold(header(query, question.end, 0, records.size)) { packet, record -> packet + record }
    }

    private fun datagramLimit(query: ByteArray): Int {
        val at = question(query)?.end ?: return PLAIN_UDP
        val advertised = short(query, 6) == 0 && short(query, 8) == 0 && short(query, 10) > 0 &&
            at + 5 <= query.size && query[at].toInt() == 0 && short(query, at + 1) == TYPE_OPT
        return if (advertised) short(query, at + 3).coerceIn(PLAIN_UDP, MAX_UDP) else PLAIN_UDP
    }

    fun fitDatagram(query: ByteArray, reply: ByteArray): ByteArray {
        if (reply.size <= datagramLimit(query)) return reply
        val end = question(query)?.end ?: HEADER
        return header(query, end, 0x200 or (reply[3].toInt() and 0x0f), 0)
    }
}
