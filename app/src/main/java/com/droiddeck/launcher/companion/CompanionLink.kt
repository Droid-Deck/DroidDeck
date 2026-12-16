package com.droiddeck.launcher.companion

import com.droiddeck.launcher.session.LoopbackWebSocket
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.coroutines.resume

class CompanionLink(private val port: Int, private val path: String = "/") {
    private val socket = AtomicReference<LoopbackWebSocket?>(null)

    val connected: Boolean get() = socket.get() != null

    private val sender = sender("companion-send-$port")

    fun send(text: String): Boolean {
        val ws = socket.get() ?: return false
        return sender.offer { runCatching { ws.send(text) } }
    }

    fun close() {
        sender.shutdown()
    }

    suspend fun run(onConnected: (Boolean) -> Unit, onText: (String) -> Unit, hello: String? = null) {
        while (currentCoroutineContext().isActive) {
            val ws = runCatching { LoopbackWebSocket(port, path) }.getOrNull()
            if (ws == null) {
                delay(RETRY_MS)
                continue
            }
            // The greeting goes out before the page can send, so it is always the first message.
            if (hello != null && runCatching { ws.send(hello) }.isFailure) {
                ws.abort()
                delay(RETRY_MS)
                continue
            }
            socket.set(ws)
            onConnected(true)
            try {
                readUntilClosed(ws, onText)
            } finally {
                socket.set(null)
                sender.queue.clear()
                ws.abort()
                onConnected(false)
            }
            currentCoroutineContext().ensureActive()
            delay(RETRY_MS)
        }
    }

    private suspend fun readUntilClosed(ws: LoopbackWebSocket, onText: (String) -> Unit) = suspendCancellableCoroutine { cont ->
        val reader = thread(name = "companion-$port", isDaemon = true) {
            try {
                while (true) onText(ws.receive() ?: break)
            } catch (_: Exception) {
            }
            if (cont.isActive) cont.resume(Unit)
        }
        cont.invokeOnCancellation {
            ws.abort()
            reader.interrupt()
        }
    }

    private companion object {
        const val RETRY_MS = 3_000L
    }
}

private const val MAX_PENDING_SENDS = 64

/** One sending thread with a short queue: a mod that stops reading makes sends fail instead of piling up. */
internal fun sender(name: String) = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(MAX_PENDING_SENDS)) { r ->
    Thread(r, name).apply { isDaemon = true }
}

internal fun ThreadPoolExecutor.offer(task: () -> Unit): Boolean = try {
    execute(task)
    true
} catch (_: RejectedExecutionException) {
    false
}
