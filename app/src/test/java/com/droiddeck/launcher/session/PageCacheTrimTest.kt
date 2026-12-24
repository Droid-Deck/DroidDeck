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
    @Test fun parsesOnlyTheBytesThatWereRead() {
        val buffer = ByteArray(512)
        val whole = "MemTotal: 9 kB\n$meminfo".toByteArray().also { it.copyInto(buffer) }
        assertEquals(PageCacheTrim.Mem(1048576, 3145728), PageCacheTrim.parse(buffer, whole.size))
        assertNull(PageCacheTrim.parse(buffer, whole.size - 20))
    }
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

    @Test fun onlyOneListWorkerCanReserveCardWatches() {
        PageCacheTrim.CardWatch().use { first ->
            PageCacheTrim.CardWatch().use { next ->
                assertTrue(first.reset() != null)
                assertNull(next.reset())
                first.scan = Scan(card, 0, emptyList())
                first.expire(2 * PageCacheTrim.RESCAN_MS - 1)
                assertNull(next.reset())
                first.expire(2 * PageCacheTrim.RESCAN_MS)
                assertTrue(next.reset() != null)
                first.close()
                assertNull(first.reset())
            }
            assertTrue(first.reset() != null)
        }
    }

    @Test fun cleanEventsCannotExtendAWatchIndefinitely() {
        val at = 37L
        val first = at + PageCacheTrim.RESCAN_MS
        val next = first + PageCacheTrim.RESCAN_MS
        val scan = Scan(card, at, emptyList())
        assertTrue(scan.canTrustWatch(card, first))
        assertTrue(scan.canTrustWatch(card, next - 1))
        assertFalse(scan.canTrustWatch(card, next))
        assertFalse(scan.canTrustWatch(card, next + 1))
        assertFalse(scan.canTrustWatch(local, first))
        assertFalse(Scan(card, at, emptyList(), PageCacheTrim.Coverage.PARTIAL).canTrustWatch(card, first))
    }

    @Test fun aRestartCanTrimTheCardBeforeTheGuestWalkFinishes() {
      val files = listOf(byteArrayOf(0xff.toByte()))
      val previous = session()
      previous.publish(Scan(card, 0, files)) { true }
      previous.publish(Scan(local, 1, paths("/private"))) { true }
      val next = session()
      val deadline = PageCacheTrim.RESCAN_MS

      assertSame(files, next.forTrim(card, deadline - 1)?.files)
      assertNull(next.forTrim(local, deadline - 1))
      assertNull(next.forTrim(File("/storage/other"), deadline - 1))
      assertFalse(next.needsScan(card, deadline - 1))
      assertTrue(next.needsScan(card, deadline))
      assertNull(session().forTrim(card, deadline))
      assertNull(recent.lookup(card, deadline - 1))
    }

    @Test fun anIncompleteWalkCanServeAMissedTrimButNotTheNextSession() {
      val first = session()
      assertNull(first.forTrim(card, 0))
      val partial = Scan(card, 1, paths("/readable"), PageCacheTrim.Coverage.PARTIAL)
      assertTrue(first.publish(partial) { true })
      assertSame(partial.files, first.forTrim(card, 2)?.files)
      assertEquals(listOf("/readable"), first.takeLate().single().files.names())
      assertTrue(session().needsScan(card, 3))
    }

    @Test fun aWarmScanKeepsLateAdviceLocalToTheCurrentSession() {
      val first = session()
      assertNull(first.forTrim(card, 0))
      first.publish(Scan(card, 1, paths("/old"))) { true }
      val next = session()
      assertFalse(next.needsScan(card, 2))
      assertTrue(next.takeLate().isEmpty())
      assertEquals(listOf("/old"), next.forTrim(card, 3)?.files?.names())
      next.publish(Scan(card, 1 + PageCacheTrim.RESCAN_MS, paths("/old", "/new"))) { true }
      assertEquals(listOf("/new"), next.takeLate().single().files.names())
      assertEquals(listOf("/old"), first.takeLate().single().files.names())
    }

    @Test fun refreshRetriesOnlyFailedNamesEvenWhenTheListWasBorrowed() {
      val missing = byteArrayOf(0xff.toByte())
      val sibling = byteArrayOf(0xfe.toByte())
      session().publish(Scan(card, 0, listOf(missing, sibling))) { true }
      val next = session()
      val batch = requireNotNull(next.forTrim(card, 1))
      next.finish(batch, listOf(missing))
      assertFalse(next.needsScan(card, 2))
      val recovered = missing.copyOf()
      next.publish(Scan(card, PageCacheTrim.RESCAN_MS, listOf(recovered, sibling.copyOf()))) { true }
      val retry = next.takeLate().single()
      assertSame(recovered, retry.files.single())
      next.finish(retry, emptyList())
      next.publish(Scan(card, 2 * PageCacheTrim.RESCAN_MS, listOf(missing, sibling))) { true }
      assertTrue(next.takeLate().isEmpty())
    }

    @Test fun failedAdviceRacingARefreshRetriesOnlyFilesStillListed() {
      val lists = session()
      lists.publish(Scan(card, 0, paths("/returned", "/gone", "/ok"))) { true }
      val batch = requireNotNull(lists.forTrim(card, 1))
      lists.publish(Scan(card, PageCacheTrim.RESCAN_MS, paths("/returned", "/ok"))) { true }
      lists.finish(batch, batch.files.take(2))
      assertEquals(listOf("/returned"), lists.takeLate().single().files.names())
    }

    @Test fun aSuccessfulTrimBeforeRefreshClearsTheEarlierFailure() {
      val lists = session()
      lists.publish(Scan(card, 0, paths("/game"))) { true }
      val batch = requireNotNull(lists.forTrim(card, 1))
      lists.finish(batch, batch.files)
      lists.finish(requireNotNull(lists.forTrim(card, 2)), emptyList())
      lists.publish(Scan(card, PageCacheTrim.RESCAN_MS, paths("/game"))) { true }
      assertTrue(lists.takeLate().isEmpty())
    }

    @Test fun aSuccessfulSubsetRetryClearsOnlyTheAttemptedNames() {
      val lists = session()
      val scan = Scan(card, 0, paths("/recovered", "/failed"))
      lists.publish(scan) { true }
      lists.finish(requireNotNull(lists.forTrim(card, 1)), scan.files)
      lists.finish(PageCacheTrim.Advice(scan, paths("/recovered")), emptyList())
      lists.publish(Scan(card, PageCacheTrim.RESCAN_MS, paths("/recovered", "/failed"))) { true }
      assertEquals(listOf("/failed"), lists.takeLate().single().files.names())
    }

    @Test fun publicationAndLateFailureQueueEachRawPathOnlyOnce() {
      val lists = session()
      val first = byteArrayOf(0xff.toByte())
      val second = byteArrayOf(0xfe.toByte())
      lists.publish(Scan(card, 0, listOf(first, second))) { true }
      lists.finish(requireNotNull(lists.forTrim(card, 1)), listOf(first))
      val outstanding = requireNotNull(lists.forTrim(card, 2))
      val refreshed = listOf(first.copyOf(), second.copyOf())
      lists.publish(Scan(card, PageCacheTrim.RESCAN_MS, refreshed)) { true }
      lists.finish(outstanding, outstanding.files)
      assertEquals(refreshed, lists.takeLate().flatMap { it.files })
      assertTrue(lists.takeLate().isEmpty())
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
      assertSame(current, session().forTrim(card, PageCacheTrim.RESCAN_MS)?.files)
      recent.expire(PageCacheTrim.RESCAN_MS + 1000)
      assertNull(session().forTrim(card, PageCacheTrim.RESCAN_MS + 1000))
    }

    @Test fun nothingIsRescannedUntilATrimAsks() {
      val refresh = java.util.concurrent.LinkedBlockingQueue<Unit>(1)
      val waiter = Thread { PageCacheTrim.awaitTrim(refresh, { true }) {} }.apply { isDaemon = true; start() }
      waiter.join(2500)
      assertTrue(waiter.isAlive)
      refresh.offer(Unit)
      waiter.join(5000)
      assertFalse(waiter.isAlive)
    }

    @Test fun aTrimLongAfterTheScanUsesTheOldListAndIsOwedTheNewFiles() {
      val lists = session()
      lists.publish(Scan(local, 0, paths("/old"))) { true }
      val late = 10 * PageCacheTrim.RESCAN_MS
      val batch = requireNotNull(lists.forTrim(local, late))
      assertEquals(listOf("/old"), batch.files.names())
      lists.finish(batch, emptyList())
      assertTrue(lists.needsScan(local, late))
      lists.publish(Scan(local, late, paths("/old", "/new"))) { true }
      assertEquals(listOf("/new"), lists.takeLate().single().files.names())
      assertFalse(lists.needsScan(local, late + 1))
    }

    @Test fun anOldLocalListReplacedDuringATrimStillRetriesTheFailedFile() {
      val lists = session()
      lists.publish(Scan(local, 0, paths("/kept", "/gone"))) { true }
      val late = 10 * PageCacheTrim.RESCAN_MS
      val batch = requireNotNull(lists.forTrim(local, late))
      lists.publish(Scan(local, late, paths("/kept", "/new"))) { true }
      assertEquals(listOf("/new"), lists.takeLate().single().files.names())
      lists.finish(batch, batch.files)
      assertEquals(listOf("/kept"), lists.takeLate().single().files.names())
    }

    private class Bench(var now: Long = 0, var rested: Long = 0)

    @Test fun aPacedWalkWorksATenthOfTheTime() {
      val bench = Bench()
      val rests = ArrayList<Long>()
      val pace = PageCacheTrim.Paced({ true }, { bench.now }) { rests += it; bench.now += it }
      repeat(10_000) {
        bench.now += 300_000
        assertTrue(pace.asBoolean)
      }
      assertEquals(3_000_000_000.0 / bench.now, 0.1, 0.001)
      assertTrue(rests.all { it < 10 * 2_300_000L })
    }

    @Test fun wakingLateDoesNotSlowAPacedWalk() {
      val bench = Bench()
      var stretch = 0L
      var longest = 0L
      val pace = PageCacheTrim.Paced({ true }, { bench.now }) { bench.now += it + 40_000_000; stretch = 0 }
      repeat(10_000) {
        bench.now += 300_000
        stretch += 300_000
        longest = maxOf(longest, stretch)
        assertTrue(pace.asBoolean)
      }
      assertEquals(3_000_000_000.0 / bench.now, 0.1, 0.005)
      assertTrue("worked $longest ns without a rest", longest <= 10_000_000)
    }

    @Test fun aRestCutShortIsMadeUpByTheNext() {
      val bench = Bench()
      val rests = ArrayList<Long>()
      val pace = PageCacheTrim.Paced({ true }, { bench.now }) {
        rests += it
        if (rests.size > 1) bench.now += it
      }
      repeat(3) {
        bench.now += PageCacheTrim.WORK_NS
        assertTrue(pace.asBoolean)
      }
      assertEquals(listOf(9, 18, 9).map { it * PageCacheTrim.WORK_NS }, rests)
      bench.now += 60_000_000_000
      rests.clear()
      repeat(2) {
        pace.asBoolean
        bench.now += PageCacheTrim.MAX_REST_NS
      }
      assertTrue(rests.all { it <= PageCacheTrim.MAX_REST_NS })
    }

    @Test fun aSlowEntryRestsForALimitedTime() {
      val bench = Bench()
      val pace = PageCacheTrim.Paced({ true }, { bench.now }) { bench.rested += it }
      bench.now += 60_000_000_000
      assertTrue(pace.asBoolean)
      assertEquals(PageCacheTrim.MAX_REST_NS, bench.rested)
    }

    @Test fun aPacedWalkStopsBeforeOrDuringARest() {
      val bench = Bench()
      var running = false
      val pace = PageCacheTrim.Paced({ running }, { bench.now }) { bench.rested += it; running = false }
      bench.now += PageCacheTrim.WORK_NS
      assertFalse(pace.asBoolean)
      assertEquals(0L, bench.rested)
      running = true
      assertFalse(pace.asBoolean)
      assertTrue(bench.rested > 0)
    }

    @Test fun onlyACardWithAListIsPaced() {
      val first = session()
      assertFalse(first.canPace(card, 0))
      first.publish(Scan(card, 0, emptyList())) { true }
      assertFalse(first.canPace(card, 1))
      first.publish(Scan(card, 1, paths("/game"))) { true }
      assertTrue(first.canPace(card, 2 * PageCacheTrim.RESCAN_MS))
      first.publish(Scan(local, 1, paths("/private"))) { true }
      assertFalse(first.canPace(local, 2 * PageCacheTrim.RESCAN_MS))

      val next = session()
      assertFalse(next.needsScan(card, 2))
      assertTrue(next.canPace(card, 2 * PageCacheTrim.RESCAN_MS))
      assertFalse(session().canPace(card, 2 * PageCacheTrim.RESCAN_MS))
    }

    @Test fun aPacedListStaysWithItsSession() {
      val first = session()
      first.publish(Scan(card, 0, paths("/old"))) { true }
      val at = 5 * PageCacheTrim.RESCAN_MS
      first.publish(Scan(card, at, paths("/old", "/new"), paced = true)) { true }
      assertFalse(first.needsScan(card, at + 1))
      assertEquals(listOf("/new"), first.takeLate().single().files.names())
      assertTrue(session().needsScan(card, at + 1))
      assertFalse(session().canPace(card, at + 1))
    }

    @Test(timeout = 20_000) fun aTrimDuringAPacedWalkIsServedAndRefreshesTheGuestList() {
      val lists = session()
      val refresh = java.util.concurrent.LinkedBlockingQueue<Unit>(1)
      val clock = java.util.concurrent.atomic.AtomicLong()
      val walks = ArrayList<Pair<File, Boolean>>()
      val resting = java.util.concurrent.CountDownLatch(1)
      PageCacheTrim.CardWatch().use { watch ->
        val lister = PageCacheTrim.Lister(local, lists, watch, refresh, { true }, clock::get) { root, active, _, paced ->
          walks += root to paced
          if (paced) {
            clock.addAndGet(PageCacheTrim.RESCAN_MS)
            Thread.sleep(3)
            resting.countDown()
            while (walks.size < 5) assertTrue(active.asBoolean)
            clock.addAndGet(PageCacheTrim.RESCAN_MS)
            refresh.offer(Unit)
            Thread.sleep(3)
          }
          Scan(root, clock.get(), paths("$root/${walks.size}"), paced = paced)
        }
        assertTrue(lister.list(local) && lister.list(card))
        clock.addAndGet(PageCacheTrim.RESCAN_MS)
        lister.list(local)
        val relisting = Thread { lister.list(card) }.apply { isDaemon = true; start() }
        resting.await()
        assertEquals(listOf("$card/2"), lists.forTrim(card, clock.get())?.files?.names())
        refresh.offer(Unit)
        relisting.join()
      }
      // Another walk of the guest tree here would mean that publishing rested.
      assertEquals(listOf(local to false, card to false, local to false, card to true, local to false), walks)
    }

    @Test fun aTrimServedDuringAPacedWalkStillGetsEveryRootCheckedAfterIt() {
      for ((trims, fails) in listOf(false to false, true to false, true to true)) {
        val lists = session()
        lists.publish(Scan(card, 0, paths("/game"))) { true }
        val refresh = java.util.concurrent.LinkedBlockingQueue<Unit>(1)
        PageCacheTrim.CardWatch().use { watch ->
          val lister = PageCacheTrim.Lister(local, lists, watch, refresh, { true }, { PageCacheTrim.RESCAN_MS }) { root, active, _, paced ->
            if (paced) {
              if (trims) refresh.offer(Unit)
              Thread.sleep(3)
              assertTrue(active.asBoolean)
              assertTrue("the rest takes the request", refresh.isEmpty())
              check(!fails)
            }
            Scan(root, PageCacheTrim.RESCAN_MS, paths("/game"), paced = paced)
          }
          try {
            assertTrue(lister.list(card))
            assertFalse(fails)
          } catch (_: IllegalStateException) {
            assertTrue(fails)
          }
        }
        assertEquals(trims, refresh.poll() != null)
      }
    }

    @Test fun theFallbackWalkAsksInFoldersWithoutFiles() {
      val root = Files.createTempDirectory("dd-trim")
      try {
        repeat(20) { Files.createDirectories(root.resolve("folder$it")) }
        var asked = 0
        PageCacheTrim.bigFiles(root.toFile()) { asked++; true }
        assertEquals(21, asked)
        asked = 0
        PageCacheTrim.bigFiles(root.toFile()) { ++asked < 5 }
        assertEquals(5, asked)
      } finally {
        root.toFile().deleteRecursively()
      }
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
