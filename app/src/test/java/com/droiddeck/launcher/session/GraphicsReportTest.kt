package com.droiddeck.launcher.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class GraphicsReportTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun deviceNumbersSplitAsLinuxDoes() {
        // /dev/mali0 on the testers' phones: 10:103 (misc); a DRM render node: 226:128.
        assertEquals(10L, GraphicsReport.major(10L shl 8 or 103L))
        assertEquals(103L, GraphicsReport.minor(10L shl 8 or 103L))
        assertEquals(226L, GraphicsReport.major(226L shl 8 or 128L))
        assertEquals(128L, GraphicsReport.minor(226L shl 8 or 128L))
    }

    @Test fun gameLogsAreCutPerFileAndOldestLaunchesGoFirst() {
        val games = tmp.newFolder("games")
        fun launch(name: String, bytes: Int) = File(games, name).apply { mkdirs() }.also { File(it, "steam-1.log").writeBytes(ByteArray(bytes)) }
        val old = launch("20261012-100000-1", 60)
        val mid = launch("20261012-110000-2", 60)
        val new = launch("20261012-120000-3", 200)
        GraphicsReport.capGames(games, fileMax = 100, totalMax = 170)
        assertEquals(100L, File(new, "steam-1.log").length())
        assertFalse(old.exists())
        assertTrue(mid.exists())
        assertTrue(new.exists())
    }

    @Test fun aCutGameLogKeepsWholeLinesFromItsStartAndItsEnd() {
        val games = tmp.newFolder("games")
        val log = File(File(games, "20261207-115605-1").apply { mkdirs() }, "steam-2993780.log")
        val lines = (1..5000).map { "668433.%04d:0160:017c:trace:seh:sigsys_handler line $it".format(it) }
        log.writeText(lines.joinToString("") { "$it\n" })
        val max = 32L * 1024
        GraphicsReport.capGames(games, fileMax = max, totalMax = Long.MAX_VALUE)
        val text = log.readText()
        assertTrue(log.length() <= max)
        assertTrue(text.startsWith(lines.first() + "\n"))
        assertTrue(text.endsWith(lines.last() + "\n"))
        assertEquals(1, text.split(EnhancedSessionLogShare.TRUNCATION_MARKER).size - 1)
        val (head, tail) = text.split(EnhancedSessionLogShare.TRUNCATION_MARKER)
        val kept = (head.lines() + tail.lines()).filter { it.isNotEmpty() }
        assertTrue(kept.all { it in lines })
        assertTrue(kept.size > 2 * 100)
        assertTrue(head.length > max / 4 && tail.length > max / 4)
    }

    @Test fun gameLogsWithinTheLimitAreLeftAlone() {
        val games = tmp.newFolder("games")
        val launch = File(games, "20261207-115605-1").apply { mkdirs() }
        val log = File(launch, "steam-1.log").apply { writeText("first\nlast\n") }
        val other = File(launch, "dxvk.log").apply { writeText("x".repeat(100)) }
        GraphicsReport.capGames(games, fileMax = 100, totalMax = Long.MAX_VALUE)
        assertEquals("first\nlast\n", log.readText())
        assertEquals("x".repeat(100), other.readText())
    }

    @Test fun linesLongerThanOneScanStillCutOnLineBoundaries() {
        val log = tmp.newFile("steam-1.log")
        val middle = (1..10).joinToString("") { "middle $it\n" }
        log.writeText("first\n" + "x".repeat(200 * 1024) + "\n" + middle + "y".repeat(400 * 1024) + "\nlast\n")
        GraphicsReport.keepHeadAndTail(log, 300L * 1024)
        assertEquals("first\n" + EnhancedSessionLogShare.TRUNCATION_MARKER + "last\n", log.readText())
    }

    @Test fun aFirstLineLongerThanHalfTheLimitIsKeptWhole() {
        val log = tmp.newFile("steam-1.log")
        val first = "a".repeat(600)
        log.writeText(first + "\n" + "m\n".repeat(1_000) + "last\n")
        val max = 1_000L + EnhancedSessionLogShare.TRUNCATION_MARKER.length
        GraphicsReport.keepHeadAndTail(log, max)
        val text = log.readText()
        assertTrue(log.length() <= max)
        assertTrue(text.startsWith(first + "\n" + EnhancedSessionLogShare.TRUNCATION_MARKER))
        assertTrue(text.endsWith("m\nlast\n"))
    }

    @Test fun aLastLineLongerThanTheTailShareIsKeptWhole() {
        val log = tmp.newFile("steam-1.log")
        val last = "x".repeat(600)
        log.writeText("first\n" + "m\n".repeat(500) + last + "\n")
        GraphicsReport.keepHeadAndTail(log, 1_000)
        val text = log.readText()
        assertTrue(log.length() <= 1_000)
        assertTrue(text.startsWith("first\nm\n"))
        assertTrue(text.endsWith("m\n" + EnhancedSessionLogShare.TRUNCATION_MARKER + last + "\n"))
    }

    @Test fun aLogWithoutLineBreaksIsStillCutToTheLimit() {
        val log = tmp.newFile("steam-1.log").apply { writeBytes(ByteArray(10_000) { 'a'.code.toByte() }) }
        GraphicsReport.keepHeadAndTail(log, 1_000)
        assertEquals(1_000L, log.length())
        assertTrue(log.readText().contains(EnhancedSessionLogShare.TRUNCATION_MARKER))
    }

    @Test fun desktopRouteRequiresTheLaunchersConfirmation() {
        val log = tmp.newFile("desktop.log")
        log.writeText("== droiddeck-desktop: Plasma started\n")
        assertNull(GraphicsReport.desktopDriverRoute(log))
        val route = "KWin uses MaliBridge; desktop applications use PanVK (/opt/panvk.json)"
        log.appendText("== droiddeck-desktop: $route\n")
        assertEquals(route, GraphicsReport.desktopDriverRoute(log))
    }

    @Test fun desktopLogCanDisappearBetweenStatAndOpen() {
        val rotated = object : File(tmp.root, "rotated.log") {
            override fun isFile() = true
        }
        assertNull(GraphicsReport.desktopDriverRoute(rotated))
    }

    @Test fun aMissingGamesFolderIsFine() {
        GraphicsReport.capGames(File(tmp.root, "none"))
        GraphicsReport.finish(tmp.newFolder("session"))
    }
}
