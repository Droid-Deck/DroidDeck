package com.droiddeck.launcher.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class HostProcessTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun appendsBothOutputStreamsToTheExistingLog() {
        val windows = System.getProperty("os.name").orEmpty().startsWith("Windows")
        val log = temporary.newFile("session.log").apply { writeText("guest output\n") }
        val script = temporary.newFile(if (windows) "tracer.cmd" else "tracer.sh").apply {
            writeText(if (windows) "@echo off\r\necho tracer stdout\r\necho tracer stderr>&2\r\n"
                else "printf 'tracer stdout\\n'\nprintf 'tracer stderr\\n' >&2\n")
        }
        val finished = CountDownLatch(1)
        var exitCode = -1
        val shell = if (windows) "cmd.exe /c" else "/bin/sh"
        HostProcess.start("$shell ${script.name}", null, temporary.root, {
            exitCode = it
            finished.countDown()
        }, null, log)
        assertTrue(finished.await(5, TimeUnit.SECONDS))
        assertEquals(0, exitCode)
        assertEquals(listOf("guest output", "tracer stdout", "tracer stderr"), log.readLines())
    }

    @Test fun anUnopenableLogStillStartsTheProgram() {
        assumeFalse(System.getProperty("os.name").orEmpty().startsWith("Windows"))
        val log = File(temporary.root, "missing/session.log")
        val script = temporary.newFile("tracer.sh").apply { writeText("printf 'still running\\n'\n") }
        val finished = CountDownLatch(1)
        var exitCode = -1
        val pid = HostProcess.startUncounted("/bin/sh ${script.name}", null, temporary.root, {
            exitCode = it
            finished.countDown()
        }, null, log)
        assertTrue("start returned $pid", finished.await(5, TimeUnit.SECONDS))
        assertEquals(0, exitCode)
        assertFalse(log.exists())
    }

    @Test fun readsThePidOfAStartedProcess() {
        assumeFalse(System.getProperty("os.name").orEmpty().startsWith("Windows"))
        val process = ProcessBuilder("/bin/sh", "-c", "echo \$\$").start()
        val printed = process.inputStream.bufferedReader().readLine().trim().toInt()
        assertTrue(process.waitFor(5, TimeUnit.SECONDS))
        assertEquals(printed, HostProcess.pidOf(process))
    }

    @Test fun readsThePidFieldWhenProcessHasNoPublicPid() {
        assertEquals(4321, HostProcess.pidOf(FieldPidProcess(4321)))
    }

    @Test fun readsThePrintedPidWhenTheFieldIsBlocked() {
        assertEquals(5678, HostProcess.pidOf(PrintedPidProcess("Process[pid=5678, exitValue=\"not exited\"]")))
    }

    @Test fun reportsNoPidWhenNothingNamesOne() {
        assertEquals(-1, HostProcess.pidOf(PrintedPidProcess("Process[running]")))
        assertEquals(-1, HostProcess.pidOf(FieldPidProcess(0)))
    }

    private open class PrintedPidProcess(private val printed: String) : Process() {
        override fun getOutputStream(): java.io.OutputStream = java.io.ByteArrayOutputStream()
        override fun getInputStream(): java.io.InputStream = java.io.ByteArrayInputStream(ByteArray(0))
        override fun getErrorStream(): java.io.InputStream = java.io.ByteArrayInputStream(ByteArray(0))
        override fun waitFor(): Int = 0
        override fun exitValue(): Int = 0
        override fun destroy() {}
        override fun toString(): String = printed
    }

    @Suppress("unused")
    private class FieldPidProcess(private val pid: Int) : PrintedPidProcess("Process[running]")
}
