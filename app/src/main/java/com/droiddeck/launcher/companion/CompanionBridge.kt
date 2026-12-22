package com.droiddeck.launcher.companion

import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.coroutines.resume

/**
 * Carries a package's messages between the mod in the game and its page, over the transport the manifest names.
 * Messages are opaque text: one line each for TCP.
 */
class CompanionBridge(private val link: CompanionManifest.Link, private val token: String? = null) {
    enum class Status { WAITING, CONNECTED, PORT_BUSY }

    private val out = AtomicReference<OutputStream?>(null)
    private val ws = AtomicReference<CompanionLink?>(null)
    private val sender = sender("companion-send-${link.port}")

    fun send(text: String): Boolean {
        if (text.length > MAX_LINE || '\n' in text || '\r' in text) return false
        ws.get()?.let { return it.send(text) }
        val stream = out.get() ?: return false
        return sender.offer {
            runCatching {
                stream.write((text + "\n").toByteArray(Charsets.UTF_8))
                stream.flush()
            }
        }
    }

    fun close() = sender.shutdown()

    private fun hello(): String? = link.hello?.let { if (token != null) it.replace(CompanionManifest.TOKEN, token) else it }

    suspend fun run(onStatus: (Status) -> Unit, onMessage: (String) -> Unit) {
        onStatus(Status.WAITING)
        when {
            link.transport == CompanionManifest.Transport.WS -> {
                val client = CompanionLink(link.port, link.path)
                ws.set(client)
                try {
                    client.run(onConnected = { onStatus(if (it) Status.CONNECTED else Status.WAITING) }, onText = onMessage, hello = hello())
                } finally {
                    ws.set(null)
                    client.close()
                }
            }
            link.listen -> listen(onStatus, onMessage)
            else -> connect(onStatus, onMessage)
        }
    }

    private suspend fun listen(onStatus: (Status) -> Unit, onMessage: (String) -> Unit) {
        while (currentCoroutineContext().isActive) {
            val server = try {
                ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), link.port), 1)
                }
            } catch (_: java.io.IOException) {
                onStatus(Status.PORT_BUSY)
                delay(RETRY_MS)
                continue
            }
            onStatus(Status.WAITING)
            try {
                while (currentCoroutineContext().isActive) {
                    val socket = blocking({ server.close() }) { server.accept() } ?: break
                    serve(socket, onStatus, onMessage)
                }
            } finally {
                runCatching { server.close() }
            }
        }
    }

    private suspend fun connect(onStatus: (Status) -> Unit, onMessage: (String) -> Unit) {
        while (currentCoroutineContext().isActive) {
            val socket = Socket()
            val ready = runCatching {
                socket.connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), link.port), 1_000)
                hello()?.let { socket.getOutputStream().apply { write((it + "\n").toByteArray(Charsets.UTF_8)); flush() } }
            }.isSuccess
            if (ready) serve(socket, onStatus, onMessage) else runCatching { socket.close() }
            delay(RETRY_MS)
        }
    }

    /** Reads lines from one connection until it closes; a newer client of a listening link takes over on the next accept. */
    private suspend fun serve(socket: Socket, onStatus: (Status) -> Unit, onMessage: (String) -> Unit) {
        socket.tcpNoDelay = true
        val trusted = AtomicBoolean(token == null || !link.listen)
        if (trusted.get()) {
            out.set(socket.getOutputStream())
            onStatus(Status.CONNECTED)
        } else {
            socket.soTimeout = TOKEN_TIMEOUT_MS
        }
        try {
            coroutineScope {
                // SO_TIMEOUT bounds each read, not the whole first line, and the next client waits until this one ends.
                val deadline = if (trusted.get()) null else launch {
                    delay(TOKEN_TIMEOUT_MS.toLong())
                    if (!trusted.get()) runCatching { socket.close() }
                }
                blocking({ socket.close() }) {
                    val tooLong = { if (!trusted.get()) throw java.io.IOException("the first line is longer than the companion token") }
                    readLines(socket.getInputStream(), tooLong) { line ->
                        if (trusted.get()) return@readLines onMessage(line)
                        if (line != token) throw java.io.IOException("the first line is not the companion token")
                        trusted.set(true)
                        socket.soTimeout = 0
                        out.set(socket.getOutputStream())
                        onStatus(Status.CONNECTED)
                    }
                }
                deadline?.cancel()
            }
        } finally {
            out.set(null)
            sender.queue.clear()
            runCatching { socket.close() }
            onStatus(Status.WAITING)
        }
    }

    private suspend fun <T> blocking(cancel: () -> Unit, body: () -> T): T? = suspendCancellableCoroutine { cont ->
        val worker = thread(name = "companion-${link.port}", isDaemon = true) {
            val result = try {
                body()
            } catch (_: Exception) {
                null
            }
            if (cont.isActive) cont.resume(result)
        }
        cont.invokeOnCancellation {
            runCatching(cancel)
            worker.interrupt()
        }
    }

    companion object {
        const val RETRY_MS = 2_000L
        const val TOKEN_TIMEOUT_MS = 3_000
        const val MAX_LINE = 1 shl 20

        /** Splits UTF-8 lines, dropping any line longer than [MAX_LINE] rather than holding it all; [onOverflow] hears of each one. */
        internal fun readLines(input: InputStream, onOverflow: () -> Unit = {}, onLine: (String) -> Unit) {
            val buffer = java.io.ByteArrayOutputStream()
            var overflow = false
            val chunk = ByteArray(16 * 1024)
            while (true) {
                val n = input.read(chunk)
                if (n < 0) break
                var start = 0
                for (i in 0 until n) {
                    if (chunk[i] != '\n'.code.toByte()) continue
                    if (!overflow && buffer.size() + (i - start) <= MAX_LINE) {
                        buffer.write(chunk, start, i - start)
                        onLine(buffer.toString(Charsets.UTF_8.name()).removeSuffix("\r"))
                    } else if (!overflow) {
                        onOverflow()
                    }
                    buffer.reset()
                    overflow = false
                    start = i + 1
                }
                if (!overflow) {
                    buffer.write(chunk, start, n - start)
                    if (buffer.size() > MAX_LINE) {
                        buffer.reset()
                        overflow = true
                        onOverflow()
                    }
                }
            }
        }
    }
}
