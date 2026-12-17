package com.droiddeck.launcher

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.SharedMemory
import android.util.Log
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.droiddeck.launcher.wayland.WaylandCompositor
import kotlin.math.roundToInt

// NPU runs alongside rendering. Reserve 60% of the interval outside inference.
// Waiting for PixelCopy's fence is not compute time. One request at a time
// already bounds the rate when the complete path takes longer than a frame.
internal fun npuInterval(rate: Int, modelMs: Float, gameMs: Float): Long =
    maxOf(1000L / rate, kotlin.math.ceil(modelMs * 2.5f).toLong(), gameMs.coerceAtMost(200f).toLong())

// The bridge caps base opacity at 0.32. Keep at least 20% of the live surface.
internal val hexenStrengths = (0..100 step 10).toList() + listOf(125, 150, 175, 200, 225, 250)

internal fun lightingInterval(ms: Float, duty: Int): Long =
    if (duty <= 0) 0 else maxOf(33L, kotlin.math.ceil(ms * 100 / duty).toLong())

internal fun hexenSize(width: Int, height: Int, compact: Boolean = false): Pair<Int, Int> {
    val limit = if (compact) 224.0 else 320.0
    val scale = minOf(1.0, limit / maxOf(width, height), (limit * 9 / 16) / minOf(width, height))
    return maxOf(1, (width * scale).roundToInt()) to maxOf(1, (height * scale).roundToInt())
}

