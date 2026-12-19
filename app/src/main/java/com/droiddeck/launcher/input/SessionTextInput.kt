package com.droiddeck.launcher.input

import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.system.Os
import android.util.Log
import com.droiddeck.launcher.runtime.LinuxRuntime
import com.droiddeck.launcher.wayland.WaylandCompositor
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

private enum class ConnectOutcome { CONNECTED, FAILED, BUSY }

private enum class TextDelivery(val result: Int) {
    NOT_DELIVERED(WaylandCompositor.TEXT_NOT_DELIVERED),
    DELIVERED(WaylandCompositor.TEXT_DELIVERED),
    UNRESOLVED(WaylandCompositor.TEXT_UNRESOLVED),
    PARTIAL(WaylandCompositor.TEXT_PARTIAL),
}

class SessionTextInput(context: Context, private val hasFocus: () -> Boolean) {
    private val delivery = deliveryFor(context)
    private val owner = Any()

    fun start() = delivery.start(owner, hasFocus)
    fun stop() = delivery.stop(owner)

    /** Whether committed text can reach the guest through the X11 fallback helper right now. */
    fun fallbackAvailable(): Boolean = delivery.fallbackAvailable()

    private companion object {
        private var instance: SessionTextDelivery? = null

        @Synchronized private fun deliveryFor(context: Context): SessionTextDelivery =
            instance ?: SessionTextDelivery(context.applicationContext).also { instance = it }
    }
}

private class SessionTextDelivery(private val appContext: Context) {
    private val handler = Handler(Looper.getMainLooper())
    private val lock = Any()
    private var generation = 0L
    @Volatile private var active = false
    private var fallbackCheckedAt = 0L
    private var fallbackPresent = false
    private var fallbackProbeIdentity: SocketIdentity? = null
    private var fallbackProbePending = false
    /** At most one kernel-blocked connect may stay alive; new probes reuse failure until it returns. */
    private val connectInFlight = AtomicBoolean(false)
    private var fallbackRejectedId: SocketIdentity? = null
    private var owner: Any? = null
    private var focusCheck: (() -> Boolean)? = null
    private var executor: ScheduledThreadPoolExecutor? = null
    private var probeExecutor: ScheduledThreadPoolExecutor? = null
    private var socket: LocalSocket? = null
    private var pendingToken = 0
    private var runningToken = 0
    private var failedToken = 0
    private val guestListener = object : WaylandCompositor.TextInputFallbackListener {
        override fun onTextInputFallback(text: String, token: Int, generation: Int, hardware: Boolean): Boolean {
            val recipient = generation
            synchronized(lock) {
                if (!active || pendingToken != 0 || failedToken != 0 || token <= 0) return false
                val received = this@SessionTextDelivery.generation
                pendingToken = token
                val posted = try {
                    handler.post { enqueue(text, received, token, recipient, hardware) }
                } catch (e: RuntimeException) {
                    false
                }
                if (!posted) pendingToken = 0
                return posted
            }
        }
    }

    fun start(nextOwner: Any, hasFocus: () -> Boolean) {
        val previous = synchronized(lock) {
            if (owner === nextOwner) return
            owner
        }
        if (previous != null) stop(previous)
        val queue = ScheduledThreadPoolExecutor(1) { runnable ->
            Thread(runnable, "session-text-input").apply { isDaemon = true }
        }
        queue.executeExistingDelayedTasksAfterShutdownPolicy = false
        val probes = ScheduledThreadPoolExecutor(1) { runnable ->
            Thread(runnable, "session-text-probe").apply { isDaemon = true }
        }
        probes.executeExistingDelayedTasksAfterShutdownPolicy = false
        synchronized(lock) {
            this.owner = nextOwner
            focusCheck = hasFocus
            active = true
            executor = queue
            probeExecutor = probes
            fallbackCheckedAt = 0L
            fallbackPresent = false
            fallbackProbeIdentity = null
            fallbackProbePending = false
            fallbackRejectedId = null
            scheduleFallbackProbeLocked(0L)
            if (failedToken != 0) scheduleRetryLocked(failedToken, INITIAL_DELAY_MS)
        }
        WaylandCompositor.setTextInputFallbackListener(guestListener)
    }

