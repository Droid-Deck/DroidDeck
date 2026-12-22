package com.droiddeck.launcher.session

import com.droiddeck.launcher.core.LogRedactor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.Writer

class SessionSteamLogsTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun names(files: List<File>) = files.map { it.name }.sorted()

    @Test fun onlyWhatTheSessionWroteIsCollected() {
        val logs = tmp.newFolder("logs")
        val session = tmp.newFolder("session")
        val out = tmp.newFolder("out")
        File(logs, "console_log.txt").writeText("old line\n")
        File(logs, "cef_log.txt").writeText("old cef\n")
        File(logs, "cef_log.previous.txt").writeText("older cef\n")
        File(logs, "shrunk.txt").writeText("a long old line\n")
        File(logs, "untouched.txt").writeText("nothing new\n")
        SessionArtifacts.markSteamLogs(session, logs)

        File(logs, "console_log.txt").appendText("new line\n")
        File(logs, "cef_log.previous.txt").delete()
        File(logs, "cef_log.txt").renameTo(File(logs, "cef_log.previous.txt"))
        File(logs, "cef_log.txt").writeText("this session's cef\n")
        File(logs, "shrunk.txt").writeText("short\n")
        File(logs, "content_log.txt").writeText("created this session\n")

        val copied = SessionArtifacts.copySessionLogs(logs, session, out)
        assertEquals(listOf("cef_log.txt", "console_log.txt", "content_log.txt", "shrunk.txt"), names(copied))
        assertEquals("new line\n", File(out, "console_log.txt").readText())
        assertEquals("this session's cef\n", File(out, "cef_log.txt").readText())
        assertEquals("short\n", File(out, "shrunk.txt").readText())
        assertFalse(File(out, "cef_log.previous.txt").exists())
        assertFalse(File(out, "untouched.txt").exists())
    }

    @Test fun aLineCutByTheMarkIsLeftOut() {
        val logs = tmp.newFolder("logs")
        val session = tmp.newFolder("session")
        val out = tmp.newFolder("out")
        File(logs, "web.txt").writeText("old\nGET /x?sessionid=")
        SessionArtifacts.markSteamLogs(session, logs)
        File(logs, "web.txt").appendText("abcdef123456 200\nnext line\n")
        SessionArtifacts.copySessionLogs(logs, session, out)
        assertEquals("next line\n", File(out, "web.txt").readText())
    }

    @Test fun withoutMarksEveryLogUnderTheCapIsCollectedAndRedacted() {
        val logs = tmp.newFolder("logs")
        val out = tmp.newFolder("out")
        File(logs, "web.txt").writeText("GET /x?sessionid=abcdef123456 200\n")
        File(logs, "big.txt").outputStream().use { it.write(ByteArray(8 * 1024 * 1024)) }
        val copied = SessionArtifacts.copySessionLogs(logs, tmp.newFolder("session"), out)
        assertEquals(listOf("web.txt"), names(copied))
        assertFalse(File(out, "web.txt").readText().contains("abcdef123456"))
    }

    private val limit = 8 * 1024 * 1024
    private val secretLine = "GET /x?sessionid=abcdef123456 200\n"

    private fun collect(before: String, session: String): String {
        val logs = tmp.newFolder("logs")
        val dir = tmp.newFolder("session")
        val log = File(logs, "web.txt").apply { writeText(before) }
        SessionArtifacts.markSteamLogs(dir, logs)
        log.appendText(session)
        val copied = SessionArtifacts.copySessionLogs(logs, dir, tmp.newFolder("out"))
        assertEquals(listOf("web.txt"), names(copied))
        assertEquals(before + session, log.readText())
        return copied.single().readText()
    }

    private fun lines(size: Int, name: String = "line") = buildString {
        var n = 0
        while (length + 40 < size) append("$name ${n++}\n")
        append("x".repeat(size - length - 1)).append('\n')
    }

    @Test fun aSessionLogUnderOrAtTheLimitIsCollectedWhole() {
        listOf(limit - 1, limit).forEach { size ->
            val text = lines(size)
            assertEquals(size, text.length)
            assertEquals(text, collect("", text))
            tmp.root.listFiles()!!.forEach { it.deleteRecursively() }
        }
    }

    @Test fun aSessionLogOverTheLimitKeepsItsStartAndItsEnd() {
        listOf(limit + 1, 3 * limit).forEach { size ->
            val text = "first\n" + secretLine + lines(size - 11 - 2 * secretLine.length) + secretLine + "last\n"
            assertEquals(size, text.length)
            val got = collect("before\n".repeat(1000), text)
            assertTrue(got.toByteArray().size <= limit)
            assertTrue(got.length > limit * 9 / 10)
            assertTrue(got.startsWith("first\n"))
            assertTrue(got.endsWith("last\n"))
            assertFalse(got.contains("before"))
            assertFalse(got.contains("abcdef123456"))
            val (head, tail) = got.split(EnhancedSessionLogShare.TRUNCATION_MARKER)
            val source = text.lines().toHashSet()
            assertTrue((head.lines() + tail.lines()).all { it in source || it.startsWith("GET /x?") })
            tmp.root.listFiles()!!.forEach { it.deleteRecursively() }
        }
    }

    @Test fun aSecretAcrossEitherCutIsNeverWritten() {
        listOf("\n", "\r\n", "\r").forEach { end ->
            (0..60 step 7).forEach { shift ->
                val secret = "GET /x?sessionid=abcdef123456abcdef123456 200"
                val text = "first" + "x".repeat(shift) + end + (secret + end).repeat(2 * limit / secret.length) + "last" + end
                val got = collect("before$end", text)
                val (head, tail) = got.split(EnhancedSessionLogShare.TRUNCATION_MARKER)
                assertFalse(got.contains("123456"))
                assertTrue(head.startsWith("first") && tail.endsWith("last\n"))
                assertEquals(setOf(LogRedactor.redact(secret)), (head.lines().drop(1) + tail.lines()).toSet() - setOf("", "last"))
                assertTrue(got.toByteArray().size <= limit)
                tmp.root.listFiles()!!.forEach { it.deleteRecursively() }
            }
        }
    }

    @Test fun aLogOverTheLimitStaysUnderItWhenScrubbingMakesItLonger() {
        val short = "sessionid=abcd\n"
        assertTrue(LogRedactor.redact(short.trim()).length > short.length)
        val grown = short.repeat(limit / short.length)
        val plain = lines(limit)
        listOf(grown + grown, grown + plain, plain + grown).forEach { middle ->
            val got = collect("before\n", "first\n" + middle + "last\n")
            val (head, tail) = got.split(EnhancedSessionLogShare.TRUNCATION_MARKER)
            assertTrue(got.toByteArray().size <= limit)
            assertTrue(got.length > limit * 9 / 10)
            assertTrue(head.startsWith("first\n") && head.length > limit / 4)
            assertTrue(tail.endsWith("last\n") && tail.length > limit / 4)
            val allowed = plain.lines().toHashSet() + setOf("first", "last", LogRedactor.redact(short.trim()))
            assertTrue((head.lines() + tail.lines()).all { it in allowed })
            tmp.root.listFiles()!!.forEach { it.deleteRecursively() }
        }
    }

    @Test fun aLogAtTheLimitStaysUnderItWhenScrubbingMakesItLonger() {
        val short = "sessionid=abcd\n"
        assertTrue(LogRedactor.redact(short.trim()).length > short.length)
        val text = "first\n" + short.repeat((limit - 100) / short.length)
        val whole = text + "\n".repeat(limit - text.length - 5) + "last\n"
        assertEquals(limit, whole.length)
        val got = collect("before\n", whole)
        val (head, tail) = got.split(EnhancedSessionLogShare.TRUNCATION_MARKER)
        assertTrue(got.toByteArray().size in limit * 9 / 10..limit)
        assertTrue(head.startsWith("first\n") && head.length > limit / 4)
        assertTrue(tail.endsWith("\nlast\n") && tail.length > limit / 4)
        val allowed = whole.lines().toHashSet() + LogRedactor.redact(short.trim())
        assertTrue((head.lines() + tail.lines()).all { it in allowed })
    }

    @Test fun whatALogGrowsByWhileItIsCopiedIsNotRead() {
        listOf(1000, limit, 3 * limit).forEach { size ->
            (2..4).forEach { moment ->
                val logs = tmp.newFolder("logs")
                val dir = tmp.newFolder("session")
                SessionArtifacts.markSteamLogs(dir, logs)
                val log = File(logs, "web.txt").apply { writeText(lines(size - 5) + "last\n") }
                var asked = 0
                val copied = SessionArtifacts.copySessionLogs(logs, dir, tmp.newFolder("out"), shouldStop = {
                    if (++asked == moment) log.appendText("late\n".repeat(limit / 5))
                    false
                })
                val got = copied.single().readText()
                assertTrue(log.length() > size + limit / 2)
                assertTrue(got.endsWith("last\n"))
                assertFalse(got.contains("late"))
                assertTrue(got.length in minOf(size, limit) * 9 / 10..limit)
                tmp.root.listFiles()!!.forEach { it.deleteRecursively() }
            }
        }
    }

    @Test fun aLogUnderTheLimitStaysWholeWhenScrubbingMakesItLonger() {
        val short = "sessionid=abcd\n"
        val text = "first\n" + short.repeat((limit - 100) / short.length) + "last\n"
        assertTrue(text.length < limit)
        val got = collect("before\n", text)
        assertTrue(got.length > limit)
        assertEquals("first\n" + "${LogRedactor.redact(short.trim())}\n".repeat((limit - 100) / short.length) + "last\n", got)
    }

    private fun collectWhileWritten(start: String, rest: String): String {
        val logs = tmp.newFolder("logs")
        val dir = tmp.newFolder("session")
        SessionArtifacts.markSteamLogs(dir, logs)
        val log = File(logs, "web.txt").apply { writeText(start) }
        var asked = 0
        val copied = SessionArtifacts.copySessionLogs(logs, dir, tmp.newFolder("out"), shouldStop = {
            if (++asked == 2) log.appendText(rest)
            false
        })
        return copied.single().readText().also { tmp.root.listFiles()!!.forEach { it.deleteRecursively() } }
    }

    @Test fun aLineStillBeingWrittenAtTheStartOfTheCopyIsFinishedOrLeftOut() {
        val value = "abcdvwxyefghqrst"
        listOf("sessionid=\"", "sessionid=", "{\"access_token\": \"").forEach { key ->
            (1 until value.length).forEach { cut ->
                val long = if (cut == 6) listOf("ok\n" + lines(2 * limit)) else emptyList()
                (listOf("ok\n") + long).forEach { before ->
                    val start = before + "GET /x?" + key + value.take(cut)
                    val rest = value.drop(cut) + "\" 200"
                    val whole = LogRedactor.redact("GET /x?$key$value\" 200")
                    val finished = collectWhileWritten(start, "$rest\nlate\n")
                    assertTrue(finished.endsWith("\n$whole\n"))
                    assertFalse(finished.contains("abc") || finished.contains("qrst"))
                    listOf(rest, "y".repeat(3 * LogRedactor.MAX_LINE_LENGTH) + "\n").forEach {
                        val left = collectWhileWritten(start, it)
                        assertFalse(left.contains("GET") || left.contains("abc") || left.contains("yyy"))
                        assertTrue(left.startsWith("ok\n"))
                    }
                }
            }
        }
    }

    @Test fun aLogThatEndsWithoutALineEndKeepsItsLastLine() {
        assertEquals("ok\nlast\n", collect("", "ok\nlast"))
        tmp.root.listFiles()!!.forEach { it.deleteRecursively() }
        assertTrue(collectWhileWritten("ok\nlast", "").endsWith("last\n"))
    }

    @Test fun aLogReplacedWhileItIsCopiedIsNeverCutInsideALine() {
        val line = "GET /x?sessionid=\"abcdvwxyefghqrst\" 200\n"
        listOf(0, 9, 18, 27).forEach { shift ->
            listOf(2, 9000, 6_000_000).forEach { moment ->
                listOf(true, false).forEach { rename ->
                    val logs = tmp.newFolder("logs")
                    val dir = tmp.newFolder("session")
                    SessionArtifacts.markSteamLogs(dir, logs)
                    val log = File(logs, "web.txt").apply { writeText("ok\n" + line.repeat(2 * limit / line.length)) }
                    val other = "x".repeat(shift) + "\n" + line.repeat((if (rename) 3 * limit else 20) / line.length)
                    var asked = 0
                    val copied = SessionArtifacts.copySessionLogs(logs, dir, tmp.newFolder("out"), shouldStop = {
                        if (++asked == moment) {
                            if (rename) log.renameTo(File(logs.parentFile, "web.previous.txt"))
                            log.writeText(other)
                        }
                        false
                    })
                    copied.forEach { assertFalse(it.readText().contains("abc") || it.readText().contains("qrst")) }
                    tmp.root.listFiles()!!.forEach { it.deleteRecursively() }
                }
            }
        }
    }

    @Test fun skippingAnUnfinishedLineCanBeStopped() {
        val logs = tmp.newFolder("logs")
        val dir = tmp.newFolder("session")
        val log = File(logs, "web.txt").apply { writeText("x") }
        SessionArtifacts.markSteamLogs(dir, logs)
        log.appendText("x".repeat(limit / 2) + "\nlast\n")
        var asked = 0
        val copied = SessionArtifacts.copySessionLogs(logs, dir, tmp.newFolder("out"), shouldStop = { ++asked > 1000 })
        assertTrue(copied.isEmpty())
        assertTrue(asked < 1100)
    }

    @Test fun aLineCutByTheMarkIsLeftOutOfALogOverTheLimit() {
        val got = collect("old\nGET /x?sessionid=", "abcdef123456 200\nfirst\n" + lines(2 * limit) + "last\n")
        assertTrue(got.startsWith("first\n"))
        assertTrue(got.endsWith("last\n"))
        assertFalse(got.contains("abcdef123456"))
    }

    @Test fun aLongLineAcrossTheCutIsNeverSplit() {
        val half = limit / 2
        fun long(size: Int) = "secretsecret ".repeat(size / 13 + 1) + "\n"
        listOf(
            lines(half - 20_000) + long(40_000) + lines(limit) + long(40_000) + lines(half - 20_000),
            lines(1000) + long(2 * limit) + lines(1000),
            long(limit - 5_000) + long(2 * limit).trimEnd('\n'),
            long(2 * limit).trimEnd('\n'),
        ).forEach { text ->
            val got = collect("before\n", text)
            val source = text.lines().toHashSet()
            val (head, tail) = got.split(EnhancedSessionLogShare.TRUNCATION_MARKER)
            assertTrue((head.lines() + tail.lines()).all { it.isEmpty() || it in source || it == LogRedactor.OVERSIZED_LINE })
            tmp.root.listFiles()!!.forEach { it.deleteRecursively() }
        }
    }

    private fun rpcs3Root(): Pair<File, File> {
        val root = tmp.newFolder("rootfs")
        return root to File(root, "root/.cache/rpcs3").apply { mkdirs() }
    }

    @Test fun rpcs3LogRewrittenThisSessionIsCollectedAloneAndRedacted() {
        val (root, logs) = rpcs3Root()
        val session = tmp.newFolder("session")
        val out = File(session, "rpcs3")
        File(logs, "RPCS3.log").writeText("earlier run\n")
        File(logs, "RPCS3.log.gz").writeBytes(byteArrayOf(0x1f, 0x8b.toByte(), 8, 0))
        File(logs, "RPCS3.buf").writeText("lock\n")
        SessionArtifacts.markRpcs3Log(session, root)

        File(logs, "RPCS3.log").writeText("PPU: compiling\nGET /x?sessionid=abcdef123456 200\n")
        File(logs, "RPCS3.log.gz").appendBytes(byteArrayOf(1, 2, 3))
        File(logs, "RPCS3.buf").appendText("more\n")

        val copied = SessionArtifacts.copyRpcs3Log(logs, session, out)
        assertEquals(listOf("RPCS3.log"), names(copied))
        val text = File(out, "RPCS3.log").readText()
        assertTrue(text.startsWith("PPU: compiling\n"))
        assertFalse(text.contains("abcdef123456"))
        assertEquals(listOf("RPCS3.log"), out.list()!!.sorted())
    }

    @Test fun rpcs3LogFirstWrittenThisSessionIsCollected() {
        val (root, logs) = rpcs3Root()
        val session = tmp.newFolder("session")
        val out = File(session, "rpcs3")
        SessionArtifacts.markRpcs3Log(session, root)

        File(logs, "RPCS3.log").writeText("first boot\n")

        assertEquals(listOf("RPCS3.log"), names(SessionArtifacts.copyRpcs3Log(logs, session, out)))
        assertEquals("first boot\n", File(out, "RPCS3.log").readText())
    }

    @Test fun anRpcs3LogFromAnEarlierSessionIsNotCollected() {
        val (root, logs) = rpcs3Root()
        val session = tmp.newFolder("session")
        val out = File(session, "rpcs3")
        File(logs, "RPCS3.log").writeText("earlier run\n")
        SessionArtifacts.markRpcs3Log(session, root)

        assertTrue(SessionArtifacts.copyRpcs3Log(logs, session, out).isEmpty())
        assertFalse(out.exists())
    }

    @Test fun anUnmarkedSessionCollectsNoRpcs3LogEvenWithSteamMarks() {
        val (_, logs) = rpcs3Root()
        val steam = tmp.newFolder("steam-logs")
        val session = tmp.newFolder("session")
        val out = File(session, "rpcs3")
        File(steam, "console_log.txt").writeText("steam\n")
        SessionArtifacts.markSteamLogs(session, steam)
        File(logs, "RPCS3.log").writeText("another session's run\n")

        assertTrue(SessionArtifacts.copyRpcs3Log(logs, session, out).isEmpty())
        assertFalse(out.exists())
        File(steam, "console_log.txt").appendText("new\n")
        assertEquals(listOf("console_log.txt"), names(SessionArtifacts.copySessionLogs(steam, session, tmp.newFolder("out"))))
    }

    @Test fun aCopyFailurePreservesThePreviousSnapshotAndRemovesPartialStaging() {
        val logs = tmp.newFolder("logs")
        val session = tmp.newFolder("session")
        val out = tmp.newFolder("out")
        File(logs, "console_log.txt").writeText("new complete line\n")
        val snapshot = File(out, "console_log.txt").apply { writeText("previous valid snapshot\n") }
        lateinit var staging: File

        val copied = SessionArtifacts.copySessionLogs(logs, session, out) { target ->
            staging = target
            val delegate = target.bufferedWriter()
            object : Writer() {
                private var failed = false

                override fun write(buffer: CharArray, offset: Int, length: Int) {
                    if (!failed) {
                        delegate.write(buffer, offset, minOf(length, 4))
                        delegate.flush()
                        failed = true
                    }
                    throw IOException("injected writer failure")
                }

                override fun flush() = delegate.flush()
                override fun close() = delegate.close()
            }
        }

        assertTrue(copied.isEmpty())
        assertEquals("previous valid snapshot\n", snapshot.readText())
        assertFalse(staging.exists())
    }
}
