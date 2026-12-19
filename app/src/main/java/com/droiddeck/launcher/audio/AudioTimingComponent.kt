package com.droiddeck.launcher.audio

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.droiddeck.launcher.core.SessionPart
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

class AudioTimingComponent(
    private val sessionRoot: File,
    private val directAudio: Boolean,
    private val probe: () -> DirectAudioTiming.Output = DirectAudioTiming::probe,
    private val debounceMs: Long = ROUTE_DEBOUNCE_MS,
    private val schedulerFactory: () -> ScheduledExecutorService = {
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "audio-timing").apply { isDaemon = true }
        }
    },
) : SessionPart() {

    private val lock = Any()
    private var stopped = false
    private var routeVersion = 0L
    private var observedVersion = -1L
    private var lastEnv: Map<String, String>? = null
    private var lastOutput: DirectAudioTiming.Output? = null
    private val knownSinkIds = HashSet<Int>()
    private var executor: ScheduledExecutorService? = null
    private var pendingProbe: ScheduledFuture<*>? = null
    private var audioManager: AudioManager? = null
    private var deviceCallback: AudioDeviceCallback? = null

    fun publishInitial(): DirectAudioTiming.Output {
        val output = probe()
        synchronized(lock) {
            if (!stopped) applyLocked(output, "start")
        }
        return output
    }

    fun onLogLine(line: String) {
        val output = DirectAudioTiming.parseOpenLine(line) ?: return
        onOutputObserved(output)
    }

    internal fun onOutputObserved(output: DirectAudioTiming.Output) {
        synchronized(lock) {
            if (stopped) return
            if (!applyLocked(output, "AAudio")) return
            observedVersion = routeVersion
            pendingProbe?.cancel(false)
            pendingProbe = null
        }
    }

    internal fun onDevicesAdded(sinkIds: Iterable<Int>) {
        val changed = synchronized(lock) {
            if (stopped) false else sinkIds.fold(false) { acc, id -> knownSinkIds.add(id) || acc }
        }
        if (changed) onRouteChanged("device added")
    }

    internal fun onDevicesRemoved(sinkIds: Iterable<Int>) {
        val changed = synchronized(lock) {
            if (stopped) false else sinkIds.fold(false) { acc, id -> knownSinkIds.remove(id) || acc }
        }
        if (changed) onRouteChanged("device removed")
    }

    internal fun onRouteChanged(reason: String) {
        val exec: ScheduledExecutorService
        val targetVersion: Long
        synchronized(lock) {
            if (stopped) return
            routeVersion++
            targetVersion = routeVersion
            pendingProbe?.cancel(false)
            pendingProbe = null
            exec = executor ?: return
            pendingProbe = exec.schedule({ runScheduledProbe(targetVersion, reason) }, debounceMs, TimeUnit.MILLISECONDS)
        }
    }

    private fun runScheduledProbe(targetVersion: Long, reason: String) {
        synchronized(lock) {
            if (stopped || routeVersion != targetVersion || observedVersion >= targetVersion) return
        }
        val output = probe()
        synchronized(lock) {
            if (stopped || routeVersion != targetVersion || observedVersion >= targetVersion) return
            applyLocked(output, reason)
        }
    }

    private fun applyLocked(output: DirectAudioTiming.Output, source: String): Boolean {
        val env = DirectAudioTiming.sessionVariables(output, directAudio)
        val prevEnv = lastEnv
        val prevOutput = lastOutput
        val sameMetadata = prevOutput != null &&
            prevOutput.lowLatency == output.lowLatency &&
            prevOutput.burstMs == output.burstMs &&
            prevOutput.bufferMs == output.bufferMs
        if (prevEnv != null && env == prevEnv && sameMetadata) return true
        if (!DirectAudioTiming.write(sessionRoot, output, directAudio)) return false
        lastEnv = env
        lastOutput = output
        if (prevEnv == null || env != prevEnv) {
            val detail = buildString {
                append(if (output.lowLatency) "low-latency" else "non-low-latency")
                if (output.burstMs > 0) append(", burst ${output.burstMs} ms")
                if (output.bufferMs > 0) append(", buffer ${output.bufferMs} ms")
            }
            val summary = if (env.isEmpty()) "keeps defaults" else env.entries.joinToString(" ") { (k, v) -> "$k=$v" }
            Log.i(TAG, "audio: output ($source: $detail); timing $summary")
        }
        return true
    }

    override fun start() {
        val exec = schedulerFactory()
        synchronized(lock) {
            if (stopped) {
                exec.shutdownNow()
                return
            }
            executor = exec
        }
        val context = app() ?: return
        val manager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val callback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<AudioDeviceInfo>) {
                onDevicesAdded(addedDevices.filter { it.isSink }.map { it.id })
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<AudioDeviceInfo>) {
                onDevicesRemoved(removedDevices.filter { it.isSink }.map { it.id })
            }
        }
        try {
            val initialIds = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter { it.isSink }.map { it.id }
            synchronized(lock) {
                if (stopped) return
                knownSinkIds.clear()
                knownSinkIds.addAll(initialIds)
            }
            manager.registerAudioDeviceCallback(callback, Handler(Looper.getMainLooper()))
            val unregisterNow = synchronized(lock) {
                if (stopped) {
                    true
                } else {
                    audioManager = manager
                    deviceCallback = callback
                    false
                }
            }
            if (unregisterNow) runCatching { manager.unregisterAudioDeviceCallback(callback) }
        } catch (e: Exception) {
            Log.w(TAG, "audio: could not watch output route changes", e)
        }
    }

    override fun stop() {
        val manager: AudioManager?
        val callback: AudioDeviceCallback?
        val exec: ScheduledExecutorService?
        synchronized(lock) {
            stopped = true
            pendingProbe?.cancel(false)
            pendingProbe = null
            manager = audioManager
            callback = deviceCallback
            audioManager = null
            deviceCallback = null
            exec = executor
            executor = null
        }
        if (manager != null && callback != null) {
            runCatching { manager.unregisterAudioDeviceCallback(callback) }
        }
        exec?.shutdownNow()
        File(sessionRoot, DirectAudioTiming.FILE_NAME).delete()
        File(sessionRoot, "${DirectAudioTiming.FILE_NAME}.tmp").delete()
    }

    companion object {
        private const val TAG = "AudioTiming"
        const val ROUTE_DEBOUNCE_MS = 350L
    }
}
