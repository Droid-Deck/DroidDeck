package com.droiddeck.launcher.glasses

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.util.function.BooleanSupplier

internal interface VitureDeviceLink : GlassesLink {
    val trackingEnabled: Boolean
    val displayIdentity: String? get() = null
    fun deviceCapabilities(): Int
    fun deviceValue(key: Int): Float
    fun deviceDisplayMode(): Int
    fun deviceControl(command: Int, value: Float = 0f, extra: Int = 0, allowed: () -> Boolean = { true }): Int?

    fun setImu(enabled: Boolean, poll: Any?): Boolean =
        send(VitureProtocol.MSG_IMU, byteArrayOf(if (enabled) 1 else 0))

    fun writeDisplay(code: Int, nativeMode: Boolean, allowed: () -> Boolean): Int? {
        if (!allowed()) return null
        if (nativeMode) return deviceControl(VitureSdk.CONTROL_NATIVE_DISPLAY, code.toFloat(), allowed = allowed)
        return if (send(VitureProtocol.MSG_DISPLAY, byteArrayOf(code.toByte()))) 0 else -1
    }
}

internal class VitureSdkLink private constructor(
    private val connection: UsbDeviceConnection,
    private val token: Long,
    private val listener: Listener?,
    family: VitureProtocol.Family?,
    productId: Int,
    private val spatial: Boolean,
) : VitureDeviceLink {
    interface Listener {
        fun onValue(msgId: Int, value: Int)
        fun onPose(q: FloatArray, timeNs: Long, poll: Any? = null)
        fun onSpatial(pose: FloatArray, timeNs: Long, valid: Boolean) {}
        fun onDeviceState(id: Int, value: Int) {}
        fun onLost()
    }

    internal val sdkToken get() = token
    internal val spatialEnabled get() = spatial
    internal val firmware = VitureSdk.nativeFirmware(token)
    internal fun spatialDiagnostics() = if (running && spatial) VitureSdk.nativeSpatialDiagnostics(token) else null
    internal val isCarina = VitureSdk.nativeType(token) == VitureSdk.CARINA
    private val lock = Any()
    @Volatile private var running = true
    private var serialIdentity: String? = null
    override val displayIdentity: String? get() = synchronized(lock) {
        if (!running) null else serialIdentity ?: VitureSpatialIdentity.fromSerialHash(VitureSdk.nativeSerialHash(token))
            ?.also { serialIdentity = it }
    }
    internal val spatialIdentity = if (isCarina) displayIdentity else null
    @Volatile private var tracking = false
    private var trackingPoll: Any? = null
    @Volatile private var pollDelayMs = 4L
    private var carinaPollingRate = 3
    override val trackingEnabled: Boolean get() = tracking
    override val ready: Boolean get() = running
    @Volatile override var hasImu = listener != null
        private set
    private val openGlAxes = VitureSdkPose.usesOpenGlAxes(isCarina, family, productId)
    private val worker = listener?.let { target ->
        Thread({ poll(target) }, "viture-sdk-pose").apply { isDaemon = true; start() }
    }

    override fun deviceCapabilities(): Int = synchronized(lock) {
        if (running) VitureSdk.nativeDeviceCapabilities(token) or (if (isCarina) VitureSdk.CAP_IMU_RATE else 0) else 0
    }

    override fun deviceValue(key: Int): Float = synchronized(lock) {
        if (!running) -10f else when {
            isCarina && key == VitureSdk.VALUE_IMU_RATE -> carinaPollingRate.toFloat()
            isCarina && key == VitureSdk.VALUE_IMU_RATE_MASK -> ((1 shl 3) or (1 shl 4) or (1 shl 5)).toFloat()
            else -> VitureSdk.nativeDeviceValue(token, key)
        }
    }

    override fun deviceDisplayMode(): Int = synchronized(lock) {
        if (running) VitureSdk.nativeCommand(token, VitureSdk.GET_DISPLAY, 0) else -10
    }

    override fun writeDisplay(code: Int, nativeMode: Boolean, allowed: () -> Boolean): Int? = synchronized(lock) {
        if (nativeMode) return super<VitureDeviceLink>.writeDisplay(code, true, allowed)
        if (!running) return -10
        if (!allowed()) return null
        val rc = VitureSdk.nativeCommand(token, VitureSdk.SET_DISPLAY, code, BooleanSupplier(allowed))
        if (rc == VitureSdk.CONTROL_REVOKED) return null
        if (rc < 0) return rc
        val actual = VitureSdk.nativeCommand(token, VitureSdk.GET_DISPLAY, 0)
        if (actual >= 0) listener?.onValue(VitureProtocol.MSG_GET_DISPLAY, actual)
        0
    }

    override fun deviceControl(command: Int, value: Float, extra: Int, allowed: () -> Boolean): Int? = synchronized(lock) {
        if (!running) return -10
        if (!allowed()) return null
        if (isCarina && command == VitureSdk.CONTROL_IMU_RATE) {
            if (value !in listOf(3f, 4f, 5f)) return -1
            carinaPollingRate = value.toInt()
            pollDelayMs = when (carinaPollingRate) { 5 -> 1L; 4 -> 2L; else -> 4L }
            return 0
        }
        val result = VitureSdk.nativeDeviceControl(token, command, value, extra, BooleanSupplier(allowed))
        if (result == VitureSdk.CONTROL_REVOKED) return null
        if (result == 0 && command == VitureSdk.CONTROL_IMU_RATE) {
            pollDelayMs = if (value >= 4f) 1L else 4L
        }
        result
    }

    override fun setImu(enabled: Boolean, poll: Any?): Boolean = synchronized(lock) {
        val accepted = super<VitureDeviceLink>.setImu(enabled, poll)
        trackingPoll = if (enabled && accepted) poll else null
        accepted
    }

    override fun send(msgId: Int, payload: ByteArray): Boolean = synchronized(lock) {
        if (!running) return false
        val value = payload.firstOrNull()?.toInt()?.and(0xff) ?: 0
        when (msgId) {
            VitureProtocol.MSG_IMU -> {
                val wanted = value != 0
                if (wanted && !hasImu) return false
                if (wanted == tracking) return true
                val rc = VitureSdk.nativeTracking(token, wanted)
                if (rc == 0 || !wanted) tracking = wanted
                if (!wanted) trackingPoll = null
                return result("tracking", rc)
            }
            VitureProtocol.MSG_IMU_RATE -> return tracking
            VitureProtocol.MSG_GET_IMU -> return true
        }
        val operation = when (msgId) {
            VitureProtocol.MSG_GET_DISPLAY -> VitureSdk.GET_DISPLAY
            VitureProtocol.MSG_DISPLAY -> return writeDisplay(value, false) { true } == 0
            VitureProtocol.MSG_GET_BRIGHTNESS -> VitureSdk.GET_BRIGHTNESS
            VitureProtocol.MSG_BRIGHTNESS -> VitureSdk.SET_BRIGHTNESS
            VitureProtocol.MSG_GET_VOLUME -> VitureSdk.GET_VOLUME
            VitureProtocol.MSG_VOLUME -> VitureSdk.SET_VOLUME
            VitureProtocol.MSG_FILM -> VitureSdk.SET_FILM
            else -> return false
        }
        val rc = VitureSdk.nativeCommand(token, operation, value)
        if (rc < 0) return result("command $operation", rc)
        if (operation == VitureSdk.GET_DISPLAY || operation == VitureSdk.GET_BRIGHTNESS || operation == VitureSdk.GET_VOLUME)
            listener?.onValue(msgId, rc)
        true
    }

    private fun result(operation: String, rc: Int): Boolean {
        if (rc < 0) Log.w("VitureSdkLink", "$operation failed: $rc")
        return rc == 0
    }

    private fun poll(listener: Listener) {
        val pose = FloatArray(4)
        val spatialPose = FloatArray(7)
        val spatialStatus = IntArray(1)
        val event = IntArray(2)
        val errors = ViturePoseErrors(isCarina)
        while (running) {
            val samplePoll: Any?
            val timestamp = synchronized(lock) {
                samplePoll = trackingPoll
                if (running) repeat(8) {
                    if (VitureSdk.nativeNextState(token, event) == 1) {
                        listener.onDeviceState(event[0], event[1])
                        when (event[0]) {
                        0 -> listener.onValue(VitureProtocol.MSG_GET_BRIGHTNESS, event[1])
                        1 -> listener.onValue(VitureProtocol.MSG_GET_VOLUME, event[1])
                        2 -> send(VitureProtocol.MSG_GET_DISPLAY)
                        3 -> listener.onValue(VitureProtocol.MSG_FILM, event[1])
                        }
                    }
                }
                if (!running || !tracking) 0L else if (spatial && isCarina) {
                    val time = VitureSdk.nativeSpatialPose(token, spatialPose, spatialStatus)
                    if (time > 0) listener.onSpatial(spatialPose, time, spatialStatus[0] == 0)
                    if (spatialStatus[0] == 0) {
                        spatialPose.copyInto(pose, 0, 3, 7)
                        time
                    } else if (spatialStatus[0] < 0) spatialStatus[0].toLong() else 0L
                } else VitureSdk.nativePose(token, pose)
            }
            if (errors.shouldClose(timestamp)) {
                // Keep the control channel alive so the previous native mode can still be restored.
                synchronized(lock) {
                    hasImu = false
                    trackingPoll = null
                }
                Log.w("VitureSdkLink", "closing after consecutive pose USB errors; last SDK result: $timestamp")
                listener.onLost()
                break
            }
            if (timestamp > 0) {
                VitureSdkPose.toGlasses(pose, openGlAxes)?.let { listener.onPose(it, timestamp, samplePoll) }
            }
            SystemClock.sleep(if (tracking) pollDelayMs else 25)
        }
    }

    override fun close() {
        synchronized(lock) {
            if (!running) return
            running = false
            VitureSdk.nativeClose(token)
            connection.close()
        }
        if (Thread.currentThread() !== worker) worker?.join(1000)
    }

    companion object {
        fun open(usb: UsbManager, device: UsbDevice, cacheDirectory: File, listener: Listener?,
            family: VitureProtocol.Family? = null, spatial: Boolean = false): VitureSdkLink? {
            if (!VitureSdk.available) return null
            val conn = usb.openDevice(device) ?: return null
            val token = runCatching {
                cacheDirectory.mkdirs()
                VitureSdk.nativeOpen(device.productId, conn.fileDescriptor, cacheDirectory.absolutePath, spatial)
            }.onFailure { Log.w("VitureSdkLink", "SDK initialization failed", it) }.getOrDefault(0)
            if (token <= 0) { conn.close(); return null }
            return runCatching { VitureSdkLink(conn, token, listener, family, device.productId, spatial) }.getOrElse {
                VitureSdk.nativeClose(token)
                conn.close()
                Log.w("VitureSdkLink", "SDK worker could not start", it)
                null
            }
        }
    }
}
