package com.droiddeck.launcher.stores

import com.droiddeck.launcher.stores.StoreNet.PutResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket

class StoreNetTest {
    private class Request(val line: String?, val authorization: String?, val body: String?)

    // Android's test classpath hides com.sun.net.httpserver. A null status is a server that never answers.
    private fun withResponse(status: String?, response: String = "", block: (String) -> Unit): Request {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val raw = status?.let { "HTTP/1.1 $it\r\nContent-Length: ${response.length}\r\nConnection: close\r\n\r\n$response" }
        var request = Request(null, null, null)
        val reader = Thread {
            server.accept().use { client ->
                client.soTimeout = 5000
                val input = client.getInputStream().bufferedReader()
                val lines = generateSequence(input.readLine()) { input.readLine() }.takeWhile { it.isNotEmpty() }.toList()
                fun header(name: String) = lines.firstOrNull { it.startsWith("$name:", ignoreCase = true) }?.substringAfter(':')?.trim()
                val chars = CharArray(header("Content-Length")?.toIntOrNull() ?: 0)
                var read = 0
                while (read < chars.size) {
                    val n = input.read(chars, read, chars.size - read)
                    if (n < 0) break
                    read += n
                }
                request = Request(lines.firstOrNull(), header("Authorization"), String(chars, 0, read))
                if (raw != null) client.getOutputStream().write(raw.toByteArray()) else while (input.read() >= 0) Unit
            }
        }
        reader.isDaemon = true
        reader.start()
        try {
            block("http://127.0.0.1:${server.localPort}/bulk")
        } finally {
            server.close()
            reader.join(2000)
        }
        return request
    }

    private fun put(url: String, timeoutMs: Int = 5000) = StoreNet.putJson(url, "{}", "token", StoreNet.BROWSER_UA, timeoutMs)

    @Test
    fun putIsAcceptedOnAnySuccessStatus() {
        for (status in listOf("204 No Content", "200 OK")) {
            var result: PutResult? = null
            val request = withResponse(status) { result = put(it) }
            assertEquals(PutResult.ACCEPTED, result)
            assertEquals("PUT /bulk HTTP/1.1", request.line)
            assertEquals("Bearer token", request.authorization)
            assertEquals("{}", request.body)
        }
    }

    @Test
    fun putIsRefusedByAClientError() {
        var result: PutResult? = null
        withResponse("400 Bad Request") { result = put(it) }
        assertEquals(PutResult.REJECTED, result)
    }

    @Test
    fun putIsUnknownOnAServerTimeoutStatus() {
        for (status in listOf("500 Internal Server Error", "504 Gateway Timeout", "408 Request Timeout")) {
            var result: PutResult? = null
            withResponse(status) { result = put(it) }
            assertEquals(PutResult.UNKNOWN, result)
        }
    }

    @Test
    fun putIsUnknownWhenTheServerNeverAnswers() {
        var result: PutResult? = null
        withResponse(null) { result = put(it, timeoutMs = 500) }
        assertEquals(PutResult.UNKNOWN, result)
    }

    @Test
    fun putIsUnknownWhenTheAnswerIsNotHttp() {
        var result: PutResult? = null
        withResponse("GARBAGE") { result = put(it) }
        assertEquals(PutResult.UNKNOWN, result)
    }

    @Test
    fun putIsRefusedWhenNothingWentOut() {
        val probe = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val url = "http://127.0.0.1:${probe.localPort}/bulk"
        probe.close()
        assertEquals(PutResult.REJECTED, put(url))
    }

    @Test
    fun postStillReturnsTheResponseBody() {
        var body: String? = null
        val request = withResponse("200 OK", response = "ok") { body = StoreNet.postJson(it, "{}", timeoutMs = 5000) }
        assertEquals("ok", body)
        assertEquals("POST /bulk HTTP/1.1", request.line)
    }

    @Test
    fun postReturnsNullOnErrors() {
        var body: String? = ""
        withResponse("500 Internal Server Error") { body = StoreNet.postJson(it, "{}", timeoutMs = 5000) }
        assertNull(body)
    }
}
