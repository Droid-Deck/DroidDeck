package com.droiddeck.launcher.input

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import com.droiddeck.launcher.core.SteamIntegration
import com.droiddeck.launcher.session.SessionState
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque
import java.util.UUID

@SuppressLint("MissingPermission")
class SteamControllerBle(private val context: Context, router: InputRouter? = null) {
    private val inputLock = router ?: Any()
    private var routedInput = router?.let(::TritonInputRouter)
    @Volatile private var stopped = false
    private var started = false
    private val thread = HandlerThread("steam-controller-ble").apply { start() }
    private val handler = Handler(thread.looper)
    private val outputReports = mutableMapOf<Int, UUID>()
    private val queuedWrites = ArrayDeque<OutputWrite>()
    private data class OutputWrite(val uuid: UUID, val value: ByteArray?, val kind: OutputKind = OutputKind.OTHER)
    internal enum class OutputKind { OTHER, NATIVE_RUMBLE, FALLBACK_RUMBLE;
        val retry get() = this != FALLBACK_RUMBLE
    }
    private var gatt: BluetoothGatt? = null
    private var running = false
    private var input: UUID? = null
    private var reportId = 0
    private var lizardOffSent = false
    private var reportedNone = false
    private var discoveries = 0
    private var outputSequence = 0L
    private var outputWritePending = false
    private var featureRead = 0L
    private var fallbackRumbleUntil = 0L
    private var fallbackRumbleReport = rumblePacket(0, 0)
    private var nextFallbackRumble = 0L
    private var lastNativeRumble = -RUMBLE_TIMEOUT_MS


    fun start(): Unit = synchronized(inputLock) {
        if (stopped || started) return@synchronized
        started = true
        synchronized(slotLock) {
            slotOwner = this
            connected = false
            FakeInputWriter.writeTritonState(SLOT, 0x45, ByteArray(STATE_BYTES))
            FakeInputWriter.setTritonConnected(SLOT, false)
        }
        handler.post {
            if (stopped || slotOwner !== this || running) return@post
            running = true
            Log.i(TAG, "looking for a paired Steam Controller")
            connect()
        }
    }

    private inline fun withSlot(block: () -> Unit) = synchronized(inputLock) {
        synchronized(slotLock) {
            if (!stopped && slotOwner === this) block()
        }
    }

    fun stop() {
        synchronized(inputLock) {
            if (stopped) return
            stopped = true
            routedInput?.close()
            routedInput = null
            synchronized(slotLock) {
                if (slotOwner === this) {
                    FakeInputWriter.writeTritonState(SLOT, if (reportId == 0x47) 0x47 else 0x45, ByteArray(STATE_BYTES))
                    connected = false
                    FakeInputWriter.setTritonConnected(SLOT, false)
                    slotOwner = null
                }
            }
        }
        handler.post {
            running = false
            handler.removeCallbacksAndMessages(null)
            disconnect("session ended")
            thread.quitSafely()
        }
    }

