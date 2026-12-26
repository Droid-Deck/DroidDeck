package com.droiddeck.launcher.storage

import android.system.OsConstants
import android.system.StructStat
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PrefixDedupTest {
    @get:Rule val tmp = TemporaryFolder()

    @After fun restoreLimits() {
        PrefixDedup.maxLinksPerInode = 1000L
    }

    private fun inodeOf(file: File): Pair<Long, Long> {
        val attrs = Files.readAttributes(file.toPath(), "unix:dev,ino", LinkOption.NOFOLLOW_LINKS)
        return (attrs["dev"] as Number).toLong() to (attrs["ino"] as Number).toLong()
    }

    private fun nlinkOf(file: File): Long {
        val attrs = Files.readAttributes(file.toPath(), "unix:nlink", LinkOption.NOFOLLOW_LINKS)
        return (attrs["nlink"] as Number).toLong()
    }

    private fun payload(seed: Int, size: Int = 8192): ByteArray =
        ByteArray(size) { i -> ((i * 31 + seed) and 0xff).toByte() }

    private fun writePrefixFile(prefix: File, rel: String, data: ByteArray, mode: String = "rw-r--r--"): File =
        File(prefix, "pfx/$rel").apply {
            parentFile!!.mkdirs()
            writeBytes(data)
            Files.setPosixFilePermissions(toPath(), PosixFilePermissions.fromString(mode))
        }

    @Test fun hardlinksIdenticalImmutableRuntimeFontAndSystemFilesAcrossPrefixes() {
        val p1 = tmp.newFolder("compatdata", "100")
        val p2 = tmp.newFolder("compatdata", "200")
        val p3 = tmp.newFolder("compatdata", "300")

        val monoData = payload(1, 16384)
        val geckoData = payload(2, 12288)
        val fontData = payload(3, 8192)
        val winsxsData = payload(4, 10240)
        val sysData = payload(5, 8192)
        val netData = payload(6, 9216)

        val f1Mono = writePrefixFile(p1, "drive_c/windows/mono/mono-2.0/lib/mscorlib.dll", monoData)
        val f2Mono = writePrefixFile(p2, "drive_c/windows/mono/mono-2.0/lib/mscorlib.dll", monoData)
        val f3Mono = writePrefixFile(p3, "drive_c/windows/mono/mono-2.0/lib/mscorlib.dll", monoData)

        val f1Gecko = writePrefixFile(p1, "drive_c/windows/system32/gecko/2.47/xul.dll", geckoData)
        val f2Gecko = writePrefixFile(p2, "drive_c/windows/system32/gecko/2.47/xul.dll", geckoData)

        val f1Font = writePrefixFile(p1, "drive_c/windows/Fonts/NotoSans.ttf", fontData)
        val f2Font = writePrefixFile(p2, "drive_c/windows/fonts/NotoSans.ttf", fontData)

        val f1Sxs = writePrefixFile(p1, "drive_c/windows/winsxs/x86_vc90/msvcr90.dll", winsxsData)
        val f2Sxs = writePrefixFile(p2, "drive_c/windows/winsxs/x86_vc90/msvcr90.dll", winsxsData)

        val f1Sys = writePrefixFile(p1, "drive_c/windows/syswow64/d3dx9_43.dll", sysData)
        val f2Sys = writePrefixFile(p2, "drive_c/windows/syswow64/d3dx9_43.dll", sysData)

        val f1Net = writePrefixFile(p1, "drive_c/windows/Microsoft.NET/Framework64/v4.0/System.dll", netData)
        val f2Net = writePrefixFile(p2, "drive_c/windows/Microsoft.NET/Framework64/v4.0/System.dll", netData)

        val result = PrefixDedup.deduplicate(listOf(p1, p2, p3))
        assertEquals(3, result.prefixesScanned)
        assertEquals(7, result.filesLinked)
        assertTrue("reclaimed bytes should be positive", result.bytesReclaimed >= monoData.size * 2L + geckoData.size + fontData.size + winsxsData.size + sysData.size + netData.size)

        assertEquals(inodeOf(f1Mono), inodeOf(f2Mono))
        assertEquals(inodeOf(f1Mono), inodeOf(f3Mono))
        assertEquals(3L, nlinkOf(f1Mono))
        assertEquals(inodeOf(f1Gecko), inodeOf(f2Gecko))
        assertEquals(inodeOf(f1Font), inodeOf(f2Font))
        assertEquals(inodeOf(f1Sxs), inodeOf(f2Sxs))
        assertEquals(inodeOf(f1Sys), inodeOf(f2Sys))
        assertEquals(inodeOf(f1Net), inodeOf(f2Net))

        // Running a second time is a fast no-op.
        val second = PrefixDedup.deduplicate(listOf(p1, p2, p3))
        assertEquals(0, second.filesLinked)
        assertEquals(0L, second.bytesReclaimed)
    }

    @Test fun leavesMutableFilesDeniedDllsConfigsSavesAndSymlinksUntouched() {
        val p1 = tmp.newFolder("compatdata", "10")
        val p2 = tmp.newFolder("compatdata", "20")
        val data = payload(42, 8192)

        val pairs = listOf(
            "system.reg",
            "user.reg",
            "drive_c/users/steamuser/Documents/save.dll",
            "drive_c/ProgramData/Shared/data.dll",
            "drive_c/Program Files/App/app.dll",
            "drive_c/windows/system32/libarm64ecfex.dll",
            "drive_c/windows/system32/libwow64fex.dll",
            "drive_c/windows/system32/d3d11.dll",
            "drive_c/windows/system32/dxgi.dll",
            "drive_c/windows/system32/nvapi64.dll",
            "drive_c/windows/system32/nvngx_dlss.dll",
            "drive_c/windows/system32/wl_xess_official.dll",
            "drive_c/windows/system32/ws2_32.dll",
            "drive_c/windows/system32/xinput1_3.dll",
            "drive_c/windows/system32/dinput8.dll",
            "drive_c/windows/system32/version.dll",
            "drive_c/windows/system32/steamclient64.dll",
            "drive_c/windows/system32/xgameruntime.dll",
            "drive_c/windows/system32/windows.web.dll",
            "drive_c/windows/system32/twinapi.appcore.dll",
            "drive_c/windows/system32/wintypes.dll",
            "drive_c/windows/system32/libnghttp2.dll",
            "drive_c/windows/system32/dd-directcontroller-wine-xinput.dll",
            "drive_c/windows/system32/foo.dll.foreign-arch",
            "drive_c/windows/system32/drivers/etc.dll",
            "drive_c/windows/Microsoft.NET/Framework64/v4.0/Config/machine.dll",
            "drive_c/windows/Microsoft.NET/Framework64/v4.0/machine.config",
            "drive_c/windows/winsxs/manifests/x86.manifest",
        ).map { rel -> writePrefixFile(p1, rel, data) to writePrefixFile(p2, rel, data) }

        // Tiny file below MIN_FILE_BYTES, different-content file, and different-mode file.
        val tiny1 = writePrefixFile(p1, "drive_c/windows/system32/tiny.dll", payload(1, 512))
        val tiny2 = writePrefixFile(p2, "drive_c/windows/system32/tiny.dll", payload(1, 512))
        val diff1 = writePrefixFile(p1, "drive_c/windows/system32/custom.dll", payload(10, 8192))
        val diff2 = writePrefixFile(p2, "drive_c/windows/system32/custom.dll", payload(11, 8192))
        val modeData = payload(43, 8192)
        val mode1 = writePrefixFile(p1, "drive_c/windows/system32/exec.dll", modeData, mode = "rwxr-xr-x")
        val mode2 = writePrefixFile(p2, "drive_c/windows/system32/exec.dll", modeData, mode = "rw-r--r--")

        // Symlink inside system32 must never be followed or replaced.
        val linkData = payload(44, 8192)
        val target = tmp.newFile("proton_builtin.dll").apply { writeBytes(linkData) }
        val sym1 = File(p1, "pfx/drive_c/windows/system32/linked.dll").apply {
            parentFile!!.mkdirs()
            Files.createSymbolicLink(toPath(), target.toPath())
        }
        val reg2 = writePrefixFile(p2, "drive_c/windows/system32/linked.dll", linkData)

        val result = PrefixDedup.deduplicate(listOf(p1, p2))
        assertEquals(0, result.filesLinked)
        assertEquals(0L, result.bytesReclaimed)

        for ((a, b) in pairs) assertNotEquals("must not link ${a.name}", inodeOf(a), inodeOf(b))
        assertNotEquals(inodeOf(tiny1), inodeOf(tiny2))
        assertNotEquals(inodeOf(diff1), inodeOf(diff2))
        assertNotEquals(inodeOf(mode1), inodeOf(mode2))
        assertTrue(Files.isSymbolicLink(sym1.toPath()))
        assertNotEquals(inodeOf(target), inodeOf(reg2))
    }

    @Test fun rollsOverToNewCanonicalWhenMaxLinksPerInodeIsReached() {
        PrefixDedup.maxLinksPerInode = 2L
        val data = payload(7, 8192)
        val prefixes = (1..4).map { tmp.newFolder("compatdata", "cap$it") }
        val files = prefixes.map { writePrefixFile(it, "drive_c/windows/Fonts/Core.ttf", data) }

        val result = PrefixDedup.deduplicate(prefixes)
        assertEquals(2, result.filesLinked)
        assertEquals(inodeOf(files[0]), inodeOf(files[1]))
        assertEquals(2L, nlinkOf(files[0]))
        assertEquals(inodeOf(files[2]), inodeOf(files[3]))
        assertEquals(2L, nlinkOf(files[2]))
        assertNotEquals(inodeOf(files[0]), inodeOf(files[2]))
    }

    @Test fun cleansStaleTempFilesAndSkipsFileModifiedBeforeCommit() {
        val p1 = tmp.newFolder("compatdata", "a")
        val p2 = tmp.newFolder("compatdata", "b")
        val data = payload(9, 8192)
        val f1 = writePrefixFile(p1, "drive_c/windows/Fonts/Main.ttf", data)
        val f2 = writePrefixFile(p2, "drive_c/windows/Fonts/Main.ttf", data)
        val stale = File(p2, "pfx/drive_c/windows/Fonts/${PrefixDedup.TEMP_PREFIX}99${PrefixDedup.TEMP_SUFFIX}").apply { writeText("old") }

        val mutated = AtomicBoolean(false)
        val result = PrefixDedup.deduplicate(listOf(p1, p2), commit = { place ->
            if (mutated.compareAndSet(false, true)) {
                f2.writeBytes(payload(99, 8192))
                f2.setLastModified(f2.lastModified() + 5000L)
            }
            place()
            true
        })

        assertFalse("stale temp file must be removed", stale.exists())
        assertEquals(0, result.filesLinked)
        assertNotEquals(inodeOf(f1), inodeOf(f2))
        assertTrue("modified content must be preserved", f2.readBytes().contentEquals(payload(99, 8192)))
        assertTrue(f2.parentFile!!.list().orEmpty().none { it.startsWith(PrefixDedup.TEMP_PREFIX) })
    }

    @Test fun honoursCancellationAndLeavesNoTempFilesBehind() {
        val p1 = tmp.newFolder("compatdata", "c1")
        val p2 = tmp.newFolder("compatdata", "c2")
        val data = payload(13, 8192)
        writePrefixFile(p1, "drive_c/windows/Fonts/A.ttf", data)
        val f2 = writePrefixFile(p2, "drive_c/windows/Fonts/A.ttf", data)

        try {
            PrefixDedup.deduplicate(listOf(p1, p2), commit = { false })
            fail("expected cancellation")
        } catch (_: InterruptedIOException) {
            // expected
        }
        assertTrue(f2.isFile)
        assertTrue(f2.parentFile!!.list().orEmpty().none { it.startsWith(PrefixDedup.TEMP_PREFIX) })
    }

    @Test fun countsReclaimedBytesOnceWhenAMultiLinkDuplicateClusterIsMerged() {
        val p1 = tmp.newFolder("compatdata", "m1")
        val p2 = tmp.newFolder("compatdata", "m2")
        val p3 = tmp.newFolder("compatdata", "m3")
        val p4 = tmp.newFolder("compatdata", "m4")
        val p5 = tmp.newFolder("compatdata", "m5")
        val data = payload(21, 8192)

        // Cluster A has 3 links (becomes canonical); Cluster B has 2 links (both get replaced).
        val a1 = writePrefixFile(p1, "drive_c/windows/Fonts/Share.ttf", data)
        val a2 = File(p2, "pfx/drive_c/windows/Fonts/Share.ttf").apply { parentFile!!.mkdirs(); Files.createLink(toPath(), a1.toPath()) }
        val a3 = File(p3, "pfx/drive_c/windows/Fonts/Share.ttf").apply { parentFile!!.mkdirs(); Files.createLink(toPath(), a1.toPath()) }
        val b1 = writePrefixFile(p4, "drive_c/windows/Fonts/Share.ttf", data)
        val b2 = File(p5, "pfx/drive_c/windows/Fonts/Share.ttf").apply { parentFile!!.mkdirs(); Files.createLink(toPath(), b1.toPath()) }

        val diskSize = PrefixDedup.statOf(b1)!!.diskBytes
        val result = PrefixDedup.deduplicate(listOf(p1, p2, p3, p4, p5))
        assertEquals(2, result.filesLinked)
        assertEquals(diskSize, result.bytesReclaimed)
        assertEquals(inodeOf(a1), inodeOf(a2))
        assertEquals(inodeOf(a1), inodeOf(a3))
        assertEquals(inodeOf(a1), inodeOf(b1))
        assertEquals(inodeOf(a1), inodeOf(b2))
        assertEquals(5L, nlinkOf(a1))
    }

    @Test fun doesNotLinkIdenticalFilesWithinTheSamePrefix() {
        val p1 = tmp.newFolder("compatdata", "sp1")
        val p2 = tmp.newFolder("compatdata", "sp2")
        val singlePrefixData = payload(31, 8192)
        val crossPrefixData = payload(32, 8192)

        val localA = writePrefixFile(p1, "drive_c/windows/Fonts/LocalA.ttf", singlePrefixData)
        val localB = writePrefixFile(p1, "drive_c/windows/Fonts/LocalB.ttf", singlePrefixData)
        val crossP1 = writePrefixFile(p1, "drive_c/windows/Fonts/CrossA.ttf", crossPrefixData)
        val crossP2First = writePrefixFile(p2, "drive_c/windows/Fonts/CrossB.ttf", crossPrefixData)
        val crossP2Second = writePrefixFile(p2, "drive_c/windows/Fonts/CrossC.ttf", crossPrefixData)

        val result = PrefixDedup.deduplicate(listOf(p1, p2))
        assertEquals(1, result.filesLinked)
        assertEquals(0, result.filesFailed)
        assertNotEquals(inodeOf(localA), inodeOf(localB))
        assertEquals(inodeOf(crossP1), inodeOf(crossP2First))
        assertNotEquals(inodeOf(crossP1), inodeOf(crossP2Second))
        assertNotEquals(inodeOf(crossP2First), inodeOf(crossP2Second))
    }

    @Test fun preservesZeroAllocatedBytesForSparseFiles() {
        val sparse = StructStat(
            1L, 42L, OsConstants.S_IFREG or 0b110100100, 1L, 0, 0, 0L, 8192L, 0L, 0L, 0L, 4096L, 0L,
        )
        assertEquals(0L, PrefixDedup.statFromPosix(sparse).diskBytes)

        val p1 = tmp.newFolder("compatdata", "z1")
        val p2 = tmp.newFolder("compatdata", "z2")
        val data = payload(33, 8192)
        writePrefixFile(p1, "drive_c/windows/Fonts/Sparse.ttf", data)
        writePrefixFile(p2, "drive_c/windows/Fonts/Sparse.ttf", data)

        val realStat = PrefixDedup.statOf
        PrefixDedup.statOf = { file -> realStat(file)?.let { if (it.regular) it.copy(diskBytes = 0L) else it } }
        try {
            val result = PrefixDedup.deduplicate(listOf(p1, p2))
            assertEquals(1, result.filesLinked)
            assertEquals(0L, result.bytesReclaimed)
        } finally {
            PrefixDedup.statOf = realStat
        }
    }

    @Test fun countsFailedReplacementsWithoutReportingThemAsLinked() {
        val p1 = tmp.newFolder("compatdata", "f1")
        val p2 = tmp.newFolder("compatdata", "f2")
        val data = payload(34, 8192)
        val f1 = writePrefixFile(p1, "drive_c/windows/Fonts/Fail.ttf", data)
        val f2 = writePrefixFile(p2, "drive_c/windows/Fonts/Fail.ttf", data)

        val result = PrefixDedup.deduplicate(listOf(p1, p2), commit = { throw IOException("disk full") })
        assertEquals(0, result.filesLinked)
        assertEquals(1, result.filesFailed)
        assertEquals(0L, result.bytesReclaimed)
        assertNotEquals(inodeOf(f1), inodeOf(f2))
        assertTrue(f2.parentFile!!.list().orEmpty().none { it.startsWith(PrefixDedup.TEMP_PREFIX) })
    }
}
