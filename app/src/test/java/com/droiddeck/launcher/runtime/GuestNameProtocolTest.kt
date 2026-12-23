package com.droiddeck.launcher.runtime

import com.droiddeck.launcher.files.FileStamp
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.File
import java.net.InetAddress
import java.net.UnknownHostException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GuestNameProtocolTest {
    @get:Rule val tmp = TemporaryFolder()

    @After fun clearHostsCache() {
        GuestNameService.clearHostsCache()
    }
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

    @Test fun localHostsCacheSkipsRereadsAndInvalidatesOnChange() {
        val hosts = File(tmp.root, "hosts").apply {
            writeText(
                """
                # comment line
                127.0.0.1   localhost LOCALHOST
                ::1         ip6-localhost
                192.0.2.1   game.local alias.local # inline comment
                not-an-ip   broken.local
                """.trimIndent() + "\n"
            )
            setLastModified(1_000_000L)
        }
        val literalParser: (String) -> ByteArray? = { token ->
            if (token == "127.0.0.1" || token == "::1" || token == "192.0.2.1" || token == "192.0.2.2") {
                InetAddress.getByName(token).address
            } else {
                null
            }
        }
        var reads = 0
        val onRead: () -> Unit = { reads++ }

        val first = GuestNameService.localAddresses(hosts, "GAME.local.", 0, 1_005_000L, literalParser, onRead)
        assertEquals(1, reads)
        assertEquals(1, first?.size)
        assertArrayEquals(v4, first!!.single())

        val alias = GuestNameService.localAddresses(hosts, "alias.local", 4, 1_006_000L, literalParser, onRead)
        assertEquals(1, reads)
        assertArrayEquals(v4, alias!!.single())

        val noV6 = GuestNameService.localAddresses(hosts, "localhost", 16, 1_007_000L, literalParser, onRead)
        assertEquals(1, reads)
        assertEquals(emptyList<ByteArray>(), noV6)

        val dupLine = GuestNameService.localAddresses(hosts, "localhost", 4, 1_007_000L, literalParser, onRead)
        assertEquals(1, dupLine!!.size)

        assertNull(GuestNameService.localAddresses(hosts, "unknown.local", 0, 1_008_000L, literalParser, onRead))
        assertNull(GuestNameService.localAddresses(hosts, "broken.local", 0, 1_008_000L, literalParser, onRead))
        assertEquals(1, reads)

        hosts.writeText("192.0.2.2 game.local\n")
        hosts.setLastModified(1_009_000L)
        val updated = GuestNameService.localAddresses(hosts, "game.local", 4, 1_015_000L, literalParser, onRead)
        assertEquals(2, reads)
        assertArrayEquals(byteArrayOf(192.toByte(), 0, 2, 2), updated!!.single())

        assertTrue(hosts.delete())
        assertNull(GuestNameService.localAddresses(hosts, "game.local", 4, 1_016_000L, literalParser, onRead))
    }

    private fun wholeSeconds(file: File): FileStamp? = FileStamp.read(file)?.let {
        it.copy(modifiedNs = Math.floorDiv(it.modifiedNs, 1_000_000_000L) * 1_000_000_000L)
    }

    private fun assertSameSizeEditInTheSameSecondIsSeen(stampOf: (File) -> FileStamp?) {
        val hosts = File(tmp.root, "hosts").apply { writeText("192.0.2.1 game.local\n"); setLastModified(1_000_100L) }
        val literalParser: (String) -> ByteArray? = { InetAddress.getByName(it).address }
        var reads = 0
        fun lookup(nowMs: Long) = GuestNameService
            .localAddresses(hosts, "game.local", 4, nowMs, literalParser, { reads++ }, stampOf)!!.single().last()

        assertEquals(1.toByte(), lookup(1_000_300L))
        hosts.writeText("192.0.2.2 game.local\n")
        hosts.setLastModified(1_000_600L)
        assertEquals(2.toByte(), lookup(1_000_900L))
        assertEquals(2.toByte(), lookup(1_005_000L))

        reads = 0
        assertEquals(2.toByte(), lookup(1_006_000L))
        assertEquals(0, reads)
    }

    @Test fun sameSizeHostsEditInTheSameSecondIsSeen() =
        assertSameSizeEditInTheSameSecondIsSeen(FileStamp::read)

    @Test fun sameSizeHostsEditIsSeenWhenFileTimesAreWholeSeconds() =
        assertSameSizeEditInTheSameSecondIsSeen(::wholeSeconds)
}
