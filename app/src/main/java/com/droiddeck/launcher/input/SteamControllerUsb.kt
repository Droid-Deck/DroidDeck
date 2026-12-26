package com.droiddeck.launcher.input

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.droiddeck.launcher.input.steamcontroller.SteamControllerModel
import com.droiddeck.launcher.session.SessionState
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

class SteamControllerUsb(
    private val context: Context,
    router: InputRouter? = null,
    private val routeActive: () -> Boolean = { SessionState.tritonPad },
    private val transportFactory: (UsbManager, UsbDevice) -> UsbTransport? = ::AndroidUsbTransport,
) {
    interface UsbTransport {
        val deviceName: String
        val vendorId: Int
        val productId: Int
        val isDongle: Boolean
        val slotIds: List<Int>
        fun claimAll(): List<Int>
        fun readInput(slotId: Int, buffer: ByteArray, timeoutMs: Int): Int
        fun writeOutput(slotId: Int, report: ByteArray, timeoutMs: Int): Int
        fun sendFeature(slotId: Int, report: ByteArray, timeoutMs: Int): Int
        fun getFeature(slotId: Int, reportId: Int, buffer: ByteArray, timeoutMs: Int): Int
        fun close()
    }

    private val inputLock = router ?: Any()
    private val workerLock = Any()
    private var routedInput = router?.let(::TritonInputRouter)
    private val usb by lazy { context.getSystemService(Context.USB_SERVICE) as? UsbManager }
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var thread: HandlerThread? = null
    @Volatile private var handler: Handler? = null
    private val permissionAction by lazy { context.packageName + ".STEAM_CONTROLLER_USB_PERMISSION" }

    @Volatile private var stopped = false
    @Volatile private var running = false
    private var started = false
    private var receiverRegistered = false
    private val askedDevices = ConcurrentHashMap.newKeySet<String>()
    private val failedDevices = ConcurrentHashMap.newKeySet<String>()

    private var activeSession: DeviceSession? = null
    private var outputSequence = 0L
    private var featureRead = 0L
    private var lastFeatureCmd = 0
    private var lastReportId = REPORT_ID_STATE_BLE

    private val pollTask = Runnable { pollAndMaintain() }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val device = usbDeviceExtra(intent)
            when (intent.action) {
                permissionAction -> {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    Log.i(TAG, "USB Steam Controller access ${if (granted) "granted" else "denied"}")
                    if (granted) {
                        device?.let {
                            askedDevices.remove(it.deviceName)
                            failedDevices.remove(it.deviceName)
                        }
                        maybeScan()
                    } else if (device != null) {
                        failedDevices.add(device.deviceName)
                        restoreFallbackIfIdle()
                    }
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    if (device == null || isSupportedDevice(device)) {
                        device?.let {
                            askedDevices.remove(it.deviceName)
                            failedDevices.remove(it.deviceName)
                        }
                        maybeScan()
                    }
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    if (device != null && isSupportedDevice(device)) {
                        askedDevices.remove(device.deviceName)
                        failedDevices.remove(device.deviceName)
                        postIfWorker {
                            if (activeSession?.transport?.deviceName == device.deviceName) {
                                closeSession("USB device detached")
                                scan()
                            }
                        }
                    }
                }
            }
        }
    }

    fun start(): Unit = synchronized(inputLock) {
        if (stopped || started) return@synchronized
        started = true
        synchronized(slotLock) {
            slotOwner = this
            if (!TritonSlot.hasOtherActiveOwner(this)) {
                connected = false
                FakeInputWriter.writeTritonState(SLOT, REPORT_ID_STATE_BLE, ByteArray(STATE_BYTES))
                FakeInputWriter.setTritonConnected(SLOT, false)
            }
        }
        running = true
        mainHandler.post {
            if (stopped || slotOwner !== this || !running) return@post
            registerReceiver()
            maybeScan()
        }
    }

    fun onRouteChanged() {
        if (stopped) return
        mainHandler.post {
            if (stopped || slotOwner !== this || !running) return@post
            maybeScan()
        }
    }

    fun stop() {
        synchronized(inputLock) {
            if (stopped) return
            stopped = true
            running = false
            routedInput?.close()
            routedInput = null
            synchronized(slotLock) {
                if (slotOwner === this) {
                    if (TritonSlot.release(this)) {
                        FakeInputWriter.writeTritonState(SLOT, lastReportId, ByteArray(STATE_BYTES))
                        FakeInputWriter.setTritonConnected(SLOT, false)
                    }
                    connected = false
                    slotOwner = null
                }
            }
        }
        mainHandler.post { unregisterReceiver() }
        val workerHandler: Handler?
        val workerThread: HandlerThread?
        synchronized(workerLock) {
            workerHandler = handler
            workerThread = thread
            handler = null
            thread = null
        }
        workerHandler?.post {
            workerHandler.removeCallbacksAndMessages(null)
            closeSession("session ended")
            workerThread?.quitSafely()
        }
    }

    private fun ensureWorker(): Handler? = synchronized(workerLock) {
        if (stopped || slotOwner !== this) return@synchronized null
        handler?.let { return@synchronized it }
        val worker = HandlerThread("steam-controller-usb").apply { start() }
        val created = Handler(worker.looper)
        thread = worker
        handler = created
        created
    }

    private fun postIfWorker(action: () -> Unit) {
        val target = synchronized(workerLock) { if (stopped) null else handler }
        target?.post(action)
    }

    private fun hasAttachedCandidate(): Boolean {
        val manager = usb ?: return false
        return runCatching { manager.deviceList.values.any { isSupportedDevice(it) && it.deviceName !in failedDevices } }
            .getOrDefault(false)
    }

    private fun restoreFallbackIfIdle() {
        if (activeSession == null && !SteamControllerBle.connected && !hasAttachedCandidate()) {
            PadBridge.setIgnoreTriton(false)
        }
    }

    private fun maybeScan() {
        if (stopped || slotOwner !== this || !running) return
        if (!routeActive()) {
            postIfWorker { closeSession("native Steam Controller route inactive") }
            return
        }
        if (activeSession != null) return
        if (hasAttachedCandidate()) ensureWorker()?.post(::scan)
    }

    private inline fun withSlot(block: () -> Unit) = synchronized(inputLock) {
        synchronized(slotLock) {
            if (!stopped && slotOwner === this) block()
        }
    }

    private fun registerReceiver() {
        if (receiverRegistered) return
        val filter = IntentFilter(permissionAction).apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(receiver, filter, null, mainHandler, Context.RECEIVER_NOT_EXPORTED)
            } else {
                context.registerReceiver(receiver, filter, null, mainHandler)
            }
            receiverRegistered = true
        }.onFailure { Log.w(TAG, "USB receiver registration failed", it) }
    }

    private fun unregisterReceiver() {
        if (!receiverRegistered) return
        runCatching { context.unregisterReceiver(receiver) }
        receiverRegistered = false
    }

    private fun scan() {
        if (stopped || slotOwner !== this || !running) return
        if (!routeActive()) {
            closeSession("native Steam Controller route inactive")
            return
        }
        if (SessionState.suspended) {
            handler?.postDelayed(::scan, RETRY_MS)
            return
        }
        if (activeSession != null) return
        val manager = usb ?: return
        val device = manager.deviceList.values.firstOrNull { isSupportedDevice(it) && it.deviceName !in failedDevices }
            ?: return
        if (!manager.hasPermission(device)) {
            if (askedDevices.add(device.deviceName)) askPermission(manager, device)
            return
        }
        val transport = transportFactory(manager, device)
        if (transport == null) {
            failedDevices.add(device.deviceName)
            restoreFallbackIfIdle()
            Log.w(TAG, String.format(Locale.ROOT, "could not open USB Steam Controller %04x:%04x", device.vendorId, device.productId))
            return
        }
        openTransport(transport)
    }

    internal fun openTransport(transport: UsbTransport) {
        if (stopped || slotOwner !== this || !running) {
            transport.close()
            return
        }
        val workerHandler = ensureWorker()
        if (workerHandler == null) {
            transport.close()
            return
        }
        val claimed = transport.claimAll()
        if (claimed.isEmpty()) {
            transport.close()
            failedDevices.add(transport.deviceName)
            restoreFallbackIfIdle()
            Log.w(TAG, String.format(Locale.ROOT, "could not claim HID interfaces on USB Steam Controller %04x:%04x",
                transport.vendorId, transport.productId))
            return
        }
        Log.i(TAG, String.format(Locale.ROOT, "opened USB Steam Controller %04x:%04x (interfaces %s)",
            transport.vendorId, transport.productId, claimed.joinToString()))
        val session = DeviceSession(transport, claimed)
        activeSession = session
        if (!transport.isDongle) {
            selectSlot(session, claimed.first(), "wired")
        } else {
            val initiallyConnected = claimed.firstOrNull { queryDongleSlotConnected(transport, it) }
            if (initiallyConnected != null) selectSlot(session, initiallyConnected, "dongle query")
        }
        session.start()
        workerHandler.removeCallbacks(pollTask)
        workerHandler.post(pollTask)
    }

    private fun closeSession(why: String) {
        val session = activeSession ?: return
        activeSession = null
        handler?.removeCallbacks(pollTask)
        session.stop()
        lastFeatureCmd = 0
        featureRead = 0L
        synchronized(inputLock) {
            if (!stopped) {
                routedInput?.release()
                withSlot {
                    if (TritonSlot.release(this)) {
                        FakeInputWriter.writeTritonState(SLOT, lastReportId, ByteArray(STATE_BYTES))
                        FakeInputWriter.setTritonConnected(SLOT, false)
                    }
                    connected = false
                }
            }
        }
        Log.i(TAG, "closed USB Steam Controller: $why")
        listener?.invoke()
    }

    private fun askPermission(manager: UsbManager, device: UsbDevice) {
        val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val intent = PendingIntent.getBroadcast(
            context,
            0,
            Intent(permissionAction).setPackage(context.packageName),
            flags,
        )
        runCatching {
            Log.i(TAG, String.format(Locale.ROOT, "requesting USB permission for %04x:%04x", device.vendorId, device.productId))
            manager.requestPermission(device, intent)
        }.onFailure {
            askedDevices.remove(device.deviceName)
            Log.w(TAG, "requestPermission failed", it)
        }
    }

    private fun selectSlot(session: DeviceSession, slotId: Int, reason: String) {
        if (activeSession !== session || stopped || slotOwner !== this) return
        val changed = session.activeSlot != slotId
        session.activeSlot = slotId
        session.lastLizardRefreshMs = 0L
        var becameConnected = false
        withSlot {
            if (TritonSlot.acquire(this, TritonSlot.Transport.USB)) {
                if (!connected) becameConnected = true
                connected = true
                PadBridge.setIgnoreTriton(true)
                FakeInputWriter.setTritonConnected(SLOT, true)
            }
        }
        if (changed || becameConnected) {
            Log.i(TAG, "USB Steam Controller connected on interface $slotId ($reason)")
            sendLizardOff(session, slotId)
            listener?.invoke()
        }
    }

    private fun disconnectSlot(session: DeviceSession, slotId: Int, reason: String) {
        if (activeSession !== session || session.activeSlot != slotId) return
        session.activeSlot = -1
        session.lastLizardRefreshMs = 0L
        lastFeatureCmd = 0
        synchronized(inputLock) {
            if (!stopped) {
                routedInput?.release()
                withSlot {
                    if (TritonSlot.release(this)) {
                        FakeInputWriter.writeTritonState(SLOT, lastReportId, ByteArray(STATE_BYTES))
                        FakeInputWriter.setTritonConnected(SLOT, false)
                    }
                    connected = false
                }
            }
        }
        Log.i(TAG, "USB Steam Controller disconnected on interface $slotId ($reason)")
        listener?.invoke()
    }

    private fun onPacket(session: DeviceSession, slotId: Int, data: ByteArray, length: Int) {
        val parsed = parseInputPacket(data, length) ?: return
        when (parsed) {
            is ParsedPacket.Wireless -> {
                postIfWorker {
                    if (parsed.connected) {
                        if (session.activeSlot < 0 || session.activeSlot == slotId) {
                            selectSlot(session, slotId, "wireless connect")
                        }
                    } else {
                        disconnectSlot(session, slotId, "wireless disconnect")
                    }
                }
            }
            is ParsedPacket.Battery -> {
                batteryPercent = parsed.percent
                batteryVoltageMv = parsed.voltageMv
                if (session.activeSlot < 0 && session.claimConnectPost()) {
                    postIfWorker {
                        session.clearConnectPost()
                        if (session.activeSlot < 0) selectSlot(session, slotId, "battery report")
                    }
                }
            }
            is ParsedPacket.State -> {
                if (session.activeSlot < 0 && session.claimConnectPost()) {
                    postIfWorker {
                        session.clearConnectPost()
                        if (session.activeSlot < 0) selectSlot(session, slotId, "input report")
                    }
                }
                if (session.activeSlot != slotId) return
                withSlot {
                    if (activeSession !== session || !TritonSlot.isOwnedBy(this)) return@withSlot
                    lastReportId = parsed.reportId
                    val timing = InputTiming.begin()
                    FakeInputWriter.writeTritonState(SLOT, parsed.reportId, routedInput?.route(parsed.payload) ?: parsed.payload)
                    InputTiming.end(timing)
                }
            }
        }
    }

    private fun pollAndMaintain() {
        val session = activeSession ?: return
        if (stopped || slotOwner !== this || !running) return
        if (SessionState.suspended) {
            session.lastLizardRefreshMs = 0L
            handler?.postDelayed(pollTask, RETRY_MS)
            return
        }
        val slotId = session.activeSlot
        if (slotId >= 0 && TritonSlot.isOwnedBy(this)) {
            val wroteFeature = consumeOutputs(session, slotId)
            val request = FakeInputWriter.readTritonFeatureRequest(SLOT)
            if (request != 0L && request != featureRead) {
                featureRead = request
                // Drain any SET_FEATURE published right before GET_FEATURE.
                consumeOutputs(session, slotId)
                val reply = readFeatureWithRetries(session.transport, slotId, lastFeatureCmd)
                if (reply == null) Log.w(TAG, "USB feature read failed on interface $slotId (cmd 0x%02x)".format(lastFeatureCmd))
                withSlot {
                    if (activeSession === session && TritonSlot.isOwnedBy(this)) {
                        FakeInputWriter.writeTritonFeatureReply(SLOT, request, reply)
                    }
                }
            } else if (!wroteFeature) {
                val now = SystemClock.uptimeMillis()
                if (session.lastLizardRefreshMs == 0L || now - session.lastLizardRefreshMs >= LIZARD_REFRESH_MS) {
                    sendLizardOff(session, slotId)
                }
            }
        }
        handler?.postDelayed(pollTask, OUTPUT_POLL_MS)
    }

    private fun consumeOutputs(session: DeviceSession, slotId: Int): Boolean {
        var count = 0
        var wroteFeature = false
        while (count++ < MAX_OUTPUT_BURST) {
            val output = FakeInputWriter.readTritonOutput(SLOT, outputSequence) ?: break
            outputSequence = ByteBuffer.wrap(output, 0, 8).order(ByteOrder.LITTLE_ENDIAN).long
            val feature = output[8] != 0.toByte()
            val report = output.copyOfRange(9, output.size)
            if (report.size < 2) continue
            if (feature) {
                wroteFeature = true
                val packet = buildFeaturePacket(report)
                lastFeatureCmd = packet[1].toInt() and 0xFF
                sendFeatureWithRetries(session.transport, slotId, packet)
            } else {
                session.transport.writeOutput(slotId, report, OUTPUT_TIMEOUT_MS)
            }
        }
        return wroteFeature
    }

    private fun sendLizardOff(session: DeviceSession, slotId: Int) {
        val sent = sendFeatureWithRetries(session.transport, slotId, buildLizardOffPacket())
        session.lastLizardRefreshMs = SystemClock.uptimeMillis()
        if (!sent) Log.w(TAG, "lizard mode off write failed on USB interface $slotId")
    }

    private inner class DeviceSession(
        val transport: UsbTransport,
        private val claimedSlots: List<Int>,
    ) {
        @Volatile var active = true
        @Volatile var activeSlot = -1
        var lastLizardRefreshMs = 0L
        private val connectPost = java.util.concurrent.atomic.AtomicBoolean(false)
        private val threads = ArrayList<Thread>(claimedSlots.size)

        fun claimConnectPost(): Boolean = connectPost.compareAndSet(false, true)
        fun clearConnectPost() = connectPost.set(false)

        fun start() {
            for (slotId in claimedSlots) {
                val reader = Thread({ readLoop(slotId) }, "sc-usb-$slotId").apply {
                    isDaemon = true
                    start()
                }
                threads.add(reader)
            }
        }

        fun stop() {
            active = false
            for (t in threads) {
                t.interrupt()
                runCatching { t.join(READ_JOIN_TIMEOUT_MS) }
            }
            threads.clear()
            transport.close()
        }

        private fun readLoop(slotId: Int) {
            val buffer = ByteArray(USB_PACKET_MAX)
            var fastFailures = 0
            while (active && !stopped) {
                val startedAt = SystemClock.uptimeMillis()
                val length = runCatching { transport.readInput(slotId, buffer, READ_TIMEOUT_MS) }.getOrDefault(-1)
                if (length > 0) {
                    fastFailures = 0
                    onPacket(this, slotId, buffer, length)
                } else if (active && !stopped && SystemClock.uptimeMillis() - startedAt < READ_TIMEOUT_MS / 2) {
                    if (++fastFailures >= MAX_FAST_FAILURES) {
                        postIfWorker {
                            if (activeSession === this) {
                                closeSession("USB read error on interface $slotId")
                                handler?.postDelayed(::scan, RETRY_MS)
                            }
                        }
                        return
                    }
                } else {
                    fastFailures = 0
                }
            }
        }
    }

    private class AndroidUsbTransport(
        private val manager: UsbManager,
        private val device: UsbDevice,
    ) : UsbTransport {
        override val deviceName: String = device.deviceName
        override val vendorId: Int = device.vendorId
        override val productId: Int = device.productId
        override val isDongle: Boolean = isProteusDongle(productId)

        private val interfaces = findControllerInterfaces(device)
        override val slotIds: List<Int> = interfaces.map { it.usbInterface.id }
        private val bySlot = interfaces.associateBy { it.usbInterface.id }
        private var connection: UsbDeviceConnection? = null
        private val claimed = mutableListOf<UsbInterface>()

        override fun claimAll(): List<Int> {
            val conn = manager.openDevice(device) ?: return emptyList()
            connection = conn
            val ok = mutableListOf<Int>()
            for (entry in interfaces) {
                if (conn.claimInterface(entry.usbInterface, true)) {
                    claimed.add(entry.usbInterface)
                    ok.add(entry.usbInterface.id)
                }
            }
            if (ok.isEmpty()) {
                conn.close()
                connection = null
            }
            return ok
        }

        override fun readInput(slotId: Int, buffer: ByteArray, timeoutMs: Int): Int {
            val conn = connection ?: return -1
            val endpoint = bySlot[slotId]?.inEndpoint ?: return -1
            val maxSize = endpoint.maxPacketSize.takeIf { it > 0 } ?: buffer.size
            return conn.bulkTransfer(endpoint, buffer, minOf(buffer.size, maxSize), timeoutMs)
        }

        override fun writeOutput(slotId: Int, report: ByteArray, timeoutMs: Int): Int {
            val conn = connection ?: return -1
            val entry = bySlot[slotId] ?: return -1
            val out = entry.outEndpoint
            if (out != null) return conn.bulkTransfer(out, report, report.size, timeoutMs)
            val reportId = report[0].toInt() and 0xFF
            return conn.controlTransfer(
                HID_SET_REPORT_REQUEST_TYPE,
                HID_SET_REPORT,
                (HID_REPORT_TYPE_OUTPUT shl 8) or reportId,
                slotId,
                report,
                0,
                report.size,
                timeoutMs,
            )
        }

        override fun sendFeature(slotId: Int, report: ByteArray, timeoutMs: Int): Int {
            val conn = connection ?: return -1
            val reportId = report[0].toInt() and 0xFF
            return conn.controlTransfer(
                HID_SET_REPORT_REQUEST_TYPE,
                HID_SET_REPORT,
                (HID_REPORT_TYPE_FEATURE shl 8) or reportId,
                slotId,
                report,
                0,
                report.size,
                timeoutMs,
            )
        }

        override fun getFeature(slotId: Int, reportId: Int, buffer: ByteArray, timeoutMs: Int): Int {
            val conn = connection ?: return -1
            return conn.controlTransfer(
                HID_GET_REPORT_REQUEST_TYPE,
                HID_GET_REPORT,
                (HID_REPORT_TYPE_FEATURE shl 8) or (reportId and 0xFF),
                slotId,
                buffer,
                0,
                buffer.size,
                timeoutMs,
            )
        }

        override fun close() {
            val conn = connection ?: return
            connection = null
            for (iface in claimed) runCatching { conn.releaseInterface(iface) }
            claimed.clear()
            runCatching { conn.close() }
        }
    }

    internal data class ControllerInterface(
        val usbInterface: UsbInterface,
        val inEndpoint: UsbEndpoint,
        val outEndpoint: UsbEndpoint?,
    )

    internal sealed class ParsedPacket {
        class State(val reportId: Int, val payload: ByteArray) : ParsedPacket()
        class Battery(val percent: Int, val voltageMv: Int) : ParsedPacket()
        class Wireless(val connected: Boolean) : ParsedPacket()
    }

    companion object {
        private val slotLock = Any()
        @Volatile private var slotOwner: SteamControllerUsb? = null

        private const val TAG = "SteamControllerUsb"
        private const val SLOT = TritonSlot.SLOT
        private const val RETRY_MS = 2_000L
        private const val LIZARD_REFRESH_MS = 3_000L
        private const val OUTPUT_POLL_MS = 4L
        private const val READ_TIMEOUT_MS = 100
        private const val READ_JOIN_TIMEOUT_MS = 400L
        private const val CONTROL_TIMEOUT_MS = 250
        private const val OUTPUT_TIMEOUT_MS = 50
        private const val GUEST_FEATURE_BUDGET_MS = 500L
        private const val FEATURE_RETRY_SLEEP_MS = 15L
        private const val FEATURE_SEND_RETRIES = 5
        private const val FEATURE_GET_RETRIES = 15
        private const val MAX_FAST_FAILURES = 5
        private const val MAX_OUTPUT_BURST = 8
        private const val USB_PACKET_MAX = 64

        const val VALVE_VENDOR_ID = 0x28DE
        const val PID_TRITON_WIRED = 0x1302
        const val PID_TRITON_BLE = 0x1303
        const val PID_PROTEUS_DONGLE = 0x1304
        const val PID_NEREID_DONGLE = 0x1305

        private const val STATE_BYTES = 45
        internal const val FEATURE_REPORT_BYTES = 64

        internal const val REPORT_ID_FEATURES_CONTROLLER = 0x01
        internal const val REPORT_ID_FEATURES_DONGLE = 0x02
        internal const val REPORT_ID_STATE_FULL = 0x42
        internal const val REPORT_ID_BATTERY = 0x43
        internal const val REPORT_ID_STATE_BLE = 0x45
        internal const val REPORT_ID_WIRELESS_X = 0x46
        internal const val REPORT_ID_STATE_TIMESTAMP = 0x47
        internal const val REPORT_ID_WIRELESS = 0x79

        private const val CMD_SET_SETTINGS_VALUES = 0x87
        private const val CMD_DONGLE_GET_WIRELESS_STATE = 0xB4
        private const val SETTING_LIZARD_MODE = 0x09
        private const val WIRELESS_EVENT_DISCONNECT = 1
        private const val WIRELESS_EVENT_CONNECT = 2

        private const val HID_SET_REPORT_REQUEST_TYPE = 0x21
        private const val HID_GET_REPORT_REQUEST_TYPE = 0xA1
        private const val HID_GET_REPORT = 0x01
        private const val HID_SET_REPORT = 0x09
        private const val HID_REPORT_TYPE_OUTPUT = 0x02
        private const val HID_REPORT_TYPE_FEATURE = 0x03

        @JvmStatic
        fun isSupportedUsbIds(vendorId: Int, productId: Int): Boolean =
            vendorId == VALVE_VENDOR_ID && (productId == PID_TRITON_WIRED || isProteusDongle(productId))

        @JvmStatic
        fun isProteusDongle(productId: Int): Boolean =
            productId == PID_PROTEUS_DONGLE || productId == PID_NEREID_DONGLE

        @JvmStatic
        fun isSupportedDevice(device: UsbDevice): Boolean =
            isSupportedUsbIds(device.vendorId, device.productId)

        @JvmStatic
        fun hasController(context: Context): Boolean {
            val manager = context.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return false
            return runCatching { manager.deviceList.values.any(::isSupportedDevice) }
                .onFailure { Log.w(TAG, "USB device list unreadable", it) }
                .getOrDefault(false)
        }

        // Proteus/Nereid dongles expose 4 controller HID interfaces on 2..5; 0-1 are internal comms and 6 is pogo pins.
        internal fun isControllerInterface(productId: Int, interfaceId: Int, interfaceClass: Int): Boolean {
            if (interfaceClass != UsbConstants.USB_CLASS_HID) return false
            return if (isProteusDongle(productId)) interfaceId in 2..5 else true
        }

        internal fun findControllerInterfaces(device: UsbDevice): List<ControllerInterface> {
            val seen = mutableSetOf<Int>()
            val result = mutableListOf<ControllerInterface>()
            for (i in 0 until device.interfaceCount) {
                val iface = device.getInterface(i)
                if (!isControllerInterface(device.productId, iface.id, iface.interfaceClass)) continue
                if (!seen.add(iface.id)) continue
                var inEp: UsbEndpoint? = null
                var outEp: UsbEndpoint? = null
                for (j in 0 until iface.endpointCount) {
                    val ep = iface.getEndpoint(j)
                    if (ep.type != UsbConstants.USB_ENDPOINT_XFER_INT) continue
                    if (ep.direction == UsbConstants.USB_DIR_IN && inEp == null) inEp = ep
                    else if (ep.direction == UsbConstants.USB_DIR_OUT && outEp == null) outEp = ep
                }
                if (inEp != null) result.add(ControllerInterface(iface, inEp, outEp))
            }
            return result
        }

        internal fun buildLizardOffPacket(): ByteArray = ByteArray(FEATURE_REPORT_BYTES).apply {
            this[0] = REPORT_ID_FEATURES_CONTROLLER.toByte()
            this[1] = CMD_SET_SETTINGS_VALUES.toByte()
            this[2] = 0x03
            this[3] = SETTING_LIZARD_MODE.toByte()
        }

        internal fun buildFeaturePacket(report: ByteArray): ByteArray {
            val packet = ByteArray(FEATURE_REPORT_BYTES)
            val id = report[0].toInt() and 0xFF
            packet[0] = (if (id == 0) REPORT_ID_FEATURES_CONTROLLER else id).toByte()
            val copyLen = minOf(report.size - 1, FEATURE_REPORT_BYTES - 1)
            if (copyLen > 0) System.arraycopy(report, 1, packet, 1, copyLen)
            return packet
        }

        // First 45 bytes of 0x42 (TritonMTUFull_t) match 0x45 (TritonMTUNoQuat_t), which /dev/hidraw18 advertises.
        internal fun parseInputPacket(data: ByteArray, length: Int): ParsedPacket? {
            if (length < 2) return null
            return when (data[0].toInt() and 0xFF) {
                REPORT_ID_STATE_FULL, REPORT_ID_STATE_BLE -> {
                    if (length < 1 + STATE_BYTES) null
                    else ParsedPacket.State(REPORT_ID_STATE_BLE, data.copyOfRange(1, 1 + STATE_BYTES))
                }
                REPORT_ID_STATE_TIMESTAMP -> {
                    if (length < 1 + STATE_BYTES) null
                    else ParsedPacket.State(REPORT_ID_STATE_TIMESTAMP, data.copyOfRange(1, 1 + STATE_BYTES))
                }
                REPORT_ID_BATTERY -> {
                    if (length < 5) null
                    else {
                        val percent = (data[2].toInt() and 0xFF).coerceIn(0, 100)
                        val voltage = (data[3].toInt() and 0xFF) or ((data[4].toInt() and 0xFF) shl 8)
                        ParsedPacket.Battery(percent, voltage)
                    }
                }
                REPORT_ID_WIRELESS, REPORT_ID_WIRELESS_X -> when (data[1].toInt() and 0xFF) {
                    WIRELESS_EVENT_CONNECT -> ParsedPacket.Wireless(true)
                    WIRELESS_EVENT_DISCONNECT -> ParsedPacket.Wireless(false)
                    else -> null
                }
                else -> null
            }
        }

        internal fun queryDongleSlotConnected(transport: UsbTransport, slotId: Int): Boolean {
            val cmd = ByteArray(FEATURE_REPORT_BYTES).apply {
                this[0] = REPORT_ID_FEATURES_DONGLE.toByte()
                this[1] = CMD_DONGLE_GET_WIRELESS_STATE.toByte()
            }
            if (transport.sendFeature(slotId, cmd, CONTROL_TIMEOUT_MS) < 0) return false
            val reply = ByteArray(FEATURE_REPORT_BYTES)
            val read = transport.getFeature(slotId, REPORT_ID_FEATURES_DONGLE, reply, CONTROL_TIMEOUT_MS)
            if (read < 4) return false
            val offset = if ((reply[0].toInt() and 0xFF) == REPORT_ID_FEATURES_DONGLE) 1 else 0
            if (offset + 3 > read) return false
            return (reply[offset].toInt() and 0xFF) == CMD_DONGLE_GET_WIRELESS_STATE &&
                (reply[offset + 1].toInt() and 0xFF) >= 1 &&
                (reply[offset + 2].toInt() and 0xFF) == WIRELESS_EVENT_CONNECT
        }

        internal fun sendFeatureWithRetries(
            transport: UsbTransport,
            slotId: Int,
            packet: ByteArray,
            sleep: (Long) -> Unit = { Thread.sleep(it) },
        ): Boolean {
            for (attempt in 0 until FEATURE_SEND_RETRIES) {
                if (transport.sendFeature(slotId, packet, CONTROL_TIMEOUT_MS) >= 0) return true
                if (attempt + 1 < FEATURE_SEND_RETRIES) runCatching { sleep(FEATURE_RETRY_SLEEP_MS) }
            }
            return false
        }

        // Over 2.4 GHz, GET_REPORT can return EPIPE or a stale command briefly while the wireless reply is in flight.
        // Stay within fakeinput_steam.cpp's TRITON_FEATURE_TIMEOUT_MS (500 ms) so a silent controller cannot stall later requests.
        internal fun readFeatureWithRetries(
            transport: UsbTransport,
            slotId: Int,
            expectedCmd: Int,
            budgetMs: Long = GUEST_FEATURE_BUDGET_MS,
            nowMs: () -> Long = SystemClock::uptimeMillis,
            sleep: (Long) -> Unit = { Thread.sleep(it) },
        ): ByteArray? {
            val deadline = nowMs() + budgetMs
            for (attempt in 0 until FEATURE_GET_RETRIES) {
                val remaining = (deadline - nowMs()).toInt()
                if (remaining <= 0) break
                val buf = ByteArray(FEATURE_REPORT_BYTES)
                val read = transport.getFeature(slotId, REPORT_ID_FEATURES_CONTROLLER, buf, minOf(CONTROL_TIMEOUT_MS, remaining))
                if (read > 1) {
                    val reply = if (read == buf.size) buf else buf.copyOf(read)
                    val cmdOffset = if ((reply[0].toInt() and 0xFF) == REPORT_ID_FEATURES_CONTROLLER) 1 else 0
                    val replyCmd = if (cmdOffset < reply.size) reply[cmdOffset].toInt() and 0xFF else 0
                    if (expectedCmd == 0 || replyCmd == expectedCmd) return reply
                }
                if (attempt + 1 < FEATURE_GET_RETRIES) {
                    val sleepRemaining = deadline - nowMs()
                    if (sleepRemaining <= 0L) break
                    runCatching { sleep(minOf(FEATURE_RETRY_SLEEP_MS, sleepRemaining)) }
                }
            }
            return null
        }

        private fun usbDeviceExtra(intent: Intent): UsbDevice? =
            if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
            else @Suppress("DEPRECATION") intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)

        fun returnLeftover(context: Context) {
            Thread({
                runCatching {
                    val usb = context.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return@runCatching
                    for (device in usb.deviceList.values) {
                        if (!isSupportedDevice(device) || !usb.hasPermission(device)) continue
                        val interfaces = findControllerInterfaces(device)
                        if (interfaces.isEmpty()) continue
                        val connection = usb.openDevice(device) ?: continue
                        var returned = false
                        for (entry in interfaces) {
                            if (connection.claimInterface(entry.usbInterface, false)) {
                                connection.releaseInterface(entry.usbInterface)
                                returned = true
                            }
                        }
                        connection.close()
                        if (returned) Log.i(TAG, "returned USB Steam Controller \"${device.productName}\" to Android")
                    }
                }.onFailure { Log.w(TAG, "returning USB Steam Controller to Android failed", it) }
            }, "sc-usb-return").start()
        }

        @Volatile @JvmStatic
        var connected = false
            private set

        @JvmStatic
        val activeModel: SteamControllerModel?
            get() = if (connected) SteamControllerModel.TRITON_2025 else null

        @Volatile @JvmStatic
        var batteryVoltageMv = 0
            private set

        @Volatile @JvmStatic
        var batteryPercent = 100
            private set

        @Volatile @JvmStatic
        var listener: (() -> Unit)? = null
    }
}
