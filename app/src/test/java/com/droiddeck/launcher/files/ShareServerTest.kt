package com.droiddeck.launcher.files

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.net.InetAddress
import java.net.Socket

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ShareServerTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var root: File
    private lateinit var server: ShareServer
    private var cookie = ""

    private class Answer(val code: Int, val headers: String, val body: ByteArray) {
        val text get() = String(body, Charsets.UTF_8)
    }

    @Before fun start() {
        root = temp.newFolder("shared").canonicalFile
        File(root, "notes.txt").writeText("0123456789")
        File(root, "Saves").mkdir()
        File(root, "Saves/slot 1.sav").writeText("save")
        temp.newFile("secret.txt").writeText("secret")
        server = ShareServer(root, InetAddress.getLoopbackAddress(), 0, PIN, { "page".toByteArray() }, JSONObject(), 60_000, {}, {})
    }

    @After fun stop() = server.close()

    private fun ask(method: String, target: String, body: ByteArray? = null, headers: List<String> = emptyList(), host: String = "127.0.0.1:${server.port}"): Answer =
        Socket(InetAddress.getLoopbackAddress(), server.port).use { socket ->
            socket.soTimeout = 10_000
            val lines = listOf("$method $target HTTP/1.1", "Host: $host") + headers + listOfNotNull(cookie.takeIf { it.isNotEmpty() }?.let { "Cookie: $it" }, body?.let { "Content-Length: ${it.size}" })
            socket.getOutputStream().apply { write((lines.joinToString("\r\n") + "\r\n\r\n").toByteArray()); body?.let(::write); flush() }
            val all = socket.getInputStream().readBytes()
            val split = String(all, Charsets.ISO_8859_1).indexOf("\r\n\r\n")
            val head = String(all, 0, split, Charsets.UTF_8)
            Answer(head.split(' ')[1].toInt(), head, all.copyOfRange(split + 4, all.size))
        }

    private fun signIn() {
        val answer = ask("POST", "/login", PIN.toByteArray())
        assertEquals(200, answer.code)
        cookie = answer.headers.lines().first { it.startsWith("Set-Cookie: ") }.removePrefix("Set-Cookie: ").substringBefore(';')
    }

    private val mine = listOf("X-Files: 1")

    @Test fun `nothing is readable or writable before the pin`() {
        assertEquals(200, ask("GET", "/").code)
        assertEquals(401, ask("GET", "/list?path=").code)
        assertEquals(401, ask("GET", "/file?path=notes.txt").code)
        assertEquals(401, ask("GET", "/zip?path=").code)
        assertEquals(401, ask("PUT", "/file?path=new.txt", "x".toByteArray(), mine).code)
        assertFalse(File(root, "new.txt").exists())
    }

    @Test fun `a visitor who dawdles before the pin loses the place`() {
        val quick = ShareServer(root, InetAddress.getLoopbackAddress(), 0, PIN, { "page".toByteArray() }, JSONObject(), 60_000, {}, {}, setupMs = 600)
        try {
            for (start in listOf("G", "POST /login HTTP/1.1\r\nHost: 127.0.0.1:${quick.port}\r\nContent-Length: 60\r\n\r\n")) {
                Socket(InetAddress.getLoopbackAddress(), quick.port).use { socket ->
                    socket.soTimeout = 100
                    val began = System.nanoTime()
                    socket.getOutputStream().write(start.toByteArray())
                    var closed = false
                    var sent = 0
                    while (!closed && System.nanoTime() - began < 10_000_000_000L) {
                        closed = try {
                            socket.getOutputStream().write('1'.code)
                            sent++
                            socket.getInputStream().read() < 0
                        } catch (_: java.net.SocketTimeoutException) {
                            false
                        } catch (_: java.io.IOException) {
                            true
                        }
                    }
                    assertTrue(closed)
                    // A sign-in that arrived whole would have been answered and closed as well.
                    assertTrue("sent $sent", sent < 60)
                }
            }
        } finally {
            quick.close()
        }
    }

    @Test fun `a link that leads out of the folder is not listed`() {
        val outside = java.nio.file.Files.createTempFile("outside", ".txt")
        org.junit.Assume.assumeTrue(runCatching { java.nio.file.Files.createSymbolicLink(File(root, "way").toPath(), outside) }.isSuccess)
        java.nio.file.Files.createSymbolicLink(File(root, "near").toPath(), File("notes.txt").toPath())
        // Java on Windows does not follow links when it works out a path.
        org.junit.Assume.assumeTrue(File(root, "way").canonicalPath == outside.toFile().canonicalPath)
        signIn()
        val items = JSONObject(ask("GET", "/list?path=").text).getJSONArray("items")
        assertEquals(listOf("Saves", "near", "notes.txt"), (0 until items.length()).map { items.getJSONObject(it).getString("name") })
    }

    @Test fun `a folder with a pipe in it can still be downloaded`() {
        org.junit.Assume.assumeTrue(runCatching { ProcessBuilder("mkfifo", File(root, "pipe").path).start().waitFor() }.getOrNull() == 0 && !File(root, "pipe").isFile)
        signIn()
        assertEquals(200, ask("GET", "/zip?path=").code)
    }

    @Test fun `an upload with a date before 1970 still arrives`() {
        signIn()
        assertEquals(200, ask("PUT", "/file?path=old.txt&time=-1", "old".toByteArray(), mine).code)
        assertEquals("old", File(root, "old.txt").readText())
    }

    @Test fun `a listing shows the folder and downloads keep their bytes`() {
        signIn()
        val items = JSONObject(ask("GET", "/list?path=").text).getJSONArray("items")
        assertEquals(listOf("Saves", "notes.txt"), (0 until items.length()).map { items.getJSONObject(it).getString("name") })
        assertEquals("0123456789", ask("GET", "/file?path=notes.txt").text)
        assertEquals("save", ask("GET", "/file?path=Saves%2Fslot+1.sav").text)
    }

    @Test fun `a broken download continues where it stopped`() {
        signIn()
        val part = ask("GET", "/file?path=notes.txt", headers = listOf("Range: bytes=4-6"))
        assertEquals(206, part.code)
        assertEquals("456", part.text)
        assertEquals("89", ask("GET", "/file?path=notes.txt", headers = listOf("Range: bytes=-2")).text)
        assertEquals(416, ask("GET", "/file?path=notes.txt", headers = listOf("Range: bytes=10-")).code)
    }

    @Test fun `paths cannot leave the shared folder`() {
        signIn()
        for (path in listOf("..%2Fsecret.txt", "Saves%2F..%2F..%2Fsecret.txt", "..", "%2F..%2Fsecret.txt")) {
            val answer = ask("GET", "/file?path=$path")
            assertTrue("$path gave ${answer.code}", answer.code in 400..499)
            assertFalse(answer.text.contains("secret"))
        }
        assertTrue(ask("PUT", "/file?path=..%2Fplanted.txt", "x".toByteArray(), mine).code in 400..499)
        assertFalse(File(root.parentFile, "planted.txt").exists())
    }

    @Test fun `an upload lands whole and never replaces a file`() {
        signIn()
        val bytes = ByteArray(700_000) { (it * 31).toByte() }
        assertEquals(200, ask("PUT", "/file?path=Saves%2Fbig.bin&time=1700000000000", bytes, mine).code)
        assertArrayEquals(bytes, File(root, "Saves/big.bin").readBytes())
        assertEquals(1_700_000_000_000, File(root, "Saves/big.bin").lastModified())
        val second = ask("PUT", "/file?path=notes.txt", "other".toByteArray(), mine)
        assertEquals(200, second.code)
        assertEquals("0123456789", File(root, "notes.txt").readText())
        assertEquals("other", File(root, JSONObject(second.text).getString("name")).readText())
        assertTrue(root.walk().none { it.name.endsWith(".part") })
    }

    @Test fun `another site cannot send files with the browser's sign-in`() {
        signIn()
        assertEquals(403, ask("PUT", "/file?path=new.txt", "x".toByteArray()).code)
        assertEquals(403, ask("GET", "/list?path=", host = "evil.example:${server.port}").code)
    }

    @Test fun `files sent at once under one name are all kept`() {
        signIn()
        val senders = (1..8).map { n -> Thread { ask("PUT", "/file?path=same.txt", "from $n".toByteArray(), mine) }.apply { start() } }
        senders.forEach { it.join() }
        assertEquals((1..8).map { "from $it" }.toSet(), root.listFiles()!!.filter { it.name.startsWith("same") }.map { it.readText() }.toSet())
    }

    @Test fun `files sent and copied at once under one name are all kept`() {
        signIn()
        val sources = (1..8).map { temp.newFolder("copy$it").resolve("same.txt").apply { writeText("copy $it") } }
        val host = object : ArchiveHost {
            override fun checkpoint() = Unit
            override fun onItem(name: String) = Unit
            override fun onBytes(count: Long) = Unit
            override fun place(target: File, size: Long, modified: Long) = FileNames.free(target)
            override fun skipped(path: String, why: FileFault) = Unit
        }
        val work = (1..8).map { n -> Thread { ask("PUT", "/file?path=same.txt", "from $n".toByteArray(), mine) } } +
            sources.map { source -> Thread { FileTransfer(host, { _, _ -> }, {}).copy(source, File(root, "same.txt")) } }
        work.shuffled().onEach { it.start() }.forEach { it.join() }
        assertEquals((1..8).flatMap { listOf("from $it", "copy $it") }.toSet(), root.listFiles()!!.filter { it.name.startsWith("same") }.map { it.readText() }.toSet())
    }

    @Test fun `an upload still going when sharing stops leaves nothing`() {
        signIn()
        Socket(InetAddress.getLoopbackAddress(), server.port).use { socket ->
            socket.soTimeout = 10_000
            val head = listOf("PUT /file?path=late.txt HTTP/1.1", "Host: 127.0.0.1:${server.port}", "X-Files: 1", "Cookie: $cookie", "Content-Length: 10")
            socket.getOutputStream().apply { write((head.joinToString("\r\n") + "\r\n\r\n12345").toByteArray()); flush() }
            val end = System.nanoTime() + 5_000_000_000L
            while (root.list()!!.none { it.endsWith(".part") } && System.nanoTime() < end) Thread.sleep(5)
            assertTrue("the upload never started", root.list()!!.any { it.endsWith(".part") })
            server.close()
            runCatching { socket.getOutputStream().apply { write("67890".toByteArray()); flush() } }
            runCatching { socket.getInputStream().readBytes() }
        }
        val end = System.nanoTime() + 5_000_000_000L
        while (root.list()!!.any { it.endsWith(".part") } && System.nanoTime() < end) Thread.sleep(5)
        assertEquals(setOf("notes.txt", "Saves"), root.list()!!.toSet())
    }

    @Test fun `another folder of the same name is not shared`() {
        signIn()
        assertEquals(200, ask("GET", "/list?path=").code)
        assertTrue(root.renameTo(File(temp.root, "moved")))
        root.mkdir()
        org.junit.Assume.assumeTrue("needs inodes", FileMark.of(root)?.id != null)
        File(root, "private.txt").writeText("private")
        assertEquals(403, ask("GET", "/file?path=private.txt").code)
        assertTrue(runCatching { ask("GET", "/list?path=") }.isFailure)
    }

    /** Starts sending ten bytes to [path], runs [then] with five of them there, and hangs up. */
    private fun halfAnUpload(path: String, dir: File, then: () -> Unit) = Socket(InetAddress.getLoopbackAddress(), server.port).use { socket ->
        val head = listOf("PUT /file?path=$path HTTP/1.1", "Host: 127.0.0.1:${server.port}", "X-Files: 1", "Cookie: $cookie", "Content-Length: 10")
        socket.getOutputStream().apply { write((head.joinToString("\r\n") + "\r\n\r\n12345").toByteArray()); flush() }
        assertTrue("the upload never started", soon { dir.list()!!.any { it.endsWith(".part") } })
        then()
    }

    private fun soon(done: () -> Boolean): Boolean {
        val end = System.nanoTime() + 5_000_000_000L
        while (!done() && System.nanoTime() < end) Thread.sleep(5)
        return done()
    }

    /** The way to [dir] that lasts while it is open. */
    private fun held(dir: File): HeldFolder {
        val open = java.nio.channels.FileChannel.open(dir.toPath(), java.nio.file.StandardOpenOption.READ)
        val at = File("/proc/self/fd").listFiles()!!.last { runCatching { it.canonicalFile == dir.canonicalFile }.getOrDefault(false) }
        return HeldFolder(at) { open.close() }
    }

    @Test fun `an upload that breaks off leaves nothing in a folder that was renamed meanwhile`() {
        org.junit.Assume.assumeTrue("needs /proc", File("/proc/self/fd").isDirectory)
        server.close()
        server = ShareServer(root, InetAddress.getLoopbackAddress(), 0, PIN, { "page".toByteArray() }, JSONObject(), 60_000, {}, {}, hold = ::held)
        signIn()
        val moved = File(root, "Moved")
        halfAnUpload("Saves%2Flate.txt", File(root, "Saves")) { assertTrue(File(root, "Saves").renameTo(moved)) }
        assertTrue(soon { moved.list()!!.none { it.endsWith(".part") } })
        assertEquals(listOf("slot 1.sav"), moved.list()!!.toList())
    }

    @Test fun `uploads leave room for everything else, also together`() {
        server.close()
        server = ShareServer(root, InetAddress.getLoopbackAddress(), 0, PIN, { "page".toByteArray() }, JSONObject(), 60_000, {}, {}, free = { FileGate.SPARE + 14 })
        signIn()
        fun refused(size: Int) = assertEquals(507, ask("PUT", "/file?path=more.txt", headers = mine + "Content-Length: $size").code)
        refused(15)
        halfAnUpload("late.txt", root) { refused(10) }
        assertTrue(soon { root.list()!!.none { it.endsWith(".part") } })
        assertTrue(soon { ask("PUT", "/file?path=more.txt", ByteArray(14), mine).code == 200 })
    }

    /** A server that holds on to the folder itself, as the app's does, with the way to it and what a card would say of its path. */
    private fun holding(test: (ShareServer) -> Unit) {
        val numbers = File("/proc/self/fd")
        org.junit.Assume.assumeTrue("needs /proc", numbers.isDirectory)
        java.nio.channels.FileChannel.open(root.toPath(), java.nio.file.StandardOpenOption.READ).use {
            val at = numbers.listFiles()!!.first { runCatching { it.canonicalFile == root }.getOrDefault(false) }
            val card = object : File(root.path) { override fun getAbsolutePath() = "/storage/1234-5678/shared" }
            val old = server
            server = ShareServer(card, InetAddress.getLoopbackAddress(), 0, PIN, { "page".toByteArray() }, JSONObject(), 60_000, {}, {}, at = at)
            try { signIn(); test(server) } finally { server.close(); server = old }
        }
    }

    @Test fun `a folder reached through its handle works like any other`() = holding {
        assertEquals("0123456789", ask("GET", "/file?path=notes.txt").text)
        assertEquals("shared", JSONObject(ask("GET", "/list?path=").text).getString("root"))
        assertTrue(ask("GET", "/zip?path=").headers.contains("shared.zip"))
        assertEquals(200, ask("PUT", "/file?path=Saves%2Fnew", "new".toByteArray(), mine).code)
        assertEquals("new", File(root, "Saves/new").readText())
        assertEquals(200, ask("POST", "/folder?path=Made", ByteArray(0), mine).code)
        assertTrue(File(root, "Made").isDirectory)
        for (path in listOf("..", "..%2Fsecret.txt", "Saves%2F..%2F..%2Fsecret.txt")) assertEquals(403, ask("GET", "/file?path=$path").code)
    }

    @Test fun `another folder of the same name on a card is not shared`() = holding {
        assertTrue(root.renameTo(File(temp.root, "moved")))
        root.mkdir()
        File(root, "private.txt").writeText("private")
        assertEquals(403, ask("GET", "/file?path=private.txt").code)
    }

    @Test fun `a download that is under way takes nothing from another folder of the same name`() = holding {
        val names = listOf("a.bin", "b.bin")
        val big = ByteArray(24_000_000).also { java.util.Random(1).nextBytes(it) }
        root.listFiles()!!.forEach { it.deleteRecursively() }
        names.forEach { File(root, it).writeBytes(big) }
        Socket(InetAddress.getLoopbackAddress(), server.port).use { socket ->
            socket.soTimeout = 10_000
            socket.getOutputStream().apply { write("GET /zip?path= HTTP/1.1\r\nHost: 127.0.0.1:${server.port}\r\nCookie: $cookie\r\n\r\n".toByteArray()); flush() }
            val input = socket.getInputStream()
            var line = 0
            while (line < 4) { val b = input.read(); if (b == '\r'.code || b == '\n'.code) line++ else line = 0 }
            assertTrue(root.renameTo(File(temp.root, "moved")))
            root.mkdir()
            names.forEach { File(root, it).writeText("private") }
            val got = ArrayList<Int>()
            runCatching {
                java.util.zip.ZipInputStream(input).use { zip -> while (true) { zip.nextEntry ?: break; got += zip.readBytes().size } }
            }
            assertTrue(got.toString(), got.size < 2 && got.all { it == big.size })
        }
    }

    @Test fun `the trash is not for visitors`() {
        signIn()
        assertEquals(403, ask("PUT", "/file?path=.droiddeck-trash%2Fx", "x".toByteArray(), mine).code)
    }

    @Test fun `a download leaves the trash out however its name is written`() {
        signIn()
        for (name in listOf(FileTrash.FOLDER, FileTrash.FOLDER.uppercase())) {
            val bin = File(root, "Saves/$name").apply { mkdirs() }
            File(bin, "deleted").writeText("deleted")
            val names = java.util.zip.ZipInputStream(ask("GET", "/zip?path=").body.inputStream()).use { zip -> generateSequence { zip.nextEntry?.name }.toList() }
            assertTrue(names.toString(), "Saves/slot 1.sav" in names && names.none { "deleted" in it })
            bin.deleteRecursively()
        }
    }

    @Test fun `guessing the pin ends the sharing`() {
        repeat(8) { assertEquals(401, ask("POST", "/login", "999999".toByteArray()).code) }
        assertTrue(runCatching { ask("POST", "/login", PIN.toByteArray()).code }.getOrDefault(0) != 200)
    }

    @Test fun `tries sent at once count like tries one by one`() {
        val waiting = (1..9).map {
            Socket(InetAddress.getLoopbackAddress(), server.port).apply {
                soTimeout = 10_000
                getOutputStream().apply { write("POST /login HTTP/1.1\r\nHost: 127.0.0.1:${server.port}\r\nContent-Length: 6\r\n\r\n".toByteArray()); flush() }
            }
        }
        val answers = waiting.mapIndexed { n, socket ->
            socket.use {
                runCatching { it.getOutputStream().apply { write((if (n < 8) "999999" else PIN).toByteArray()); flush() } }
                runCatching { String(it.getInputStream().readBytes()).split(' ')[1] }.getOrDefault("closed")
            }
        }
        assertEquals(List(7) { "401" }, answers.take(7))
        assertTrue(answers.toString(), "200" !in answers)
    }

    @Test fun `a folder that cannot be made says why`() {
        signIn()
        assertEquals("EXISTS", ask("POST", "/folder?path=Saves", ByteArray(0), mine).also { assertEquals(409, it.code) }.text)
        assertEquals(200, ask("POST", "/folder?path=New", ByteArray(0), mine).code)
    }

    @Test fun `a malformed request is refused and the server carries on`() {
        signIn()
        assertEquals(400, ask("GET", "/file?path=notes.txt", headers = listOf("Range: bytes=99999999999999999999-")).code)
        assertEquals(200, ask("GET", "/list?path=").code)
    }

    private companion object {
        const val PIN = "482913"
    }
}
