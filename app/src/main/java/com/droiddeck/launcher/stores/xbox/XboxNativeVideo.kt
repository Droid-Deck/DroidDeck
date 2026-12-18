package com.droiddeck.launcher.stores.xbox

import android.content.Context
import android.graphics.PixelFormat
import android.hardware.HardwareBuffer
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import com.droiddeck.launcher.gpu.FrameGen
import com.droiddeck.launcher.gpu.Lossless
import com.droiddeck.launcher.wayland.CompositorHost
import com.droiddeck.launcher.wayland.WaylandCompositor
import org.webrtc.EglBase
import org.webrtc.EglRenderer
import org.webrtc.GlRectDrawer
import org.webrtc.VideoFrame
import org.webrtc.VideoSink
import java.io.File
import java.util.ArrayDeque

internal class XboxNativeVideo internal constructor(
    private val context: Context,
    private val log: (String) -> Unit,
    private val releaseEglSurface: (Runnable) -> Unit,
    private val createEglSurface: (Surface) -> Unit,
    private val renderFrame: (VideoFrame) -> Unit,
    private val releaseEgl: () -> Unit,
    private val openReader: (Int, Int) -> ImageReader = { w, h ->
        ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 4,
            HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or HardwareBuffer.USAGE_GPU_COLOR_OUTPUT)
    },
) : VideoSink {
    constructor(context: Context, eglBase: EglBase, log: (String) -> Unit) : this(
        context,
        EglRenderer("xcloud-native").apply { init(eglBase.eglBaseContext, EglBase.CONFIG_RGBA, GlRectDrawer()) },
        log,
    )

    private constructor(context: Context, egl: EglRenderer, log: (String) -> Unit) : this(
        context = context,
        log = log,
        releaseEglSurface = { done -> egl.releaseEglSurface(done) },
        createEglSurface = { surface -> egl.createEglSurface(surface) },
        renderFrame = { frame -> egl.onFrame(frame) },
        releaseEgl = { egl.release() },
    )
    companion object {
        const val FG_OFF = "off"
        const val FG_DDFG = "ddfg"
        const val FG_LSFG = "lsfg"
        const val FG_LSFG3 = "lsfg3"
        const val FG_LSFG4 = "lsfg4"
        const val FG_ZEROFG = "zerofg"
        const val FG_ZEROFG3 = "zerofg3"
        const val FG_ZEROFG4 = "zerofg4"
        val ALL_MODES = listOf(FG_OFF, FG_DDFG, FG_ZEROFG, FG_ZEROFG3, FG_ZEROFG4, FG_LSFG, FG_LSFG3, FG_LSFG4)
        fun isLsfg(mode: String) = mode == FG_LSFG || mode == FG_LSFG3 || mode == FG_LSFG4
        fun isZeroFg(mode: String) = mode == FG_ZEROFG || mode == FG_ZEROFG3 || mode == FG_ZEROFG4
        // Below the stream's 60 fps the real frames alone fill the target, so ZeroFG generates nothing there.
        fun generates(mode: String, fpsTarget: Int) = mode != FG_OFF && !(isZeroFg(mode) && fpsTarget in 1 until 60)
        fun multiplier(mode: String) = when (mode) { FG_LSFG3, FG_ZEROFG3 -> 3; FG_LSFG4, FG_ZEROFG4 -> 4; FG_OFF -> 0; else -> 2 }
        // ZeroFG ships in the app, so it is offered with DDFG; LSFG only once Lossless Scaling is installed.
        fun modes(lsfg: Boolean) = if (lsfg) ALL_MODES else ALL_MODES.filterNot(::isLsfg)
        fun modeName(mode: String) = when (mode) {
            FG_DDFG -> "DDFG 2×"; FG_ZEROFG -> "ZeroFG 2×"; FG_ZEROFG3 -> "ZeroFG 3×"; FG_ZEROFG4 -> "ZeroFG 4×"
            FG_LSFG -> "LSFG 2×"; FG_LSFG3 -> "LSFG 3×"; FG_LSFG4 -> "LSFG 4×"; else -> "Off"
        }
        fun lsfgReady(context: Context) = Lossless.state(context).ready
        private const val SCALE_FIT = 1
        private const val ALIGN_CENTER = 0
    }

    private class RetiredReader(val reader: ImageReader, val images: List<Image>) {
        fun close() {
            images.forEach { runCatching { it.close() } }
            runCatching { reader.close() }
        }
    }

    private val lock = Any()
    private val readerThread = HandlerThread("xcloud-frames").apply { start() }
    private val readerHandler = Handler(readerThread.looper)
    private var reader: ImageReader? = null
    private var readerW = 0
    private var readerH = 0
    private val held = ArrayDeque<Image>()
    private val retiring = LinkedHashSet<RetiredReader>()
    private var released = false
    private var surface: Surface? = null
    private var attached = false
    @Volatile private var frameGen = FG_OFF
    @Volatile private var refreshHz = 60f
    @Volatile private var fpsTarget = 0
    private var nextDueNs = 0L
    @Volatile var frames = 0L
        private set
    @Volatile var onFirstFrame: (() -> Unit)? = null

    fun setSurface(target: Surface?, width: Int, height: Int, displayRefreshHz: Float) = synchronized(lock) {
        refreshHz = displayRefreshHz
        if (target == null) {
            if (attached) letGo()
            attached = false; surface = null
            return@synchronized
        }
        surface = target
        val runtime = File(context.cacheDir, "xcloud-wayland").apply { mkdirs() }
        val started = CompositorHost.startOrAttach(context, target, runtime.path, null, null, context.applicationInfo.nativeLibraryDir,
            width, height, displayRefreshHz, 0)
        if (started) {
            WaylandCompositor.nativeSetScaleMode(SCALE_FIT, ALIGN_CENTER)
            log("compositor started on ${width}x$height at ${displayRefreshHz.toInt()} Hz")
        } else {
            WaylandCompositor.nativeResizeOutput(width, height)
        }
        WaylandCompositor.nativeStreamMode(true)
        attached = true
        applyFrameGen()
    }

    private fun letGo() {
        WaylandCompositor.nativeSetFrameGenArmed(false, 0, 0)
        CompositorHost.detach(surface)
        WaylandCompositor.nativeVsync(System.nanoTime())
        if (!WaylandCompositor.nativeWaitSurface(1000)) log("compositor did not let go of the screen within 1 s")
    }

    fun setFpsTarget(fps: Int) {
        fpsTarget = fps
        synchronized(lock) { if (attached) applyFrameGen() }
    }

    fun setFrameGeneration(mode: String) {
        frameGen = mode
        synchronized(lock) { if (attached) applyFrameGen() }
    }

    override fun onFrame(frame: VideoFrame) {
        val w = frame.rotatedWidth; val h = frame.rotatedHeight
        synchronized(lock) {
            if (released) return
            if (w != readerW || h != readerH) startReader(w, h)
        }
        renderFrame(frame)
    }

    private fun startReader(w: Int, h: Int) {
        val old = reader
        val oldHeld = if (held.isEmpty()) emptyList() else ArrayList(held).also { held.clear() }
        readerW = w; readerH = h
        val next = openReader(w, h)
        next.setOnImageAvailableListener({ r -> onImage(r) }, readerHandler)
        reader = next
        if (old != null) {
            old.setOnImageAvailableListener(null, null)
            val retired = RetiredReader(old, oldHeld)
            retiring.add(retired)
            // EglRenderer releases the old surface asynchronously on its render thread; closing the
            // ImageReader before that callback runs frees the native window underneath EGL.
            releaseEglSurface(Runnable { closeRetired(retired) })
        } else {
            oldHeld.forEach { runCatching { it.close() } }
        }
        createEglSurface(next.surface)
        log("native video ${w}x$h")
    }

    private fun closeRetired(retired: RetiredReader) {
        val shouldClose = synchronized(lock) { retiring.remove(retired) }
        if (shouldClose) retired.close()
    }

    private fun onImage(r: ImageReader) {
        val image = runCatching { r.acquireLatestImage() }.getOrNull() ?: return
        synchronized(lock) {
            if (r !== reader) { runCatching { image.close() }; return }
            val buffer = image.hardwareBuffer
            val now = System.nanoTime()
            val target = fpsTarget
            // A target below the stream's 60 fps drops real frames too: ZeroFG only stops
            // generating at the cap, it never holds back a real frame.
            val skip = (frameGen == FG_OFF || isZeroFg(frameGen)) && target in 1 until 60 && run {
                val interval = 1_000_000_000L / target
                if (nextDueNs == 0L || now - nextDueNs > interval) nextDueNs = now
                if (now + 4_000_000L < nextDueNs) true else { nextDueNs += interval; false }
            }
            if (attached && buffer != null && !skip) {
                WaylandCompositor.nativeStreamFrame(buffer); frames++
                onFirstFrame?.let { onFirstFrame = null; it() }
            }
            buffer?.close()
            held.addLast(image)
            while (held.size > 2) held.removeFirst().close()
        }
    }

    private fun applyFrameGen() {
        val cap = if (fpsTarget > 0) fpsTarget.toFloat() else refreshHz
        val mode = when {
            frameGen == FG_DDFG -> FrameGen.Mode(FrameGen.ENGINE_DDFG, 2)
            isLsfg(frameGen) -> FrameGen.Mode(FrameGen.ENGINE_LSFG, multiplier(frameGen))
            !generates(frameGen, fpsTarget) -> FrameGen.Mode.OFF
            isZeroFg(frameGen) -> FrameGen.Mode(FrameGen.ENGINE_ZEROFG, multiplier(frameGen))
            else -> FrameGen.Mode.OFF
        }
        val problem = FrameGen.apply(context, mode, cap)
        log("native frame generation: $frameGen, target ${if (fpsTarget > 0) fpsTarget else "screen"} fps" + (problem?.let { " ($it)" } ?: ""))
    }

    // No engine running (off, or it failed to start): no rates, so the overlay never shows a stopped engine's last numbers.
    fun stats(): FloatArray? = synchronized(lock) {
        if (attached && WaylandCompositor.nativeFrameGenActive()) WaylandCompositor.nativeFrameGenStats() else null
    }

    fun frameGenProblem(): Int = synchronized(lock) { if (attached) WaylandCompositor.nativeFrameGenProblem() else -1 }

    fun release() {
        synchronized(lock) { released = true }
        releaseEgl()
        val leftover: List<RetiredReader>
        val activeImages: List<Image>
        val activeReader: ImageReader?
        synchronized(lock) {
            if (attached) { WaylandCompositor.nativeStreamMode(false); letGo() }
            attached = false; surface = null
            leftover = ArrayList(retiring).also { retiring.clear() }
            activeImages = ArrayList(held).also { held.clear() }
            activeReader = reader.also { reader = null }
        }
        leftover.forEach { it.close() }
        activeImages.forEach { runCatching { it.close() } }
        activeReader?.let { runCatching { it.close() } }
        readerThread.quitSafely()
    }
}
