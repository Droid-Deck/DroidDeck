package com.droiddeck.launcher.runtime

import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.net.UnknownHostException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GuestNameProtocolTest {
    private fun packet(type: Int, key: String, version: Int = 2): DataInputStream {
        val name = key.encodeToByteArray()
        val request = ByteBuffer.allocate(12 + name.size).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(version).putInt(type).putInt(name.size).put(name).array()
        return DataInputStream(ByteArrayInputStream(request))
    }

    private val v4 = byteArrayOf(192.toByte(), 0, 2, 1)
    private val v6 = byteArrayOf(0x20, 1, 0x0d, 0xb8.toByte()) + ByteArray(12)

    @Test fun getaddrinfoSendsBothFamiliesWithNoAdditionalLookup() {
        var calls = 0
        val response = GuestNameProtocol.respond(packet(14, "test.invalid\u0000")) { name, family ->
            assertEquals("test.invalid", name)
            assertEquals(0, family)
            calls++
            listOf(v6, v4)
        }!!
        assertEquals(1, calls)
        val fields = ByteBuffer.wrap(response).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(listOf(2, 1, 2, 20, 0, 0), List(6) { fields.int })
        assertArrayEquals(v6 + v4 + byteArrayOf(10, 2), response.copyOfRange(24, response.size))
    }

    @Test fun getaddrinfoRetainsTheOtherFamilyAtTheAddressLimit() {
        for ((leading, trailing) in listOf(v4 to v6, v6 to v4)) {
            val addresses = List(32) { leading } + listOf(trailing)
            val response = GuestNameProtocol.respond(packet(14, "mixed.invalid\u0000")) { _, _ -> addresses }!!
            val fields = ByteBuffer.wrap(response).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(listOf(2, 1, 32, 31 * leading.size + trailing.size, 0, 0), List(6) { fields.int })
            assertEquals(if (trailing.size == 16) 10 else 2, response.last().toInt())
            assertArrayEquals(trailing, GuestNameProtocol.addressesForReply(addresses.asSequence(), trailing.size).single())
        }
    }

    @Test fun legacyHostLookupSendsOnlyTheRequestedFamily() {
        val name = "test.invalid\u0000"
        val response = GuestNameProtocol.respond(packet(4, name)) { _, family ->
            assertEquals(4, family)
            listOf(v6, v4)
        }!!
        val fields = ByteBuffer.wrap(response).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(listOf(2, 1, name.length, 0, 2, 4, 1, 0), List(8) { fields.int })
        assertArrayEquals(name.encodeToByteArray() + v4, response.copyOfRange(32, response.size))
    }

    @Test fun notFoundCannotBecomeAPublicFallback() {
        val response = GuestNameProtocol.respond(packet(14, "not-found.invalid\u0000")) { _, _ -> emptyList() }!!
        val fields = ByteBuffer.wrap(response).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(listOf(2, 0, 0, 0, 0, 1), List(6) { fields.int })
        assertEquals(0, fields.remaining())
    }

    @Test fun distinguishesMalformedTemporaryAndUnsupportedRequests() {
        for (key in listOf("test.invalid", "bad name\u0000", "one\u0000two\u0000")) {
            val response = GuestNameProtocol.respond(packet(14, key)) { _, _ -> error("must not resolve") }!!
            val fields = ByteBuffer.wrap(response).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(listOf(2, 0, 0, 0, 0, 1), List(6) { fields.int })
        }
        val retry = GuestNameProtocol.respond(packet(14, "retry.invalid\u0000")) { _, _ -> null }!!
        val fields = ByteBuffer.wrap(retry).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(listOf(2, 0, 0, 0, 0, 2), List(6) { fields.int })
        val legacy = GuestNameProtocol.respond(packet(4, "retry.invalid\u0000")) { _, _ -> null }!!
        assertEquals(2, ByteBuffer.wrap(legacy).order(ByteOrder.LITTLE_ENDIAN).getInt(28))

        val rejected = listOf(packet(8, "shutdown\u0000"), packet(13, "hosts\u0000"),
            packet(14, "test.invalid\u0000", 1))
        for (request in rejected) {
            assertNull(GuestNameProtocol.respond(request) { _, _ -> error("must not resolve") })
        }
    }

    @Test fun recognizesAndroidResolverMissesWithoutHiddenApiAccess() {
        fun failure(code: String) = UnknownHostException("lookup failed").apply {
            initCause(IllegalStateException("android_getaddrinfo failed: $code (detail)"))
        }
        assertTrue(GuestNameService.isDefinitiveAndroidMiss(failure("EAI_NONAME")))
        assertTrue(GuestNameService.isDefinitiveAndroidMiss(failure("EAI_NODATA")))
        assertFalse(GuestNameService.isDefinitiveAndroidMiss(failure("EAI_AGAIN")))
        assertFalse(GuestNameService.isDefinitiveAndroidMiss(failure("EAI_FAIL")))
        assertTrue(GuestNameService.isDefinitiveAndroidMiss(
            UnknownHostException("Unable to resolve host \"none.invalid\": No address associated with hostname"),
        ))
        assertFalse(GuestNameService.isDefinitiveAndroidMiss(UnknownHostException("vendor error")))
    }
}
