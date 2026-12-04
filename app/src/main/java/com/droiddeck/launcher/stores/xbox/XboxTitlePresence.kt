package com.droiddeck.launcher.stores.xbox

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

internal class XboxTitlePresence(
    private val current: () -> Boolean,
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
) {
    internal data class HttpResult(val status: Int, val retryAfter: String? = null)

    private data class Credentials(val user: String, val authorization: String, val post: String, val remove: String)

    private val lock = Any()
    private var credentials: Credentials? = null
    private var user: String? = null
    private var lastSeen = 0L
    private var nextAttempt = 0L
    private var sent = false
    private var closed = false
    private var retiring = false
    private var postInFlight = false
    private var activeCancel: (() -> Unit)? = null
    private var httpExecutor: ExecutorService? = null
    private var watchdogExecutor: ScheduledExecutorService? = null
    private var closing: CompletableFuture<Unit>? = null

    private fun diagnostic(line: String) {
        try {
            report(line)
        } catch (_: Throwable) {
            // Optional presence must not fail a game because its log is unavailable.
        }
    }

    fun accept(user: String, authorization: String, post: String, remove: String): Boolean {
        if (!isValidXuid(user)) return false
        if (authorization.length > MAX_AUTH_LENGTH || !AUTH_PATTERN.matches(authorization)) return false
        if (!SIGNATURE_PATTERN.matches(post) || !SIGNATURE_PATTERN.matches(remove)) return false

        val toSend: Credentials?
        val exec: ExecutorService?
        synchronized(lock) {
            if (closed || retiring || !current() || (this.user != null && this.user != user)) return false
            val currentTime = now()
            val creds = Credentials(user, authorization, post, remove)
            this.user = user
            this.credentials = creds
            this.lastSeen = currentTime
            ensureWatchdogLocked()
            if (!postInFlight && currentTime >= nextAttempt) {
                nextAttempt = currentTime + MIN_REFRESH_MS
                postInFlight = true
                // Even a timed-out POST may have reached Xbox Live, so still clean it up on exit.
                sent = true
                toSend = creds
                exec = ensureHttpExecutorLocked()
            } else {
                toSend = null
                exec = null
            }
        }
        if (toSend != null && exec != null) {
            exec.execute { sendPost(toSend) }
        }
        return true
    }

    private fun ensureHttpExecutorLocked(): ExecutorService {
        return httpExecutor ?: Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "xbox-presence-http").apply { isDaemon = true }
        }.also { httpExecutor = it }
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
        val shouldRetire: Boolean
        synchronized(lock) {
            if (closed) return
            if (!current()) {
                shouldStop = true
                shouldRetire = false
            } else if (suspended()) {
                if (credentials != null) lastSeen = maxOf(lastSeen, now())
                shouldStop = false
                shouldRetire = false
            } else {
                shouldStop = false
                shouldRetire = credentials != null && !retiring && now() - lastSeen >= HEARTBEAT_TIMEOUT_MS
            }
        }
        if (shouldStop) stopAsync()
        else if (shouldRetire) retire()
    }

    private fun sendPost(creds: Credentials) {
        try {
            synchronized(lock) {
                if (closed || retiring) return
            }
            val result = send("POST", creds, abortable = true)
            if (result != null) {
                synchronized(lock) {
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
                    activeCancel = cancel
                    abortNow = cancel != null && (closed || retiring)
                }
                if (abortNow) runCatching { cancel?.invoke() }
            }
            val success = if (method == "POST") result.status in POST_OK else result.status in DELETE_OK
            // Never log responses, tokens, signatures or account identifiers.
            diagnostic("Xbox title presence $action: HTTP ${result.status}${if (success) "" else " (not confirmed)"}.")
            result
        } catch (_: Throwable) {
            diagnostic("Xbox title presence $action was not confirmed.")
            null
        }
    }

    private fun retire() {
        val creds: Credentials?
        val wasSent: Boolean
        val cancel: (() -> Unit)?
        val exec: ExecutorService?
        synchronized(lock) {
            if (retiring || closed) return
            retiring = true
            creds = credentials
            wasSent = sent
            cancel = activeCancel
            credentials = null
            sent = false
            exec = if (wasSent && creds != null) ensureHttpExecutorLocked() else httpExecutor
        }
        runCatching { cancel?.invoke() }
        if (exec == null) {
            synchronized(lock) { retiring = false }
            return
        }
        exec.execute {
            try {
                if (wasSent && creds != null) send("DELETE", creds, abortable = false)
            } finally {
                synchronized(lock) { retiring = false }
            }
        }
    }

    fun stopAsync(): Future<Unit> {
        val creds: Credentials?
        val wasSent: Boolean
        val cancel: (() -> Unit)?
        val watch: ScheduledExecutorService?
        val exec: ExecutorService?
        val done: CompletableFuture<Unit>
        synchronized(lock) {
            closing?.let { return it }
            closed = true
            creds = credentials
            wasSent = sent
            cancel = activeCancel
            watch = watchdogExecutor
            exec = httpExecutor
            credentials = null
            sent = false
            watchdogExecutor = null
            httpExecutor = null
            done = CompletableFuture()
            closing = done
        }
        runCatching { watch?.shutdownNow() }
        runCatching { cancel?.invoke() }
        if (exec == null) {
            done.complete(Unit)
            return done
        }
        try {
            exec.execute {
                try {
                    if (wasSent && creds != null) send("DELETE", creds, abortable = false)
                } finally {
                    done.complete(Unit)
                }
            }
        } catch (_: Throwable) {
            done.complete(Unit)
        } finally {
            runCatching { exec.shutdown() }
        }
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
            registerCancel { runCatching { connection.disconnect() } }
            try {
                if (body != null) {
                    connection.outputStream.use { it.write(body) }
                }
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
