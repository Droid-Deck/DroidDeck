package com.droiddeck.launcher.glasses

import android.content.Context
import android.util.Log
import java.io.IOException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

internal class XrealLink internal constructor(
    private val connector: XrealConnector,
    private val listener: Listener,
    private val model: XrealModel = XrealModel.ONE_S,
) : GlassesLink {
    interface Listener {
        fun onReady()
        fun onValue(message: Int, value: Int)
        fun onPose(raw: ByteArray, pose: FloatArray, timeNs: Long)
        fun onUnavailable(networkMissing: Boolean)
    }

    private data class Command(val message: Int, val value: Int)
    private val commands = ArrayBlockingQueue<Command>(16)
    private val connection = AtomicReference<XrealChannels?>()
    @Volatile private var running = true
    @Volatile private var tracking = false
    @Volatile override var ready = false
        private set
    override val hasImu = true
    private val worker = Thread(::run, "xreal-control").apply { isDaemon = true; start() }

    companion object {
        fun open(context: Context, model: XrealModel, listener: Listener) =
            XrealLink(AndroidXrealConnector(context), listener, model)
    }

    override fun send(msgId: Int, payload: ByteArray): Boolean {
        if (!running || !ready) return false
        val value = payload.firstOrNull()?.toInt()?.and(255) ?: -1
        if (msgId == VitureProtocol.MSG_IMU) {
            if (value !in 0..1) return false
            tracking = value == 1
            return true
        }
        if (msgId == VitureProtocol.MSG_GET_IMU) return true
        val valid = when (msgId) {
            VitureProtocol.MSG_GET_DISPLAY -> true
            VitureProtocol.MSG_DISPLAY -> model.supportsDisplayMode(value)
            VitureProtocol.MSG_BRIGHTNESS -> model.hardwareControls && value in 0..model.brightnessMax
            VitureProtocol.MSG_FILM -> !model.stereoOnlyControl && value in 0..1
            else -> false
        }
        return valid && commands.offer(Command(msgId, value))
    }

    private fun run() {
        var lastError: String? = null
        while (running) {
            var channels: XrealChannels? = null
            var reports: Thread? = null
            val failure = AtomicReference<Exception?>()
            try {
                channels = connector.connect()
                connection.set(channels)
                if (!running) break
                val control = XrealControl(channels, model = model)
                listener.onValue(VitureProtocol.MSG_GET_DISPLAY, control.display())
                val current = channels
                reports = Thread({
                    try {
                        var filter = XrealOrientationFilter(model)
                        var wasTracking = false
                        var lastSensor = System.nanoTime()
                        while (running && connection.get() === current) {
                            val frame = XrealProtocol.read(current.reports)
                            val sample = XrealProtocol.sample(frame)
                            if (sample != null) {
                                lastSensor = System.nanoTime()
                                val enabled = tracking
                                if (enabled && !wasTracking) filter = XrealOrientationFilter(model)
                                wasTracking = enabled
                                if (enabled) filter.update(sample)?.let {
                                    if (running && ready && tracking && connection.get() === current)
                                        listener.onPose(frame.body, it, System.nanoTime())
                                }
                            } else if (System.nanoTime() - lastSensor > 3_000_000_000L) {
                                throw IOException("No valid XREAL IMU reports")
                            }
                        }
                    } catch (e: Exception) {
                        failure.set(e)
                        current.close()
                    }
                }, "xreal-reports").apply { isDaemon = true; start() }
                ready = true
                lastError = null
                listener.onReady()
                var heartbeat = System.nanoTime()
                while (running && failure.get() == null) {
                    val command = commands.poll(250, TimeUnit.MILLISECONDS)
                    if (command != null) {
                        when (command.message) {
                            VitureProtocol.MSG_GET_DISPLAY ->
                                listener.onValue(command.message, control.display())
                            VitureProtocol.MSG_DISPLAY -> {
                                listener.onValue(VitureProtocol.MSG_GET_DISPLAY, control.changeDisplay(command.value))
                            }
                            VitureProtocol.MSG_BRIGHTNESS -> {
                                control.set(XrealProtocol.SET_BRIGHTNESS, command.value)
                                listener.onValue(command.message, command.value)
                            }
                            VitureProtocol.MSG_FILM -> {
                                control.set(XrealProtocol.SET_DIMMER, if (command.value == 1) 2 else 0)
                                listener.onValue(command.message, command.value)
                            }
                        }
                    }
                    if (System.nanoTime() - heartbeat > 5_000_000_000L) {
                        listener.onValue(VitureProtocol.MSG_GET_DISPLAY, control.display())
                        heartbeat = System.nanoTime()
                    }
                }
                failure.get()?.let { throw it }
            } catch (e: Exception) {
                ready = false
                if (running && lastError != e.message) {
                    lastError = e.message
                    Log.w("XrealLink", "Connection unavailable: ${e.message}")
                    listener.onUnavailable(e is XrealNetworkMissing)
                }
            } finally {
                ready = false
                tracking = false
                commands.clear()
                connection.compareAndSet(channels, null)
                channels?.close()
                try { reports?.join(2500) } catch (_: InterruptedException) { }
            }
            if (running) try { Thread.sleep(2000) } catch (_: InterruptedException) { }
        }
    }

    override fun close() {
        running = false
        ready = false
        tracking = false
        commands.clear()
        connection.getAndSet(null)?.close()
        connector.close()
        worker.interrupt()
    }
}

