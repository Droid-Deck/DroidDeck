package com.droiddeck.launcher.session

import com.droiddeck.launcher.session.PageCacheTrim.Scan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

class PageCacheTrimTest {
    private val meminfo = "MemFree:         1048576 kB\nActive(file):    2097152 kB\nInactive(file):  1048576 kB\n"

    @Test fun parsesFreeAndFileLru() = assertEquals(PageCacheTrim.Mem(1048576, 3145728), PageCacheTrim.parse(meminfo))
    @Test fun rejectsMissingFields() = assertNull(PageCacheTrim.parse("MemFree: 1 kB\n"))
    @Test fun trimsWhenCacheBuiltUpAndFreeIsLow() = assertTrue(PageCacheTrim.shouldTrim(PageCacheTrim.Mem(2000 * 1024, 2000 * 1024), 1000 * 1024))
    @Test fun skipsSmallBuildUp() = assertFalse(PageCacheTrim.shouldTrim(PageCacheTrim.Mem(2000 * 1024, 1200 * 1024), 1000 * 1024))
    @Test fun aQuarterGigabyteReadSinceTheLastTrimCounts() = assertTrue(PageCacheTrim.shouldTrim(PageCacheTrim.Mem(2200 * 1024, 1300 * 1024), 1000 * 1024))
    // MemFree counts the Movable zone, which page cache cannot use: a Thor was killed with 3.7 GB free.
    @Test fun trimsWithPlentyFree() = assertTrue(PageCacheTrim.shouldTrim(PageCacheTrim.Mem(3700 * 1024, 1300 * 1024), 1000 * 1024))
    @Test fun plentyFreeStillSkipsSmallBuildUp() = assertFalse(PageCacheTrim.shouldTrim(PageCacheTrim.Mem(6000 * 1024, 1200 * 1024), 1000 * 1024))
    @Test fun lowFreeAcceptsSmallerBuildUp() = assertTrue(PageCacheTrim.shouldTrim(PageCacheTrim.Mem(500 * 1024, 1200 * 1024), 1000 * 1024))
    @Test fun listIsReusedForTwoMinutes() {
        assertFalse(PageCacheTrim.stale(10_000, 129_999))
        assertTrue(PageCacheTrim.stale(10_000, 130_000))
    }

    private fun paths(vararg names: String) = names.map { it.toByteArray() }
    private fun List<ByteArray>.names() = map { String(it) }

    @Test fun aRefreshedListOwesOnlyItsNewFiles() =
        assertEquals(listOf("/c"), PageCacheTrim.unadvised(paths("/a", "/b"), paths("/a", "/b", "/c"), missed = false).names())

    @Test fun aListATrimWaitedForOwesAllItsFiles() =
        assertEquals(listOf("/a", "/b"), PageCacheTrim.unadvised(null, paths("/a", "/b"), missed = true).names())

    @Test fun aFirstListNoTrimNeededOwesNothing() =
        assertEquals(emptyList<String>(), PageCacheTrim.unadvised(null, paths("/a"), missed = false).names())

    private val local = File("/guest")
    private val card = File("/storage/card")
    private val recent = PageCacheTrim.RecentScan()
    private fun session() = PageCacheTrim.Lists(local, recent)

    @Test fun aLocalOnlyTrimDoesNotRepeatACompleteCardWalk() {
      val lists = session()
      val old = paths("/known")
      val due = PageCacheTrim.RESCAN_MS
      assertTrue(lists.beginScan(card, 0))
      lists.publish(Scan(card, 0, old)) { true }
      lists.publish(Scan(local, 0, paths("/private"))) { true }
      lists.forTrim(local, due)
      assertTrue(lists.beginScan(local, due))
      assertFalse(lists.beginScan(card, due))
      assertTrue(lists.beginScan(File("/storage/new"), due))

      assertSame(old, lists.forTrim(card, due * 2))
      lists.forTrim(local, due * 2)
      assertTrue(lists.beginScan(card, due * 2))
      lists.publish(Scan(card, due * 2, paths("/known", "/new"))) { true }
      assertEquals(listOf("/new"), lists.takeLate().names())
      assertFalse(lists.beginScan(card, due * 3))
    }

    @Test fun aRestartRetainsDemandForTheAdoptedCardList() {
      val due = PageCacheTrim.RESCAN_MS
      val first = session()
      first.publish(Scan(card, 0, paths("/known"))) { true }
      first.forTrim(card, 1)
      val next = session()
      assertFalse(next.beginScan(card, due - 1))
      next.forTrim(local, due)
      assertTrue(next.beginScan(card, due))
    }

    @Test fun aTrimDuringRefreshStillRequestsTheFollowingWalk() {
      val due = PageCacheTrim.RESCAN_MS
      val lists = session()
      lists.publish(Scan(card, 0, paths("/known"))) { true }
      lists.forTrim(card, 1)
      assertTrue(lists.beginScan(card, due))
      lists.forTrim(card, due + 1)
      lists.publish(Scan(card, due + 2, paths("/known", "/added"))) { true }
      assertEquals(listOf("/added"), lists.takeLate().names())
      assertFalse(lists.beginScan(card, due + 3))
      assertTrue(lists.beginScan(card, due * 2 + 2))
      lists.publish(Scan(card, due * 2 + 3, paths("/known", "/added"))) { true }
      assertFalse(lists.beginScan(card, due * 3 + 3))
    }

