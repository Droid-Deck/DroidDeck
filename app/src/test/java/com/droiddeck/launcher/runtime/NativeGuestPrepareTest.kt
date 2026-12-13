package com.droiddeck.launcher.runtime

import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class NativeGuestPrepareTest {
    private val svc = 0xd4000001.toInt()
    private val rseq = 0xd28024a8.toInt()
    private val enosys = 0x928004a0.toInt()

    private fun unpatchedLoader(): ByteArray {
        val data = ByteArray(0x200)
        val b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        b.put(0, 0x7f); b.put(1, 'E'.code.toByte()); b.put(2, 'L'.code.toByte()); b.put(3, 'F'.code.toByte())
        b.put(4, 2); b.put(5, 1)
        b.putShort(18, 183)
        b.putLong(32, 64)
        b.putShort(54, 56); b.putShort(56, 1)
        b.putInt(64, 1); b.putInt(68, 5)
        b.putLong(72, 0x100); b.putLong(96, 0x100)
        b.putInt(0x100, rseq); b.putInt(0x104, svc)
        return data
    }

    private fun rootWithUnpatchedLoader(): Pair<File, File> {
        val root = Files.createTempDirectory("native-prepare").toFile()
        val loader = File(root, "usr/lib/ld-linux-aarch64.so.1")
        loader.parentFile!!.mkdirs()
        loader.writeBytes(unpatchedLoader())
        return root to loader
    }

    private fun instructionAfterRseq(loader: File): Int =
        ByteBuffer.wrap(loader.readBytes()).order(ByteOrder.LITTLE_ENDIAN).getInt(0x104)

    @After
    fun endSession() {
        NativeGuest.sessionMode = null
    }

    @Test
    fun aProgramStartedOutsideASessionGetsALoaderThatSurvivesSeccomp() {
        val (root, loader) = rootWithUnpatchedLoader()
        NativeGuest.sessionMode = null
        NativeGuest.processBuilder(ApplicationProvider.getApplicationContext(), root, emptyList(), listOf("/usr/bin/true"))
        assertEquals(enosys, instructionAfterRseq(loader))
    }

    @Test
    fun aProgramStartedInARunningSessionLeavesTheRootfsAsTheSessionPreparedIt() {
        val (root, loader) = rootWithUnpatchedLoader()
        val before = loader.readBytes()
        NativeGuest.sessionMode = true
        NativeGuest.processBuilder(ApplicationProvider.getApplicationContext(), root, emptyList(), listOf("/usr/bin/true"))
        assertArrayEquals(before, loader.readBytes())
    }

    @Test
    fun theBrowserNameServiceUsesTheSameHookAfterRestaging() {
        val (root, _) = rootWithUnpatchedLoader()
        val hook = NativeGuest.hook(root).apply { writeText("initial") }
        val module = File(hook.parentFile, "libnss_droiddeck_android.so.2")
        NativeGuest.prepareNameService(root)
        assertEquals(hook.toPath().fileName, Files.readSymbolicLink(module.toPath()))
        val updated = File(hook.parentFile, "new-hook").apply { writeText("updated") }
        Files.move(updated.toPath(), hook.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        NativeGuest.prepareNameService(root)
        assertEquals("updated", module.readText())
    }

    @Test
    fun theProotNameServiceUsesTheSessionPreload() {
        val (root, _) = rootWithUnpatchedLoader()
        val preload = File(root, "usr/local/lib/libddsession.so")
        val module = File(root, "usr/lib/aarch64-linux-gnu/libnss_droiddeck_proot.so.2")
        NativeGuest.prepareProotNameService(root)
        assertFalse(Files.isSymbolicLink(module.toPath()))
        preload.parentFile!!.mkdirs()
        preload.writeText("preload")
        NativeGuest.prepareProotNameService(root)
        assertEquals(preload.canonicalPath, module.canonicalPath)
        val updated = File(preload.parentFile, "new-preload").apply { writeText("updated") }
        Files.move(updated.toPath(), preload.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        assertEquals("updated", module.readText())
    }

    @Test
    fun anAlreadyPreparedLoaderIsNotRewritten() {
        val (root, loader) = rootWithUnpatchedLoader()
        NativeGuest.processBuilder(ApplicationProvider.getApplicationContext(), root, emptyList(), listOf("/usr/bin/true"))
        val modified = loader.lastModified()
        val bytes = loader.readBytes()
        loader.setLastModified(modified - 10_000)
        NativeGuest.processBuilder(ApplicationProvider.getApplicationContext(), root, emptyList(), listOf("/usr/bin/true"))
        assertArrayEquals(bytes, loader.readBytes())
        assertEquals(modified - 10_000, loader.lastModified())
    }
}
