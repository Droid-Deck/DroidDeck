package com.droiddeck.launcher.stores.xbox

import com.droiddeck.launcher.stores.StoreAccounts
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class XboxTitlePresenceTest {
    private val auth = "XBL3.0 x=synthetic;synthetic-token"
    private val postSig = "A".repeat(102) + "=="
    private val removeSig = "B".repeat(102) + "=="

    private data class Call(val url: String, val method: String, val headers: Map<String, String>, val body: String?)

    private fun awaitCalls(calls: List<*>, expected: Int, timeoutMs: Long = 3_000L) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            if (calls.size >= expected) return
            Thread.sleep(10)
        }
        assertEquals(expected, calls.size)
    }

    @Test fun sendsRunningTitlePostAndDrainsDeleteOnStopWithoutLeakingSecrets() {
        val calls = Collections.synchronizedList(ArrayList<Call>())
        val logs = Collections.synchronizedList(ArrayList<String>())
        val presence = XboxTitlePresence(
            current = { true },
            report = { logs.add(it) },
            request = { url, method, headers, body, _ ->
                calls.add(Call(url, method, headers, body?.toString(Charsets.UTF_8)))
                XboxTitlePresence.HttpResult(if (method == "POST") 200 else 204)
            },
            now = { 1_000L },
            watchdogIntervalMs = 0L,
        )
        assertTrue(presence.accept("42", auth, postSig, removeSig))
        awaitCalls(calls, 1)
        assertEquals(XboxTitlePresence.presenceUrl("42"), calls[0].url)
        assertEquals("POST", calls[0].method)
        assertEquals(XboxTitlePresence.BODY, calls[0].body)
        assertEquals(
            mapOf(
                "Authorization" to auth,
                "Signature" to postSig,
                "x-xbl-contract-version" to "3",
                "Content-Type" to "application/json",
            ),
            calls[0].headers,
        )

        presence.stop()
        assertEquals(2, calls.size)
        assertEquals("DELETE", calls[1].method)
        assertNull(calls[1].body)
        assertEquals(removeSig, calls[1].headers["Signature"])
        assertEquals(auth, calls[1].headers["Authorization"])

        presence.stop()
        assertEquals(2, calls.size)
        assertFalse(presence.accept("42", auth, postSig, removeSig))

        val joinedLogs = logs.joinToString("\n")
        assertTrue(joinedLogs.contains("HTTP 200."))
        assertTrue(joinedLogs.contains("HTTP 204."))
        for (secret in listOf("synthetic", "XBL3", "42", "AAAA", "BBBB")) {
            assertFalse("Log leaked $secret: $joinedLogs", joinedLogs.contains(secret))
        }
    }

    @Test fun rejectsMalformedInjectedAndMismatchedCredentialsWithoutNetworkCall() {
        val calls = AtomicInteger(0)
        val presence = XboxTitlePresence(
            current = { true },
            request = { _, _, _, _, _ -> calls.incrementAndGet(); XboxTitlePresence.HttpResult(200) },
            now = { 1_000L },
            watchdogIntervalMs = 0L,
        )
        try {
            for (badUser in listOf("", "0", "-1", "042", "42/foo", "18446744073709551616")) {
                assertFalse(badUser, presence.accept(badUser, auth, postSig, removeSig))
            }
            for (badAuth in listOf("Bearer social", "$auth\r\nInjected: 1", "$auth\u0000", "XBL3.0 x=;token", "XBL3.0 x=u;tok en")) {
                assertFalse(badAuth, presence.accept("42", badAuth, postSig, removeSig))
            }
            for (badSig in listOf("", postSig + "A", postSig.drop(1), postSig.replaceFirst('A', '\n'))) {
                assertFalse(badSig, presence.accept("42", auth, badSig, removeSig))
                assertFalse(badSig, presence.accept("42", auth, postSig, badSig))
            }
            assertEquals(0, calls.get())

            assertTrue(presence.accept("42", auth, postSig, removeSig))
            assertFalse(presence.accept("43", auth, postSig, removeSig))
        } finally {
            presence.stop()
        }
    }

    @Test fun deduplicatesRapidRefreshesAndUsesFreshSignatures() {
        val time = AtomicLong(1_000L)
        val calls = Collections.synchronizedList(ArrayList<Call>())
        val presence = XboxTitlePresence(
            current = { true },
            request = { url, method, headers, body, _ ->
                calls.add(Call(url, method, headers, body?.toString(Charsets.UTF_8)))
                XboxTitlePresence.HttpResult(200)
            },
            now = { time.get() },
            watchdogIntervalMs = 0L,
        )
        assertTrue(presence.accept("42", auth, postSig, removeSig))
        assertTrue(presence.awaitIdle())
        assertEquals(1, calls.size)
        repeat(10) { assertTrue(presence.accept("42", auth, postSig, removeSig)) }
        assertTrue(presence.awaitIdle())
        assertEquals(1, calls.size)

        time.addAndGet(60_000L)
        val nextPost = "C".repeat(102) + "=="
        val nextRemove = "D".repeat(102) + "=="
        assertTrue(presence.accept("42", auth, nextPost, nextRemove))
        assertTrue(presence.awaitIdle())
        assertEquals(2, calls.size)
        assertEquals(nextPost, calls[1].headers["Signature"])

        presence.stop()
        assertEquals(3, calls.size)
        assertEquals("DELETE", calls[2].method)
        assertEquals(nextRemove, calls[2].headers["Signature"])
    }

    @Test fun retiresAfterHeartbeatInactivityRespectsSuspensionAndResumesForSameUser() {
        val time = AtomicLong(1_000L)
        val suspended = AtomicBoolean(true)
        val calls = Collections.synchronizedList(ArrayList<Call>())
        val presence = XboxTitlePresence(
            current = { true },
            suspended = { suspended.get() },
            request = { url, method, headers, body, _ ->
                calls.add(Call(url, method, headers, body?.toString(Charsets.UTF_8)))
                XboxTitlePresence.HttpResult(if (method == "POST") 200 else 204)
            },
            now = { time.get() },
            watchdogIntervalMs = 0L,
        )
        assertTrue(presence.accept("42", auth, postSig, removeSig))
        assertTrue(presence.awaitIdle())
        assertEquals(1, calls.size)

        time.addAndGet(120_000L)
        presence.watchTick()
        assertTrue(presence.awaitIdle())
        assertEquals(1, calls.size)

        suspended.set(false)
        time.addAndGet(90_000L)
        presence.watchTick()
        assertTrue(presence.awaitIdle())
        assertEquals(listOf("POST", "DELETE"), calls.map { it.method })

        assertFalse(presence.accept("43", auth, postSig, removeSig))
        assertTrue(presence.accept("42", auth, postSig, removeSig))
        assertTrue(presence.awaitIdle())
        assertEquals(listOf("POST", "DELETE", "POST"), calls.map { it.method })

        presence.stop()
        assertEquals(listOf("POST", "DELETE", "POST", "DELETE"), calls.map { it.method })
    }

    @Test fun revokesWhenSessionOrAccountChangesAndAbortsInFlightPost() {
        val current = AtomicBoolean(true)
        val postStarted = CountDownLatch(1)
        val postCancelled = CountDownLatch(1)
        val methods = Collections.synchronizedList(ArrayList<String>())
        val presence = XboxTitlePresence(
            current = { current.get() },
            request = { _, method, _, _, registerCancel ->
                methods.add(method)
                if (method == "POST") {
                    registerCancel { postCancelled.countDown() }
                    postStarted.countDown()
                    postCancelled.await(3, TimeUnit.SECONDS)
                    throw java.io.IOException("aborted")
                }
                XboxTitlePresence.HttpResult(204)
            },
            now = { 1_000L },
            watchdogIntervalMs = 0L,
        )
        assertTrue(presence.accept("42", auth, postSig, removeSig))
        assertTrue(postStarted.await(3, TimeUnit.SECONDS))

        current.set(false)
        assertFalse(presence.accept("43", auth, postSig, removeSig))
        presence.watchTick()
        assertTrue(postCancelled.await(3, TimeUnit.SECONDS))
        presence.stop()
        assertEquals(listOf("POST", "DELETE"), methods)
    }

    @Test fun honors429ThrottleAnd500BackoffAndContainsErrors() {
        val time = AtomicLong(1_000L)
        val statusToReturn = AtomicInteger(429)
        val retryAfter = arrayOf<String?>("900")
        val calls = Collections.synchronizedList(ArrayList<Call>())
        val logs = Collections.synchronizedList(ArrayList<String>())
        val presence = XboxTitlePresence(
            current = { true },
            report = { logs.add(it) },
            request = { url, method, headers, body, _ ->
                calls.add(Call(url, method, headers, body?.toString(Charsets.UTF_8)))
                if (statusToReturn.get() < 0) throw RuntimeException("secret-token synthetic-account")
                XboxTitlePresence.HttpResult(statusToReturn.get(), if (statusToReturn.get() == 429) retryAfter[0] else null)
            },
            now = { time.get() },
            watchdogIntervalMs = 0L,
            deleteRetryDelayMs = 0L,
        )
        assertTrue(presence.accept("42", auth, postSig, removeSig))
        assertTrue(presence.awaitIdle())
        assertEquals(1, calls.size)

        time.addAndGet(300_000L)
        assertTrue(presence.accept("42", auth, postSig, removeSig))
        assertTrue(presence.awaitIdle())
        assertEquals(1, calls.size)

        time.addAndGet(600_000L)
        statusToReturn.set(500)
        assertTrue(presence.accept("42", auth, postSig, removeSig))
        assertTrue(presence.awaitIdle())
        assertEquals(2, calls.size)

        time.addAndGet(30_000L)
        assertTrue(presence.accept("42", auth, postSig, removeSig))
        assertTrue(presence.awaitIdle())
        assertEquals(2, calls.size)

        time.addAndGet(30_000L)
        statusToReturn.set(-1)
        assertTrue(presence.accept("42", auth, postSig, removeSig))
        assertTrue(presence.awaitIdle())
        assertEquals(3, calls.size)

        presence.stop()
        assertEquals(6, calls.size)
        assertEquals(listOf("POST", "POST", "POST", "DELETE", "DELETE", "DELETE"), calls.map { it.method })
        val joined = logs.joinToString("\n")
        assertFalse(joined.contains("secret-token"))
        assertFalse(joined.contains("synthetic-account"))
        assertTrue(joined.contains("not confirmed"))
    }

    @Test fun idleLaunchNeverContactsNetworkAndLoggingFailureNeverBreaksStop() {
        val calls = AtomicInteger(0)
        val idle = XboxTitlePresence(
            current = { true },
            request = { _, _, _, _, _ -> calls.incrementAndGet(); XboxTitlePresence.HttpResult(200) },
            watchdogIntervalMs = 0L,
        )
        idle.stop()
        assertEquals(0, calls.get())

        val postStarted = CountDownLatch(1)
        val throwingLog = XboxTitlePresence(
            current = { true },
            report = { throw IllegalStateException("log unavailable") },
            request = { _, method, _, _, _ ->
                calls.incrementAndGet()
                if (method == "POST") postStarted.countDown()
                XboxTitlePresence.HttpResult(200)
            },
            now = { 1_000L },
            watchdogIntervalMs = 0L,
        )
        assertTrue(throwingLog.accept("42", auth, postSig, removeSig))
        assertTrue(postStarted.await(3, TimeUnit.SECONDS))
        throwingLog.stop()
        assertEquals(2, calls.get())
    }

    @Test fun loopbackBridgeValidatesProtocolHandlesInvitesAndDrainsHttpDelete() {
        val received = Collections.synchronizedList(ArrayList<String>())
        val httpServer = ServerSocket(0, 8, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
        val httpRunning = AtomicBoolean(true)
        val httpThread = Thread {
            while (httpRunning.get()) {
                val client = try { httpServer.accept() } catch (_: Exception) { break }
                try {
                    client.soTimeout = 3_000
                    val reader = client.getInputStream().bufferedReader(Charsets.US_ASCII)
                    val requestLine = reader.readLine() ?: continue
                    var contentLength = 0
                    val headers = HashMap<String, String>()
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        val colon = line.indexOf(':')
                        if (colon > 0) {
                            val name = line.substring(0, colon).trim().lowercase()
                            val value = line.substring(colon + 1).trim()
                            headers[name] = value
                            if (name == "content-length") contentLength = value.toInt()
                        }
                    }
                    val body = if (contentLength > 0) CharArray(contentLength).also {
                        var read = 0
                        while (read < contentLength) {
                            val n = reader.read(it, read, contentLength - read)
                            if (n < 0) break
                            read += n
                        }
                    }.concatToString() else ""
                    val code = if (requestLine.startsWith("DELETE ")) "204 No Content" else "201 Created"
                    received.add("$requestLine|${headers["authorization"]}|${headers["signature"]}|${headers["x-xbl-contract-version"]}|$body")
                    client.getOutputStream().write("HTTP/1.1 $code\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    client.getOutputStream().flush()
                } catch (_: Exception) {
                } finally {
                    runCatching { client.close() }
                }
            }
        }.apply { isDaemon = true; start() }

        val presence = XboxTitlePresence(
            current = { true },
            request = { url, method, headers, body, registerCancel ->
                assertEquals(XboxTitlePresence.presenceUrl("42"), url)
                val path = java.net.URI(url).rawPath
                val localUrl = "http://127.0.0.1:${httpServer.localPort}$path"
                val conn = (java.net.URL(localUrl).openConnection() as java.net.HttpURLConnection).apply {
                    requestMethod = method
                    instanceFollowRedirects = false
                    connectTimeout = 3_000
                    readTimeout = 3_000
                    headers.forEach { (k, v) -> setRequestProperty(k, v) }
                    if (body != null) {
                        doOutput = true
                        setFixedLengthStreamingMode(body.size)
                    } else {
                        doOutput = false
                    }
                }
                registerCancel { runCatching { conn.disconnect() } }
                try {
                    if (body != null) conn.outputStream.use { it.write(body) }
                    val status = conn.responseCode
                    runCatching { (if (status < 400) conn.inputStream else conn.errorStream)?.close() }
                    XboxTitlePresence.HttpResult(status)
                } finally {
                    registerCancel(null)
                    runCatching { conn.disconnect() }
                }
            },
            now = { 1_000L },
            watchdogIntervalMs = 0L,
        )
        val bridge = XboxPresenceBridge("123", { true }, presence)
        try {
            Socket("127.0.0.1", bridge.port).use { bad ->
                bad.soTimeout = 2_000
                bad.getOutputStream().write(("0".repeat(64) + "NXSI").toByteArray(Charsets.US_ASCII) + byteArrayOf(4, 0, 0, 0, 0, 0, 0, 0))
                val reply = runCatching { bad.getInputStream().read() }.getOrElse { e ->
                    if (e is java.net.SocketException) -1 else throw e
                }
                assertEquals(-1, reply)
            }

            assertEquals(XboxPresenceBridge.S_OK, sendNxsi(bridge.port, bridge.key, listOf("presence-ready")))
            assertEquals(XboxPresenceBridge.E_INVALIDARG, sendNxsi(bridge.port, bridge.key, listOf("presence", "42", "999", auth, postSig, removeSig)))
            assertEquals(XboxPresenceBridge.E_ACCESSDENIED, sendNxsi(bridge.port, bridge.key, listOf("hello-events", "42", "123")))
            assertEquals(XboxPresenceBridge.E_NOTIMPL, sendNxsi(bridge.port, bridge.key, listOf("hello", "42", "123")))
            assertEquals(XboxPresenceBridge.S_OK, sendNxsi(bridge.port, bridge.key, listOf("presence", "42", "123", auth, postSig, removeSig)))

            awaitCalls(received, 1)
            bridge.stopAndAwait()
            awaitCalls(received, 2)
            assertEquals(2, received.size)
            assertEquals("POST /users/xuid(42)/devices/current/titles/current HTTP/1.1|$auth|$postSig|3|{\"state\":\"active\"}", received[0])
            assertEquals("DELETE /users/xuid(42)/devices/current/titles/current HTTP/1.1|$auth|$removeSig|3|", received[1])
        } finally {
            bridge.stopAndAwait()
            httpRunning.set(false)
            runCatching { httpServer.close() }
            httpThread.join(1_000)
        }
    }

    @Test fun stopAwaitsQueuedRetirementDeleteWithoutDroppingIt() {
        val time = AtomicLong(1_000L)
        val deleteStarted = CountDownLatch(1)
        val releaseDelete = CountDownLatch(1)
        val methods = Collections.synchronizedList(ArrayList<String>())
        val presence = XboxTitlePresence(
            current = { true },
            request = { _, method, _, _, _ ->
                methods.add(method)
                if (method == "DELETE") {
                    deleteStarted.countDown()
                    releaseDelete.await()
                }
                XboxTitlePresence.HttpResult(if (method == "POST") 200 else 204)
            },
            now = { time.get() },
            watchdogIntervalMs = 0L,
        )
        try {
            assertTrue(presence.accept("42", auth, postSig, removeSig))
            assertTrue(presence.awaitIdle())

            time.addAndGet(90_000L)
            presence.watchTick()
            val stopFuture = presence.stopAsync()
            assertTrue(deleteStarted.await(3, TimeUnit.SECONDS))
            assertFalse(stopFuture.isDone)
            releaseDelete.countDown()
            stopFuture.get(3, TimeUnit.SECONDS)
            assertEquals(listOf("POST", "DELETE"), methods)
        } finally {
            releaseDelete.countDown()
            presence.stop()
        }
    }

    @Test fun temporaryCredentialUnavailabilityPausesWithoutClosingAndResumesOnRecovery() {
        val time = AtomicLong(1_000L)
        val state = java.util.concurrent.atomic.AtomicReference(XboxTitlePresence.Lifecycle.ACTIVE)
        val calls = Collections.synchronizedList(ArrayList<Call>())
        val presence = XboxTitlePresence(
            lifecycle = { state.get() },
            request = { url, method, headers, body, _ ->
                calls.add(Call(url, method, headers, body?.toString(Charsets.UTF_8)))
                XboxTitlePresence.HttpResult(if (method == "POST") 200 else 204)
            },
            now = { time.get() },
            watchdogIntervalMs = 0L,
        )
        try {
            assertTrue(presence.accept("42", auth, postSig, removeSig))
            assertTrue(presence.awaitIdle())
            assertEquals(listOf("POST"), calls.map { it.method })

            state.set(XboxTitlePresence.Lifecycle.UNAVAILABLE)
            time.addAndGet(30_000L)
            presence.watchTick()
            assertFalse(presence.accept("42", auth, postSig, removeSig))
            assertTrue(presence.awaitIdle())
            assertEquals(listOf("POST"), calls.map { it.method })

            state.set(XboxTitlePresence.Lifecycle.ACTIVE)
            time.addAndGet(30_000L)
            val nextPost = "C".repeat(102) + "=="
            val nextRemove = "D".repeat(102) + "=="
            assertTrue(presence.accept("42", auth, nextPost, nextRemove))
            assertTrue(presence.awaitIdle())
            assertEquals(listOf("POST", "POST"), calls.map { it.method })
            assertEquals(nextPost, calls[1].headers["Signature"])

            state.set(XboxTitlePresence.Lifecycle.REVOKED)
            presence.watchTick()
            assertTrue(presence.awaitIdle())
            assertFalse(presence.accept("42", auth, nextPost, nextRemove))
            assertEquals(listOf("POST", "POST", "DELETE"), calls.map { it.method })
            assertEquals(nextRemove, calls[2].headers["Signature"])
        } finally {
            presence.stop()
        }
    }

    @Test fun retainsSameUserHeartbeatDuringRetirementAndPostsAfterDelete() {
        val time = AtomicLong(1_000L)
        val deleteStarted = CountDownLatch(1)
        val releaseDelete = CountDownLatch(1)
        val calls = Collections.synchronizedList(ArrayList<Call>())
        val presence = XboxTitlePresence(
            current = { true },
            request = { url, method, headers, body, _ ->
                calls.add(Call(url, method, headers, body?.toString(Charsets.UTF_8)))
                if (method == "DELETE" && calls.size == 2) {
                    deleteStarted.countDown()
                    releaseDelete.await()
                }
                XboxTitlePresence.HttpResult(if (method == "POST") 200 else 204)
            },
            now = { time.get() },
            watchdogIntervalMs = 0L,
        )
        try {
            assertTrue(presence.accept("42", auth, postSig, removeSig))
            assertTrue(presence.awaitIdle())

            time.addAndGet(90_000L)
            presence.watchTick()
            assertTrue(deleteStarted.await(3, TimeUnit.SECONDS))

            val nextPost = "C".repeat(102) + "=="
            val nextRemove = "D".repeat(102) + "=="
            assertFalse(presence.accept("43", auth, nextPost, nextRemove))
            assertTrue(presence.accept("42", auth, nextPost, nextRemove))

            releaseDelete.countDown()
            assertTrue(presence.awaitIdle())
            assertEquals(listOf("POST", "DELETE", "POST"), calls.map { it.method })
            assertEquals(nextPost, calls[2].headers["Signature"])

            presence.stop()
            assertEquals(listOf("POST", "DELETE", "POST", "DELETE"), calls.map { it.method })
            assertEquals(nextRemove, calls[3].headers["Signature"])
        } finally {
            releaseDelete.countDown()
            presence.stop()
        }
    }

    @Test fun skipsQueuedPostWhenLeaseRevokedBeforeDispatch() {
        val checks = AtomicInteger(0)
        val methods = Collections.synchronizedList(ArrayList<String>())
        val presence = XboxTitlePresence(
            lifecycle = {
                if (checks.incrementAndGet() == 1) XboxTitlePresence.Lifecycle.ACTIVE
                else XboxTitlePresence.Lifecycle.REVOKED
            },
            request = { _, method, _, _, _ ->
                methods.add(method)
                XboxTitlePresence.HttpResult(204)
            },
            now = { 1_000L },
            watchdogIntervalMs = 0L,
        )
        assertTrue(presence.accept("42", auth, postSig, removeSig))
        assertTrue(presence.awaitIdle())
        assertEquals(emptyList<String>(), methods)
        presence.stop()
        assertEquals(emptyList<String>(), methods)
    }

    @Test fun abortsPostBeforeConnectWhenStoppedBeforeCancelRegistration() {
        val enteredPost = CountDownLatch(1)
        val proceedToRegister = CountDownLatch(1)
        val postConnected = AtomicBoolean(false)
        val cancelInvoked = AtomicBoolean(false)
        val methods = Collections.synchronizedList(ArrayList<String>())
        val presence = XboxTitlePresence(
            current = { true },
            request = { _, method, _, _, registerCancel ->
                methods.add(method)
                if (method == "POST") {
                    enteredPost.countDown()
                    assertTrue(proceedToRegister.await(3, TimeUnit.SECONDS))
                    registerCancel { cancelInvoked.set(true) }
                    postConnected.set(true)
                }
                XboxTitlePresence.HttpResult(if (method == "POST") 200 else 204)
            },
            now = { 1_000L },
            watchdogIntervalMs = 0L,
        )
        assertTrue(presence.accept("42", auth, postSig, removeSig))
        assertTrue(enteredPost.await(3, TimeUnit.SECONDS))

        val stopFuture = presence.stopAsync()
        proceedToRegister.countDown()
        stopFuture.get(3, TimeUnit.SECONDS)

        assertTrue(cancelInvoked.get())
        assertFalse(postConnected.get())
        assertEquals(listOf("POST", "DELETE"), methods)
    }

    @Test fun bridgeDropsTricklingClientWhenFrameDeadlineExpires() {
        val presence = XboxTitlePresence(
            current = { true },
            request = { _, _, _, _, _ -> XboxTitlePresence.HttpResult(200) },
            watchdogIntervalMs = 0L,
        )
        val bridge = XboxPresenceBridge("123", { true }, presence, frameTimeoutMs = 250L)
        try {
            val started = System.nanoTime()
            Socket("127.0.0.1", bridge.port).use { slow ->
                slow.soTimeout = 2_000
                val out = slow.getOutputStream()
                val header = (bridge.key + "NXSI").toByteArray(Charsets.US_ASCII) + byteArrayOf(8, 0, 0, 0)
                var failed = false
                for (b in header) {
                    try {
                        out.write(b.toInt())
                        out.flush()
                        Thread.sleep(40)
                    } catch (_: Exception) {
                        failed = true
                        break
                    }
                }
                if (!failed) {
                    val reply = runCatching { slow.getInputStream().read() }.getOrElse { e ->
                        if (e is java.net.SocketException) -1 else throw e
                    }
                    assertEquals(-1, reply)
                }
            }
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            assertTrue("Slow client should be dropped near the 250ms frame deadline, took ${elapsedMs}ms", elapsedMs < 2_000L)
            assertEquals(XboxPresenceBridge.S_OK, sendNxsi(bridge.port, bridge.key, listOf("presence-ready")))
        } finally {
            bridge.stopAndAwait()
        }
    }

    @Test fun bridgeKeepsAcceptLoopAliveAndClosesSocketWhenClientThreadStartFails() {
        val attempts = AtomicInteger(0)
        val presence = XboxTitlePresence(
            current = { true },
            request = { _, _, _, _, _ -> XboxTitlePresence.HttpResult(200) },
            watchdogIntervalMs = 0L,
        )
        val bridge = XboxPresenceBridge(
            titleId = "123",
            current = { true },
            presence = presence,
            startClient = { task ->
                if (attempts.incrementAndGet() == 1) throw OutOfMemoryError("thread limit")
                Thread(task, "xbox-presence-client").apply { isDaemon = true }.start()
            },
        )
        try {
            Socket("127.0.0.1", bridge.port).use { dropped ->
                dropped.soTimeout = 2_000
                val reply = runCatching { dropped.getInputStream().read() }.getOrElse { e ->
                    if (e is java.net.SocketException) -1 else throw e
                }
                assertEquals(-1, reply)
            }
            assertEquals(XboxPresenceBridge.S_OK, sendNxsi(bridge.port, bridge.key, listOf("presence-ready")))
        } finally {
            bridge.stopAndAwait()
        }
    }

    @Test fun bridgeKeepsReadinessDuringTemporaryCredentialOutageWhileGatingPublishOnActive() {
        val state = java.util.concurrent.atomic.AtomicReference(XboxTitlePresence.Lifecycle.UNAVAILABLE)
        val methods = Collections.synchronizedList(ArrayList<String>())
        val presence = XboxTitlePresence(
            lifecycle = { state.get() },
            request = { _, method, _, _, _ ->
                methods.add(method)
                XboxTitlePresence.HttpResult(if (method == "POST") 200 else 204)
            },
            now = { 1_000L },
            watchdogIntervalMs = 0L,
        )
        val bridge = XboxPresenceBridge("123", { state.get() != XboxTitlePresence.Lifecycle.REVOKED }, presence)
        try {
            assertEquals(XboxPresenceBridge.S_OK, sendNxsi(bridge.port, bridge.key, listOf("presence-ready")))
            assertEquals(
                XboxPresenceBridge.E_ACCESSDENIED,
                sendNxsi(bridge.port, bridge.key, listOf("presence", "42", "123", auth, postSig, removeSig)),
            )
            assertEquals(emptyList<String>(), methods)

            state.set(XboxTitlePresence.Lifecycle.ACTIVE)
            assertEquals(XboxPresenceBridge.S_OK, sendNxsi(bridge.port, bridge.key, listOf("presence-ready")))
            assertEquals(
                XboxPresenceBridge.S_OK,
                sendNxsi(bridge.port, bridge.key, listOf("presence", "42", "123", auth, postSig, removeSig)),
            )
            assertTrue(presence.awaitIdle())
            assertEquals(listOf("POST"), methods)

            state.set(XboxTitlePresence.Lifecycle.REVOKED)
            assertEquals(XboxPresenceBridge.E_ACCESSDENIED, sendNxsi(bridge.port, bridge.key, listOf("presence-ready")))
            assertEquals(
                XboxPresenceBridge.E_ACCESSDENIED,
                sendNxsi(bridge.port, bridge.key, listOf("presence", "42", "123", auth, postSig, removeSig)),
            )
        } finally {
            bridge.stopAndAwait()
        }
        assertEquals(listOf("POST", "DELETE"), methods)
    }

    @Test fun retriesUnconfirmedDeleteUpToBoundAndStopsOnPermanentClientError() {
        val deleteAttempts = AtomicInteger(0)
        val transientMethods = Collections.synchronizedList(ArrayList<String>())
        val transient = XboxTitlePresence(
            current = { true },
            request = { _, method, _, _, _ ->
                transientMethods.add(method)
                if (method == "DELETE") {
                    when (deleteAttempts.incrementAndGet()) {
                        1 -> XboxTitlePresence.HttpResult(503)
                        2 -> throw java.io.IOException("network down")
                        else -> XboxTitlePresence.HttpResult(204)
                    }
                } else {
                    XboxTitlePresence.HttpResult(200)
                }
            },
            now = { 1_000L },
            watchdogIntervalMs = 0L,
            deleteRetryDelayMs = 0L,
        )
        assertTrue(transient.accept("42", auth, postSig, removeSig))
        assertTrue(transient.awaitIdle())
        transient.stop()
        assertEquals(listOf("POST", "DELETE", "DELETE", "DELETE"), transientMethods)

        val permanentMethods = Collections.synchronizedList(ArrayList<String>())
        val permanent = XboxTitlePresence(
            current = { true },
            request = { _, method, _, _, _ ->
                permanentMethods.add(method)
                XboxTitlePresence.HttpResult(if (method == "POST") 200 else 403)
            },
            now = { 1_000L },
            watchdogIntervalMs = 0L,
            deleteRetryDelayMs = 0L,
        )
        assertTrue(permanent.accept("42", auth, postSig, removeSig))
        assertTrue(permanent.awaitIdle())
        permanent.stop()
        assertEquals(listOf("POST", "DELETE"), permanentMethods)
    }

    @Test fun rapidRelaunchSerializesSuccessorPostAfterPredecessorDeleteWithoutCrossAccountInterference() {
        val coordinator = XboxTitlePresence.Coordinator()
        val firstDeleteStarted = CountDownLatch(1)
        val releaseFirstDelete = CountDownLatch(1)
        val firstDeleteAttempts = AtomicInteger(0)
        val events = Collections.synchronizedList(ArrayList<String>())
        val launchA = XboxTitlePresence(
            current = { true },
            request = { _, method, headers, _, _ ->
                events.add("A:$method:${headers["Signature"]}")
                if (method == "DELETE") {
                    if (firstDeleteAttempts.incrementAndGet() == 1) {
                        firstDeleteStarted.countDown()
                        releaseFirstDelete.await()
                        XboxTitlePresence.HttpResult(503)
                    } else {
                        XboxTitlePresence.HttpResult(204)
                    }
                } else {
                    XboxTitlePresence.HttpResult(200)
                }
            },
            now = { 1_000L },
            watchdogIntervalMs = 0L,
            coordinator = coordinator,
            coordinatorScope = "acct-a",
            deleteRetryDelayMs = 0L,
        )
        val nextPost = "C".repeat(102) + "=="
        val nextRemove = "D".repeat(102) + "=="
        val launchB = XboxTitlePresence(
            current = { true },
            request = { _, method, headers, _, _ ->
                events.add("B:$method:${headers["Signature"]}")
                XboxTitlePresence.HttpResult(if (method == "POST") 200 else 204)
            },
            now = { 2_000L },
            watchdogIntervalMs = 0L,
            coordinator = coordinator,
            coordinatorScope = "acct-a",
            deleteRetryDelayMs = 0L,
        )
        val otherAccountPost = CountDownLatch(1)
        val otherAccount = XboxTitlePresence(
            current = { true },
            request = { _, method, _, _, _ ->
                if (method == "POST") otherAccountPost.countDown()
                XboxTitlePresence.HttpResult(if (method == "POST") 200 else 204)
            },
            now = { 2_000L },
            watchdogIntervalMs = 0L,
            coordinator = coordinator,
            coordinatorScope = "acct-b",
            deleteRetryDelayMs = 0L,
        )
        try {
            assertTrue(launchA.accept("42", auth, postSig, removeSig))
            assertTrue(launchA.awaitIdle())

            val stopA = launchA.stopAsync()
            assertTrue(firstDeleteStarted.await(3, TimeUnit.SECONDS))

            assertTrue(otherAccount.accept("42", auth, nextPost, nextRemove))
            assertTrue(otherAccountPost.await(3, TimeUnit.SECONDS))

            assertTrue(launchB.accept("42", auth, nextPost, nextRemove))
            releaseFirstDelete.countDown()
            stopA.get(3, TimeUnit.SECONDS)
            assertTrue(launchB.awaitIdle())
            assertEquals(
                listOf("A:POST:$postSig", "A:DELETE:$removeSig", "A:DELETE:$removeSig", "B:POST:$nextPost"),
                events,
            )
        } finally {
            releaseFirstDelete.countDown()
            launchA.stop()
            launchB.stop()
            otherAccount.stop()
        }
    }

    @Test fun inactivityRetirementRetryAbortsImmediatelyWhenHeartbeatResumesAndRetainsDeleteDuringBackoff() {
        val time = AtomicLong(1_000L)
        val deleteFailed = CountDownLatch(1)
        val methods = Collections.synchronizedList(ArrayList<String>())
        val presence = XboxTitlePresence(
            current = { true },
            request = { _, method, _, _, _ ->
                methods.add(method)
                when {
                    method == "POST" && methods.size == 1 -> XboxTitlePresence.HttpResult(429, retryAfter = "600")
                    method == "DELETE" && methods.size == 2 -> {
                        deleteFailed.countDown()
                        XboxTitlePresence.HttpResult(503)
                    }
                    else -> XboxTitlePresence.HttpResult(if (method == "POST") 200 else 204)
                }
            },
            now = { time.get() },
            watchdogIntervalMs = 0L,
            deleteRetryDelayMs = 30_000L,
        )
        try {
            assertTrue(presence.accept("42", auth, postSig, removeSig))
            assertTrue(presence.awaitIdle())

            time.addAndGet(90_000L)
            presence.watchTick()
            assertTrue(deleteFailed.await(3, TimeUnit.SECONDS))

            val nextPost = "C".repeat(102) + "=="
            val nextRemove = "D".repeat(102) + "=="
            assertTrue(presence.accept("42", auth, nextPost, nextRemove))
            assertTrue(presence.awaitIdle(3_000L))
            assertEquals(listOf("POST", "DELETE"), methods)

            presence.stop()
            assertEquals(listOf("POST", "DELETE", "DELETE"), methods)
        } finally {
            presence.stop()
        }
    }

    @Test fun failedRetirementPreservesCleanupForStopAndLatePredecessorDeleteSkipsAfterSuccessorPublishes() {
        val time = AtomicLong(1_000L)
        val deleteAttempts = AtomicInteger(0)
        val idleMethods = Collections.synchronizedList(ArrayList<String>())
        val idle = XboxTitlePresence(
            current = { true },
            request = { _, method, _, _, _ ->
                idleMethods.add(method)
                if (method == "DELETE" && deleteAttempts.incrementAndGet() <= 3) XboxTitlePresence.HttpResult(503)
                else XboxTitlePresence.HttpResult(if (method == "POST") 200 else 204)
            },
            now = { time.get() },
            watchdogIntervalMs = 0L,
            deleteRetryDelayMs = 0L,
        )
        assertTrue(idle.accept("42", auth, postSig, removeSig))
        assertTrue(idle.awaitIdle())
        time.addAndGet(90_000L)
        idle.watchTick()
        assertTrue(idle.awaitIdle())
        assertEquals(listOf("POST", "DELETE", "DELETE", "DELETE"), idleMethods)
        idle.stop()
        assertEquals(listOf("POST", "DELETE", "DELETE", "DELETE", "DELETE"), idleMethods)

        val coordinator = XboxTitlePresence.Coordinator()
        val events = Collections.synchronizedList(ArrayList<String>())
        val predecessor = XboxTitlePresence(
            current = { true },
            request = { _, method, _, _, _ ->
                events.add("old:$method")
                XboxTitlePresence.HttpResult(if (method == "POST") 200 else 204)
            },
            now = { 1_000L },
            watchdogIntervalMs = 0L,
            coordinator = coordinator,
            coordinatorScope = "acct-a",
            deleteRetryDelayMs = 0L,
        )
        val successor = XboxTitlePresence(
            current = { true },
            request = { _, method, _, _, _ ->
                events.add("new:$method")
                XboxTitlePresence.HttpResult(if (method == "POST") 200 else 204)
            },
            now = { 2_000L },
            watchdogIntervalMs = 0L,
            coordinator = coordinator,
            coordinatorScope = "acct-a",
            deleteRetryDelayMs = 0L,
        )
        assertTrue(predecessor.accept("42", auth, postSig, removeSig))
        assertTrue(predecessor.awaitIdle())
        assertTrue(successor.accept("42", auth, postSig, removeSig))
        assertTrue(successor.awaitIdle())
        predecessor.stop()
        successor.stop()
        assertEquals(listOf("old:POST", "new:POST", "new:DELETE"), events)

        val failedCoord = XboxTitlePresence.Coordinator()
        val failedEvents = Collections.synchronizedList(ArrayList<String>())
        val owner = XboxTitlePresence(
            current = { true },
            request = { _, method, _, _, _ ->
                failedEvents.add("owner:$method")
                XboxTitlePresence.HttpResult(if (method == "POST") 200 else 204)
            },
            now = { 1_000L },
            watchdogIntervalMs = 0L,
            coordinator = failedCoord,
            coordinatorScope = "acct-a",
            deleteRetryDelayMs = 0L,
        )
        val failedOther = XboxTitlePresence(
            current = { true },
            request = { _, method, _, _, _ ->
                failedEvents.add("failed:$method")
                XboxTitlePresence.HttpResult(if (method == "POST") 500 else 204)
            },
            now = { 2_000L },
            watchdogIntervalMs = 0L,
            coordinator = failedCoord,
            coordinatorScope = "acct-a",
            deleteRetryDelayMs = 0L,
        )
        val cancelledChecks = AtomicInteger(0)
        val cancelledOther = XboxTitlePresence(
            lifecycle = {
                if (cancelledChecks.incrementAndGet() == 1) XboxTitlePresence.Lifecycle.ACTIVE
                else XboxTitlePresence.Lifecycle.REVOKED
            },
            request = { _, method, _, _, _ ->
                failedEvents.add("cancelled:$method")
                XboxTitlePresence.HttpResult(204)
            },
            now = { 3_000L },
            watchdogIntervalMs = 0L,
            coordinator = failedCoord,
            coordinatorScope = "acct-a",
            deleteRetryDelayMs = 0L,
        )
        assertTrue(owner.accept("42", auth, postSig, removeSig))
        assertTrue(owner.awaitIdle())
        assertTrue(failedOther.accept("42", auth, postSig, removeSig))
        assertTrue(failedOther.awaitIdle())
        failedOther.stop()
        assertTrue(cancelledOther.accept("42", auth, postSig, removeSig))
        assertTrue(cancelledOther.awaitIdle())
        cancelledOther.stop()
        owner.stop()
        assertEquals(listOf("owner:POST", "failed:POST", "owner:DELETE"), failedEvents)

        val retireTime = AtomicLong(1_000L)
        val retireDeleteStarted = CountDownLatch(1)
        val releaseRetireDelete = CountDownLatch(1)
        val retireAttempts = AtomicInteger(0)
        val overlapMethods = Collections.synchronizedList(ArrayList<String>())
        val overlap = XboxTitlePresence(
            current = { true },
            request = { _, method, _, _, _ ->
                overlapMethods.add(method)
                if (method == "DELETE") {
                    val n = retireAttempts.incrementAndGet()
                    if (n == 1) {
                        retireDeleteStarted.countDown()
                        releaseRetireDelete.await()
                    }
                    XboxTitlePresence.HttpResult(if (n <= 3) 503 else 204)
                } else {
                    XboxTitlePresence.HttpResult(200)
                }
            },
            now = { retireTime.get() },
            watchdogIntervalMs = 0L,
            deleteRetryDelayMs = 0L,
        )
        try {
            assertTrue(overlap.accept("42", auth, postSig, removeSig))
            assertTrue(overlap.awaitIdle())
            retireTime.addAndGet(90_000L)
            overlap.watchTick()
            assertTrue(retireDeleteStarted.await(3, TimeUnit.SECONDS))
            val stopFuture = overlap.stopAsync()
            releaseRetireDelete.countDown()
            stopFuture.get(3, TimeUnit.SECONDS)
            assertEquals(listOf("POST", "DELETE", "DELETE", "DELETE", "DELETE"), overlapMethods)
        } finally {
            releaseRetireDelete.countDown()
            overlap.stop()
        }
    }

    @Test fun unsentLaunchDoesNotDeleteUnconfirmedOwnerAndPostAfterClearedOwnerStillCleansUp() {
        val unconfirmedCoord = XboxTitlePresence.Coordinator()
        val unconfirmedEvents = Collections.synchronizedList(ArrayList<String>())
        val unconfirmedOwner = XboxTitlePresence(
            current = { true },
            request = { _, method, _, _, _ ->
                unconfirmedEvents.add("owner:$method")
                if (method == "POST") throw java.io.IOException("lost response")
                XboxTitlePresence.HttpResult(204)
            },
            now = { 1_000L },
            watchdogIntervalMs = 0L,
            coordinator = unconfirmedCoord,
            coordinatorScope = "acct-a",
            deleteRetryDelayMs = 0L,
        )
        val unsentChecks = AtomicInteger(0)
        val unsentOther = XboxTitlePresence(
            lifecycle = {
                if (unsentChecks.incrementAndGet() == 1) XboxTitlePresence.Lifecycle.ACTIVE
                else XboxTitlePresence.Lifecycle.REVOKED
            },
            request = { _, method, _, _, _ ->
                unconfirmedEvents.add("unsent:$method")
                XboxTitlePresence.HttpResult(204)
            },
            now = { 2_000L },
            watchdogIntervalMs = 0L,
            coordinator = unconfirmedCoord,
            coordinatorScope = "acct-a",
            deleteRetryDelayMs = 0L,
        )
        assertTrue(unconfirmedOwner.accept("42", auth, postSig, removeSig))
        assertTrue(unconfirmedOwner.awaitIdle())
        assertTrue(unsentOther.accept("42", auth, postSig, removeSig))
        assertTrue(unsentOther.awaitIdle())
        unsentOther.stop()
        unconfirmedOwner.stop()
        assertEquals(listOf("owner:POST", "owner:DELETE"), unconfirmedEvents)

        val sequentialCoord = XboxTitlePresence.Coordinator()
        val sequentialEvents = Collections.synchronizedList(ArrayList<String>())
        val earlier = XboxTitlePresence(
            current = { true },
            request = { _, method, _, _, _ ->
                sequentialEvents.add("earlier:$method")
                XboxTitlePresence.HttpResult(if (method == "POST") 200 else 503)
            },
            now = { 1_000L },
            watchdogIntervalMs = 0L,
            coordinator = sequentialCoord,
            coordinatorScope = "acct-a",
            deleteMaxAttempts = 1,
            deleteRetryDelayMs = 0L,
        )
        val unconfirmedNext = XboxTitlePresence(
            current = { true },
            request = { _, method, _, _, _ ->
                sequentialEvents.add("next:$method")
                if (method == "POST") throw java.io.IOException("lost response")
                XboxTitlePresence.HttpResult(204)
            },
            now = { 2_000L },
            watchdogIntervalMs = 0L,
            coordinator = sequentialCoord,
            coordinatorScope = "acct-a",
            deleteRetryDelayMs = 0L,
        )
        assertTrue(earlier.accept("42", auth, postSig, removeSig))
        assertTrue(earlier.awaitIdle())
        earlier.stop()
        assertTrue(unconfirmedNext.accept("42", auth, postSig, removeSig))
        assertTrue(unconfirmedNext.awaitIdle())
        unconfirmedNext.stop()
        assertEquals(listOf("earlier:POST", "earlier:DELETE", "next:POST", "next:DELETE"), sequentialEvents)

        val supersededCoord = XboxTitlePresence.Coordinator()
        val supersededEvents = Collections.synchronizedList(ArrayList<String>())
        val staleUnconfirmed = XboxTitlePresence(
            current = { true },
            request = { _, method, _, _, _ ->
                supersededEvents.add("stale:$method")
                if (method == "POST") throw java.io.IOException("lost response")
                XboxTitlePresence.HttpResult(204)
            },
            now = { 1_000L },
            watchdogIntervalMs = 0L,
            coordinator = supersededCoord,
            coordinatorScope = "acct-a",
            deleteRetryDelayMs = 0L,
        )
        val newerConfirmed = XboxTitlePresence(
            current = { true },
            request = { _, method, _, _, _ ->
                supersededEvents.add("newer:$method")
                XboxTitlePresence.HttpResult(if (method == "POST") 200 else 204)
            },
            now = { 2_000L },
            watchdogIntervalMs = 0L,
            coordinator = supersededCoord,
            coordinatorScope = "acct-a",
            deleteRetryDelayMs = 0L,
        )
        assertTrue(staleUnconfirmed.accept("42", auth, postSig, removeSig))
        assertTrue(staleUnconfirmed.awaitIdle())
        assertTrue(newerConfirmed.accept("42", auth, postSig, removeSig))
        assertTrue(newerConfirmed.awaitIdle())
        newerConfirmed.stop()
        staleUnconfirmed.stop()
        assertEquals(listOf("stale:POST", "newer:POST", "newer:DELETE"), supersededEvents)
    }

    @Test fun retirementDeleteRetryAfterDeadlineIsPreservedAcrossStopHandoff() {
        val time = AtomicLong(1_000L)
        val immediateMethods = Collections.synchronizedList(ArrayList<String>())
        val immediateStop = XboxTitlePresence(
            current = { true },
            request = { _, method, _, _, _ ->
                immediateMethods.add(method)
                if (method == "DELETE") XboxTitlePresence.HttpResult(429, retryAfter = "60")
                else XboxTitlePresence.HttpResult(200)
            },
            now = { time.get() },
            watchdogIntervalMs = 0L,
            deleteRetryDelayMs = 0L,
            deleteMaxRetryDelayMs = 10_000L,
        )
        assertTrue(immediateStop.accept("42", auth, postSig, removeSig))
        assertTrue(immediateStop.awaitIdle())
        time.addAndGet(90_000L)
        immediateStop.watchTick()
        assertTrue(immediateStop.awaitIdle())
        assertEquals(listOf("POST", "DELETE"), immediateMethods)

        time.addAndGet(1_000L)
        immediateStop.stop()
        assertEquals(listOf("POST", "DELETE"), immediateMethods)

        val laterTime = AtomicLong(1_000L)
        val laterDeleteAttempts = AtomicInteger(0)
        val laterMethods = Collections.synchronizedList(ArrayList<String>())
        val laterStop = XboxTitlePresence(
            current = { true },
            request = { _, method, _, _, _ ->
                laterMethods.add(method)
                if (method == "DELETE") {
                    if (laterDeleteAttempts.incrementAndGet() == 1) XboxTitlePresence.HttpResult(429, retryAfter = "60")
                    else XboxTitlePresence.HttpResult(204)
                } else {
                    XboxTitlePresence.HttpResult(200)
                }
            },
            now = { laterTime.get() },
            watchdogIntervalMs = 0L,
            deleteRetryDelayMs = 0L,
            deleteMaxRetryDelayMs = 10_000L,
        )
        assertTrue(laterStop.accept("42", auth, postSig, removeSig))
        assertTrue(laterStop.awaitIdle())
        laterTime.addAndGet(90_000L)
        laterStop.watchTick()
        assertTrue(laterStop.awaitIdle())
        assertEquals(listOf("POST", "DELETE"), laterMethods)

        laterTime.addAndGet(60_000L)
        laterStop.stop()
        assertEquals(listOf("POST", "DELETE", "DELETE"), laterMethods)
    }

    @Test fun runtimePresenceLifecycleUsesAccountSnapshot() {
        assertEquals(
            XboxTitlePresence.Lifecycle.ACTIVE,
            XboxRuntime.presenceLifecycle(true, "player@example.test", StoreAccounts.AccountState.SignedIn("player@example.test")),
        )
        assertEquals(
            XboxTitlePresence.Lifecycle.UNAVAILABLE,
            XboxRuntime.presenceLifecycle(true, "player@example.test", StoreAccounts.AccountState.Unavailable),
        )
        assertEquals(
            XboxTitlePresence.Lifecycle.REVOKED,
            XboxRuntime.presenceLifecycle(true, "player@example.test", StoreAccounts.AccountState.SignedIn("other@example.test")),
        )
        assertEquals(
            XboxTitlePresence.Lifecycle.REVOKED,
            XboxRuntime.presenceLifecycle(true, "player@example.test", StoreAccounts.AccountState.SignedOut),
        )
        assertEquals(
            XboxTitlePresence.Lifecycle.REVOKED,
            XboxRuntime.presenceLifecycle(false, "player@example.test", StoreAccounts.AccountState.SignedIn("player@example.test")),
        )
        assertEquals(
            XboxTitlePresence.Lifecycle.REVOKED,
            XboxRuntime.presenceLifecycle(false, "player@example.test", StoreAccounts.AccountState.Unavailable),
        )
    }

    private fun sendNxsi(port: Int, key: String, fields: List<String>): Int {
        val body = XboxPresenceBridge.encodeFields(fields)
        val frame = ByteArrayOutputStream(72 + body.size)
        frame.write(key.toByteArray(Charsets.US_ASCII))
        frame.write("NXSI".toByteArray(Charsets.US_ASCII))
        frame.write(body.size and 0xFF)
        frame.write((body.size ushr 8) and 0xFF)
        frame.write((body.size ushr 16) and 0xFF)
        frame.write((body.size ushr 24) and 0xFF)
        frame.write(body)
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 3_000
            socket.getOutputStream().write(frame.toByteArray())
            socket.getOutputStream().flush()
            val input = socket.getInputStream()
            val header = readBytes(input, 8)
            val size = u32Le(header, 0)
            assertTrue(size in 8..32772)
            readBytes(input, size - 4)
            return u32Le(header, 4)
        }
    }

    private fun readBytes(input: InputStream, count: Int): ByteArray {
        val out = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val n = input.read(out, offset, count - offset)
            assertTrue("Unexpected EOF after $offset/$count bytes", n >= 0)
            offset += n
        }
        return out
    }

    private fun u32Le(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)
}