internal class XrealControl(
    private val channels: XrealChannels,
    private val settleDelayMs: Long = 150,
    private val model: XrealModel = XrealModel.ONE_S,
) {
    private val stereoOnly get() = model.stereoOnlyControl
    private var transaction = 0
    private fun exchange(command: Int, value: Int? = null): ByteArray {
        transaction = if (transaction == Int.MAX_VALUE) 1 else transaction + 1
        channels.controlOutput.write(XrealProtocol.request(command, transaction, value))
        channels.controlOutput.flush()
        val deadline = System.nanoTime() + 3_000_000_000L
        repeat(32) {
            if (System.nanoTime() > deadline) throw IOException("XREAL control timed out")
            XrealProtocol.response(XrealProtocol.read(channels.controlInput), command, transaction)?.let { return it }
        }
        throw IOException("XREAL control response was not received")
    }
    fun display(): Int {
        if (stereoOnly) return stereoDisplay()
        val reply = exchange(XrealProtocol.GET_DISPLAY)
        return XrealProtocol.numeric(reply)?.takeIf(model::supportsDisplayMode)
            ?: throw IOException("Unsupported XREAL display response: ${reply.take(32).joinToString("") { "%02x".format(it) }}")
    }
    private fun stereoDisplay(): Int {
        val reply = exchange(XrealProtocol.GET_INPUT)
        return when {
            XrealProtocol.acknowledged(reply) -> XrealModel.NATIVE_60HZ
            else -> when (XrealProtocol.numeric(reply)) {
                0 -> XrealModel.NATIVE_60HZ
                1 -> 5
                else -> throw IOException("Unsupported XREAL stereo response: ${reply.take(32).joinToString("") { "%02x".format(it) }}")
            }
        }
    }
    fun changeDisplay(mode: Int): Int {
        require(model.supportsDisplayMode(mode))
        val stereo = mode == 5
        set(XrealProtocol.SET_INPUT, if (stereo) 1 else 0)
        if (model === XrealModel.ONE) {
            switchOne(stereo)
            return mode
        }
        val current = awaitDisplay { (it == 5) == stereo }
        if (current == mode || stereoOnly) return current
        set(XrealProtocol.SET_DISPLAY, mode)
        return awaitDisplay { it == mode }
    }
    // The One can keep its 2D display mode after SET_INPUT. It reports busy (error 5001) while that is pending.
    private fun switchOne(stereo: Boolean) {
        var requested = false
        awaitDisplay(fromInput = false) { current ->
            if ((current == 5) == stereo) return@awaitDisplay true
            if (stereo && !requested) {
                val reply = exchange(XrealProtocol.SET_DISPLAY, 5)
                if (XrealProtocol.acknowledged(reply)) requested = true
                else if (!XrealProtocol.busy(reply)) notAcknowledged(XrealProtocol.SET_DISPLAY, reply)
            }
            false
        }
    }
    private fun awaitDisplay(fromInput: Boolean = stereoOnly, matches: (Int) -> Boolean): Int {
        val deadline = System.nanoTime() + 8_000_000_000L
        repeat(40) {
            if (fromInput) {
                stereoDisplay().let { if (matches(it)) return it }
            } else {
                val reply = exchange(XrealProtocol.GET_DISPLAY)
                val value = XrealProtocol.numeric(reply)
                if (value != null && matches(value)) return value
                if (value == null && !XrealProtocol.acknowledged(reply))
                    throw IOException("Invalid XREAL display transition response")
            }
            if (System.nanoTime() > deadline) throw IOException("XREAL display transition timed out")
            Thread.sleep(settleDelayMs)
        }
        throw IOException("XREAL display transition did not complete")
    }
    fun set(command: Int, value: Int) {
        val reply = exchange(command, value)
        if (!XrealProtocol.acknowledged(reply)) notAcknowledged(command, reply)
    }
    private fun notAcknowledged(command: Int, reply: ByteArray): Nothing =
        throw IOException("XREAL command %04x was not acknowledged: %s".format(
            command, reply.take(32).joinToString("") { "%02x".format(it) }))
}