    fun stop(oldOwner: Any) {
        var probesToStop: ScheduledThreadPoolExecutor? = null
        var delayedToken = 0
        val detached = synchronized(lock) {
            if (owner !== oldOwner) return
            owner = null
            focusCheck = null
            active = false
            fallbackCheckedAt = 0L
            fallbackPresent = false
            fallbackProbeIdentity = null
            fallbackProbePending = false
            fallbackRejectedId = null
            generation += 1
            val queue = executor
            val open = socket
            val token = pendingToken
            // A frame already handed to the helper may still be tapping. Keep its ordering
            // barrier until the worker/helper settles, with a bounded fallback for a stuck helper.
            val inFlight = token != 0 && (runningToken == token || failedToken == token)
            if (inFlight) delayedToken = token
            executor = null
            probesToStop = probeExecutor
            probeExecutor = null
            socket = null
            Triple(queue, open, if (inFlight) 0 else token)
        }
        probesToStop?.shutdownNow()
        WaylandCompositor.clearTextInputFallbackListener(guestListener)
        handler.removeCallbacksAndMessages(null)
        detached.second?.let { requestCancel(it) }
        detached.first?.shutdown()
        if (detached.third != 0) complete(detached.third)
        if (delayedToken != 0) {
            handler.postDelayed({
                synchronized(lock) {
                    if (pendingToken == delayedToken) complete(delayedToken, TextDelivery.NOT_DELIVERED)
                }
            }, STOP_GRACE_MS)
        }
    }

