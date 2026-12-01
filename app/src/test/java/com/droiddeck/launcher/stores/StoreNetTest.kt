package com.droiddeck.launcher.stores

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket

class StoreNetTest {
    // Android's test classpath hides com.sun.net.httpserver.
    private fun withResponse(method: String, status: String, body: String = "", block: (String) -> Unit) {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val raw = "HTTP/1.1 $status\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
        var requestLine: String? = null
        val reader = Thread {
            server.accept().use { client ->
                client.soTimeout = 5000
                val input = client.getInputStream().bufferedReader()
                requestLine = input.readLine()
                while (!input.readLine().isNullOrEmpty()) Unit
                client.getOutputStream().write(raw.toByteArray())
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
        assertEquals("$method /bulk HTTP/1.1", requestLine)
    }

    private fun put(url: String) = StoreNet.putJson(url, "{}", "token", StoreNet.BROWSER_UA, 5000)

    @Test
    fun putAcceptsNoContentAndRejectsErrors() {
        withResponse("PUT", "204 No Content") { assertTrue(put(it)) }
        withResponse("PUT", "500 Internal Server Error") { assertFalse(put(it)) }
    }

    @Test
    fun postStillReturnsTheResponseBody() = withResponse("POST", "200 OK", "ok") { url ->
        assertEquals("ok", StoreNet.postJson(url, "{}", timeoutMs = 5000))
    }
}
