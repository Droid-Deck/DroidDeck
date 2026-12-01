package com.droiddeck.launcher.runtime

import android.content.ContextWrapper
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class LinuxRuntimeProcFilesTest {
    private val root = Files.createTempDirectory("guest-proc-files").toFile()
    private val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
        override fun getFilesDir() = File(root, "files").apply { mkdirs() }
        override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
        override fun getNoBackupFilesDir() = File(root, "no_backup").apply { mkdirs() }
    }
    private val fakeProc get() = File(LinuxRuntime.rootDir(context), "etc/droiddeck/proc")

    @After fun tearDown() {
        root.deleteRecursively()
    }

    @Test fun theGuestGetsAnOvercommitPolicyItCanRead() {
        LinuxRuntime.binds(context, null, null, null, null)
        assertEquals("0\n", File(fakeProc, "overcommit_memory").readText())
        assertEquals("9223372036854775807\n", File(fakeProc, "file-max").readText())
    }

    @Test fun aSeededFileIsKept() {
        File(fakeProc, "overcommit_memory").apply { parentFile!!.mkdirs(); writeText("1\n") }
        LinuxRuntime.binds(context, null, null, null, null)
        assertEquals("1\n", File(fakeProc, "overcommit_memory").readText())
    }
    @Test fun restrictedFilesystemsHaveAConservativeFallback() {
        val binds = LinuxRuntime.binds(context, null, null, null, null)
        val fallback = File(fakeProc, "filesystems")
        assertEquals("", fallback.readText())
        assertEquals(!File("/proc/filesystems").canRead(), binds.contains("${fallback.path}:/proc/filesystems"))
        assertTrue(binds.contains("/proc"))
        assertFalse(binds.any { it.endsWith(":/proc/self/status") })
    }

    @Test fun explicitFilesystemsBindingWins() {
        val source = File(root, "supported-fs").apply { writeText("nodev\ttmpfs\n") }
        val explicit = "${source.path}:/proc/filesystems"
        val binds = LinuxRuntime.binds(context, null, null, null, listOf(explicit))
        assertEquals(listOf(explicit), binds.filter { it.endsWith(":/proc/filesystems") })
    }

    @Test fun existingFilesystemsDataIsPreserved() {
        val fallback = File(fakeProc, "filesystems").apply { parentFile!!.mkdirs(); writeText("nodev\ttmpfs\n") }
        LinuxRuntime.binds(context, null, null, null, null)
        assertEquals("nodev\ttmpfs\n", fallback.readText())
    }

}
