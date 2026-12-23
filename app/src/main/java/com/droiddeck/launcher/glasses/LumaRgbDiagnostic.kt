package com.droiddeck.launcher.glasses

import android.Manifest
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.usb.UsbManager
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.util.AtomicFile
import com.droiddeck.launcher.agent.AgentAccess
import org.json.JSONObject
import java.io.File
import java.util.function.BooleanSupplier

internal object LumaRgbDiagnostic {
    private const val CHECK_GRANT = IBinder.FIRST_CALL_TRANSACTION
    private const val WATCH_GRANT = CHECK_GRANT + 1
    private const val PUBLISH_SNAPSHOT = CHECK_GRANT + 2

    private fun captureFolder(context: Context, id: Long) = File(context.filesDir, "spatial/rgb-captures/$id")

    // The worker has its own process and cannot observe the app's in-memory grant or preference cache.
    internal fun grantBinder(app: Context, grant: AgentAccess.CommandGrant, folder: File): IBinder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code !in CHECK_GRANT..PUBLISH_SNAPSHOT) return super.onTransact(code, data, reply, flags)
            if (reply == null || Binder.getCallingUid() != android.os.Process.myUid()) return false
            if (code == WATCH_GRANT) return try {
                grant.writeRevocationSignal(app, reply)
            } catch (_: java.io.IOException) {
                false
            }
            val accepted = if (code == PUBLISH_SNAPSHOT) {
                grant.publishIfValid(app, File(folder, "rgb.jpg.pending"), File(folder, "rgb.jpg"))
            } else grant.isValid(app)
            reply.writeInt(if (accepted) 1 else 0)
            return true
        }
    }

    private fun <T> queryGrant(binder: IBinder?, code: Int, read: (Parcel) -> T): T? {
        if (binder == null) return null
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            if (binder.transact(code, data, reply, 0)) read(reply) else null
        } catch (_: android.os.RemoteException) {
            null
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    internal fun grantValid(binder: IBinder?) = queryGrant(binder, CHECK_GRANT) { it.readInt() } == 1

    internal fun watchGrant(binder: IBinder?): ParcelFileDescriptor? =
        queryGrant(binder, WATCH_GRANT) { it.readFileDescriptor() }

    private fun requireGrant(allowed: BooleanSupplier) = check(allowed.asBoolean) { "RGB capture authorization expired" }

    internal fun saveSnapshot(folder: File, jpeg: ByteArray, grant: IBinder?) {
        val pending = File(folder, "rgb.jpg.pending")
        try {
            pending.writeBytes(jpeg)
            // The app serializes the rename with revocation. The worker never sends a path over Binder.
            check(queryGrant(grant, PUBLISH_SNAPSHOT) { it.readInt() } == 1) {
                if (grantValid(grant)) "Could not save RGB capture" else "RGB capture authorization expired"
            }
        } finally {
            pending.delete()
        }
    }

    private fun file(context: Context) = AtomicFile(File(context.filesDir, "spatial/rgb-diagnostic.json"))
    private fun save(context: Context, value: JSONObject) {
        val target = file(context)
        target.baseFile.parentFile?.mkdirs()
        val output = target.startWrite()
        try {
            output.write(value.toString().toByteArray(Charsets.UTF_8))
            target.finishWrite(output)
        } catch (e: Exception) { target.failWrite(output); throw e }
    }

    private fun expired(value: JSONObject, nowMs: Long) = nowMs-value.optLong("startedMs") !in
        0..value.optLong("timeoutMs",15_000).coerceIn(15_000,45_000)

    private fun workerAlive(context: Context, pid: Int): Boolean = pid > 0 && pid != android.os.Process.myPid() &&
        runCatching {
            File("/proc/$pid/cmdline").readText().substringBefore('\u0000') == "${context.packageName}:rgb_diagnostic"
        }.getOrDefault(false)

    internal fun resolveStatus(value: JSONObject, nowMs: Long, workerAlive: Boolean): JSONObject {
        val pending = value.optString("state") == "capturing"
        if (workerAlive && !expired(value,nowMs)) {
            if (!pending) value.put("resultState",value.optString("state")).put("phase","finishing")
            return value.put("state","capturing").put("busy",true)
        }
        if (pending && (expired(value,nowMs) || value.optInt("workerPid") > 0 && !workerAlive))
            value.put("state","failed").put("message","RGB capture worker stopped or timed out")
        return value.put("busy",workerAlive || value.optString("state") == "capturing")
    }

    fun status(context: Context): JSONObject = runCatching {
        val value = JSONObject(file(context).readFully().toString(Charsets.UTF_8))
        val now = android.os.SystemClock.elapsedRealtime()
        val pid = value.optInt("workerPid")
        if (expired(value,now) && workerAlive(context,pid)) android.os.Process.killProcess(pid)
        resolveStatus(value,now,workerAlive(context,pid))
    }.getOrElse { JSONObject().put("state", "idle") }

    @Synchronized fun capture(context: Context, grant: AgentAccess.CommandGrant, transport: String = "sdk", width: Int = 640, height: Int = 480,
                              fps: Int = 30, durationMs: Int = 5000): JSONObject {
        require(transport in listOf("sdk","uvc") && width in 160..1920 && height in 120..1080 &&
            fps in 5..30 && durationMs in 1000..30000) { "Invalid RGB capture options" }
        val app = context.applicationContext
        check(grant.isValid(app)) { "RGB capture authorization expired" }
        val old = status(app)
        if (old.optBoolean("busy")) return old
        val usb = app.getSystemService(Context.USB_SERVICE) as UsbManager
        val device = usb.deviceList.values.singleOrNull { it.vendorId == 0x0c45 && it.productId == 0x636b }
        fun state(value: String, message: String): JSONObject {
            val result = JSONObject().put("state", value).put("message", message)
            save(app, result)
            return result
        }
        if (!Glasses.state.value.spatialConnected || device == null)
            return state("unavailable", "Connect the Luma Ultra glasses and RGB camera")
        if (app.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            return state("permission_required", "Grant Android camera permission to capture the RGB camera")
        if (!usb.hasPermission(device)) {
            val intent = Intent("${app.packageName}.RGB_DIAGNOSTIC_PERMISSION").setPackage(app.packageName)
            val pending = PendingIntent.getBroadcast(app, 3, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            usb.requestPermission(device, pending)
            return state("permission_required", "Approve the USB camera permission, then request the capture again")
        }
        val result = JSONObject().put("state", "capturing").put("startedMs", android.os.SystemClock.elapsedRealtime())
            .put("timeoutMs",durationMs+15000).put("transport",transport)
        save(app, result)
        val captureId = System.nanoTime()
        try { app.startService(Intent(app, LumaRgbCaptureService::class.java).putExtra("device", device.deviceName)
            .putExtra("captureId", captureId)
            .putExtras(Bundle().apply { putBinder("grant", grantBinder(app, grant, captureFolder(app, captureId))) })
            .putExtra("transport",transport).putExtra("width",width).putExtra("height",height)
            .putExtra("fps",fps).putExtra("durationMs",durationMs)) }
        catch (e: Exception) { return state("failed", e.message ?: e.toString()) }
        return result
    }

    internal fun perform(context: Context, deviceName: String, transport: String, width: Int, height: Int,
                         fps: Int, durationMs: Int, grant: IBinder?, captureId: Long) {
        val allowed = BooleanSupplier { grantValid(grant) }
        val folder = captureFolder(context, captureId).apply { mkdirs() }
        val startedMs=android.os.SystemClock.elapsedRealtime()
        val workerPid=android.os.Process.myPid()
        save(context,JSONObject().put("state","capturing").put("path",folder.path)
            .put("startedMs",startedMs).put("timeoutMs",durationMs+15000)
            .put("transport",transport).put("workerPid",workerPid))
        val result = try {
            requireGrant(allowed)
            val direct=transport=="uvc"
            val usb = context.getSystemService(Context.USB_SERVICE) as UsbManager
            val device = checkNotNull(usb.deviceList[deviceName]) { "RGB camera disconnected" }
            check(device.vendorId == 0x0c45 && device.productId == 0x636b && usb.hasPermission(device))
            check(context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                "Grant Android camera permission to capture the RGB camera"
            }
            requireGrant(allowed)
            val available = if (direct) UvcRgbDiagnostic.available
                else VitureSdk.available || VitureSdkImport.loadForDiagnostic(context, allowed)
            requireGrant(allowed)
            check(available) { "Requested RGB transport is unavailable" }
            val connection = checkNotNull(usb.openDevice(device)) { "Could not open RGB camera" }
            val metadata=LongArray(if(direct) 14 else 7)
            val jpeg=try {
                File(folder,"usb-descriptors.bin").writeBytes(connection.rawDescriptors)
                android.os.ParcelFileDescriptor.open(File(folder,"usb.log"),
                    android.os.ParcelFileDescriptor.MODE_CREATE or android.os.ParcelFileDescriptor.MODE_TRUNCATE or
                        android.os.ParcelFileDescriptor.MODE_WRITE_ONLY).use { log ->
                    checkNotNull(watchGrant(grant)) { "RGB capture authorization expired" }.use { signal ->
                        if (direct) UvcRgbDiagnostic.nativeSnapshot(connection.fileDescriptor, width, height, fps,
                            durationMs, metadata, log.fd, signal.fd)
                        else VitureSdk.nativeRgbSnapshot(device.vendorId, device.productId,
                            connection.fileDescriptor, metadata, log.fd, signal.fd)
                    }
                }
            } finally { connection.close() }
            requireGrant(allowed)
            check(jpeg != null) { "RGB camera returned no frame ($transport status ${metadata[4]}, callbacks ${metadata[5]})" }
            saveSnapshot(folder, jpeg, grant)
            val info=JSONObject().put("state","completed").put("path",folder.path)
                .put("width",metadata[0]).put("height",metadata[1]).put("timestampNs",metadata[2])
                .put("sequence",metadata[3]).put("callbacks",metadata[5]).put("source","Luma Ultra UVC RGB")
                .put("receiptNs",metadata[6]).put("timingBasis","Host callback receipt; not exposure time")
                .put("snapshotAcquired",true)
            if(direct) {
                val health=UvcStreamHealth.assess(metadata,fps,durationMs)
                info.put("firstReceiptNs",metadata[7]).put("maxFrameGapMs",health.maximumGapMs)
                    .put("completeFrames",metadata[9]).put("invalidFrames",metadata[10]).put("bytes",metadata[11])
                    .put("observationEndNs",metadata[12]).put("tailFrameAgeMs",metadata[13]/1e6)
                    .put("observationMs",health.observationMs).put("observedFps",health.observedFps)
                    .put("streamHealthy",health.healthy)
            }
            info
        } catch (e: Exception) { JSONObject().put("state","failed").put("snapshotAcquired",false)
            .put("message",e.message ?: e.toString()) }
        result.put("path",folder.path).put("transport",transport).put("requestedWidth",width).put("requestedHeight",height)
            .put("requestedFps",fps).put("durationMs",durationMs).put("workerPid",workerPid)
            .put("startedMs",startedMs).put("timeoutMs",durationMs+15000)
        if (transport == "uvc" && !result.has("streamHealthy")) result.put("streamHealthy",false)
        File(folder,"frame.json").writeText(result.toString())
        save(context,result)
    }
}

class LumaRgbCaptureService : Service() {
    private var running = false
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!running) {
            running = true
            val grant = intent?.extras?.getBinder("grant")
            Thread({
                try { LumaRgbDiagnostic.perform(this,intent?.getStringExtra("device") ?: "",
                    intent?.getStringExtra("transport") ?: "sdk",intent?.getIntExtra("width",640) ?: 640,
                    intent?.getIntExtra("height",480) ?: 480,intent?.getIntExtra("fps",30) ?: 30,
                    intent?.getIntExtra("durationMs",5000) ?: 5000, grant,
                    intent?.getLongExtra("captureId", 0L) ?: 0L) }
                finally {
                    stopSelf()
                    android.os.Process.killProcess(android.os.Process.myPid())
                }
            }, "luma-rgb-diagnostic").start()
        }
        return START_NOT_STICKY
    }
}
