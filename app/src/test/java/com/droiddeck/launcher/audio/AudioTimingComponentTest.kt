package com.droiddeck.launcher.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Delayed
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class AudioTimingComponentTest {
    private class ManualScheduler : AbstractExecutorService(), ScheduledExecutorService {
        private class Task(val action: Runnable) : ScheduledFuture<Any?> {
            @Volatile var cancelled = false
            @Volatile var done = false
            override fun cancel(mayInterruptIfRunning: Boolean): Boolean {
                if (done || cancelled) return false
                cancelled = true
                return true
            }
            override fun isCancelled(): Boolean = cancelled
            override fun isDone(): Boolean = done || cancelled
            override fun get(): Any? = null
            override fun get(timeout: Long, unit: TimeUnit): Any? = null
            override fun getDelay(unit: TimeUnit): Long = 0L
            override fun compareTo(other: Delayed): Int = 0
        }

        private val tasks = ArrayList<Task>()
        @Volatile private var shutdown = false

        fun runPending(): Int {
            var ran = 0
            while (true) {
                val next = tasks.firstOrNull { !it.done && !it.cancelled } ?: break
                next.done = true
                next.action.run()
                ran++
            }
            return ran
        }

        val cancelledCount: Int get() = tasks.count { it.cancelled }

        override fun schedule(command: Runnable, delay: Long, unit: TimeUnit): ScheduledFuture<*> =
            Task(command).also { tasks += it }

        override fun <V> schedule(callable: Callable<V>, delay: Long, unit: TimeUnit): ScheduledFuture<V> =
            throw UnsupportedOperationException()
        override fun scheduleAtFixedRate(command: Runnable, initialDelay: Long, period: Long, unit: TimeUnit): ScheduledFuture<*> =
            throw UnsupportedOperationException()
        override fun scheduleWithFixedDelay(command: Runnable, initialDelay: Long, delay: Long, unit: TimeUnit): ScheduledFuture<*> =
            throw UnsupportedOperationException()
        override fun shutdown() { shutdown = true }
        override fun shutdownNow(): MutableList<Runnable> { shutdown = true; return mutableListOf() }
        override fun isShutdown(): Boolean = shutdown
        override fun isTerminated(): Boolean = shutdown
        override fun awaitTermination(timeout: Long, unit: TimeUnit): Boolean = true
        override fun execute(command: Runnable) { command.run() }
    }
    @get:Rule
    val temp = TemporaryFolder()

    private fun readEnv(dir: File): Map<String, String> {
        val text = File(dir, DirectAudioTiming.FILE_NAME).readText()
        val envBlock = Regex(""""env":\{([^}]*)\}""").find(text)?.groupValues?.get(1) ?: ""
        return Regex(""""([^"]+)":"([^"]+)"""")
            .findAll(envBlock)
            .associate { it.groupValues[1] to it.groupValues[2] }
    }

    @Test
    fun midSessionRouteChangeFromSpeakersToHeadphonesAndBackUpdatesTimingFile() {
        val dir = temp.newFolder("session")
        val component = AudioTimingComponent(
            sessionRoot = dir,
            directAudio = true,
            probe = { DirectAudioTiming.Output(lowLatency = true) },
            debounceMs = 20L,
        )
        component.publishInitial()
        assertTrue(readEnv(dir).isEmpty())

        component.onLogLine(
            "directaudio-native-sink: open #2: device buffer 4800 frames (100 ms), burst 2400, capacity 4800, performance mode 10 (asked 12), ring target 4800 frames"
        )
        assertEquals(
            mapOf("AUDIO_DIRECT_PERIOD_MS" to "20", "AUDIO_DIRECT_MS" to "120", "PULSE_LATENCY_MSEC" to "120"),
            readEnv(dir),
        )

        component.onLogLine(
            "directaudio-native-sink: open #4: device buffer 576 frames (12 ms), burst 192, capacity 4800, performance mode 12 (asked 12), ring target 576 frames"
        )
        assertTrue(readEnv(dir).isEmpty())

        component.stop()
        assertFalse(File(dir, DirectAudioTiming.FILE_NAME).exists())
    }

    @Test
    fun pulseOnlySessionStillPublishesPulseLatencyOnHeadphones() {
        val dir = temp.newFolder("session")
        val component = AudioTimingComponent(
            sessionRoot = dir,
            directAudio = false,
            probe = { DirectAudioTiming.Output(lowLatency = false, bufferFrames = 4800) },
            debounceMs = 20L,
        )
        component.publishInitial()
        assertEquals(mapOf("PULSE_LATENCY_MSEC" to "100"), readEnv(dir))

        component.onLogLine(
            "directaudio-native-sink: open #1: device buffer 4800 frames (100 ms), burst 2400, capacity 4800, performance mode 10 (asked 12), ring target 4800 frames"
        )
        assertEquals(mapOf("PULSE_LATENCY_MSEC" to "120"), readEnv(dir))
        component.stop()
    }

    @Test
    fun routeCallbackReprobesWhenSinkIsIdleAndIgnoresAlreadyKnownDevices() {
        val dir = temp.newFolder("session")
        val current = AtomicReference(DirectAudioTiming.Output(lowLatency = true))
        val probes = AtomicInteger(0)
        val secondProbe = CountDownLatch(1)
        val component = AudioTimingComponent(
            sessionRoot = dir,
            directAudio = true,
            probe = {
                if (probes.incrementAndGet() >= 2) secondProbe.countDown()
                current.get()
            },
            debounceMs = 25L,
        )
        component.publishInitial()
        component.start()
        try {
            // Seed speaker sink id 1 (simulating initial device)
            component.onDevicesAdded(listOf(1))
            assertTrue(secondProbe.await(2, TimeUnit.SECONDS))
            val beforeDuplicate = probes.get()
            // Repeating the same sink id must not schedule another probe.
            component.onDevicesAdded(listOf(1))
            Thread.sleep(80L)
            assertEquals(beforeDuplicate, probes.get())

            // Connecting headphones (new sink id 2) re-probes and updates audio-timing.json.
            val headphoneProbe = CountDownLatch(1)
            val component2 = AudioTimingComponent(
                sessionRoot = dir,
                directAudio = true,
                probe = {
                    val out = current.get()
                    if (!out.lowLatency) headphoneProbe.countDown()
                    out
                },
                debounceMs = 25L,
            )
            component2.publishInitial()
            component2.start()
            try {
                current.set(DirectAudioTiming.Output(lowLatency = false, bufferFrames = 4800))
                component2.onDevicesAdded(listOf(2))
                assertTrue(headphoneProbe.await(2, TimeUnit.SECONDS))
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                while (readEnv(dir).isEmpty() && System.nanoTime() < deadline) Thread.sleep(10L)
                assertEquals(
                    mapOf("AUDIO_DIRECT_PERIOD_MS" to "20", "AUDIO_DIRECT_MS" to "100", "PULSE_LATENCY_MSEC" to "100"),
                    readEnv(dir),
                )
            } finally {
                component2.stop()
            }
        } finally {
            component.stop()
        }
    }

    @Test
    fun aaudioObservationAfterRouteChangePreventsCoarserProbeFromOverwritingBurstSizing() {
        val dir = temp.newFolder("session")
        val scheduler = ManualScheduler()
        val probeCalls = AtomicInteger(0)
        val component = AudioTimingComponent(
            sessionRoot = dir,
            directAudio = true,
            probe = {
                probeCalls.incrementAndGet()
                // Coarser AudioTrack probe without burst info would only compute 60 ms.
                DirectAudioTiming.Output(lowLatency = false)
            },
            debounceMs = 120L,
            schedulerFactory = { scheduler },
        )
        component.publishInitial()
        component.start()
        try {
            assertEquals(1, probeCalls.get())
            component.onDevicesAdded(listOf(42))
            // AAudio sink opens with exact 50 ms burst before the debounced probe fires.
            component.onLogLine(
                "directaudio-native-sink: open #2: device buffer 4800 frames (100 ms), burst 2400, capacity 4800, performance mode 10 (asked 12), ring target 4800 frames"
            )
            assertEquals("120", readEnv(dir)["AUDIO_DIRECT_MS"])
            assertEquals("120", readEnv(dir)["PULSE_LATENCY_MSEC"])
            assertEquals(1, scheduler.cancelledCount)
            assertEquals(0, scheduler.runPending())
            assertEquals(1, probeCalls.get())
            assertEquals("120", readEnv(dir)["AUDIO_DIRECT_MS"])
            assertEquals("120", readEnv(dir)["PULSE_LATENCY_MSEC"])
        } finally {
            component.stop()
        }
    }

    @Test
    fun lateLogLinesAfterStopDoNotRecreateTimingFile() {
        val dir = temp.newFolder("session")
        val component = AudioTimingComponent(
            sessionRoot = dir,
            directAudio = true,
            probe = { DirectAudioTiming.Output(lowLatency = true) },
            debounceMs = 20L,
        )
        component.publishInitial()
        component.stop()
        assertFalse(File(dir, DirectAudioTiming.FILE_NAME).exists())

        component.onLogLine(
            "DA-Relay: [12579] open: buffer 4800 frames (100 ms) burst 2400 cap 4800 perf 10 sharing req=1 got=1 ring target 4800"
        )
        assertFalse(File(dir, DirectAudioTiming.FILE_NAME).exists())
    }

    @Test
    fun exactLowLatencyObservationUpdatesBurstAndBufferMetadataEvenWhenEnvStaysEmpty() {
        val dir = temp.newFolder("session")
        val component = AudioTimingComponent(
            sessionRoot = dir,
            directAudio = true,
            probe = { DirectAudioTiming.Output(lowLatency = true) },
            debounceMs = 20L,
        )
        component.publishInitial()
        val initial = File(dir, DirectAudioTiming.FILE_NAME).readText()
        assertTrue(initial.contains("\"burstMs\":0,\"bufferMs\":0"))

        component.onLogLine(
            "directaudio-native-sink: open #1: device buffer 576 frames (12 ms), burst 192, capacity 4800, performance mode 12 (asked 12), ring target 576 frames"
        )
        val updated = File(dir, DirectAudioTiming.FILE_NAME).readText()
        assertTrue(updated.contains("\"burstMs\":4,\"bufferMs\":12"))
        assertTrue(readEnv(dir).isEmpty())
        component.stop()
    }

    @Test
    fun failedObservationWriteKeepsPendingRouteProbeAlive() {
        val dir = temp.newFolder("session")
        val scheduler = ManualScheduler()
        val probeCount = AtomicInteger(0)
        val component = AudioTimingComponent(
            sessionRoot = dir,
            directAudio = true,
            probe = {
                if (probeCount.incrementAndGet() == 1) {
                    DirectAudioTiming.Output(lowLatency = true)
                } else {
                    DirectAudioTiming.Output(lowLatency = false, bufferFrames = 4800)
                }
            },
            debounceMs = 20L,
            schedulerFactory = { scheduler },
        )
        component.publishInitial()
        component.start()
        try {
            component.onDevicesAdded(listOf(99))
            // Block the exact observation write with a non-empty directory at the temp path.
            val blocker = File(dir, "${DirectAudioTiming.FILE_NAME}.tmp")
            blocker.mkdir()
            File(blocker, "hold").writeText("x")
            component.onLogLine(
                "directaudio-native-sink: open #2: device buffer 4800 frames (100 ms), burst 2400, capacity 4800, performance mode 10 (asked 12), ring target 4800 frames"
            )
            assertEquals(0, scheduler.cancelledCount)
            // Exact write failed; remove the blocker and advance the still-pending route probe.
            blocker.deleteRecursively()
            assertEquals(1, scheduler.runPending())
            assertEquals("100", readEnv(dir)["AUDIO_DIRECT_MS"])
            assertEquals("100", readEnv(dir)["PULSE_LATENCY_MSEC"])
        } finally {
            component.stop()
        }
    }
}
