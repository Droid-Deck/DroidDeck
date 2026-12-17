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
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice

/**
 * Reads a USB mouse from its HID interface, detaching it from Android meanwhile. Android only grants pointer
 * capture on the focused display, so an app shown elsewhere, as in REDMAGIC's cast mode, gets a cursor that
 * stops at the screen edge.
 */
class UsbMouse(private val context: Context, private val listener: Listener) {
    interface Listener {
        /** Called on the main thread and again on the reader just before detaching Android input. */
        fun canClaim(inputDeviceIds: Set<Int>): Boolean
        /** Return the physical buttons already accounted for before the first report. */
        fun onReady(inputDeviceId: Int?): Int
        fun onDetached(inputDeviceId: Int)
        fun onMove(dx: Int, dy: Int)
        fun onButton(index: Int, down: Boolean)
        fun onWheel(steps: Int)
        fun onChanged()
        /** The mouse stopped responding while read here, so buttons held then never got their releases. */
        fun onLost()
    }

    private val usb by lazy { context.getSystemService(Context.USB_SERVICE) as UsbManager }
    private val main = Handler(Looper.getMainLooper())
    private val permissionAction by lazy { context.packageName + ".USB_MOUSE_PERMISSION" }
    private val asked = mutableSetOf<String>()
    private val failed = mutableSetOf<String>()
    private val tried = mutableSetOf<String>()
    private var receiverRegistered = false
    @Volatile private var grab: Grab? = null
    private var lastReader: Thread? = null

    val active: Boolean get() = grab != null

