package com.droiddeck.launcher.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DirectAudioTimingTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun lowLatencyOutputKeepsTheDriverDefaults() {
        assertTrue(DirectAudioTiming.environment(lowLatencyOutput = true).isEmpty())
        val speakers = DirectAudioTiming.Output(lowLatency = true, burstFrames = 192, bufferFrames = 576)
        assertEquals(4, speakers.burstMs)
        assertEquals(12, speakers.bufferMs)
        assertFalse(speakers.needsSlowTiming)
        assertEquals(0, DirectAudioTiming.bufferMs(speakers))
        assertTrue(DirectAudioTiming.sessionVariables(speakers, directAudio = true).isEmpty())
        assertTrue(DirectAudioTiming.sessionVariables(speakers, directAudio = false).isEmpty())
    }

    @Test
    fun outputWithoutLowLatencyGetsALongerPeriodAndBuffer() {
        assertEquals(listOf("AUDIO_DIRECT_PERIOD_MS=20", "AUDIO_DIRECT_MS=60"), DirectAudioTiming.environment(lowLatencyOutput = false))
        val thor = DirectAudioTiming.Output(lowLatency = false, burstFrames = 960, bufferFrames = 1920)
        assertEquals(20, thor.burstMs)
        assertEquals(40, thor.bufferMs)
        assertEquals(
            mapOf(
                "AUDIO_DIRECT_PERIOD_MS" to "20",
                "AUDIO_DIRECT_MS" to "60",
                "PULSE_LATENCY_MSEC" to "60",
            ),
            DirectAudioTiming.sessionVariables(thor, directAudio = true),
        )
        assertEquals(
            mapOf("PULSE_LATENCY_MSEC" to "60"),
            DirectAudioTiming.sessionVariables(thor, directAudio = false),
        )
    }

    @Test
    fun highBurstHeadphoneOutputScalesBufferAboveTwoBursts() {
        val headphones = DirectAudioTiming.Output(lowLatency = false, burstFrames = 2400, bufferFrames = 4800)
        assertEquals(50, headphones.burstMs)
        assertEquals(100, headphones.bufferMs)
        assertEquals(120, DirectAudioTiming.bufferMs(headphones))
        assertEquals(
            mapOf(
                "AUDIO_DIRECT_PERIOD_MS" to "20",
                "AUDIO_DIRECT_MS" to "120",
                "PULSE_LATENCY_MSEC" to "120",
            ),
            DirectAudioTiming.sessionVariables(headphones, directAudio = true),
        )
        assertEquals(
            mapOf("PULSE_LATENCY_MSEC" to "120"),
            DirectAudioTiming.sessionVariables(headphones, directAudio = false),
        )
    }

    @Test
    fun highBurstEvenWithLowLatencyFlagStillGetsSafeTimingAndCapsAtMax() {
        val weirdHal = DirectAudioTiming.Output(lowLatency = true, burstFrames = 2400, bufferFrames = 4800)
        assertTrue(weirdHal.needsSlowTiming)
        assertEquals(120, DirectAudioTiming.bufferMs(weirdHal))

        val huge = DirectAudioTiming.Output(lowLatency = false, burstFrames = 9600, bufferFrames = 19200)
        assertEquals(DirectAudioTiming.MAX_AUTO_BUFFER_MS, DirectAudioTiming.bufferMs(huge))
    }

    @Test
    fun parsesSinkAndRelayOpenLines() {
        val sinkSpeakers = DirectAudioTiming.parseOpenLine(
            "I: [directaudio-native-sink] module-directaudio-native-sink.c: directaudio-native-sink: open #1: " +
                "device buffer 576 frames (12 ms), burst 192, capacity 4800, performance mode 12 (asked 12), " +
                "ring target 576 frames - Android adds its own output latency on top"
        )
        assertEquals(DirectAudioTiming.Output(lowLatency = true, burstFrames = 192, bufferFrames = 576), sinkSpeakers)

        val sinkHeadphones = DirectAudioTiming.parseOpenLine(
            "E: [AAudio_2] module-directaudio-native-sink.c: directaudio-native-sink: open #2: " +
                "device buffer 4800 frames (100 ms), burst 2400, capacity 4800, performance mode 10 (asked 12), ring target 4800 frames"
        )
        assertEquals(DirectAudioTiming.Output(lowLatency = false, burstFrames = 2400, bufferFrames = 4800), sinkHeadphones)

        val relayHeadphones = DirectAudioTiming.parseOpenLine(
            "DA-Relay: [12579] open: buffer 4800 frames (100 ms) burst 2400 cap 4800 perf 10 sharing req=1 got=1 ring target 4800"
        )
        assertEquals(DirectAudioTiming.Output(lowLatency = false, burstFrames = 2400, bufferFrames = 4800), relayHeadphones)

        assertNull(DirectAudioTiming.parseOpenLine("DA-Relay: [12579] hb: cb=1000 buf=4800 cap=4800 xruns=0"))
        assertNull(DirectAudioTiming.parseOpenLine("directaudio-native-sink: reopen: stream error"))
    }

    @Test
    fun writesAtomicJsonTimingFile() {
        val dir = temp.newFolder("session")
        val headphones = DirectAudioTiming.Output(lowLatency = false, burstFrames = 2400, bufferFrames = 4800)
        assertTrue(DirectAudioTiming.write(dir, headphones, directAudio = true))

        val file = File(dir, DirectAudioTiming.FILE_NAME)
        assertTrue(file.isFile)
        assertFalse(File(dir, "${DirectAudioTiming.FILE_NAME}.tmp").exists())
        assertEquals(
            "{\"version\":1,\"lowLatency\":false,\"burstMs\":50,\"bufferMs\":100," +
                "\"env\":{\"AUDIO_DIRECT_PERIOD_MS\":\"20\",\"AUDIO_DIRECT_MS\":\"120\",\"PULSE_LATENCY_MSEC\":\"120\"}}",
            file.readText(),
        )
    }
}
