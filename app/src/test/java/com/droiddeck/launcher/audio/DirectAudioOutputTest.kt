package com.droiddeck.launcher.audio

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class DirectAudioOutputTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun outputControlIsWrittenWithAndWithoutTheMicrophone() {
        for (fifo in listOf(null, File(folder.root, "mic.fifo"))) {
            val relay = DirectAudioRelayComponent(File(folder.root, "relay.sock"), fifo)
            val control = File(folder.root, "output-enabled")
            assertTrue(relay.setOutputEnabled(false))
            assertEquals("0", control.readText())
            assertTrue(relay.setOutputEnabled(true))
            assertEquals("1", control.readText())
        }
    }

    @Test fun suspendWaitsForTheRelayToStopItsOutput() {
        val relay = DirectAudioRelayComponent(File(folder.root, "relay.sock"), File(folder.root, "mic.fifo"))
        ReflectionHelpers.setField(relay, "pid", 4242)
        assertTrue(relay.setOutputEnabled(false))
        assertFalse(relay.awaitOutputStopped(0))
        output(relay, "DA-Relay: mic stop (session toggle)")
        output(relay, "DA-Relay: output enabled=1")
        assertFalse(relay.awaitOutputStopped(0))
        output(relay, "DA-Relay: output enabled=0")
        assertTrue(relay.awaitOutputStopped(0))
        assertTrue(relay.setOutputEnabled(true))
        assertFalse(relay.awaitOutputStopped(0))
    }

    @Test fun lateAcknowledgementReleasesAWaitingSuspend() {
        val relay = DirectAudioRelayComponent(File(folder.root, "relay.sock"), null)
        ReflectionHelpers.setField(relay, "pid", 4242)
        assertTrue(relay.setOutputEnabled(false))
        val ack = Thread {
            Thread.sleep(100)
            output(relay, "DA-Relay: output enabled=0")
        }
        ack.start()
        assertTrue(relay.awaitOutputStopped(5_000))
        ack.join()
    }

    @Test fun outputAcknowledgementLeavesTheMicrophoneWait() {
        val relay = DirectAudioRelayComponent(File(folder.root, "relay.sock"), File(folder.root, "mic.fifo"))
        ReflectionHelpers.setField(relay, "pid", 4242)
        mic(relay, "DA-Relay: mic start (game wants it, 1 consumer(s))")
        output(relay, "DA-Relay: output enabled=0")
        assertFalse(relay.awaitMicReleased(0))
        mic(relay, "DA-Relay: mic stop (game)")
        assertTrue(relay.awaitMicReleased(0))
    }

    @Test fun relayThatIsNotRunningDoesNotDelaySuspend() {
        val relay = DirectAudioRelayComponent(File(folder.root, "relay.sock"), null)
        assertTrue(relay.setOutputEnabled(false))
        assertTrue(relay.awaitOutputStopped(5_000))
    }

    @Test fun startClearsAStaleStopAndPassesTheOutputControl() {
        val context = RuntimeEnvironment.getApplication()
        val info = context.applicationInfo
        val previous = info.nativeLibraryDir
        val nativeDir = folder.newFolder("native")
        val args = File(folder.root, "arguments")
        File(nativeDir, DirectAudioRelayComponent.BINARY).apply {
            writeText("#!/bin/sh\nprintf '%s\\n' \"\$@\" > '${args.path}.new'\nmv '${args.path}.new' '${args.path}'\n")
            setExecutable(true)
        }
        val control = File(folder.root, "output-enabled").apply { writeText("0") }
        val relay = DirectAudioRelayComponent(File(folder.root, "relay.sock"), null)
        relay.attach(context)
        try {
            info.nativeLibraryDir = nativeDir.path
            relay.start()
            val deadline = System.nanoTime() + 3_000_000_000L
            while (!args.isFile && System.nanoTime() < deadline) Thread.sleep(10)
            assertTrue("Playback helper did not start", args.isFile)
            assertFalse(control.exists())
            val command = args.readLines()
            val at = command.indexOf("--output-control")
            assertTrue(at >= 0)
            assertEquals(control.absolutePath, command[at + 1])
            assertFalse(command.contains("--mic-fifo"))
        } finally {
            info.nativeLibraryDir = previous
        }
    }

    private fun output(relay: DirectAudioRelayComponent, line: String) = call(relay, "trackOutput", line)

    private fun mic(relay: DirectAudioRelayComponent, line: String) = call(relay, "trackMic", line)

    private fun call(relay: DirectAudioRelayComponent, method: String, line: String) =
        ReflectionHelpers.callInstanceMethod<Unit>(relay, method, ReflectionHelpers.ClassParameter.from(String::class.java, line))
}