    @Test fun aPartialCardWalkIsRetriedEvenAfterALocalOnlyTrim() {
      val lists = session()
      lists.publish(Scan(card, 0, paths("/known"), PageCacheTrim.Coverage.PARTIAL)) { true }
      assertTrue(lists.beginScan(card, PageCacheTrim.RESCAN_MS))
    }

    @Test fun aRestartCanTrimTheCardBeforeTheGuestWalkFinishes() {
      val files = listOf(byteArrayOf(0xff.toByte()))
      val previous = session()
      previous.publish(Scan(card, 0, files)) { true }
      previous.publish(Scan(local, 1, paths("/private"))) { true }
      val next = session()
      val deadline = PageCacheTrim.RESCAN_MS

      assertSame(files, next.forTrim(card, deadline - 1))
      assertNull(next.forTrim(local, deadline - 1))
      assertNull(next.forTrim(File("/storage/other"), deadline - 1))
      assertFalse(next.beginScan(card, deadline - 1))
      assertTrue(next.beginScan(card, deadline))
      assertNull(session().forTrim(card, deadline))
      assertNull(recent.lookup(card, deadline - 1))
    }

    @Test fun anIncompleteWalkCanServeAMissedTrimButNotTheNextSession() {
      val first = session()
      assertNull(first.forTrim(card, 0))
      val partial = Scan(card, 1, paths("/readable"), PageCacheTrim.Coverage.PARTIAL)
      assertTrue(first.publish(partial) { true })
      assertSame(partial.files, first.forTrim(card, 2))
      assertEquals(listOf("/readable"), first.takeLate().names())
      assertTrue(session().beginScan(card, 3))
    }

    @Test fun aWarmScanKeepsLateAdviceLocalToTheCurrentSession() {
      val first = session()
      assertNull(first.forTrim(card, 0))
      first.publish(Scan(card, 1, paths("/old"))) { true }
      val next = session()
      assertFalse(next.beginScan(card, 2))
      assertTrue(next.takeLate().isEmpty())
      assertEquals(listOf("/old"), next.forTrim(card, 3)?.names())
      next.publish(Scan(card, 1 + PageCacheTrim.RESCAN_MS, paths("/old", "/new"))) { true }
      assertEquals(listOf("/new"), next.takeLate().names())
      assertEquals(listOf("/old"), first.takeLate().names())
    }

    @Test fun aCancelledCollectorCannotPublishItsPartialListWhenTheServiceRunsAgain() {
      var running = true
      val active = PageCacheTrim.untilCancelled { running }
      assertTrue(active.asBoolean)
      running = false
      assertFalse(active.asBoolean)
      running = true
      val first = session()
      assertFalse(first.publish(Scan(card, 0, paths("/partial")), active))
      assertNull(first.forTrim(card, 1))
      assertNull(session().forTrim(card, 1))
    }

    @Test fun aCancelledWalkAndAnOldExpiryCannotReplaceANewerScan() {
      val current = paths("/current")
      val first = session()
      assertTrue(first.publish(Scan(card, 0, emptyList())) { true })
      assertTrue(session().publish(Scan(card, 1000, current)) { true })
      assertFalse(first.publish(Scan(card, 2000, paths("/partial"))) { false })
      recent.expire(PageCacheTrim.RESCAN_MS)
      assertSame(current, session().forTrim(card, PageCacheTrim.RESCAN_MS))
      recent.expire(PageCacheTrim.RESCAN_MS + 1000)
      assertNull(session().forTrim(card, PageCacheTrim.RESCAN_MS + 1000))
    }

    @Test fun bigFilesSkipLinksButEnterALinkedRoot() {
        fun big(dir: Path, name: String): Path = Files.createFile(dir.resolve(name)).also {
            java.io.RandomAccessFile(it.toFile(), "rw").use { it.setLength(PageCacheTrim.MIN_FILE_BYTES + 1) }
        }
        val base = Files.createTempDirectory("dd-trim")
        try {
            val root = Files.createDirectories(base.resolve("root"))
            val outside = Files.createDirectories(base.resolve("outside"))
            val big = big(root, "big.bin")
            big(Files.createDirectories(root.resolve("sub")), "nested.bin")
            Files.createFile(root.resolve("small.bin"))
            big(outside, "outside.bin")
            Files.createSymbolicLink(root.resolve("linked-dir"), outside)
            Files.createSymbolicLink(root.resolve("linked-file"), big)
            val rootLink = Files.createSymbolicLink(base.resolve("root-link"), root)

            val expected = listOf("big.bin", "nested.bin")
            assertEquals(expected, PageCacheTrim.bigFiles(root.toFile()).map { it.name }.sorted())
            assertEquals(expected, PageCacheTrim.bigFiles(rootLink.toFile()).map { it.name }.sorted())

            val dangling = Files.createSymbolicLink(base.resolve("dangling"), base.resolve("gone"))
            assertTrue(PageCacheTrim.bigFiles(dangling.toFile()).isEmpty())
        } finally {
            base.toFile().deleteRecursively()
        }
    }
}
