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
import java.net.SocketException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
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
        GuestDnsServer.open(answer = ::addressAnswer).use { server ->
            assertThrows(java.net.SocketTimeoutException::class.java) {
                udp(server.port, query("dd.test.invalid", 1, flags = 0x8100), timeout = 300)
            }
        }
    }

    @Test fun nothingListensOrRunsAfterClose() {
        val before = dnsThreads()
        val server = GuestDnsServer.open(answer = ::addressAnswer)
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
            } catch (_: SocketException) {
                // Linux resets a connection that was still in the queue when the listener closed.
                Thread.sleep(20)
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
        GuestDnsServer.open(answer = ::addressAnswer).use { server ->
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
            GuestDnsServer.open(answer = ::addressAnswer).use { server ->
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

    @Test fun anAgentCommandKeepsTheServerPastASessionAndNoLonger() {
        val root = temporary.newFolder("command")
        val file = root.resolve(GuestDnsServer.PORT_FILE)
        GuestDnsServer.acquire(root)
        val port = file.readText().trim().toInt()
        try {
            val session = LinuxNetworkLinkComponent(ApplicationProvider.getApplicationContext(), root)
            session.start()
            session.stop()
            answersOn(port)
            assertTrue(file.delete())
            GuestDnsServer.acquire(root)
            GuestDnsServer.release(root)
            assertEquals(port, file.readText().trim().toInt())
        } finally {
            GuestDnsServer.release(root)
        }
        assertFalse(file.exists())
        assertNull(GuestDnsServer.currentPort(root))
    }

    @Test fun anOwnerFileReplacedWhileItOpensIsOpenedAgain() {
        val root = temporary.newFolder("swapped")
        val owner = root.resolve(GuestDnsServer.PORT_FILE).resolveSibling(".droiddeck-dns-server")
        owner.parentFile!!.mkdirs()
        owner.writeText("old")
        var opens = 0
        val (channel, _) = GuestDnsServer.openOwner(root) {
            FileChannel.open(owner.toPath(), StandardOpenOption.READ, StandardOpenOption.WRITE).also {
                if (++opens == 1) {
                    assertTrue(owner.renameTo(owner.resolveSibling("earlier")))
                    owner.writeText("new")
                }
            }
        }
        channel.use {
            val text = ByteBuffer.allocate(3)
            it.read(text, 0)
            assertEquals("new", String(text.array()))
        }
        assertEquals(2, opens)
    }

    @Test fun aReplacedTreeIsOwnedAgainBeforeItsPortIsPublished() {
        val root = temporary.newFolder("repaired")
        val file = root.resolve(GuestDnsServer.PORT_FILE)
        val owner = file.resolveSibling(".droiddeck-dns-server")
        GuestDnsServer.acquire(root)
        try {
            assertTrue(root.renameTo(temporary.root.resolve("replaced")))
            assertTrue(root.mkdir())
            GuestDnsServer.acquire(root)
            try {
                val port = file.readText().trim().toInt()
                assertEquals(port, owner.readText().trim().toInt())
                answersOn(port)
            } finally {
                GuestDnsServer.release(root)
            }
        } finally {
            GuestDnsServer.release(root)
        }
        assertFalse(file.exists())
    }

    private fun holder(owner: java.io.File, port: Int? = null): Process {
        val source = temporary.root.resolve("Holder.java")
        source.writeText("""
            class Holder {
                public static void main(String[] args) throws Exception {
                    var file = new java.io.RandomAccessFile(args[0], "rw");
                    file.getChannel().lock();
                    System.out.println("held");
                    System.in.read();
                    if (args.length > 1) {
                        file.setLength(0);
                        file.writeBytes(args[1] + "\n");
                        System.out.println("published");
                        System.in.read();
                    }
                }
            }
        """.trimIndent())
        val process = ProcessBuilder("${System.getProperty("java.home")}/bin/java", source.path, owner.path, *listOfNotNull(port?.toString()).toTypedArray()).start()
        assertEquals("held", process.inputStream.bufferedReader().readLine())
        return process
    }

    private fun within(seconds: Int, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + seconds * 1_000_000_000L
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            Thread.sleep(20)
        }
        return condition()
    }

    @Test fun aKilledOwnerIsReplacedOnItsPort() {
        val file = temporary.root.resolve(GuestDnsServer.PORT_FILE).apply { parentFile!!.mkdirs() }
        val port = GuestDnsServer.open(answer = ::addressAnswer).use { it.port }
        file.writeText("$port\n")
        val owner = file.resolveSibling(".droiddeck-dns-server").apply { writeText("$port\n") }
        val holder = holder(owner)
        val component = component()
        try {
            component.start()
            Thread.sleep(200)
            assertThrows(java.io.IOException::class.java) { udp(port, query("dd.test.invalid", 1), timeout = 200) }
            holder.destroyForcibly().waitFor()
            assertTrue(within(5) { runCatching { answersOn(port) }.isSuccess })
            assertTrue(within(5) { runCatching { file.readText().trim().toInt() }.getOrNull() == port })
        } finally {
            holder.destroyForcibly()
            component.stop()
        }
        assertFalse(file.exists())
    }

    @Test fun aLiveOwnerInAnotherProcessLendsItsPort() {
        val file = temporary.root.resolve(GuestDnsServer.PORT_FILE).apply { parentFile!!.mkdirs() }
        val server = GuestDnsServer.open(answer = ::addressAnswer)
        val holder = holder(file.resolveSibling(".droiddeck-dns-server").apply { writeText("${server.port}\n") })
        try {
            assertNull(GuestDnsServer.currentPort(temporary.root))
            GuestDnsServer.acquire(temporary.root)
            assertEquals(server.port, GuestDnsServer.currentPort(temporary.root))
            assertEquals(server.port, GuestDnsServer.awaitPort(temporary.root))
            server.close()
            assertNull(GuestDnsServer.currentPort(temporary.root))
        } finally {
            server.close()
            GuestDnsServer.release(temporary.root)
            holder.destroyForcibly()
        }
    }

    @Test fun aPortSomethingElseTookIsNotLent() {
        val file = temporary.root.resolve(GuestDnsServer.PORT_FILE).apply { parentFile!!.mkdirs() }
        DatagramSocket(0, InetAddress.getByName("127.0.0.1")).use { other ->
            val echo = Thread {
                runCatching {
                    while (true) {
                        val packet = DatagramPacket(ByteArray(512), 512)
                        other.receive(packet)
                        other.send(packet)
                    }
                }
            }.apply { isDaemon = true; start() }
            val holder = holder(file.resolveSibling(".droiddeck-dns-server").apply { writeText("${other.localPort}\n") })
            try {
                GuestDnsServer.acquire(temporary.root)
                assertTrue(echo.isAlive)
                assertNull(GuestDnsServer.currentPort(temporary.root))
            } finally {
                GuestDnsServer.release(temporary.root)
                holder.destroyForcibly()
            }
        }
    }

    @Test(timeout = 20_000) fun aStoppedCommandDoesNotWaitForThePort() {
        fun stopped(running: () -> Boolean) = assertEquals(
            "Stopped while waiting for DNS server",
            assertThrows(java.io.IOException::class.java) { GuestDnsServer.awaitPort(temporary.root, running = running) }.message,
        )
        var checks = 0
        stopped { ++checks < 3 }
        GuestDnsServer.acquire(temporary.root)
        try {
            stopped { false }
        } finally {
            GuestDnsServer.release(temporary.root)
        }
    }

    @Test(timeout = 20_000) fun aPipeOrAHugeFileInPlaceOfThePortNeverBlocks() {
        val file = temporary.root.resolve(GuestDnsServer.PORT_FILE).apply { parentFile!!.mkdirs() }
        val staged = java.io.File(file.path + ".staged")
        fun pipe(at: java.io.File) = assertEquals(0, ProcessBuilder("mkfifo", at.path).start().waitFor())
        fun check() {
            GuestDnsServer.acquire(temporary.root)
            try {
                assertTrue(file.isFile)
                answersOn(file.readText().trim().toInt())
                assertEquals(setOf(file.name, staged.name, ".droiddeck-dns-server"), file.parentFile!!.list()!!.toSet())
            } finally {
                GuestDnsServer.release(temporary.root)
            }
            assertFalse(file.exists())
        }
        pipe(file)
        pipe(staged)
        check()
        java.io.RandomAccessFile(file, "rw").use { it.setLength(1L shl 40) }
        check()
    }

    @Test fun aWaiterThatStartedBeforePublicationTakesOverTheSamePort() {
        val file = temporary.root.resolve(GuestDnsServer.PORT_FILE).apply { parentFile!!.mkdirs() }
        val port = GuestDnsServer.open(answer = ::addressAnswer).use { it.port }
        val holder = holder(file.resolveSibling(".droiddeck-dns-server"), port)
        val component = component()
        try {
            component.start()
            Thread.sleep(200)
            assertFalse(file.exists())
            holder.outputStream.apply { write(1); flush() }
            assertEquals("published", holder.inputStream.bufferedReader().readLine())
            holder.outputStream.apply { write(1); flush() }
            holder.waitFor()
            assertTrue(within(5) { runCatching { answersOn(port) }.isSuccess })
            assertTrue(within(5) { runCatching { file.readText().trim().toInt() }.getOrNull() == port })
        } finally {
            holder.destroyForcibly()
            component.stop()
        }
        assertFalse(file.exists())
    }

    @Test(timeout = 30_000) fun aWaiterOnAReplacedTreeLeavesTheNewOwnersPortAlone() {
        val file = temporary.root.resolve(GuestDnsServer.PORT_FILE)
        val directory = file.parentFile!!.apply { mkdirs() }
        val owner = file.resolveSibling(".droiddeck-dns-server")
        val before = holder(owner)
        var after: Process? = null
        try {
            GuestDnsServer.acquire(temporary.root)
            assertTrue(directory.renameTo(temporary.root.resolve("replaced")))
            directory.mkdirs()
            after = holder(owner)
            file.writeText("1\n")
            before.destroyForcibly().waitFor()
            Thread.sleep(500)
            assertEquals("1", file.readText().trim())
            assertTrue(after.isAlive)
            after.destroyForcibly().waitFor()
            assertTrue(within(5) { runCatching { answersOn(file.readText().trim().toInt()) }.isSuccess })
        } finally {
            GuestDnsServer.release(temporary.root)
            before.destroyForcibly()
            after?.destroyForcibly()
        }
    }

    @Test fun aLivePortIsPublishedAgainOnlyWhenTheTreeLostIt() {
        val file = temporary.root.resolve(GuestDnsServer.PORT_FILE).apply { parentFile!!.mkdirs() }
        val holder = holder(file.resolveSibling(".droiddeck-dns-server"), 4242)
        try {
            holder.outputStream.apply { write(1); flush() }
            assertTrue(within(3) { file.resolveSibling(".droiddeck-dns-server").readText().trim() == "4242" })
            GuestDnsServer.acquire(temporary.root)
            assertEquals("4242", file.readText().trim())
            GuestDnsServer.release(temporary.root)
            file.writeText("1\n")
            GuestDnsServer.acquire(temporary.root)
            assertEquals("1", file.readText().trim())
        } finally {
            GuestDnsServer.release(temporary.root)
            holder.destroyForcibly()
        }
    }

    @Test fun stoppingWhileAnotherProcessOwnsTheServerLeavesItAlone() {
        val before = dnsThreads()
        val file = temporary.root.resolve(GuestDnsServer.PORT_FILE).apply { parentFile!!.mkdirs(); writeText("1\n") }
        val holder = holder(file.resolveSibling(".droiddeck-dns-server"))
        try {
            repeat(3) {
                val component = component()
                component.start()
                assertEquals(setOf("guest-dns-wait"), (dnsThreads() - before).map { it.name }.toSet())
                component.stop()
                assertTrue(within(3) { (dnsThreads() - before).isEmpty() })
            }
            assertEquals("1", file.readText().trim())
            assertTrue(holder.isAlive)
        } finally {
            holder.destroyForcibly()
        }
    }

    @Test fun aRuntimeRenamedAwayIsNotCreatedAgain() {
        val root = temporary.newFolder("runtime")
        val away = root.resolveSibling("runtime.old")
        assertTrue(root.renameTo(away))
        LinuxNetworkLinkComponent(ApplicationProvider.getApplicationContext(), root).publish(details = false)
        GuestDnsServer.acquire(root)
        assertFalse(root.exists())
        assertTrue(away.renameTo(root))
        GuestDnsServer.acquire(root)
        try {
            answersOn(root.resolve(GuestDnsServer.PORT_FILE).readText().trim().toInt())
        } finally {
            repeat(2) { GuestDnsServer.release(root) }
        }
    }

    @Test fun linksAreNeverFollowed() {
        val outside = temporary.newFolder("outside")
        val root = temporary.newFolder("root")
        val file = root.resolve(GuestDnsServer.PORT_FILE).apply { parentFile!!.mkdirs() }
        fun link(name: java.io.File, target: String) = java.nio.file.Files.createSymbolicLink(name.toPath(), outside.resolve(target).toPath())
        fun run(check: () -> Unit) = LinuxNetworkLinkComponent(ApplicationProvider.getApplicationContext(), root).let { component ->
            component.start()
            try { check() } finally { component.stop() }
        }
        for (name in listOf("port", "staged")) outside.resolve(name).writeText("keep")
        link(file, "port")
        link(java.io.File(file.path + ".staged"), "staged")
        run {
            assertFalse(java.nio.file.Files.isSymbolicLink(file.toPath()))
            answersOn(file.readText().trim().toInt())
        }
        for (name in listOf("port", "staged")) assertEquals("keep", outside.resolve(name).readText())
        val owner = file.resolveSibling(".droiddeck-dns-server").apply { delete() }
        link(owner, "owner")
        run { assertFalse(file.exists()) }
        assertFalse(outside.resolve("owner").exists())
        val other = temporary.newFolder("other")
        other.resolve("run").mkdirs()
        java.nio.file.Files.createSymbolicLink(other.resolve(GuestNameService.DIR).toPath(), outside.toPath())
        GuestDnsServer.acquire(other)
        GuestDnsServer.release(other)
        assertEquals(setOf("port", "staged"), outside.list()!!.toSet())
    }
}
