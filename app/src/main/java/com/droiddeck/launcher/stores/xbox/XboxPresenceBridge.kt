package com.droiddeck.launcher.stores.xbox

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

internal class XboxPresenceBridge(
    private val titleId: String,
    private val current: () -> Boolean,
    private val presence: XboxTitlePresence,
    private val frameTimeoutMs: Long = SOCKET_TIMEOUT_MS.toLong(),
    private val startClient: (Runnable) -> Unit = { task ->
        Thread(task, "xbox-presence-client").apply { isDaemon = true }.start()
    },
) : Closeable {
    val key: String = ByteArray(32).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
    private val expectedKey = key.toByteArray(Charsets.US_ASCII)
    private val server = ServerSocket(0, MAX_CLIENTS, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
    val port: Int get() = server.localPort

    @Volatile private var stopped = false
    private val clients = HashSet<Socket>()
    private val acceptThread: Thread = try {
        Thread(::acceptLoop, "xbox-presence-bridge").apply {
            isDaemon = true
            start()
        }
    } catch (t: Throwable) {
        stopped = true
        runCatching { server.close() }
        throw t
    }

    private fun acceptLoop() {
        while (!stopped) {
            val socket = try {
                server.accept()
            } catch (_: Exception) {
                if (stopped) break
                continue
            }
            val admitted = synchronized(clients) {
                if (stopped || clients.size >= MAX_CLIENTS) false
                else {
                    clients.add(socket)
                    true
                }
            }
            if (!admitted) {
                runCatching { socket.close() }
                continue
            }
            try {
                startClient(Runnable { handle(socket) })
            } catch (_: Throwable) {
                synchronized(clients) { clients.remove(socket) }
                runCatching { socket.close() }
            }
        }
    }

    private fun handle(socket: Socket) {
        try {
            val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(frameTimeoutMs)
            val input = socket.getInputStream()
            val header = ByteArray(HEADER_SIZE)
            if (!readExact(socket, input, header, deadlineNanos)) return
            if (!MessageDigest.isEqual(header.copyOfRange(0, KEY_BYTES), expectedKey)) return
            if (header[64] != MAGIC[0] || header[65] != MAGIC[1] || header[66] != MAGIC[2] || header[67] != MAGIC[3]) return
            val bodyLength = readU32Le(header, 68)
            if (bodyLength < 4 || bodyLength > MAX_BODY_BYTES) return
            val body = ByteArray(bodyLength)
            if (!readExact(socket, input, body, deadlineNanos)) return

            val status = try {
                exchange(decodeFields(body))
            } catch (_: IllegalArgumentException) {
                E_INVALIDARG
            }
            val reply = encodeReply(status)
            socket.getOutputStream().apply {
                write(reply)
                flush()
            }
        } catch (_: Exception) {
        } finally {
            synchronized(clients) { clients.remove(socket) }
            runCatching { socket.close() }
        }
    }

    internal fun exchange(fields: List<String>): Int {
        if (stopped || !current()) return E_ACCESSDENIED
        val op = fields.firstOrNull() ?: return E_INVALIDARG
        val args = fields.drop(1)
        return when (op) {
            "presence-ready" -> if (args.isEmpty()) S_OK else E_INVALIDARG
            "presence" -> {
                if (args.size != 5 || !XboxTitlePresence.isValidXuid(args[0]) || args[1] != titleId) E_INVALIDARG
                else if (presence.accept(args[0], args[2], args[3], args[4])) S_OK
                else E_ACCESSDENIED
            }
            "hello-events" -> E_ACCESSDENIED
            else -> E_NOTIMPL
        }
    }

    fun stopAsync(): Future<Unit> {
        stopped = true
        runCatching { server.close() }
        val active = synchronized(clients) { clients.toList().also { clients.clear() } }
        active.forEach { runCatching { it.close() } }
        return presence.stopAsync()
    }

    fun stopAndAwait(timeoutMs: Long = 10_000L) {
        runCatching { stopAsync().get(timeoutMs, TimeUnit.MILLISECONDS) }
    }

    override fun close() {
        stopAsync()
    }

    companion object {
        const val S_OK = 0
        const val E_NOTIMPL = 0x80004001.toInt()
        const val E_ACCESSDENIED = 0x80070005.toInt()
        const val E_INVALIDARG = 0x80070057.toInt()

        private const val KEY_BYTES = 64
        private const val HEADER_SIZE = 72
        private const val MAX_BODY_BYTES = 32_768
        private const val MAX_FIELDS = 16
        private const val MAX_FIELD_BYTES = 8_192
        private const val MAX_CLIENTS = 8
        private const val SOCKET_TIMEOUT_MS = 5_000
        private val MAGIC = byteArrayOf('N'.code.toByte(), 'X'.code.toByte(), 'S'.code.toByte(), 'I'.code.toByte())

        private fun readExact(socket: Socket, input: InputStream, buffer: ByteArray, deadlineNanos: Long): Boolean {
            var offset = 0
            while (offset < buffer.size) {
                val remainingNanos = deadlineNanos - System.nanoTime()
                if (remainingNanos <= 0L) return false
                val remainingMs = TimeUnit.NANOSECONDS.toMillis(remainingNanos).coerceAtLeast(1L)
                socket.soTimeout = remainingMs.coerceAtMost(SOCKET_TIMEOUT_MS.toLong()).toInt()
                val read = input.read(buffer, offset, buffer.size - offset)
                if (read < 0) return false
                offset += read
            }
            return true
        }

        private fun readU32Le(bytes: ByteArray, offset: Int): Int =
            (bytes[offset].toInt() and 0xFF) or
                ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
                ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
                ((bytes[offset + 3].toInt() and 0xFF) shl 24)

        private fun writeU32Le(out: ByteArrayOutputStream, value: Int) {
            out.write(value and 0xFF)
            out.write((value ushr 8) and 0xFF)
            out.write((value ushr 16) and 0xFF)
            out.write((value ushr 24) and 0xFF)
        }

        internal fun encodeFields(fields: List<String>): ByteArray {
            val out = ByteArrayOutputStream()
            writeU32Le(out, fields.size)
            for (field in fields) {
                val encoded = field.toByteArray(Charsets.UTF_8)
                writeU32Le(out, encoded.size)
                out.write(encoded)
            }
            return out.toByteArray()
        }

        internal fun decodeFields(body: ByteArray): List<String> {
            require(body.size in 4..MAX_BODY_BYTES) { "Invalid frame size" }
            val count = readU32Le(body, 0)
            require(count in 0..MAX_FIELDS) { "Invalid field count" }
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            val fields = ArrayList<String>(count)
            var offset = 4
            for (i in 0 until count) {
                require(offset + 4 <= body.size) { "Truncated field length" }
                val length = readU32Le(body, offset)
                offset += 4
                require(length in 0..MAX_FIELD_BYTES && offset + length <= body.size) { "Invalid field length" }
                val text = try {
                    decoder.reset()
                    decoder.decode(ByteBuffer.wrap(body, offset, length)).toString()
                } catch (e: Exception) {
                    throw IllegalArgumentException("Invalid UTF-8", e)
                }
                require('\u0000' !in text) { "NUL byte in field" }
                fields.add(text)
                offset += length
            }
            require(offset == body.size) { "Trailing bytes" }
            return fields
        }

        internal fun encodeReply(status: Int, fields: List<String> = emptyList()): ByteArray {
            val payload = encodeFields(fields)
            val out = ByteArrayOutputStream(8 + payload.size)
            writeU32Le(out, payload.size + 4)
            writeU32Le(out, status)
            out.write(payload)
            return out.toByteArray()
        }
    }
}