class Hexen internal constructor(
    root: FrameLayout,
    private val game: SurfaceView,
    private val hold: (Boolean) -> Unit,
    val nss: Boolean = false,
) : DefaultLifecycleObserver {
    internal var alternative: Hexen? = null
    private val context = game.context
    private val prefs = context.getSharedPreferences(if (nss) "arm-nss" else "hexen", Context.MODE_PRIVATE)
    private val main = Handler(Looper.getMainLooper())
    private val thread = HandlerThread("HexEn capture")
    private val worker by lazy { thread.start(); Handler(thread.looper) }
    private val copyThread = HandlerThread("HexEn surface read")
    private val copier by lazy { copyThread.start(); Handler(copyThread.looper) }
    private val image = ImageView(context).apply {
        visibility = View.GONE
        scaleType = ImageView.ScaleType.FIT_XY
        root.addView(this, root.indexOfChild(game) + 1)
    }

    private val stats = android.widget.TextView(context).apply {
        visibility = View.GONE
        setTextColor(0xffa4ffe5.toInt())
        setBackgroundColor(0xc0101823.toInt())
        setPadding(18, 8, 18, 8)
        textSize = 12f
        root.addView(this, root.indexOfChild(image)+1, FrameLayout.LayoutParams(-2, -2,
            android.view.Gravity.BOTTOM or android.view.Gravity.CENTER_HORIZONTAL).apply { bottomMargin = 28 })
    }
    private val arch = com.droiddeck.launcher.session.UpscaleComponent.npuArch()
    val hasNpu = if (nss) arch == "v79" else HexenPack.supports(arch)
    var gpu by mutableStateOf(!hasNpu || prefs.getBoolean("gpu", !nss && !HexenPack.ready(context, false)))
        private set
    var showStats by mutableStateOf(prefs.getBoolean("stats", false))
        private set
    val hasDetail = !nss && hasNpu && HexenPack.ready(context, false, true)
    var detail by mutableStateOf(hasDetail && prefs.getBoolean("detail", false))
        private set

    fun chooseDetail(value: Boolean) {
        if (gpu || !hasDetail || detail == value) return
        detail = value
        prefs.edit().putBoolean("detail", value).apply()
        if (enabled) refresh()
    }
    var rate by mutableStateOf(prefs.getInt("rate", 30))
        private set
    var stabilize by mutableStateOf(prefs.getBoolean("stabilize", true))
        private set

    fun setStabilization(value: Boolean) {
        stabilize = value
        prefs.edit().putBoolean("stabilize", value).apply()
    }
    var duty by mutableStateOf(prefs.getInt("duty", 10))
        private set
    var enabled by mutableStateOf(prefs.getBoolean("enabled", false))
        private set
    var split by mutableStateOf(prefs.getBoolean("split", false))
        private set
    var strength by mutableStateOf(prefs.getInt("strength", if (nss) 100 else 50).coerceIn(0, hexenStrengths.last()))
        private set
    var status by mutableStateOf("")
        private set
    private var resumed = false
    @Volatile private var current: Stream? = null

    fun select(value: Boolean) {
        if (gpu == value) return
        if (enabled) toggle()
        gpu = value
        status = ""
        prefs.edit().putBoolean("gpu", value).apply()
    }

    fun setLimit(value: Int) {
        rate = value
        prefs.edit().putInt("rate", value).apply()
    }

    fun chooseDuty(value: Int) {
        duty = value
        prefs.edit().putInt("duty", value).apply()
        refreshLighting()
    }

    fun refreshLighting() { current?.request() }

    fun toggleStats() {
        showStats = !showStats
        prefs.edit().putBoolean("stats", showStats).apply()
        updateStats()
    }

    private fun updateStats() {
        stats.visibility = if (showStats && enabled && resumed) View.VISIBLE else View.GONE
        stats.text = if (nss) "NSS  ·  $status" else "HexEn  ·  $status"
    }

    fun toggle() {
        if (!enabled) alternative?.takeIf { it.enabled }?.toggle()
        enabled = !enabled
        prefs.edit().putBoolean("enabled", enabled).apply()
        refresh()
    }

    fun compare(value: Boolean) {
        split = value
        prefs.edit().putBoolean("split", value).apply()
        if (gpu) refreshLighting()
    }

    fun adjust(value: Int) {
        strength = value.coerceIn(0, hexenStrengths.last())
        prefs.edit().putInt("strength", strength).apply()
        if (gpu) refreshLighting()
    }

    private val sample = object : Runnable {
        private val times = FloatArray(1)
        override fun run() {
            val mode = if (!enabled) "off" else if (gpu) "gpu" else "npu"
            val count = WaylandCompositor.nativeHudFrameTimes(times)
            Log.i("NssPerf", "mode=$mode frames=$count at=${System.nanoTime()} split=$split strength=$strength")
            main.postDelayed(this, 1000)
        }
    }

    override fun onResume(owner: LifecycleOwner) {
        resumed = true
        if (nss && Log.isLoggable("NssPerf", Log.DEBUG)) main.post(sample)
        refresh()
    }

    override fun onPause(owner: LifecycleOwner) {
        main.removeCallbacks(sample)
        resumed = false
        refresh()
    }

    override fun onDestroy(owner: LifecycleOwner) {
        if (copyThread.isAlive) copyThread.quitSafely()
        if (thread.isAlive) thread.quitSafely()
    }

    private fun refresh() {
        current?.let {
            current = null
            image.visibility = View.GONE
            image.setImageDrawable(null)
            hold(false)
            it.stop()
        }
        status = ""
        if (enabled && resumed) {
            status = context.getString(if (nss) R.string.nss_start else R.string.hexen_start)
            val stream = Stream()
            current = stream
            hold(true)
            stream.start()
        }
        updateStats()
    }

    // One in-flight copy. Binder carries commands only, with pixels in a
    // reusable shared allocation. Retired streams cannot publish late frames.
    @android.annotation.TargetApi(27)
    private inner class Stream : ServiceConnection {
        private val useGpu = gpu
        private val useDetail = !gpu && detail
        // V73 spends nearly as long composing the layer as running the graph.
        // Keep the same Fast graph and reduce only the guide and overlay.
        private val compact = !useGpu && !useDetail &&
            com.droiddeck.launcher.session.UpscaleComponent.npuArch() == "v73"
        private var frameStart = 0L
        private var waiting = false
        private var requested = false
        private var graphTime = 0f
        private var pathSum = 0f
        private var modelTime = 0f
        private var captureEnd = 0L
        private var gameTime = 0f
        private val gameFrames = FloatArray(30)
        private var warm = false
        private var captureStart = 0L
        private var pendingCopy: Copy? = null

        // PixelCopy can wait on a render fence. Once the input is in shared
        // memory, the capture bitmap is free for one read during inference.
        // Complete on worker so a result cannot race shared memory or Binder.
        private inner class Copy(val target: Bitmap, deadline: Long) {
            val ready = java.util.concurrent.CompletableFuture<Int>()
            var start = 0L
            var nanos = 0L
            init {
                copier.postAtTime({
                    if (current !== this@Stream) return@postAtTime
                    start = android.os.SystemClock.uptimeMillis()
                    nanos = System.nanoTime()
                    try {
                        PixelCopy.request(game, target, { ready.complete(it) }, worker)
                    } catch (_: IllegalArgumentException) {
                        worker.post { ready.complete(PixelCopy.ERROR_SOURCE_INVALID) }
                    } catch (e: Exception) {
                        failed(e)
                    }
                }, deadline)
            }
        }
        private val scheduled = Runnable {
            waiting = false
            main.postDelayed(timeout, 5000)
            next()
        }

        fun request() {
            if (!waiting) {
                requested = true
                return
            }
            main.removeCallbacks(scheduled)
            scheduled.run()
        }
        private var bound = false
        private lateinit var remote: IBinder
        private var memory: SharedMemory? = null
        private var buffer: java.nio.ByteBuffer? = null
        private lateinit var capture: Bitmap
        private var output = emptyArray<Bitmap>()
        private var index = 0
        private var errors = 0
        private var started = System.nanoTime()
        private var frames = 0
        private var elapsed = 0f
        private val timeout = Runnable { fail(R.string.hexen_timeout) }

        fun start() {
            if (nss) {
                if (!NssPack.ready(context)) return fail(R.string.nss_missing)
            } else if (!HexenPack.ready(context, useGpu, useDetail)) return fail(R.string.hexen_missing)
            bound = runCatching {
                val service = if (nss) NssService::class.java else HexenService::class.java
                context.bindService(Intent(context, service), this, Context.BIND_AUTO_CREATE)
            }.getOrDefault(false)
            if (!bound) fail(R.string.hexen_error)
            else main.postDelayed(timeout, if (useGpu) 120000 else 15000)
        }

        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            if (current !== this) return
            remote = service
            next()
        }

        override fun onServiceDisconnected(name: ComponentName) = fail(R.string.hexen_error)
        override fun onBindingDied(name: ComponentName) = fail(R.string.hexen_error)
        override fun onNullBinding(name: ComponentName) = fail(R.string.hexen_error)

        private fun fail(message: Int) {
            if (current !== this) return
            toggle()
            status = context.getString(if (useGpu && message == R.string.hexen_error) R.string.hexen_gpu_error else message)
        }

        private fun releaseMemory() {
            buffer?.let { SharedMemory.unmap(it) }
            buffer = null
            memory?.close()
            memory = null
        }

        fun stop() {
            main.removeCallbacks(timeout)
            main.removeCallbacks(scheduled)
            if (bound) context.unbindService(this)
            if (thread.isAlive) worker.post { releaseMemory() }
        }

        private fun call(code: Int, write: Parcel.() -> Unit) {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.write()
                check(remote.transact(code, data, reply, 0))
                val ms = reply.readFloat()
                check(ms >= 0)
                if (code == HexenService.FRAME) {
                    elapsed += ms
                    graphTime = ms
                }
            } finally {
                reply.recycle()
                data.recycle()
            }
        }

        private fun next() {
            if (current !== this) return
            if (!game.isShown || game.width < 1 || game.height < 1 || !game.holder.surface.isValid) {
                image.visibility = View.GONE
                main.postDelayed({ next() }, 150)
                return
            }
            val (w, h) = if (nss) 1280 to 720 else hexenSize(game.width, game.height, compact)
            frameStart = android.os.SystemClock.uptimeMillis()
            val gain = strength / 100f
            val compare = split
            val smooth = stabilize && (nss || !useGpu)
            val prefetch = (!useGpu || nss) && !useDetail && warm && rate == 30
            val interval = npuInterval(rate, modelTime, gameTime)
            worker.post {
                if (current !== this) return@post
                try {
                    if (memory == null || capture.width != w || capture.height != h) {
                        releaseMemory()
                        capture = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                        output = Array(2) { Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888) }
                        val region = SharedMemory.create("HexEn", w * h * 4)
                        memory = region
                        buffer = region.mapReadWrite()
                        call(HexenService.OPEN) {
                            region.writeToParcel(this, 0)
                            writeInt(if (useGpu) 1 else 0)
                            writeInt(if (useDetail) 1 else 0)
                        }
                    }
                    if (current !== this) return@post
                    val copy = pendingCopy?.takeIf { it.target === capture } ?: Copy(capture, android.os.SystemClock.uptimeMillis())
                    pendingCopy = null
                    copy.ready.thenAccept { result ->
                        if (current !== this) return@thenAccept
                        if (result != PixelCopy.SUCCESS) {
                            retry()
                            return@thenAccept
                        }
                        try {
                            frameStart = copy.start
                            captureStart = copy.nanos
                            captureEnd = System.nanoTime()
                            val bytes = checkNotNull(buffer)
                            bytes.rewind()
                            capture.copyPixelsToBuffer(bytes)
                            if (prefetch) {
                                // After a slow read, avoid queuing a stale frame for the entire inference.
                                val earliest = android.os.SystemClock.uptimeMillis() + modelTime.toLong()
                                pendingCopy = Copy(capture, maxOf(frameStart + interval, earliest))
                            }
                            call(HexenService.FRAME) {
                                writeInt(w)
                                writeInt(h)
                                writeFloat(gain)
                                writeInt(if (compare) 1 else 0)
                                writeInt(if (smooth) 1 else 0)
                            }
                            bytes.rewind()
                            val frame = output[index]
                            index = 1 - index
                            frame.copyPixelsFromBuffer(bytes)
                            main.post { show(frame) }
                        } catch (e: Exception) {
                            failed(e)
                        }
                    }
                } catch (_: IllegalArgumentException) {
                    retry()
                } catch (e: Exception) {
                    failed(e)
                }
            }
        }

        private fun failed(error: Exception) {
            Log.e("HexEn", "Lighting request failed", error)
            main.post { fail(R.string.hexen_error) }
        }

        private fun retry() = main.post {
            if (current === this) {
                image.visibility = View.GONE
                if (++errors >= 30) fail(R.string.hexen_capture)
                else main.postDelayed({ next() }, 100)
            }
        }

        private fun show(frame: Bitmap) {
            if (current !== this) return
            errors = 0
            main.removeCallbacks(timeout)
            if (image.layoutParams.width != game.width || image.layoutParams.height != game.height)
                image.layoutParams = FrameLayout.LayoutParams(game.width, game.height)
            image.x = game.x
            image.y = game.y
            image.setImageBitmap(frame)
            image.visibility = View.VISIBLE
            frames++
            val now = System.nanoTime()
            val cost = (now - captureStart) / 1e6f
            val cold = !warm
            if (cold) {
                warm = true
                started = captureStart
            }
            pathSum += cost
            modelTime = if (cold) graphTime else modelTime + .15f * (graphTime - modelTime)
            if ((useGpu && !nss) || now - started >= 1_000_000_000L) {
                val samples = WaylandCompositor.nativeHudFrameTimes(gameFrames).coerceIn(0, gameFrames.size.toLong()).toInt()
                gameTime = if (samples == 0) 0f else gameFrames.sum() / samples
                val fps = frames * 1e9 / (now - started)
                status = if (useGpu && !nss && duty == 0) context.getString(R.string.hexen_manual_stats, graphTime.roundToInt())
                else context.getString(R.string.hexen_stats, if (useGpu) "GPU" else "NPU", fps,
                    (elapsed / frames).roundToInt(), (pathSum / frames).roundToInt())
                updateStats()
                started = now
                frames = 0
                elapsed = 0f
                pathSum = 0f
            }
            // Leave room for game rendering between long GPU submissions.
            // Idle time is intentional and must not trigger the watchdog.
            if (nss && Log.isLoggable("NssPerf", Log.DEBUG)) {
                Log.i("NssPerf", "graph=$graphTime copy=${(captureEnd - captureStart) / 1e6f} path=$cost game=$gameTime at=$now")
            } else if (showStats && Log.isLoggable("HexEnPerf", Log.DEBUG)) {
                Log.i("HexEnPerf", "graph=$graphTime copy=${(captureEnd - captureStart) / 1e6f} path=$cost game=$gameTime at=$now")
            }
            val interval = if (useGpu && !nss) lightingInterval(cost, duty) else npuInterval(rate, modelTime, gameTime)
            waiting = true
            if (requested) {
                requested = false
                main.post(scheduled)
            } else if (pendingCopy != null) {
                main.post(scheduled)
            } else if (interval > 0) {
                val start = if (cold) android.os.SystemClock.uptimeMillis() - cost.toLong() else frameStart
                main.postAtTime(scheduled, start + interval)
            }
        }
    }
}
