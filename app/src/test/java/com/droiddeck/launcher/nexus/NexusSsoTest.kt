package com.droiddeck.launcher.nexus

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.ArrayDeque

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NexusSsoTest {
    private val connect = NexusSso.connect
    private val pause = NexusSso.pause
    private val clock = NexusSso.clock

    @After fun restore() {
        NexusSso.connect = connect
        NexusSso.pause = pause
        NexusSso.clock = clock
    }

    /** One connection to the service: what it answers, in order, then a close (null) or a drop (an exception). */
    private class FakeLink(vararg replies: Any?) : NexusSso.Link {
        val sent = mutableListOf<JSONObject>()
        private val replies = ArrayDeque<Any>(replies.map { it ?: CLOSED })
        override fun send(text: String) { sent += JSONObject(text) }
        override fun receive(): String? = when (val next = replies.poll() ?: CLOSED) {
            CLOSED -> null
            is IOException -> throw next
            else -> next as String
        }
        override fun abort() {}
        override fun close() {}
        companion object { val CLOSED = Any() }
    }

    private fun serve(vararg links: FakeLink): MutableList<FakeLink> {
        val queue = ArrayDeque(links.toList())
        val used = mutableListOf<FakeLink>()
        NexusSso.connect = { (queue.poll() ?: throw IOException("refused")).also { used += it } }
        NexusSso.pause = {}
        return used
    }

    private fun ok(data: String) = """{"success":true,"data":$data,"error":null}"""

    @Test fun theKeyArrivesAfterTheApprovalPageOpens() {
        val link = FakeLink(ok("""{"connection_token":"tok"}"""), ok("""{"api_key":"KEY"}"""))
        serve(link)
        val opened = mutableListOf<String>()

        assertEquals("KEY", NexusSso.requestKey { opened += it })

        val request = link.sent.single()
        assertEquals(2, request.getInt("protocol"))
        assertTrue(request.isNull("token"))
        assertEquals(listOf(NexusSso.approvalPage(request.getString("id"))), opened)
    }

    @Test fun aDroppedConnectionResumesWithTheSameRequestAndToken() {
        val first = FakeLink(ok("""{"connection_token":"tok"}"""), IOException("reset"))
        val second = FakeLink(ok("""{"connection_token":"tok2"}"""), ok("""{"api_key":"KEY"}"""))
        serve(first, second)
        val opened = mutableListOf<String>()

        assertEquals("KEY", NexusSso.requestKey { opened += it })

        assertEquals(1, opened.size)
        val resumed = second.sent.single()
        assertEquals(first.sent.single().getString("id"), resumed.getString("id"))
        assertEquals("tok", resumed.getString("token"))
    }

    @Test fun anUnreachableServiceFailsWithoutOpeningThePage() {
        serve()
        val opened = mutableListOf<String>()
        assertThrows(IOException::class.java) { NexusSso.requestKey { opened += it } }
        assertTrue(opened.isEmpty())
    }

    @Test fun aRefusalEndsTheSignIn() {
        serve(FakeLink("""{"success":false,"data":null,"error":"Invalid application"}"""))
        val e = assertThrows(NexusSso.Refused::class.java) { NexusSso.requestKey {} }
        assertEquals("Invalid application", e.message)
    }

    @Test fun cancellingWhileWaitingEndsTheRequest() {
        val waiting = object : NexusSso.Link {
            var aborted = false
            var replies = 0
            override fun send(text: String) {}
            override fun receive(): String? {
                if (replies++ == 0) return ok("""{"connection_token":"tok"}""")
                NexusSso.cancel()
                if (aborted) throw IOException("socket closed")
                return null
            }
            override fun abort() { aborted = true }
            override fun close() {}
        }
        NexusSso.connect = { waiting }
        NexusSso.pause = {}
        assertThrows(NexusSso.Cancelled::class.java) { NexusSso.requestKey {} }
        assertTrue(waiting.aborted)
    }

    @Test fun aRequestNobodyApprovesTimesOut() {
        var now = 0L
        NexusSso.clock = { now }
        val links = List(5) { FakeLink(ok("""{"connection_token":"tok"}"""), null) }
        serve(*links.toTypedArray())
        NexusSso.pause = { now += 4 * 60_000L }
        assertThrows(NexusSso.TimedOut::class.java) { NexusSso.requestKey {} }
    }
}
