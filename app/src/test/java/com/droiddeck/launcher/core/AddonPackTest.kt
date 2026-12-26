package com.droiddeck.launcher.core

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.github.luben.zstd.ZstdOutputStream
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AddonPackTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val root get() = File(context.filesDir, "addons/sample")

    @Before fun clean() {
        root.deleteRecursively()
    }

    private fun installed(version: String, complete: Boolean = true, modified: Long = 1_000L): File =
        File(root, version).apply {
            mkdirs()
            File(this, "tool").writeText("x")
            if (complete) File(this, AddonPack.COMPLETE).writeText(version)
            setLastModified(modified)
        }

    @Test fun unpinnedLocalBuildReusesTheNewestCompletePack() {
        installed("a".repeat(64), modified = 1_000L)
        installed("b".repeat(64), modified = 2_000L)
        installed("c".repeat(64), complete = false, modified = 3_000L)
        val pack = AddonPack("sample", "", 0L, listOf("tool"), reuseDeviceCopy = true)

        assertTrue(pack.installed(context))
        assertEquals("b".repeat(64), pack.dir(context).name)
    }

    @Test fun unpinnedLocalBuildWithNothingInstalledHasNoPack() {
        assertFalse(AddonPack("sample", "", 0L, listOf("tool"), reuseDeviceCopy = true).installed(context))
    }

    @Test fun pinnedBuildIgnoresOtherInstalledVersions() {
        installed("b".repeat(64))
        val pack = AddonPack("sample", "a".repeat(64), 1L, listOf("tool"))

        assertFalse(pack.installed(context))
        assertEquals("a".repeat(64), pack.dir(context).name)
    }

    @Test fun ciBuildWithoutAPinNeverReuses() {
        installed("b".repeat(64))
        assertFalse(AddonPack("sample", "", 0L, listOf("tool"), reuseDeviceCopy = false).installed(context))
    }

    @Test fun labBuildReusesInstalledPackDespiteDifferentSourcePin() {
        installed("b".repeat(64))
        val pack = AddonPack("sample", "a".repeat(64), 1L, listOf("tool"), labBuild = true)

        assertTrue(pack.installed(context))
        assertEquals("b".repeat(64), pack.dir(context).name)
    }

    @Test fun labBuildInstallsThePinnedProotOverAnOlderOne() {
        val proot = File(context.filesDir, "addons/proot/${"b".repeat(64)}").apply { mkdirs() }
        File(proot, "tool").writeText("x")
        File(proot, AddonPack.COMPLETE).writeText(proot.name)
        val pack = AddonPack("proot", "a".repeat(64), 1L, listOf("tool"), labBuild = true)

        assertFalse(pack.installed(context))
        assertEquals("a".repeat(64), pack.dir(context).name)
    }

    @Test fun labBuildWithoutCompleteInstalledPackKeepsSourcePin() {
        installed("b".repeat(64), complete = false)
        val pack = AddonPack("sample", "a".repeat(64), 1L, listOf("tool"), labBuild = true)

        assertFalse(pack.installed(context))
        assertEquals("a".repeat(64), pack.dir(context).name)
    }

    @Test fun aBuildWithoutThePackSaysSoWhenAwaited() {
        val pack = AddonPack("sample", "", 0L, listOf("tool"), reuseDeviceCopy = false)

        assertFalse(pack.await(context))
        assertEquals("this build has no pack", pack.failure)
    }

    @Test fun localBuildInstallsTheBundledPackWithoutDownloading() {
        val archive = tarZst("tool" to "x")
        val pack = AddonPack("sample", Hashes.sha256(archive), archive.length(), listOf("tool"), bundle = { archive.inputStream() })

        assertTrue(pack.await(context))
        assertEquals("x", pack.file(context, "tool").readText())
    }

    @Test(timeout = 15000) fun concurrentInstallersShareOneExtractionAndRecoverStaleStaging() {
        val archive = tarZst("tool" to "x")
        val digest = Hashes.sha256(archive)
        File(root, "$digest.partial").mkdirs()
        val started = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val reads = AtomicInteger()
        fun installer() = AddonPack("sample", digest, archive.length(), listOf("tool"), bundle = {
            reads.incrementAndGet()
            started.countDown()
            check(resume.await(5, TimeUnit.SECONDS))
            archive.inputStream()
        })
        val first = installer()
        val second = installer()
        first.ensure(context)
        assertTrue(started.await(5, TimeUnit.SECONDS))
        val completed = CountDownLatch(1)
        second.ensure(context) { completed.countDown() }
        resume.countDown()
        assertTrue(first.await(context))
        assertTrue(completed.await(5, TimeUnit.SECONDS))
        assertTrue(second.installed(context))
        assertEquals(1, reads.get())
        assertEquals("x", second.file(context, "tool").readText())
        assertFalse(File(root, "$digest.partial").exists())
    }

    @Test(timeout = 15000) fun anotherProcessCannotTakeTheLockDuringInstallation() {
        org.junit.Assume.assumeTrue(runCatching {
            ProcessBuilder("python3", "-c", "import fcntl").start().waitFor() == 0
        }.getOrDefault(false))
        val probe = """
            import fcntl, sys
            with open(sys.argv[1], 'a') as f:
                try:
                    fcntl.lockf(f, fcntl.LOCK_EX | fcntl.LOCK_NB)
                except BlockingIOError:
                    sys.exit(23)
        """.trimIndent()
        fun tryLock() = ProcessBuilder("python3", "-c", probe, File(root.parentFile, ".sample.lock").path)
            .start().waitFor()
        val archive = tarZst("tool" to "x")
        val pack = AddonPack("sample", Hashes.sha256(archive), archive.length(), listOf("tool"), bundle = {
            check(tryLock() == 23)
            archive.inputStream()
        }, sources = emptyList())
        assertTrue(pack.await(context))
        assertEquals(0, tryLock())
    }

    @Test fun bundledPackWithTheWrongDigestIsRejected() {
        val archive = tarZst("tool" to "x")
        val pack = AddonPack("sample", "a".repeat(64), archive.length(), listOf("tool"),
            bundle = { archive.inputStream() })

        val copy = File(context.cacheDir, "copy.tar.zst")

        assertFalse(pack.bundled(context, copy))
        assertFalse(copy.exists())
    }

    @Test fun aPartialDownloadOutlivesAMissingBundle() {
        val partial = File(context.cacheDir, "partial.tar.zst").apply { writeText("half") }
        val pack = AddonPack("sample", "a".repeat(64), 1L, listOf("tool"), bundle = { throw java.io.FileNotFoundException() })

        assertFalse(pack.bundled(context, partial))
        assertEquals("half", partial.readText())
    }

    @Test fun aSessionStartDoesNotWaitForALostNetwork() {
        val digest = "a".repeat(64)
        val url = "http://127.0.0.1:1/sample.tar.zst"
        root.mkdirs()
        val archive = File(root, "$digest.tar.zst").apply { writeText("half") }
        File(archive.path + ".resume.properties").writeText("source=$url\netag=\"x\"\nsha256=$digest\ntotal=9\n".replace(":", "\\:"))
        val pack = AddonPack("sample", digest, 9L, listOf("tool"), bundle = { throw java.io.FileNotFoundException() }, sources = listOf(url))

        val started = System.nanoTime()
        assertFalse(pack.awaitNow(context) { true })
        assertTrue("took ${(System.nanoTime() - started) / 1_000_000} ms", System.nanoTime() - started < 1_900_000_000L)
        assertEquals("half", archive.readText())
        assertTrue("a lost network does not count as a failed pack", pack.cutOff)

        pack.ensure(context)
        Thread.sleep(500)
        assertTrue("setup waits for the network", pack.state.value is AddonPack.State.Downloading)
        val joined = System.nanoTime()
        assertFalse(pack.awaitNow(context) { true })
        assertTrue("took ${(System.nanoTime() - joined) / 1_000_000} ms", System.nanoTime() - joined < 1_000_000_000L)
    }

    @Test fun aPackThatCannotInstallIsNotCutOff() {
        val archive = tarZst("other" to "x")
        val pack = AddonPack("sample", Hashes.sha256(archive), archive.length(), listOf("tool"), bundle = { archive.inputStream() })
        assertFalse(pack.await(context))
        assertFalse(pack.cutOff)

        val wrong = java.net.ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress())
        Thread {
            runCatching {
                while (true) wrong.accept().use { s ->
                    val input = s.getInputStream().bufferedReader()
                    while (!input.readLine().isNullOrEmpty()) Unit
                    s.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 3\r\nConnection: close\r\n\r\nbad".toByteArray())
                }
            }
        }.apply { isDaemon = true }.start()
        wrong.use {
            val rejected = AddonPack("sample", "b".repeat(64), 3L, listOf("tool"), bundle = { throw java.io.FileNotFoundException() },
                sources = listOf("http://127.0.0.1:${it.localPort}/sample.tar.zst"))
            assertFalse(rejected.await(context))
            assertFalse(rejected.failure, rejected.cutOff)
        }
    }

    private fun tarZst(vararg files: Pair<String, String>): File =
        File(context.cacheDir, "sample-${System.nanoTime()}.tar.zst").apply {
            TarArchiveOutputStream(ZstdOutputStream(outputStream())).use { tar ->
                for ((path, text) in files) {
                    val bytes = text.toByteArray()
                    tar.putArchiveEntry(TarArchiveEntry(path).apply { size = bytes.size.toLong() })
                    tar.write(bytes)
                    tar.closeArchiveEntry()
                }
            }
        }
}