    private fun connect() {
        if (stopped || slotOwner !== this || !running || gatt != null) return
        if (SessionState.suspended || !SteamIntegration.bluetoothAllowed(context)) {
            handler.postDelayed(::connect, RETRY_MS)
            return
        }
        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        val bonded = runCatching { adapter?.takeIf(BluetoothAdapter::isEnabled)?.bondedDevices }
            .onFailure { Log.w(TAG, "paired devices unreadable", it) }
            .getOrNull()
        val device = bonded?.firstOrNull(::isSteamController)
        if (device == null) {
            if (!reportedNone) {
                reportedNone = true
                Log.i(TAG, "no paired Steam Controller (Bluetooth ${if (adapter?.isEnabled == true) "on" else "off"}; paired: " +
                    (bonded?.joinToString { "\"${it.name}\" type ${it.type}" } ?: "unreadable") + "); looking again every ${RETRY_MS / 1000} s")
            }
            handler.postDelayed(::connect, RETRY_MS)
            return
        }
        Log.i(TAG, "connecting to \"${device.name}\"")
        gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE, BluetoothDevice.PHY_LE_1M_MASK, handler)
    }

    private fun disconnect(why: String) {
        val g = gatt ?: return
        gatt = null
        discoveries = 0
        input = null
        lizardOffSent = false
        outputWritePending = false
        featureRead = 0L
        queuedWrites.clear()
        fallbackRumbleUntil = 0L
        nextFallbackRumble = 0L
        lastNativeRumble = -RUMBLE_TIMEOUT_MS
        outputReports.clear()
        synchronized(inputLock) {
            if (!stopped) {
                release()
                withSlot {
                    connected = false
                    FakeInputWriter.setTritonConnected(SLOT, false)
                }
            }
        }
        // Android can refuse these (BLUETOOTH_CONNECT revoked); an exception on this thread would end the app.
        runCatching { g.disconnect() }.onFailure { Log.w(TAG, "disconnect failed", it) }
        runCatching { g.close() }.onFailure { Log.w(TAG, "close failed", it) }
        Log.i(TAG, "disconnected: $why")
        listener?.invoke()
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (g !== gatt) return
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                disconnect("link lost (status $status)")
                if (running) handler.postDelayed(::connect, RETRY_MS)
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (g !== gatt) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                disconnect("service discovery failed (status $status)")
                if (running) handler.postDelayed(::connect, RETRY_MS)
                return
            }
            if (!g.requestMtu(517)) subscribe(g)
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            if (g === gatt) subscribe(g)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            withSlot {
                if (g !== gatt || descriptor.characteristic.uuid != input) return
                Log.i(TAG, "subscribed to report 0x%02x (status %d)".format(reportId, status))
                connected = status == BluetoothGatt.GATT_SUCCESS
                FakeInputWriter.setTritonConnected(SLOT, connected)
            }
            listener?.invoke()
            if (connected) {
                refreshLizardMode()
                pollOutput()
            }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            if (g !== gatt) return
            if (characteristic.uuid == REPORT && !lizardOffSent) {
                lizardOffSent = true
                Log.i(TAG, "lizard mode off (status $status)")
            } else if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.w(TAG, "output report write failed for ${characteristic.uuid} (status $status)")
            }
            outputWritePending = false
            writeNextOutput()
        }

        override fun onCharacteristicRead(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            if (g === gatt) onFeatureRead(value.takeIf { status == BluetoothGatt.GATT_SUCCESS })
        }

        @Deprecated("Below Android 13 only", ReplaceWith(""))
        override fun onCharacteristicRead(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            @Suppress("DEPRECATION")
            if (g === gatt) onFeatureRead(characteristic.value.takeIf { status == BluetoothGatt.GATT_SUCCESS })
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            if (g === gatt && characteristic.uuid == input) onState(value)
        }

        @Deprecated("Below Android 13 only", ReplaceWith(""))
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            if (g === gatt && characteristic.uuid == input) onState(characteristic.value ?: return)
        }
    }

    private fun subscribe(g: BluetoothGatt) {
        if (stopped || slotOwner !== this) return
        val service = g.getService(SERVICE)
        if (service == null) {
            Log.w(TAG, "no Valve service on \"${g.device.name}\" (attempt ${discoveries + 1}); services: " +
                g.services.joinToString { it.uuid.toString().take(8) })
            if (++discoveries < 3) {
                refreshCache(g)
                handler.postDelayed({ if (g === gatt) g.discoverServices() }, 500)
            } else {
                disconnect("no Valve service")
                if (running) handler.postDelayed(::connect, RETRY_MS)
            }
            return
        }
        val chr = service.getCharacteristic(INPUT_0X47)?.also { reportId = 0x47 }
            ?: service.getCharacteristic(INPUT_0X45)?.also { reportId = 0x45 }
        if (chr == null) {
            disconnect("no state report characteristic")
            return
        }
        outputReports.clear()
        service.characteristics.forEach { characteristic ->
            val uuid = characteristic.uuid.toString().lowercase()
            if (uuid.startsWith(OUTPUT_UUID_PREFIX)) {
                val characteristicId = uuid.substring(6, 8).toIntOrNull(16) ?: return@forEach
                val outputId = characteristicId - OUTPUT_UUID_OFFSET
                if (outputId in 0x80..0x85) outputReports[outputId] = characteristic.uuid
            }
        }
        Log.i(TAG, "found Triton haptic reports: ${outputReports.keys.sorted().joinToString { "0x%02x".format(it) }}")
        input = chr.uuid
        g.setCharacteristicNotification(chr, true)
        val cccd = chr.getDescriptor(CCCD) ?: return disconnect("state report cannot notify")
        @Suppress("DEPRECATION")
        cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        @Suppress("DEPRECATION")
        g.writeDescriptor(cccd)
    }

    private fun refreshCache(g: BluetoothGatt) {
        runCatching { g.javaClass.getMethod("refresh").invoke(g) }
            .onFailure { Log.w(TAG, "could not refresh the service cache", it) }
    }

    private fun refreshLizardMode() = withSlot {
        if (!connected) return@withSlot
        val msg = ByteArray(FEATURE_BYTES)
        msg[0] = 0x87.toByte(); msg[1] = 3; msg[2] = 9
        enqueueOutput(REPORT, msg)
        handler.postDelayed(::refreshLizardMode, LIZARD_REFRESH_MS)
    }

    private fun onState(data: ByteArray) = withSlot {
        if (data.size < STATE_BYTES) return@withSlot
        val timing = InputTiming.begin()
        FakeInputWriter.writeTritonState(SLOT, reportId, routedInput?.route(data) ?: data)
        InputTiming.end(timing)
    }

    private fun release() = synchronized(inputLock) {
        if (stopped) return@synchronized
        routedInput?.release()
        withSlot {
            FakeInputWriter.writeTritonState(SLOT, if (reportId == 0x47) 0x47 else 0x45, ByteArray(STATE_BYTES))
        }
    }

    private fun pollOutput() = withSlot {
        if (!running || !connected || gatt == null) return@withSlot
        FakeInputWriter.readTritonOutput(SLOT, outputSequence)?.let { output ->
            outputSequence = ByteBuffer.wrap(output, 0, 8).order(ByteOrder.LITTLE_ENDIAN).long
            val report = output.copyOfRange(9, output.size)
            val feature = output[8] != 0.toByte()
            val kind = if (!feature && report.firstOrNull() == RUMBLE_REPORT.toByte()) OutputKind.NATIVE_RUMBLE else OutputKind.OTHER
            sendOutputReport(feature, report, kind)
        }
        val request = FakeInputWriter.readTritonFeatureRequest(SLOT)
        if (request != 0L && request != featureRead) {
            featureRead = request
            queuedWrites.addLast(OutputWrite(REPORT, null))
            writeNextOutput()
        }
        val now = SystemClock.uptimeMillis()
        if (fallbackRumbleAllowed(now, fallbackRumbleUntil, nextFallbackRumble, lastNativeRumble) &&
            !outputWritePending && queuedWrites.isEmpty()) {
            if (!PadBridge.nativeSteamControllerPrimary() || PadBridge.anyGuestControllerConnected()) {
                fallbackRumbleUntil = 0L
            } else {
                sendOutputReport(false, fallbackRumbleReport, OutputKind.FALLBACK_RUMBLE)
                nextFallbackRumble = now + RUMBLE_RESEND_MS
            }
        }
        handler.postDelayed(::pollOutput, OUTPUT_POLL_MS)
    }

    private fun onFeatureRead(value: ByteArray?) = withSlot {
        outputWritePending = false
        if (featureRead != 0L) {
            if (value == null) Log.w(TAG, "feature read failed")
            FakeInputWriter.writeTritonFeatureReply(SLOT, featureRead, value)
        }
        writeNextOutput()
    }

    private fun sendOutputReport(feature: Boolean, report: ByteArray, kind: OutputKind = OutputKind.OTHER) {
        if (report.size < 2) return
        val characteristic = if (feature) {
            REPORT
        } else {
            val id = report[0].toInt() and 0xff
            outputReports[id] ?: run {
                Log.w(TAG, "no BLE output characteristic for report 0x%02x".format(id))
                return
            }
        }
        enqueueOutput(characteristic, report.copyOfRange(1, report.size - 1), kind)
    }

    private fun enqueueOutput(characteristic: UUID, value: ByteArray?, kind: OutputKind = OutputKind.OTHER) {
        queuedWrites.addLast(OutputWrite(characteristic, value, kind))
        writeNextOutput()
    }

    private fun writeNextOutput() = withSlot {
        if (outputWritePending) return@withSlot
        val g = gatt ?: return@withSlot
        val write = queuedWrites.pollFirst() ?: return@withSlot
        val (uuid, value, kind) = write
        val characteristic = g.getService(SERVICE)?.getCharacteristic(uuid)
        if (characteristic == null) {
            Log.w(TAG, "BLE output characteristic $uuid disappeared")
            return@withSlot
        }
        if (value == null) {
            if (g.readCharacteristic(characteristic)) {
                outputWritePending = true
            } else {
                queuedWrites.addFirst(write)
                handler.postDelayed(::writeNextOutput, OUTPUT_RETRY_MS)
            }
            return@withSlot
        }
        @Suppress("DEPRECATION")
        characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        @Suppress("DEPRECATION")
        characteristic.value = value
        @Suppress("DEPRECATION")
        if (!g.writeCharacteristic(characteristic)) {
            if (kind.retry) {
                queuedWrites.addFirst(write)
                handler.postDelayed(::writeNextOutput, OUTPUT_RETRY_MS)
            }
        } else {
            if (kind == OutputKind.NATIVE_RUMBLE) lastNativeRumble = SystemClock.uptimeMillis()
            outputWritePending = true
        }
    }

    companion object {
        private val slotLock = Any()
        @Volatile private var slotOwner: SteamControllerBle? = null
        private const val TAG = "SteamControllerBle"
        private const val SLOT = 0
        private const val RETRY_MS = 5_000L
        private const val LIZARD_REFRESH_MS = 3_000L
        private const val OUTPUT_POLL_MS = 4L
        private const val OUTPUT_RETRY_MS = 10L
        private const val RUMBLE_REPORT = 0x80
        private const val RUMBLE_RESEND_MS = 40L
        private const val RUMBLE_TIMEOUT_MS = 50L

        // Triton rumble report layout and 40 ms refresh: SDL's SDL_hidapi_steam_triton.c.
        internal fun rumblePacket(strong: Int, weak: Int): ByteArray =
            ByteBuffer.allocate(10).order(ByteOrder.LITTLE_ENDIAN).apply {
                put(0, RUMBLE_REPORT.toByte())
                putShort(4, strong.coerceIn(0, 65535).toShort())
                putShort(7, weak.coerceIn(0, 65535).toShort())
            }.array()

        internal fun fallbackRumbleAllowed(now: Long, until: Long, next: Long, lastNative: Long): Boolean =
            now < until && now >= next && now - lastNative >= RUMBLE_TIMEOUT_MS

        fun virtualRumble(strong: Int, weak: Int, durationMs: Long) {
            val owner = slotOwner ?: return
            owner.handler.post {
                owner.withSlot {
                    if (!connected || owner.gatt == null) return@withSlot
                    val now = SystemClock.uptimeMillis()
                    owner.fallbackRumbleReport = rumblePacket(strong, weak)
                    owner.fallbackRumbleUntil = if (strong == 0 && weak == 0) 0L else now + durationMs.coerceIn(0L, 5000L)
                    owner.nextFallbackRumble = now
                }
            }
        }

        private const val FEATURE_BYTES = 62
        private const val STATE_BYTES = 45
        private const val OUTPUT_UUID_PREFIX = "100f6c"
        private const val OUTPUT_UUID_OFFSET = 0x35

        private val SERVICE = UUID.fromString("100F6C32-1735-4313-B402-38567131E5F3")
        private val INPUT_0X45 = UUID.fromString("100F6C7A-1735-4313-B402-38567131E5F3")
        private val INPUT_0X47 = UUID.fromString("100F6C7C-1735-4313-B402-38567131E5F3")
        private val REPORT = UUID.fromString("100F6C34-1735-4313-B402-38567131E5F3")
        private val CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        private fun isSteamController(device: BluetoothDevice): Boolean =
            device.type and BluetoothDevice.DEVICE_TYPE_LE != 0 &&
                (device.name ?: "").let { it.startsWith("Steam Ctrl") || it.startsWith("SteamController") }

        @JvmStatic
        fun hasPairedController(context: Context): Boolean {
            if (!SteamIntegration.bluetoothAllowed(context)) return false
            val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter ?: return false
            return runCatching { adapter.isEnabled && adapter.bondedDevices.any(::isSteamController) }
                .onFailure { Log.w(TAG, "paired devices unreadable", it) }
                .getOrDefault(false)
        }

        @Volatile @JvmStatic
        var connected = false
            private set

        @Volatile @JvmStatic
        var listener: (() -> Unit)? = null
    }
}