    private fun enqueue(text: String, received: Long, token: Int, recipient: Int, hardware: Boolean) {
        val currentFocus = synchronized(lock) { if (active && generation == received) focusCheck else null }
        if (currentFocus == null || !currentFocus() || !WaylandCompositor.isTextInputFallbackListener(guestListener) ||
            WaylandCompositor.textInputGeneration() != recipient) {
            Log.d(TAG, "guest text fallback skipped outside the active focused session")
            complete(token)
            return
        }
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.isEmpty() || bytes.size > MAX_BYTES) {
            complete(token)
            return
        }
        val queue = synchronized(lock) {
            if (active && generation == received) executor else null
        }
        if (queue == null) {
            complete(token)
            return
        }
        try {
            queue.execute {
                try {
                    val delivery = send(bytes, received, token, recipient, hardware)
                    if (delivery == TextDelivery.UNRESOLVED) recover(token)
                    else complete(token, delivery)
                } finally {
                    releaseRunning(token)
                }
            }
        } catch (e: RejectedExecutionException) {
            complete(token)
        }
    }

    private fun recover(token: Int) {
        if (probe()) {
            complete(token)
            return
        }
        val marked = synchronized(lock) {
            if (pendingToken == token && failedToken == 0) {
                failedToken = token
                WaylandCompositor.completeTextInputFallback(token, TextDelivery.UNRESOLVED.result)
                scheduleRetryLocked(token, INITIAL_DELAY_MS)
                true
            } else {
                false
            }
        }
        if (marked) Log.w(TAG, "text injection could not be confirmed")
    }

    private fun scheduleRetryLocked(token: Int, delayMs: Long) {
        if (!active || failedToken != token || pendingToken != token) return
        val queue = executor ?: return
        val current = generation
        try {
            queue.schedule({ retryProbe(current, token, delayMs) }, delayMs, TimeUnit.MILLISECONDS)
        } catch (e: RejectedExecutionException) {
        }
    }

    private fun retryProbe(received: Long, token: Int, delayMs: Long) {
        val ready = synchronized(lock) {
            active && generation == received && failedToken == token && pendingToken == token
        }
        if (!ready) return
        val proven = probe()
        val owned = synchronized(lock) {
            if (proven) {
                if (active && generation == received && failedToken == token && pendingToken == token) {
                    pendingToken = 0
                    runningToken = 0
                    failedToken = 0
                    true
                } else {
                    false
                }
            } else {
                if (active && generation == received && failedToken == token && pendingToken == token) {
                    val next = (delayMs * 2).coerceAtMost(MAX_DELAY_MS)
                    scheduleRetryLocked(token, next)
                }
                false
            }
        }
        if (owned) WaylandCompositor.completeTextInputFallback(token, TextDelivery.NOT_DELIVERED.result)
    }

    private fun probe(): Boolean {
        val live = LocalSocket()
        return try {
            if (connectBounded(live, endpoint().path, CONNECT_TIMEOUT_MS) != ConnectOutcome.CONNECTED) return false
            live.soTimeout = TIMEOUT_MS
            val out = live.outputStream
            out.write(lengthPrefix(0))
            out.flush()
            live.inputStream.read() == 0
        } catch (e: IOException) {
            Log.w(TAG, "could not probe guest text input state", e)
            false
        } finally {
            close(live)
        }
    }

    private fun complete(token: Int, delivery: TextDelivery = TextDelivery.NOT_DELIVERED) {
        val owned = synchronized(lock) {
            if (pendingToken == token) {
                pendingToken = 0
                runningToken = 0
                failedToken = 0
                true
            } else {
                false
            }
        }
        if (owned) WaylandCompositor.completeTextInputFallback(token, delivery.result)
    }

    private fun releaseRunning(token: Int) {
        synchronized(lock) {
            if (runningToken == token) runningToken = 0
        }
    }

    private fun send(bytes: ByteArray, received: Long, token: Int, recipient: Int, hardware: Boolean): TextDelivery {
        if (WaylandCompositor.textInputGeneration() != recipient) return TextDelivery.NOT_DELIVERED
        val live = LocalSocket()
        if (!claim(live, received, token)) {
            close(live)
            return TextDelivery.NOT_DELIVERED
        }
        var requested = false
        val attemptedIdentity = socketIdentity()
        var watch: RecipientWatch? = null
        try {
            val busyDeadline = SystemClock.uptimeMillis() + CONNECT_BUSY_WAIT_MS
            var outcome: ConnectOutcome
            while (true) {
                if (!isCurrent(received) || WaylandCompositor.textInputGeneration() != recipient)
                    return TextDelivery.NOT_DELIVERED
                outcome = connectBounded(live, endpoint().path, CONNECT_TIMEOUT_MS)
                if (outcome != ConnectOutcome.BUSY) break
                if (SystemClock.uptimeMillis() >= busyDeadline) return TextDelivery.NOT_DELIVERED
                try {
                    Thread.sleep(CONNECT_RETRY_MS)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return TextDelivery.NOT_DELIVERED
                }
            }
            if (outcome == ConnectOutcome.FAILED) {
                if (attemptedIdentity != null) invalidateFallback(attemptedIdentity, received)
                return TextDelivery.NOT_DELIVERED
            }
            live.soTimeout = TIMEOUT_MS
            if (!isCurrent(received) || WaylandCompositor.textInputGeneration() != recipient) {
                return TextDelivery.NOT_DELIVERED
            }
            val frameIdentity = socketIdentity()
            if (hardware) {
                if ((attemptedIdentity != null && !fallbackCapabilityMatches(attemptedIdentity)) ||
                    (frameIdentity != null && !fallbackCapabilityMatches(frameIdentity))) {
                    Log.w(TAG, "refusing physical text frame for a helper without recipient support")
                    return TextDelivery.NOT_DELIVERED
                }
            }
            val helperId = frameIdentity ?: attemptedIdentity
            val recipientAware = helperSupportsRecipientTag(helperId)
            val generationCapable = helperSupportsRecipientGeneration(helperId)
            val published = if (hardware) {
                if (!publishExpectedRecipient(recipient)) return TextDelivery.NOT_DELIVERED
                true
            } else {
                val ok = publishExpectedRecipient(recipient)
                if (!ok && recipientAware && !generationCapable) {
                    Log.w(TAG, "refusing software text frame for a recipient-aware helper")
                    return TextDelivery.NOT_DELIVERED
                }
                // v3 frames bind the captured generation directly; legacy/v2 helpers rely on the sidecar.
                ok
            }
            val recipientTagged = recipientAware && (published || generationCapable)
            val generationTagged = recipientTagged && generationCapable
            watch = RecipientWatch(live, received, recipient)
            watch.start()
            val ack = try {
                val out = live.outputStream
                out.write(lengthPrefix(bytes.size, recipientTagged, generationTagged))
                if (generationTagged) {
                    out.write(byteArrayOf(
                        (recipient ushr 24).toByte(),
                        (recipient ushr 16).toByte(),
                        (recipient ushr 8).toByte(),
                        recipient.toByte(),
                    ))
                }
                requested = true
                out.write(bytes)
                out.flush()
                val input = live.inputStream
                try {
                    input.read()
                } catch (e: IOException) {
                    // Android may report a socket read timeout as a plain IOException.
                    requestCancel(live)
                    input.read()
                }
            } finally {
                watch.stop()
            }
            if (ack == 0) Log.d(TAG, "guest did not complete text delivery")
            if (ack != 0 && ack != 1 && ack != 2 && isCurrent(received)) Log.w(TAG, "guest did not acknowledge text delivery")
            return when (ack) {
                1 -> TextDelivery.DELIVERED
                2 -> TextDelivery.PARTIAL
                0 -> TextDelivery.NOT_DELIVERED
                else -> TextDelivery.UNRESOLVED
            }
        } catch (e: IOException) {
            if (isCurrent(received)) Log.w(TAG, "could not hand text to the guest", e)
            if (!requested) {
                val cancelledByWatch = watch?.cancelled?.get() == true
                if (!cancelledByWatch && attemptedIdentity != null) {
                    invalidateFallback(attemptedIdentity, received)
                }
                return TextDelivery.NOT_DELIVERED
            }
            return TextDelivery.UNRESOLVED
        } finally {
            release(live)
            close(live)
        }
    }

    /** Cancels the helper frame once native focus moves away from the recipient it was typed for. */
    private inner class RecipientWatch(
        private val live: LocalSocket,
        private val received: Long,
        private val recipient: Int,
    ) {
        private val done = AtomicBoolean(false)
        val cancelled = AtomicBoolean(false)
        private val thread = Thread({
            while (!done.get()) {
                if (!isCurrent(received) || WaylandCompositor.textInputGeneration() != recipient) {
                    cancelled.set(true)
                    if (done.compareAndSet(false, true)) requestCancel(live)
                    return@Thread
                }
                try {
                    Thread.sleep(RECIPIENT_WATCH_MS)
                } catch (e: InterruptedException) {
                    return@Thread
                }
            }
        }, "session-text-recipient").apply { isDaemon = true }

        fun start() { thread.start() }

        fun stop() {
            done.set(true)
            thread.interrupt()
            try {
                thread.join(100)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    private fun publishExpectedRecipient(recipient: Int): Boolean {
        val parent = endpoint().parentFile
        if (parent == null || !parent.isDirectory) return true
        return try {
            File(parent, "text-input-expected").writeText("$recipient\n")
            true
        } catch (e: IOException) {
            Log.w(TAG, "could not publish the expected text recipient", e)
            false
        }
    }

    private fun requestCancel(live: LocalSocket) {
        try {
            live.shutdownOutput()
        } catch (e: IOException) {
            Log.w(TAG, "could not request guest text input cancellation", e)
        }
    }

    private fun isCurrent(received: Long) = synchronized(lock) { active && generation == received }

    private fun claim(live: LocalSocket, received: Long, token: Int) = synchronized(lock) {
        if (!active || generation != received || pendingToken != token || runningToken != 0 || failedToken != 0) {
            false
        } else {
            runningToken = token
            socket = live
            true
        }
    }

    private fun release(live: LocalSocket) {
        synchronized(lock) {
            if (socket === live) socket = null
        }
    }

    fun fallbackAvailable(): Boolean {
        val now = SystemClock.uptimeMillis()
        synchronized(lock) {
            // A busy/failed fallback still serializes later text behind the native queue,
            // so keep the text route to preserve input order instead of switching to raw keys.
            if (!active) return false
            val identity = socketIdentity()
            if (identity == null || identity != fallbackProbeIdentity) {
                fallbackPresent = false
                scheduleFallbackProbeLocked(0L)
                return false
            }
            val age = now - fallbackCheckedAt
            if (age >= FALLBACK_CHECK_MS) {
                fallbackPresent = false
                scheduleFallbackProbeLocked(0L)
                return false
            }
            // Start refreshing before the cached result expires so a pending probe is not an outage.
            if (age >= FALLBACK_REFRESH_MS) scheduleFallbackProbeLocked(0L)
            return fallbackPresent
        }
    }

    private fun scheduleFallbackProbeLocked(delayMs: Long) {
        if (fallbackProbePending) return
        val queue = probeExecutor ?: return
        val received = generation
        fallbackProbePending = true
        try {
            queue.schedule({ probeFallback(received) }, delayMs, TimeUnit.MILLISECONDS)
        } catch (e: RejectedExecutionException) {
            fallbackProbePending = false
        }
    }

    /** Verifies helper liveness off the key-dispatch thread; a stale socket path is not enough. */
    private fun probeFallback(received: Long) {
        val current = synchronized(lock) { active && generation == received }
        if (!current) {
            synchronized(lock) { fallbackProbePending = false }
            return
        }
        val identity = socketIdentity()
        val usable = synchronized(lock) {
            active && generation == received && identity != null && identity != fallbackRejectedId &&
                fallbackPrerequisites() && fallbackCapabilityMatches(identity)
        }
        var outcome = ConnectOutcome.FAILED
        if (usable && identity != null) {
            val live = LocalSocket()
            try {
                outcome = connectBounded(live, endpoint().path, CONNECT_TIMEOUT_MS)
            } finally {
                close(live)
            }
        }
        synchronized(lock) {
            fallbackProbePending = false
            if (!active || generation != received) return
            if (outcome == ConnectOutcome.BUSY) {
                // Another connector owned the slot: keep the identity-matched result until its
                // existing expiry instead of turning connector contention into a probe failure.
                if (identity != fallbackProbeIdentity) {
                    fallbackPresent = false
                    fallbackProbeIdentity = null
                }
                scheduleFallbackProbeLocked(CONNECT_BUSY_RETRY_MS)
                return
            }
            val alive = outcome == ConnectOutcome.CONNECTED
            fallbackPresent = usable && alive
            fallbackProbeIdentity = if (usable && alive) identity else null
            fallbackCheckedAt = SystemClock.uptimeMillis()
            scheduleFallbackProbeLocked(FALLBACK_REFRESH_MS)
        }
    }

    /** Connects with a deadline so a stopped helper cannot block a delivery worker or probe task. */
    private fun connectBounded(socket: LocalSocket, path: String, timeoutMs: Long): ConnectOutcome {
        // A full listen backlog keeps a blocking AF_UNIX connect alive after a caller timeout.
        // Skip new attempts while that connector is alive so stalled cycles cannot accumulate threads.
        if (!connectInFlight.compareAndSet(false, true)) return ConnectOutcome.BUSY
        val done = CountDownLatch(1)
        val connected = AtomicBoolean(false)
        val thread = Thread({
            try {
                socket.connect(LocalSocketAddress(path, LocalSocketAddress.Namespace.FILESYSTEM))
                connected.set(true)
            } catch (e: IOException) {
                Log.d(TAG, "could not connect to the guest text helper", e)
            } finally {
                connectInFlight.set(false)
                done.countDown()
            }
        }, "session-text-connect").apply { isDaemon = true }
        try {
            thread.start()
        } catch (e: RuntimeException) {
            connectInFlight.set(false)
            return ConnectOutcome.FAILED
        }
        val finished = try {
            done.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!finished) {
            close(socket)
            thread.interrupt()
            return ConnectOutcome.FAILED
        }
        return if (connected.get()) ConnectOutcome.CONNECTED else ConnectOutcome.FAILED
    }

    /** A killed helper can leave its socket path behind; a recreated socket gets a new identity. */
    private data class SocketIdentity(val dev: Long, val ino: Long)

    private fun socketIdentity(): SocketIdentity? {
        if (!endpoint().exists()) return null
        return try {
            val stat = Os.stat(endpoint().path)
            SocketIdentity(stat.st_dev, stat.st_ino)
        } catch (e: Exception) {
            null
        }
    }

    private fun invalidateFallback(failed: SocketIdentity, sessionGeneration: Long) {
        synchronized(lock) {
            if (!active || generation != sessionGeneration) return
            fallbackRejectedId = failed
            fallbackPresent = false
            fallbackCheckedAt = 0L
        }
    }

    /** An older helper without the recipient guard must not receive physical text frames. */
    private fun fallbackCapabilityMatches(identity: SocketIdentity): Boolean {
        val version = fallbackCapabilityVersion(identity) ?: return false
        return version == "recipient-v2" || version == "recipient-v3"
    }

    private fun fallbackCapabilityVersion(identity: SocketIdentity): String? {
        val parent = endpoint().parentFile ?: return null
        return try {
            val parts = File(parent, "text-input-capability").readText().trim().split(Regex("\\s+"))
            if (parts.size != 3 || parts[1] != identity.dev.toString() || parts[2] != identity.ino.toString())
                null
            else parts[0]
        } catch (e: IOException) {
            null
        }
    }

    private fun helperSupportsRecipientTag(identity: SocketIdentity?): Boolean {
        val version = identity?.let { fallbackCapabilityVersion(it) } ?: return false
        return version == "recipient-v2" || version == "recipient-v3"
    }

    private fun helperSupportsRecipientGeneration(identity: SocketIdentity?): Boolean =
        identity != null && fallbackCapabilityVersion(identity) == "recipient-v3"

    /** The helper refuses frames without the recipient sidecars, so do not consume a key for it. */
    private fun fallbackPrerequisites(): Boolean {
        val root = LinuxRuntime.sessionRoot(appContext)
        val generation = File(root, "text-input-generation")
        return root.isDirectory && root.canWrite() && generation.isFile && generation.canRead()
    }

    private fun endpoint(): File = File(LinuxRuntime.sessionRoot(appContext), "text-input.sock")

    private fun lengthPrefix(size: Int, recipientTagged: Boolean = false,
                             generationTagged: Boolean = false): ByteArray {
        var flagged = if (size == 0) size else size or Int.MIN_VALUE
        if (recipientTagged && size != 0) flagged = flagged or RECIPIENT_TAG
        if (generationTagged && size != 0) flagged = flagged or RECIPIENT_GEN_TAG
        return byteArrayOf(
            (flagged ushr 24).toByte(),
            (flagged ushr 16).toByte(),
            (flagged ushr 8).toByte(),
            flagged.toByte(),
        )
    }

    private fun close(sock: LocalSocket) {
        try {
            sock.close()
        } catch (e: IOException) {
        }
    }

    private companion object {
        const val TAG = "SessionTextInput"
        const val MAX_BYTES = 65536
        const val TIMEOUT_MS = 3000
        const val CONNECT_TIMEOUT_MS = 250L
        const val STOP_GRACE_MS = 3000L
        const val CONNECT_BUSY_WAIT_MS = 1000L
        const val CONNECT_RETRY_MS = 20L
        const val CONNECT_BUSY_RETRY_MS = 100L
        const val FALLBACK_CHECK_MS = 500L
        const val FALLBACK_REFRESH_MS = 250L
        const val RECIPIENT_TAG = 1 shl 30
        const val RECIPIENT_GEN_TAG = 1 shl 29
        const val RECIPIENT_WATCH_MS = 5L
        const val INITIAL_DELAY_MS = 500L
        const val MAX_DELAY_MS = 5000L
    }
}
