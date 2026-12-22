package com.droiddeck.launcher.runtime

import androidx.test.core.app.ApplicationProvider
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.ConnectException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 34], manifest = Config.NONE)
class GuestDnsServerTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun query(name: String, type: Int, flags: Int = 0x0100, ednsSize: Int = 0) = ByteArrayOutputStream().also { bytes ->
        DataOutputStream(bytes).apply {
            writeShort(0x1234); writeShort(flags); writeShort(1); writeShort(0); writeShort(0)
            writeShort(if (ednsSize > 0) 1 else 0)
            name.split('.').forEach { writeByte(it.length); writeBytes(it) }
            writeByte(0); writeShort(type); writeShort(1)
            if (ednsSize > 0) { writeByte(0); writeShort(41); writeShort(ednsSize); writeInt(0); writeShort(0) }
        }
    }.toByteArray()

    private fun code(reply: ByteArray) = reply[3].toInt() and 0x0f
    private fun answers(reply: ByteArray) = reply[7].toInt()
    private fun truncated(reply: ByteArray) = (reply[2].toInt() and 2) != 0

    private fun udp(port: Int, packet: ByteArray, host: String = "127.0.0.1", timeout: Int = 3000): ByteArray =
        DatagramSocket().use { socket ->
            socket.soTimeout = timeout
            socket.send(DatagramPacket(packet, packet.size, InetAddress.getByName(host), port))
            val reply = DatagramPacket(ByteArray(8192), 8192)
            socket.receive(reply)
            reply.data.copyOf(reply.length)
        }

    private fun tcp(port: Int, vararg packets: ByteArray): List<ByteArray> = Socket("127.0.0.1", port).use { socket ->
        socket.soTimeout = 3000
        val out = DataOutputStream(socket.getOutputStream())
        val input = DataInputStream(socket.getInputStream())
        packets.map { packet ->
            out.writeShort(packet.size)
            out.write(packet)
            ByteArray(input.readUnsignedShort()).also(input::readFully)
        }
    }

    private fun addressAnswer(query: ByteArray) =
        DnsPackets.addresses(query, DnsPackets.question(query)!!, listOf(byteArrayOf(192.toByte(), 0, 2, 7)))

    @Test fun answersOverDatagramAndStreamWithTheCallersId() {
        GuestDnsServer.open { query -> addressAnswer(query).also { it[0] = 0; it[1] = 0 } }.use { server ->
            val packet = query("dd.test.invalid", 1)
            val replies = tcp(server.port, packet, packet) + udp(server.port, packet)
            assertEquals(3, replies.size)
            replies.forEach { reply ->
                assertArrayEquals(packet.copyOf(2), reply.copyOf(2))
                assertEquals(0, code(reply))
                assertEquals(1, answers(reply))
                assertArrayEquals(byteArrayOf(192.toByte(), 0, 2, 7), reply.takeLast(4).toByteArray())
            }
        }
    }

    @Test fun failuresAndMalformedQueriesGetAnErrorReply() {
        GuestDnsServer.open { query -> if (DnsPackets.question(query)!!.type == 16) null else error("lookup") }.use { server ->
            assertEquals(DnsPackets.SERVER_FAILURE, code(udp(server.port, query("dd.test.invalid", 16))))
            assertEquals(DnsPackets.SERVER_FAILURE, code(udp(server.port, query("dd.test.invalid", 65280))))
            assertEquals(DnsPackets.NOT_IMPLEMENTED, code(udp(server.port, query("dd.test.invalid", 1, flags = 0x2800))))
            assertEquals(DnsPackets.FORMAT_ERROR, code(udp(server.port, query("dd.test.invalid", 1).copyOf(20))))
        }
    }

    @Test fun largeRepliesAreTruncatedToWhatTheCallerAccepts() {
        GuestDnsServer.open { query -> addressAnswer(query).copyOf(1000) }.use { server ->
            val short = udp(server.port, query("dd.test.invalid", 1))
            assertTrue(truncated(short))
            assertEquals(0, answers(short))
            assertEquals(1000, udp(server.port, query("dd.test.invalid", 1, ednsSize = 1232)).size)
            assertEquals(1000, tcp(server.port, query("dd.test.invalid", 1)).single().size)
        }
    }

    @Test fun repliesAreNotAnswered() {
        GuestDnsServer.open(::addressAnswer).use { server ->
            assertThrows(java.net.SocketTimeoutException::class.java) {
                udp(server.port, query("dd.test.invalid", 1, flags = 0x8100), timeout = 300)
            }
        }
    }

    @Test fun nothingListensOrRunsAfterClose() {
        val before = dnsThreads()
        val server = GuestDnsServer.open(::addressAnswer)
        udp(server.port, query("dd.test.invalid", 1))
        assertTrue((dnsThreads() - before).isNotEmpty())
        Socket("127.0.0.1", server.port).use { idle ->
            idle.soTimeout = 3000
            Thread.sleep(100)
            server.close()
            assertEquals(-1, runCatching { idle.getInputStream().read() }.getOrDefault(-1))
        }
        val deadline = System.nanoTime() + 3_000_000_000
        var refused = false
        while (!refused && System.nanoTime() < deadline) {
            try {
                Socket("127.0.0.1", server.port).close()
                Thread.sleep(20)
            } catch (_: ConnectException) {
                refused = true
            }
        }
        assertTrue(refused)
        while ((dnsThreads() - before).isNotEmpty() && System.nanoTime() < deadline) Thread.sleep(20)
        assertEquals(emptySet<Thread>(), dnsThreads() - before)
    }

    private fun dnsThreads() = Thread.getAllStackTraces().keys.filter { it.name.startsWith("guest-dns-") }.toSet()

    @Test fun theSessionPublishesAndWithdrawsThePort() {
        val component = LinuxNetworkLinkComponent(ApplicationProvider.getApplicationContext(), temporary.root)
        val file = temporary.root.resolve(GuestDnsServer.PORT_FILE)
        component.start()
        try {
            val port = file.readText().trim().toInt()
            assertEquals(DnsPackets.NOT_IMPLEMENTED, code(udp(port, query("dd.test.invalid", 1, flags = 0x2800))))
        } finally {
            component.stop()
        }
        assertFalse(file.exists())
    }

    @Test fun idleConnectionsDoNotHoldUpDatagrams() {
        GuestDnsServer.open(::addressAnswer).use { server ->
            val idle = List(GuestDnsServer.CONNECTIONS) { Socket("127.0.0.1", server.port) }
            try {
                Thread.sleep(200)
                repeat(20) { assertEquals(1, answers(udp(server.port, query("dd.test.invalid", 1), timeout = 1000))) }
                Socket("127.0.0.1", server.port).use { extra ->
                    extra.soTimeout = 1000
                    assertEquals(-1, extra.getInputStream().read())
                }
            } finally {
                idle.forEach { it.close() }
            }
        }
    }

    @Test fun everyLoopbackFamilyIsAnsweredOnTheSamePort() {
        val ipv6 = runCatching { DatagramSocket(java.net.InetSocketAddress("::1", 0)).close() }.isSuccess
        org.junit.Assume.assumeTrue(ipv6)
        repeat(50) {
            GuestDnsServer.open(::addressAnswer).use { server ->
                assertEquals(1, answers(udp(server.port, query("dd.test.invalid", 1), host = "::1")))
            }
        }
    }

    private fun component() = LinuxNetworkLinkComponent(ApplicationProvider.getApplicationContext(), temporary.root)

    private fun answersOn(port: Int) =
        assertEquals(DnsPackets.NOT_IMPLEMENTED, code(udp(port, query("dd.test.invalid", 1, flags = 0x2800))))

    @Test fun componentsOnOneRootShareTheServerUntilTheLastStops() {
        val file = temporary.root.resolve(GuestDnsServer.PORT_FILE)
        for (stopFirst in 0..1) {
            val components = List(2) { component() }
            components.forEach { it.start() }
            val port = file.readText().trim().toInt()
            try {
                answersOn(port)
                repeat(2) { components[stopFirst].stop() }
                assertEquals(port, file.readText().trim().toInt())
                answersOn(port)
            } finally {
                components.forEach { it.stop() }
            }
            assertFalse(file.exists())
        }
    }

    @Test fun anotherProcessKeepsItsPortAndIsReplacedWhenItEnds() {
        val file = temporary.root.resolve(GuestDnsServer.PORT_FILE).apply { parentFile!!.mkdirs(); writeText("1\n") }
        val source = temporary.newFile("Holder.java").apply {
            writeText("""
                class Holder {
                    public static void main(String[] args) throws Exception {
                        var file = new java.io.RandomAccessFile(args[0], "rw");
                        file.getChannel().lock();
                        System.out.println("held");
                        System.in.read();
                    }
                }
            """.trimIndent())
        }
        val owner = file.resolveSibling(".droiddeck-dns-server")
        val holder = ProcessBuilder("${System.getProperty("java.home")}/bin/java", source.path, owner.path).start()
        val component = component()
        try {
            assertEquals("held", holder.inputStream.bufferedReader().readLine())
            component.start()
            assertEquals("1", file.readText().trim())
            holder.outputStream.close()
            assertTrue(holder.waitFor(10, java.util.concurrent.TimeUnit.SECONDS))
            GuestDnsServer.ensureStarted(temporary.root)
            answersOn(file.readText().trim().toInt())
        } finally {
            holder.destroy()
            component.stop()
        }
        assertFalse(file.exists())
    }
}
