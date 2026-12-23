package com.droiddeck.launcher.glasses

import android.Manifest
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import com.droiddeck.launcher.agent.AgentAccess
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicLong
import java.util.function.BooleanSupplier

internal class VitureCamera(context: Context, private val vendorId: Int, private val productId: Int,
    private val glassesName: String, private val onUsbPrompt: (Boolean) -> Unit = {}) {
    class Source(val path: String, val label: String)
    enum class Status { PAUSED, SELECT, CAMERA_PERMISSION, USB_PERMISSION, USB_DENIED, STARTING, LIVE, DISCONNECTED, FAILED }

    private val app = context.applicationContext
    private val usb = app.getSystemService(Context.USB_SERVICE) as UsbManager
    private val permissionAction = "${app.packageName}.VITURE_CAMERA_PERMISSION"
    private val worker = VitureCameraWorker()
    private val generation = AtomicLong()
    private val _status = MutableStateFlow(Status.PAUSED)
    val status = _status.asStateFlow()
    private val _frame = MutableStateFlow<Bitmap?>(null)
    val frame = _frame.asStateFlow()
    @Volatile private var closed = false
    @Volatile private var resumed = false
    @Volatile private var activeDevice: String? = null
    private var permissionDevice: String? = null
        set(value) {
            if ((field == null) != (value == null)) onUsbPrompt(value != null)
            field = value
        }
    private var selected: String? = null
    private var selectionGrant: AgentAccess.CommandGrant? = null
    private val _source = MutableStateFlow<Source?>(null)
    val source = _source.asStateFlow()

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (closed) return
            if (intent.action == UsbManager.ACTION_USB_DEVICE_DETACHED) {
                @Suppress("DEPRECATION")
                val detached = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)?.deviceName
                val expected = selected ?: _source.value?.path
                if (detached == glassesName || (expected != null &&
                    (detached == expected || usb.deviceList[expected] == null))) {
                    val restart = resumed
                    stop()
                    selected = null
                    permissionDevice = null
                    _source.value = null
                    if (restart) {
                        resumed = true
                        _status.value = Status.DISCONNECTED
                    }
                    return
                }
            }
            if (!resumed) {
                if (intent.action == permissionAction) permissionDevice = null
                return
            }
            when (intent.action) {
                permissionAction -> {
                    val requested = permissionDevice ?: return
                    permissionDevice = null
                    val device = usb.deviceList[requested]
                    if (device != null && usb.hasPermission(device)) start()
                    else _status.value = if (device == null) Status.DISCONNECTED else Status.USB_DENIED
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> if (activeDevice == null) start()
            }
        }
    }

    init {
        val filter = IntentFilter(permissionAction).apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else app.registerReceiver(receiver, filter)
    }

    @Synchronized fun select(source: Source) {
        val grant = AgentAccess.requireCommandsForUiAction()
        if (!resumed || closed || source !== _source.value) return
        selected = source.path
        selectionGrant = grant
        _source.value = null
        resumeSelection()
    }

    private fun candidate(): UsbDevice? {
        val devices = usb.deviceList
        if (devices[glassesName]?.vendorId != VitureProtocol.VENDOR_ID) return null
        return devices.values.singleOrNull { it.vendorId == vendorId && it.productId == productId }
    }

    @Synchronized fun start() {
        AgentAccess.requireCommandsForUiAction()?.let { selectionGrant = it }
        resumeSelection()
    }

    @Synchronized fun retry() {
        selectionGrant = AgentAccess.requireCommandsForUiAction()
        resumeSelection()
    }

    private fun resumeSelection() {
        if (closed) return
        resumed = true
        if (activeDevice != null) return
        if (app.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            _status.value = Status.CAMERA_PERMISSION
            return
        }
        val device = candidate()
        val grant = selectionGrant
        if (device == null || selected != device.deviceName || grant?.isValid(app) == false) {
            selected = null
            selectionGrant = null
            permissionDevice = null
            _source.value = device?.let { Source(it.deviceName, listOfNotNull(it.productName, it.deviceName).joinToString(" - ")) }
            _status.value = if (device == null) Status.DISCONNECTED else Status.SELECT
            return
        }
        if (!usb.hasPermission(device)) {
            _status.value = Status.USB_PERMISSION
            if (permissionDevice != device.deviceName) {
                permissionDevice = device.deviceName
                runCatching {
                    val pending = PendingIntent.getBroadcast(app, 4, Intent(permissionAction).setPackage(app.packageName),
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                    usb.requestPermission(device, pending)
                }.onFailure {
                    permissionDevice = null
                    _status.value = Status.USB_DENIED
                    Log.w("VitureCamera", "Camera USB permission request failed", it)
                }
            }
            return
        }
        permissionDevice = null
        activeDevice = device.deviceName
        val current = generation.incrementAndGet()
        _status.value = Status.STARTING
        worker.execute { capture(device, current, grant) }
    }

    @Synchronized fun stop() {
        resumed = false
        generation.incrementAndGet()
        activeDevice = null
        _frame.value = null
        _status.value = Status.PAUSED
    }

    @Synchronized fun close() {
        if (closed) return
        closed = true
        permissionDevice = null
        stop()
        app.unregisterReceiver(receiver)
        worker.close()
    }

    private fun current(value: Long) = !closed && resumed && generation.get() == value

    private fun capture(device: UsbDevice, generationId: Long, grant: AgentAccess.CommandGrant?) {
        if (!current(generationId)) return
        val allowed = BooleanSupplier { current(generationId) && grant?.isValid(app) != false }
        var token = 0L
        var signal: ParcelFileDescriptor? = null
        var connection: android.hardware.usb.UsbDeviceConnection? = null
        var failure: Exception? = null
        try {
            if (!allowed.asBoolean) return
            check(VitureSdk.available) { "VITURE SDK unavailable" }
            check(candidate()?.deviceName == device.deviceName)
            if (!allowed.asBoolean) return
            connection = checkNotNull(usb.openDevice(device)) { "Camera USB connection unavailable" }
            if (!allowed.asBoolean) return
            signal = grant?.openRevocationSignal(app)
            token = nativeOpen(vendorId, productId, connection.fileDescriptor, allowed, signal?.fd ?: -1)
            check(token > 0) { "Camera stream could not start: $token" }
            var lastFrame = SystemClock.elapsedRealtime()
            var received = false
            val options = BitmapFactory.Options().apply { inSampleSize = 2; inPreferredConfig = Bitmap.Config.RGB_565 }
            while (allowed.asBoolean) {
                val bytes = nativeFrame(token)
                if (bytes != null) {
                    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                    if (bitmap != null) {
                        synchronized(this) {
                            if (allowed.asBoolean) {
                                _frame.value = bitmap
                                _status.value = Status.LIVE
                            } else bitmap.recycle()
                        }
                        lastFrame = SystemClock.elapsedRealtime()
                        received = true
                    }
                }
                check(SystemClock.elapsedRealtime() - lastFrame < if (received) 3_000 else 8_000) { "Camera stopped delivering frames" }
                Thread.sleep(66)
            }
        } catch (error: Exception) {
            failure = error
        } finally {
            if (token > 0) nativeClose(token)
            runCatching { signal?.close() }.onFailure { Log.w("VitureCamera", "Could not close preview grant", it) }
            connection?.close()
            synchronized(this) {
                if (current(generationId)) {
                    activeDevice = null
                    if (grant?.isValid(app) == false) {
                        _frame.value = null
                        _status.value = Status.FAILED
                    } else failure?.let {
                        _frame.value = null
                        _status.value = Status.FAILED
                        Log.w("VitureCamera", "Live camera preview stopped", it)
                    }
                }
            }
        }
    }

    private external fun nativeOpen(vid: Int, pid: Int, fd: Int, allowed: BooleanSupplier, grantFd: Int): Long
    private external fun nativeFrame(token: Long): ByteArray?
    private external fun nativeClose(token: Long)
}