    // Claiming the HID interface can detach Android's input before setup completes.
    fun deferRemoval(inputDeviceId: Int): Boolean = grab?.deferRemoval(inputDeviceId) == true

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            Log.i(TAG, "USB mouse access ${if (granted) "granted" else "denied"}")
            if (granted) listener.onChanged() else tried.clear()
        }
    }

    /**
     * Returns whether a reader is starting or active. Only [Listener.onReady] signals handoff. Asks for access once per
     * plugged-in mouse. A mouse that fails setup after being claimed isn't tried again until it is replugged, since
     * releasing it re-adds Android's mouse, which would start another attempt.
     */
    fun grab(onBlocked: () -> Unit = {}): Boolean {
        if (grab != null) return true
        val devices = usb.deviceList.values
        var blocked = false
        var permission: UsbDevice? = null
        for (device in devices) {
            if (device.deviceName in failed || device.deviceName in tried) continue
            val mouse = (0 until device.interfaceCount).map(device::getInterface).firstOrNull(::isBootMouse) ?: continue
            val endpoint = (0 until mouse.endpointCount).map(mouse::getEndpoint).firstOrNull {
                it.direction == UsbConstants.USB_DIR_IN && it.type == UsbConstants.USB_ENDPOINT_XFER_INT
            } ?: continue
            val inputs = matchingInputs(device)
            if (inputs.isEmpty()) continue
            if (!listener.canClaim(inputs)) {
                blocked = true
                continue
            }
            if (!usb.hasPermission(device)) {
                if (permission == null && device.deviceName !in asked) permission = device
                continue
            }
            // USB bus IDs are not Android input IDs. For identical mice, let
            // onInputDeviceRemoved identify the detached input instead of guessing.
            val inputId = inputs.singleOrNull()?.takeIf {
                devices.none { other -> other.deviceName != device.deviceName &&
                    other.vendorId == device.vendorId && other.productId == device.productId }
            }
            val reader = Grab(device, mouse, endpoint, inputs, inputId, lastReader, onBlocked)
            grab = reader
            lastReader = reader.thread
            reader.thread.start()
            return true
        }
        if (permission != null && asked.add(permission.deviceName)) askPermission(permission)
        if (blocked) onBlocked() else if (permission == null) tried.clear()
        return false
    }

    /** Hands the mouse back to Android. */
    fun release() {
        tried.clear()
        val current = grab ?: return
        grab = null
        current.cancel()
        current.finishRemoval()
    }

    fun close() {
        release()
        if (receiverRegistered) runCatching { context.unregisterReceiver(receiver) }
        receiverRegistered = false
    }

    private fun matchingInputs(device: UsbDevice): Set<Int> =
        InputDevice.getDeviceIds().filterTo(mutableSetOf()) { id ->
            val input = InputDevice.getDevice(id) ?: return@filterTo false
            !input.isVirtual && input.supportsSource(InputDevice.SOURCE_MOUSE) &&
                input.vendorId == device.vendorId && input.productId == device.productId
        }

    private fun askPermission(device: UsbDevice) {
        if (!receiverRegistered) {
            val filter = IntentFilter(permissionAction)
            if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            else context.registerReceiver(receiver, filter)
            receiverRegistered = true
        }
        val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val intent = PendingIntent.getBroadcast(context, 0, Intent(permissionAction).setPackage(context.packageName), flags)
        runCatching { usb.requestPermission(device, intent) }.onFailure {
            asked.remove(device.deviceName)
            Log.w(TAG, "requestPermission", it)
        }
    }

    private inner class Grab(
        private val device: UsbDevice,
        private val mouse: UsbInterface,
        private val endpoint: UsbEndpoint,
        private val inputs: Set<Int>,
        private val inputDeviceId: Int?,
        private val previous: Thread?,
        private val onBlocked: () -> Unit,
    ) {
        @Volatile private var running = true
        private val claimLock = Any()
        private var ready = false
        private var removalDeferred = false
        private var buttons = 0
        private var suppressed: Int? = if (inputDeviceId == null) null else 0
        val thread = Thread({
            try {
                run()
            } catch (error: RuntimeException) {
                Log.w(TAG, "USB mouse reader stopped", error)
                main.post { if (ready) lost() else ended(markFailed = true) }
            }
        }, "usb-mouse")

        fun deferRemoval(id: Int): Boolean {
            if (ready || inputDeviceId != id) return false
            removalDeferred = true
            return true
        }

        fun finishRemoval() {
            if (removalDeferred) {
                removalDeferred = false
                inputDeviceId?.let(listener::onDetached)
            }
        }

        /** Once this returns, the reader either never claims the interface or sees the cancellation after claiming. */
        fun cancel() = synchronized(claimLock) { running = false }

        // The reader owns the connection: closing it while a transfer is pending would free it under the transfer.
        // A previous reader may still hold the interface, which would make this claim fail.
        private fun run() {
            runCatching { previous?.join() }
            val connection = if (running) usb.openDevice(device) else null
            if (connection == null) {
                main.post { ended(markFailed = false) }
                return
            }
            var claimed = false
            var boot = false
            try {
                if (matchingInputs(device) != inputs || !listener.canClaim(inputs)) {
                    main.post {
                        if (grab !== this) return@post
                        grab = null
                        finishRemoval()
                        listener.onChanged()
                    }
                    return
                }
                claimed = synchronized(claimLock) { running && connection.claimInterface(mouse, true) }
                if (!claimed) {
                    main.post { ended(markFailed = false) }
                    return
                }
                if (!running) return
                val format = setUp(connection)
                if (format == null) {
                    main.post { ended(markFailed = true) }
                    return
                }
                boot = format === HidMouseReport.BOOT
                if (!running) return
                main.post {
                    if (grab !== this) return@post
                    tried.clear()
                    ready = true
                    removalDeferred = false
                    buttons = listener.onReady(inputDeviceId)
                }
                Log.i(TAG, String.format(java.util.Locale.ROOT, "reading USB mouse %04x:%04x \"%s\" directly (%s)",
                    device.vendorId, device.productId, device.productName, if (boot) "boot protocol" else "report ${format.reportId}"))
                read(connection, format)
            } finally {
                if (claimed) {
                    if (boot) connection.controlTransfer(0x21, SET_PROTOCOL, HID_REPORT_PROTOCOL, mouse.id, null, 0, CONTROL_TIMEOUT_MS)
                    connection.releaseInterface(mouse)
                }
                connection.close()
            }
        }

        /** HID 1.11 7.2.6: a host must not assume the protocol a device is in, so it is set either way. */
        private fun setUp(connection: UsbDeviceConnection): HidMouseReport? {
            val descriptor = ByteArray(1024)
            val length = connection.controlTransfer(0x81, GET_DESCRIPTOR, HID_REPORT_DESCRIPTOR shl 8, mouse.id,
                descriptor, descriptor.size, CONTROL_TIMEOUT_MS)
            val parsed = if (length > 0) HidMouseReport.parse(descriptor.copyOf(length)) else null
            if (parsed != null && running &&
                connection.controlTransfer(0x21, SET_PROTOCOL, HID_REPORT_PROTOCOL, mouse.id, null, 0, CONTROL_TIMEOUT_MS) >= 0) return parsed
            val boot = running &&
                connection.controlTransfer(0x21, SET_PROTOCOL, HID_BOOT_PROTOCOL, mouse.id, null, 0, CONTROL_TIMEOUT_MS) >= 0
            return HidMouseReport.BOOT.takeIf { boot }
        }

        private fun read(connection: UsbDeviceConnection, format: HidMouseReport) {
            val report = ByteArray(maxOf(endpoint.maxPacketSize, 8))
            var failures = 0
            while (running) {
                val started = SystemClock.uptimeMillis()
                val length = connection.bulkTransfer(endpoint, report, report.size, READ_TIMEOUT_MS)
                if (length <= 0) {
                    if (SystemClock.uptimeMillis() - started < READ_TIMEOUT_MS / 2 && ++failures >= MAX_FAILURES) {
                        main.post { lost() }
                        return
                    }
                    continue
                }
                failures = 0
                val state = format.decode(report, length) ?: continue
                main.post { deliver(state) }
            }
        }

        private fun ended(markFailed: Boolean) {
            if (grab !== this) return
            if (markFailed) failed += device.deviceName
            Log.i(TAG, "USB mouse \"${device.productName}\" could not be set up")
            grab = null
            finishRemoval()
            // Recheck current devices and holds, including any pending permission
            // candidate. Each reader gets at most one attempt during this pass.
            tried += device.deviceName
            grab(onBlocked)
        }

        private fun deliver(state: HidMouseReport.State) {
            if (grab !== this) return
            // An unmatched first report describes state, not new presses. Each
            // inherited bit becomes eligible after its first physical release.
            val blocked = (suppressed ?: state.buttons) and state.buttons
            suppressed = blocked
            val next = state.buttons and blocked.inv()
            val changed = buttons xor next
            buttons = next
            if (state.dx != 0 || state.dy != 0) listener.onMove(state.dx, state.dy)
            for (i in 0 until BUTTONS) if (changed and (1 shl i) != 0) listener.onButton(i, next and (1 shl i) != 0)
            if (state.wheel != 0) listener.onWheel(state.wheel)
        }

        private fun lost() {
            if (grab !== this) return
            failed += device.deviceName
            Log.i(TAG, "USB mouse stopped responding")
            grab = null
            listener.onLost()
        }
    }

    companion object {
        private const val TAG = "UsbMouse"
        private const val GET_DESCRIPTOR = 0x06
        private const val SET_PROTOCOL = 0x0b
        private const val HID_BOOT_PROTOCOL = 0
        private const val HID_REPORT_PROTOCOL = 1
        private const val HID_REPORT_DESCRIPTOR = 0x22
        private const val SUBCLASS_BOOT = 1
        private const val PROTOCOL_MOUSE = 2
        private const val CONTROL_TIMEOUT_MS = 1000
        private const val READ_TIMEOUT_MS = 100
        private const val MAX_FAILURES = 5
        private const val BUTTONS = 5

        private fun isBootMouse(iface: UsbInterface) = iface.interfaceClass == UsbConstants.USB_CLASS_HID &&
            iface.interfaceSubclass == SUBCLASS_BOOT && iface.interfaceProtocol == PROTOCOL_MOUSE

        /**
         * A process killed while reading a mouse leaves it with no driver until it is replugged. Claiming without
         * force only succeeds when no driver has the interface, and releasing it reattaches Android's.
         */
        fun returnLeftover(context: Context) {
            Thread({
                runCatching {
                    val usb = context.getSystemService(Context.USB_SERVICE) as UsbManager
                    for (device in usb.deviceList.values) {
                        if (!usb.hasPermission(device)) continue
                        val mouse = (0 until device.interfaceCount).map(device::getInterface).firstOrNull(::isBootMouse) ?: continue
                        val connection = usb.openDevice(device) ?: continue
                        if (connection.claimInterface(mouse, false)) {
                            connection.releaseInterface(mouse)
                            Log.i(TAG, "returned USB mouse \"${device.productName}\" to Android")
                        }
                        connection.close()
                    }
                }.onFailure { Log.w(TAG, "returning a USB mouse to Android failed", it) }
            }, "usb-mouse-return").start()
        }
    }
}
