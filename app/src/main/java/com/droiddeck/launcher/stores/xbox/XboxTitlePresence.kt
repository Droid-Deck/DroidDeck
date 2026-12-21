package com.droiddeck.launcher.stores.xbox

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal class XboxTitlePresence(
    private val current: () -> Boolean = { true },
    private val lifecycle: () -> Lifecycle = { if (current()) Lifecycle.ACTIVE else Lifecycle.REVOKED },
    private val suspended: () -> Boolean = { false },
    private val report: (String) -> Unit = {},
    private val request: (
        url: String,
        method: String,
        headers: Map<String, String>,
        body: ByteArray?,
        registerCancel: ((() -> Unit)?) -> Unit,
    ) -> HttpResult = ::defaultRequest,
    private val now: () -> Long = { android.os.SystemClock.uptimeMillis() },
    private val wallNow: () -> Long = { System.currentTimeMillis() },
    private val watchdogIntervalMs: Long = 1_000L,
    private val coordinator: Coordinator = Coordinator(),
    private val coordinatorScope: String = "",
    private val deleteMaxAttempts: Int = DELETE_MAX_ATTEMPTS,
    private val deleteRetryDelayMs: Long = DELETE_RETRY_DELAY_MS,
    private val deleteMaxRetryDelayMs: Long = DELETE_MAX_RETRY_DELAY_MS,
) {
    internal enum class Lifecycle { ACTIVE, UNAVAILABLE, REVOKED }

    internal data class HttpResult(val status: Int, val retryAfter: String? = null)

    internal class Coordinator {
        private class Lane(val executor: ExecutorService, var pending: Int = 0)

        private val lock = ReentrantLock()
        private var nextPublished = 0L
        private val publishedEpochs = HashMap<String, Long>()
        private val lanes = HashMap<String, Lane>()

        fun latestPublished(key: String): Long = lock.withLock {
            publishedEpochs[key] ?: 0L
        }

        fun markPublished(key: String): Long = lock.withLock {
            val epoch = ++nextPublished
            publishedEpochs[key] = epoch
            epoch
        }

        fun submit(key: String, task: () -> Unit): CompletableFuture<Unit> {
            val done = CompletableFuture<Unit>()
            lock.withLock {
                val lane = lanes.getOrPut(key) {
                    Lane(
                        Executors.newSingleThreadExecutor { runnable ->
                            Thread(runnable, "xbox-presence-http").apply { isDaemon = true }
                        },
                    )
                }
                lane.pending++
                try {
                    lane.executor.execute {
                        try {
                            task()
                        } finally {
                            lock.withLock {
                                lane.pending--
                                if (lane.pending == 0 && lanes[key] === lane) {
                                    lanes.remove(key)
                                    runCatching { lane.executor.shutdown() }
                                }
                            }
                            done.complete(Unit)
                        }
                    }
                } catch (t: Throwable) {
                    lane.pending--
                    if (lane.pending == 0 && lanes[key] === lane) {
                        lanes.remove(key)
                        runCatching { lane.executor.shutdown() }
                    }
                    done.complete(Unit)
                    throw t
                }
            }
            return done
        }
    }

    private data class Credentials(val user: String, val authorization: String, val post: String, val remove: String)

    private val lock = Any()
    private val retireLock = ReentrantLock()
    private val retireChanged = retireLock.newCondition()
    private var retireGeneration = 0L
    private var credentials: Credentials? = null
    private var pendingCleanup: Credentials? = null
    private var user: String? = null
    private var publishedEpoch = 0L
    private var lastSeen = 0L
    private var nextAttempt = 0L
    private var sent = false
    private var closed = false
    private var retiring = false
    private var postInFlight = false
    private var activeCancel: (() -> Unit)? = null
    private var watchdogExecutor: ScheduledExecutorService? = null
    private var closing: CompletableFuture<Unit>? = null

    private fun laneKey(user: String): String =
        if (coordinatorScope.isEmpty()) user else "$coordinatorScope:$user"

    private fun cancelRetirementRetry() {
        retireLock.withLock {
            retireGeneration++
            retireChanged.signalAll()
        }
    }

    private fun isRetirementCurrent(retireGen: Long?): Boolean =
        retireGen == null || retireLock.withLock { retireGeneration == retireGen }

    private fun waitForDeleteRetry(retireGen: Long?, delayMs: Long): Boolean {
        if (delayMs <= 0L) return isRetirementCurrent(retireGen)
        var remainingNs = TimeUnit.MILLISECONDS.toNanos(delayMs)
        retireLock.withLock {
            while (retireGen == null || retireGeneration == retireGen) {
                if (remainingNs <= 0L) return true
                remainingNs = try {
                    retireChanged.awaitNanos(remainingNs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
            return false
        }
    }

    private fun diagnostic(line: String) {
        try {
            report(line)
        } catch (_: Throwable) {
        }
    }

    fun accept(user: String, authorization: String, post: String, remove: String): Boolean {
        if (!isValidXuid(user)) return false
        if (authorization.length > MAX_AUTH_LENGTH || !AUTH_PATTERN.matches(authorization)) return false
        if (!SIGNATURE_PATTERN.matches(post) || !SIGNATURE_PATTERN.matches(remove)) return false

        synchronized(lock) {
            if (closed || (this.user != null && this.user != user) || lifecycle() != Lifecycle.ACTIVE) return false
            val currentTime = now()
            val creds = Credentials(user, authorization, post, remove)
            this.user = user
            this.credentials = creds
            this.lastSeen = currentTime
            if (pendingCleanup != null) {
                sent = true
                pendingCleanup = null
            }
            if (retiring) cancelRetirementRetry()
            ensureWatchdogLocked()
            if (!retiring && !postInFlight && currentTime >= nextAttempt) {
                schedulePostLocked(creds, currentTime)
            }
        }
        return true
    }

    private fun schedulePostLocked(creds: Credentials, currentTime: Long) {
        nextAttempt = currentTime + MIN_REFRESH_MS
        postInFlight = true
        sent = true
        try {
            coordinator.submit(laneKey(creds.user)) { sendPost(creds) }
        } catch (_: Throwable) {
            postInFlight = false
            nextAttempt = 0L
        }
    }

    private fun ensureWatchdogLocked() {
        if (watchdogExecutor != null || watchdogIntervalMs <= 0L) return
        val scheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "xbox-presence-watch").apply { isDaemon = true }
        }
        watchdogExecutor = scheduler
        scheduler.scheduleWithFixedDelay(::watchTick, watchdogIntervalMs, watchdogIntervalMs, TimeUnit.MILLISECONDS)
    }

    internal fun watchTick() {
        val shouldStop: Boolean
        var cancel: (() -> Unit)? = null
        synchronized(lock) {
            if (closed) return
            if (lifecycle() == Lifecycle.REVOKED) {
                shouldStop = true
            } else if (suspended()) {
                if (credentials != null) lastSeen = maxOf(lastSeen, now())
                shouldStop = false
            } else {
                shouldStop = false
                if (credentials != null && !retiring && now() - lastSeen >= HEARTBEAT_TIMEOUT_MS) {
                    cancel = retireLocked()
                }
            }
        }
        if (shouldStop) stopAsync()
        else runCatching { cancel?.invoke() }
    }

    private fun sendPost(creds: Credentials) {
        try {
            val state = synchronized(lock) {
                if (closed || retiring) return
                lifecycle()
            }
            if (state != Lifecycle.ACTIVE) {
                if (state == Lifecycle.UNAVAILABLE) {
                    synchronized(lock) {
                        if (!closed && !retiring) nextAttempt = 0L
                    }
                }
                return
            }
            val result = send("POST", creds, abortable = true)
            if (result != null) {
                val epoch = if (result.status in POST_OK) coordinator.markPublished(laneKey(creds.user)) else 0L
                synchronized(lock) {
                    if (epoch > publishedEpoch) publishedEpoch = epoch
                    if (result.status == 429) {
                        val retryMs = parseRetryAfterMs(result.retryAfter, wallNow())
                        val backoff = maxOf(THROTTLE_MIN_MS, retryMs.coerceIn(0L, THROTTLE_MAX_MS))
                        nextAttempt = now() + backoff
                    } else if (result.status >= 500) {
                        nextAttempt = now() + SERVER_ERROR_BACKOFF_MS
                    }
                }
            }
        } finally {
            synchronized(lock) {
                activeCancel = null
                postInFlight = false
            }
        }
    }

    private fun sendDeleteWithRetry(creds: Credentials, retireGen: Long?, expectedPublishedEpoch: Long): Boolean {
        val key = laneKey(creds.user)
        val attempts = deleteMaxAttempts.coerceAtLeast(1)
        for (attempt in 1..attempts) {
            if (!isRetirementCurrent(retireGen)) return false
            if (coordinator.latestPublished(key) > expectedPublishedEpoch) return true
            val result = send("DELETE", creds, abortable = false)
            if (result != null && result.status in DELETE_OK) return true
            if (result != null && result.status in 400..499 && result.status != 408 && result.status != 429) return true
            if (attempt >= attempts) return false
            val delayMs = if (result?.status == 429) {
                val retryAfterMs = parseRetryAfterMs(result.retryAfter, wallNow())
                if (retryAfterMs > deleteMaxRetryDelayMs) return false
                maxOf(deleteRetryDelayMs, retryAfterMs)
            } else {
                deleteRetryDelayMs * attempt
            }
            if (!waitForDeleteRetry(retireGen, delayMs)) return false
        }
        return false
    }

    private fun send(method: String, creds: Credentials, abortable: Boolean): HttpResult? {
        val action = if (method == "POST") "update" else "cleanup"
        return try {
            val headers = linkedMapOf(
                "Authorization" to creds.authorization,
                "Signature" to if (method == "POST") creds.post else creds.remove,
                "x-xbl-contract-version" to "3",
                "Content-Type" to "application/json",
            )
            val body = if (method == "POST") BODY_BYTES else null
            val result = request(presenceUrl(creds.user), method, headers, body) { cancel ->
                if (!abortable) return@request
                val abortNow: Boolean
                synchronized(lock) {
                    abortNow = cancel != null && (closed || retiring)
                    activeCancel = if (abortNow) null else cancel
                }
                if (abortNow) {
                    runCatching { cancel?.invoke() }
                    throw IOException("cancelled")
                }
            }
            val success = if (method == "POST") result.status in POST_OK else result.status in DELETE_OK
            diagnostic("Xbox title presence $action: HTTP ${result.status}${if (success) "" else " (not confirmed)"}.")
            result
        } catch (_: Throwable) {
            diagnostic("Xbox title presence $action was not confirmed.")
            null
        }
    }

    private fun retireLocked(): (() -> Unit)? {
        val creds = credentials
        val wasSent = sent
        val expectedEpoch = publishedEpoch
        val cancel = activeCancel
        credentials = null
        sent = false
        val currentUser = creds?.user ?: user ?: return cancel
        if (!wasSent && !postInFlight) return cancel
        val retireGen = retireLock.withLock { retireGeneration }
        retiring = true
        try {
            coordinator.submit(laneKey(currentUser)) {
                var confirmed = true
                try {
                    if (wasSent && creds != null) {
                        val effectiveEpoch = synchronized(lock) { maxOf(expectedEpoch, publishedEpoch) }
                        confirmed = sendDeleteWithRetry(creds, retireGen, effectiveEpoch)
                    }
                } finally {
                    synchronized(lock) {
                        retiring = false
                        val pending = credentials
                        if (!confirmed) {
                            if (pending != null) sent = true
                            else if (wasSent && creds != null) pendingCleanup = creds
                        }
                        val currentTime = now()
                        if (!closed && pending != null && !postInFlight && currentTime >= nextAttempt && lifecycle() == Lifecycle.ACTIVE) {
                            schedulePostLocked(pending, currentTime)
                        }
                    }
                }
            }
        } catch (_: Throwable) {
            retiring = false
            if (wasSent && creds != null && credentials == null) {
                pendingCleanup = creds
            }
        }
        return cancel
    }

    internal fun awaitIdle(timeoutMs: Long = 3_000L): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (true) {
            val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            if (remainingMs <= 0L) return false
            val future: Future<Unit> = synchronized(lock) {
                if (closed) {
                    closing ?: return true
                } else if (!postInFlight && !retiring) {
                    return true
                } else {
                    val currentUser = user ?: return true
                    coordinator.submit(laneKey(currentUser)) {}
                }
            }
            if (runCatching { future.get(remainingMs, TimeUnit.MILLISECONDS); true }.isFailure) return false
            synchronized(lock) {
                if (closed || (!postInFlight && !retiring)) return true
            }
        }
    }

    fun stopAsync(): Future<Unit> {
        val cancel: (() -> Unit)?
        val watch: ScheduledExecutorService?
        val done: CompletableFuture<Unit>
        synchronized(lock) {
            closing?.let { return it }
            closed = true
            val creds = credentials ?: pendingCleanup
            val wasSent = sent || pendingCleanup != null
            val expectedEpoch = publishedEpoch
            val currentUser = creds?.user ?: user
            cancel = activeCancel
            watch = watchdogExecutor
            credentials = null
            pendingCleanup = null
            sent = false
            watchdogExecutor = null
            done = if (currentUser == null || (!wasSent && !postInFlight && !retiring)) {
                CompletableFuture.completedFuture(Unit)
            } else {
                try {
                    coordinator.submit(laneKey(currentUser)) {
                        val deferred = synchronized(lock) {
                            val saved = pendingCleanup
                            pendingCleanup = null
                            saved
                        }
                        val finalCreds = if (wasSent && creds != null) creds else deferred
                        if (finalCreds != null) {
                            val effectiveEpoch = synchronized(lock) { maxOf(expectedEpoch, publishedEpoch) }
                            sendDeleteWithRetry(finalCreds, retireGen = null, effectiveEpoch)
                        }
                    }
                } catch (_: Throwable) {
                    CompletableFuture.completedFuture(Unit)
                }
            }
            closing = done
        }
        runCatching { watch?.shutdownNow() }
        runCatching { cancel?.invoke() }
        return done
    }

    fun stop(timeoutMs: Long = TIMEOUT_MS.toLong() + 2_000L) {
        runCatching { stopAsync().get(timeoutMs, TimeUnit.MILLISECONDS) }
    }

    companion object {
        const val BODY = "{\"state\":\"active\"}"
        private val BODY_BYTES = BODY.toByteArray(Charsets.UTF_8)
        private const val TIMEOUT_MS = 8_000
        private const val MAX_AUTH_LENGTH = 8_192
        private const val MIN_REFRESH_MS = 30_000L
        private const val HEARTBEAT_TIMEOUT_MS = 90_000L
        private const val THROTTLE_MIN_MS = 300_000L
        private const val THROTTLE_MAX_MS = 86_400_000L
        private const val SERVER_ERROR_BACKOFF_MS = 60_000L
        private const val DELETE_MAX_ATTEMPTS = 3
        private const val DELETE_RETRY_DELAY_MS = 2_000L
        private const val DELETE_MAX_RETRY_DELAY_MS = 10_000L
        private val POST_OK = setOf(200, 201)
        private val DELETE_OK = setOf(200, 204, 404)
        private val XUID_PATTERN = Regex("^[1-9][0-9]{0,19}$")
        private val AUTH_PATTERN = Regex("^XBL3\\.0 x=[A-Za-z0-9_-]{1,128};[\\x21-\\x7e]{1,8000}$")
        private val SIGNATURE_PATTERN = Regex("^[A-Za-z0-9+/]{102}==$")
        private val RETRY_SECONDS = Regex("^\\d{1,6}$")

        fun presenceUrl(user: String): String =
            "https://userpresence.xboxlive.com/users/xuid($user)/devices/current/titles/current"

        fun isValidXuid(value: String): Boolean =
            XUID_PATTERN.matches(value) && value.toULongOrNull() != null

        internal fun parseRetryAfterMs(header: String?, wallNowMs: Long): Long {
            val value = header?.trim().orEmpty()
            if (value.isEmpty()) return 0L
            if (RETRY_SECONDS.matches(value)) return value.toLong() * 1_000L
            val parsed = runCatching {
                ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
            }.getOrNull() ?: return 0L
            return (parsed - wallNowMs).coerceAtLeast(0L)
        }

        private fun defaultRequest(
            url: String,
            method: String,
            headers: Map<String, String>,
            body: ByteArray?,
            registerCancel: ((() -> Unit)?) -> Unit,
        ): HttpResult {
            val connection = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                instanceFollowRedirects = false
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                headers.forEach { (name, value) -> setRequestProperty(name, value) }
                if (body != null) {
                    doOutput = true
                    setFixedLengthStreamingMode(body.size)
                } else {
                    doOutput = false
                }
            }
            val cancelled = AtomicBoolean(false)
            registerCancel {
                cancelled.set(true)
                runCatching { connection.disconnect() }
            }
            try {
                if (cancelled.get()) throw IOException("cancelled")
                if (body != null) {
                    connection.outputStream.use { it.write(body) }
                }
                if (cancelled.get()) throw IOException("cancelled")
                val status = connection.responseCode
                val retryAfter = if (status == 429) connection.getHeaderField("Retry-After") else null
                runCatching { (if (status < 400) connection.inputStream else connection.errorStream)?.close() }
                return HttpResult(status, retryAfter)
            } finally {
                registerCancel(null)
                runCatching { connection.disconnect() }
            }
        }
    }
}
