package com.droiddeck.launcher.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

object DirectAudioTiming {
    private const val TAG = "DirectAudioTiming"
    const val PERIOD_ENV = "AUDIO_DIRECT_PERIOD_MS"
    const val BUFFER_ENV = "AUDIO_DIRECT_MS"
    const val PULSE_LATENCY_ENV = "PULSE_LATENCY_MSEC"
    const val FILE_NAME = "audio-timing.json"
    const val SLOW_OUTPUT_PERIOD_MS = 20
    const val SLOW_OUTPUT_BUFFER_MS = 60
    const val LOW_LATENCY_MAX_BURST_MS = 20
    const val MAX_AUTO_BUFFER_MS = 200
    const val SAMPLE_RATE = 48_000
    const val AAUDIO_PERFORMANCE_MODE_LOW_LATENCY = 12

    private val SINK_OPEN_RE = Regex(
        """directaudio-native-sink: open #\d+: device buffer (\d+) frames \(\d+ ms\), burst (\d+), capacity \d+, performance mode (\d+)"""
    )
    private val RELAY_OPEN_RE = Regex(
        """DA-Relay: \[\d+\] open: buffer (\d+) frames \(\d+ ms\) burst (\d+) cap \d+ perf (\d+)"""
    )

    data class Output(
        val lowLatency: Boolean,
        val burstFrames: Int = 0,
        val bufferFrames: Int = 0,
        val sampleRate: Int = SAMPLE_RATE,
    ) {
        val burstMs: Int
            get() = framesToMs(burstFrames, sampleRate)
        val bufferMs: Int
            get() = framesToMs(bufferFrames, sampleRate)
        val needsSlowTiming: Boolean
            get() = !lowLatency || burstMs > LOW_LATENCY_MAX_BURST_MS
    }

    private fun framesToMs(frames: Int, sampleRate: Int): Int {
        if (frames <= 0 || sampleRate <= 0) return 0
        return ((frames.toLong() * 1000L + sampleRate - 1L) / sampleRate).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    fun bufferMs(output: Output): Int {
        if (!output.needsSlowTiming) return 0
        val fromBurst = if (output.burstMs > 0) output.burstMs * 2 + 20 else 0
        return maxOf(SLOW_OUTPUT_BUFFER_MS, fromBurst, output.bufferMs).coerceAtMost(MAX_AUTO_BUFFER_MS)
    }

    fun directAudioVariables(output: Output): Map<String, String> {
        val buffer = bufferMs(output)
        if (buffer <= 0) return emptyMap()
        return linkedMapOf(
            PERIOD_ENV to SLOW_OUTPUT_PERIOD_MS.toString(),
            BUFFER_ENV to buffer.toString(),
        )
    }

    fun pulseVariables(output: Output): Map<String, String> {
        val buffer = bufferMs(output)
        if (buffer <= 0) return emptyMap()
        return linkedMapOf(PULSE_LATENCY_ENV to buffer.toString())
    }

    fun sessionVariables(output: Output, directAudio: Boolean): Map<String, String> = buildMap {
        if (directAudio) putAll(directAudioVariables(output))
        putAll(pulseVariables(output))
    }

    fun environment(lowLatencyOutput: Boolean): List<String> =
        environment(Output(lowLatency = lowLatencyOutput))

    fun environment(output: Output): List<String> =
        directAudioVariables(output).map { (name, value) -> "$name=$value" }

    fun parseOpenLine(line: String): Output? {
        val match = SINK_OPEN_RE.find(line) ?: RELAY_OPEN_RE.find(line) ?: return null
        val buffer = match.groupValues[1].toIntOrNull() ?: return null
        val burst = match.groupValues[2].toIntOrNull() ?: return null
        val perfMode = match.groupValues[3].toIntOrNull() ?: return null
        if (buffer <= 0 || burst <= 0) return null
        return Output(
            lowLatency = perfMode == AAUDIO_PERFORMANCE_MODE_LOW_LATENCY,
            burstFrames = burst,
            bufferFrames = buffer,
            sampleRate = SAMPLE_RATE,
        )
    }

    fun formatJson(output: Output, directAudio: Boolean): String {
        val envJson = sessionVariables(output, directAudio).entries
            .joinToString(separator = ",", prefix = "{", postfix = "}") { (k, v) -> "\"$k\":\"$v\"" }
        return "{\"version\":1,\"lowLatency\":${output.lowLatency}," +
            "\"burstMs\":${output.burstMs},\"bufferMs\":${output.bufferMs},\"env\":$envJson}"
    }

    fun write(sessionRoot: File, output: Output, directAudio: Boolean): Boolean = try {
        sessionRoot.mkdirs()
        val target = File(sessionRoot, FILE_NAME)
        val tmp = File(sessionRoot, "$FILE_NAME.tmp")
        try {
            tmp.writeText(formatJson(output, directAudio))
            try {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: Exception) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
        true
    } catch (e: Exception) {
        Log.w(TAG, "audio: could not write $FILE_NAME", e)
        false
    }

    fun probe(): Output = try {
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_GAME)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build())
            .setAudioFormat(AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .build())
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        try {
            val lowLatency = track.performanceMode == AudioTrack.PERFORMANCE_MODE_LOW_LATENCY
            val rate = track.sampleRate.takeIf { it > 0 } ?: SAMPLE_RATE
            val bufferFrames = if (lowLatency) 0 else track.bufferSizeInFrames.coerceAtLeast(0)
            Output(lowLatency = lowLatency, bufferFrames = bufferFrames, sampleRate = rate)
        } finally {
            track.release()
        }
    } catch (e: Exception) {
        Log.w(TAG, "audio: could not check for low-latency output; DirectAudio keeps its defaults", e)
        Output(lowLatency = true)
    }

    fun lowLatencyOutput(): Boolean = probe().lowLatency
}
