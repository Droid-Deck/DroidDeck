package com.droiddeck.launcher.stores

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket

class StoreNetTest {
    /** Answers one HTTP request with a raw response; com.sun.net.httpserver is hidden by android.jar. */
    private fun <T> withResponse(raw: String, block: (String) -> T): T {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val reader = Thread {
            runCatching {
                server.accept().use { client ->
                    val head = StringBuilder()
                    val buf = ByteArray(4096)
                    val input = client.getInputStream()
                    // drain the request head without closing the socket (a closed reader closes it)
                    while (!head.contains("\r\n\r\n")) {
                        val n = input.read(buf)
                        if (n < 0) break
                        head.append(String(buf, 0, n))
                    }
                    client.getOutputStream().write(raw.toByteArray())
                    client.getOutputStream().flush()
                }
            }
        }
        reader.isDaemon = true
        reader.start()
        try {
            return block("http://127.0.0.1:${server.localPort}/bulk")
        } finally {
            server.close()
            reader.join(2000)
        }
    }

    private fun response(status: String, body: String = "") = buildString {
        append("HTTP/1.1 $status\r\n")
        append("Content-Type: application/json\r\n")
        append("Content-Length: ${body.length}\r\n")
        append("Connection: close\r\n\r\n")
        append(body)
    }

    @Test
    fun treats204AsSuccessWithoutReadingABody() = withResponse("HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n") { url ->
        assertEquals("", StoreNet.putJson(url, "{}", bearer = "token", timeoutMs = 5000))
    }

    @Test
    fun returnsTheBodyOn200() = withResponse(response("200 OK", "ok")) { url ->
        assertEquals("ok", StoreNet.putJson(url, "{}", timeoutMs = 5000))
    }

    @Test
    fun returnsNullOnServerError() = withResponse(response("500 Internal Server Error")) { url ->
        assertNull(StoreNet.putJson(url, "{}", timeoutMs = 5000))
    }
}
