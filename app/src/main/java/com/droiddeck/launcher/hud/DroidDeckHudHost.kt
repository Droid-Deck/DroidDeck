package com.droiddeck.launcher.hud

import android.content.Context
import android.graphics.Rect
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.animation.ValueAnimator
import android.view.Choreographer
import android.view.View
import android.view.animation.PathInterpolator
import android.view.ViewGroup
import android.widget.FrameLayout
import com.droiddeck.launcher.gpu.GpuInfo
import com.droiddeck.launcher.runtime.LinuxRuntime
import com.droiddeck.launcher.session.MacGames
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.session.SessionState
import com.droiddeck.launcher.ui.Motion
import com.droiddeck.launcher.wayland.WaylandCompositor
import java.io.File
import kotlin.math.ceil
import kotlin.math.roundToInt

class DroidDeckHudHost(context: Context) {
    private val context = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())
    private val feed = GameFrameFeed.forRoot(LinuxRuntime.rootDir(this.context))
    private val readings = MangoReadings(File(this.context.filesDir, "session"), LinuxRuntime.rootDir(this.context))
    private var view: DroidDeckHudView? = null
    private var graph: HudGraphSurface? = null
    private var controlArea: Rect? = null
    private var controlCheckedMs = 0L
    private var controlFound = false
    private var parent: ViewGroup? = null
    private var running = false
    private var hidden = false
    private var backgrounded = false
    private var polling = false
    private var wantX = Float.NaN
    private var wantY = Float.NaN
    private var anchorX = Float.NaN
    private var snaps = true
    private var snapping = false
    private var previewFade: ValueAnimator? = null
    private var flingX = 0f
    private var flingY = 0f
    private var throwSpring: com.droiddeck.launcher.ui.FlingSpring? = null
    private var engine = ""
    private var gpuName = ""
    private var protonPid = 0
    private var proton = ""
    @Volatile private var lastWindow: String? = null
    @Volatile private var presentingWindow: String? = null
    @Volatile private var lastCompositorFrameNanos = 0L
    @Volatile private var lastVisibilityGameActive = false
    private var candidateGameActive = false
    private var candidateGameActiveSinceNs = 0L
    private var stableGameActive = false

    private fun isGameActive(): Boolean {
        val now = System.nanoTime()
        val compositorLive = lastCompositorFrameNanos > 0L &&
            now - lastCompositorFrameNanos <= 1_000_000_000L
        val detected = if (feed.live) {
            feed.steamFocusKnown && !feed.steamFocused
        } else {
            compositorLive
        }

        if (detected != candidateGameActive) {
            candidateGameActive = detected
            candidateGameActiveSinceNs = now
        }

        if (detected != stableGameActive &&
            now - candidateGameActiveSinceNs >= GAME_ACTIVITY_STABLE_NS
        ) {
            stableGameActive = detected
        }

        return stableGameActive
    }

    var onPresentingWindowChanged: (() -> Unit)? = null

    val liveFps: Float? get() = if (polling) feed.stats.fps else null

    var onConfigChanged: (() -> Unit)? = null

    var passesTouchAt: ((rawX: Float, rawY: Float) -> Boolean)? = null

    private val listener = object : WaylandCompositor.GameListener {
        // Already on screen when the HUD starts, so frame generation is not re-armed for it.
        override fun onCurrentGameSurface(window: String?, gpuName: String?) {
            if (window != null) lastWindow = window
            onGameSurface(window, gpuName)
        }

        override fun onGameSurface(window: String?, gpuName: String?) {
            if (!gpuName.isNullOrBlank()) handler.post { this@DroidDeckHudHost.gpuName = cleanGpuName(gpuName) }
            presentingWindow = window
            if (window != null && window != lastWindow) {
                lastWindow = window
                handler.post {
                    onPresentingWindowChanged?.invoke()
                    applyShown()
                }
            }
        }

        override fun onGameFrame() {
            if (feed.live && (!feed.steamFocusKnown || feed.steamFocused)) return
            lastCompositorFrameNanos = System.nanoTime()
            feed.onCompositorFrame(lastCompositorFrameNanos)
        }

        override fun onCompositorFrame() {
            feed.onCompositorFrame(System.nanoTime())
        }
    }

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running || !polling) return
            val added = feed.poll(System.nanoTime())
            reconcileGameActivity()
            view?.let { hud ->
                val nowMs = SystemClock.uptimeMillis()
                graph?.place(hud.graphArea()?.takeUnless { controlUnder(it, nowMs) }, nowMs, hud::graphLook)
                if (added && hud.visibility == View.VISIBLE) hud.onFrames()
            }
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    private val enabled: Boolean
        get() = SessionPrefs.hudEnabled(context) &&
            !File(Environment.getExternalStorageDirectory(), "Download/droiddeck-no-hud").exists()

    fun attach(root: FrameLayout, index: Int) {
        if (view != null) return
        val hud = DroidDeckHudView(root.context)
        hud.setFrameStats(feed.stats)
        hud.setMangoReadings(readings)
        hud.setGpuModel(cleanGpuName(GpuInfo.detect().displayName(context)))
        hud.onRefresh = Runnable { refreshLabels(hud) }
        hud.setOnDraggedListener { rawX, rawY ->
            anchorX = Float.NaN; snapping = false
            previewFade?.cancel(); previewFade = null
            stopMotion(hud)
            shrinkPastEdge(hud, rawX, rawY)
        }
        hud.setOnFlungListener { vx, vy -> flingX = vx; flingY = vy }
        hud.setOnTabDraggedListener { x, y -> dragTab(hud, x, y) }
        hud.setOnTabDroppedListener { dropTab(hud) }
        hud.setOnTabDragCancelledListener { snapping = false; keepOnScreen(hud) }
        hud.setOnMovedListener { x, y ->
            wantX = x; wantY = y
            val vx = flingX
            val vy = flingY
            flingX = 0f
            flingY = 0f
            // A throw only carries the strip into its tab; a floating HUD flung across goes to the other side.
            val coast = hud.isStrip
            dockEdgeFor(hud, if (coast) vx else 0f, if (coast) vy else 0f)?.let { edge -> setDock(hud, edge); return@setOnMovedListener }
            stopMotion(hud)
            fadeDockPreview(hud)
            if (snaps && !hud.isStrip) { snapToAnchor(hud, vx, vy); return@setOnMovedListener }
            val fromX = hud.x; val fromY = hud.y
            keepOnScreen(hud)
            wantX = hud.x; wantY = hud.y
            SessionPrefs.setDroidDeckHudPosition(context, hud.x, hud.y)
            glideFrom(hud, fromX, fromY)
        }
        hud.setOnSizeCycledListener { size ->
            if (running && hud.visibility == View.VISIBLE) visibleRows = hud.enabledRows
            DroidDeckHudConfig.set(context, "hudSize", size)
            onConfigChanged?.invoke()
        }
        hud.setOnDockChangedListener { token -> setDock(hud, DroidDeckHudDock.from(token)) }
        hud.setOnHoldListener { rawX, rawY -> collapseAt(hud, rawX, rawY) }
        hud.setOnScaledListener { percent ->
            DroidDeckHudConfig.set(context, "hudScale", percent.toString())
            onConfigChanged?.invoke()
        }
        hud.setOnLockChangedListener { locked ->
            DroidDeckHudConfig.set(context, "hudLocked", if (locked) "1" else "0")
            onConfigChanged?.invoke()
        }
        hud.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> if (!hud.isDragging) keepOnScreen(hud) }
        hud.passesTouchAt = { x, y -> passesTouchAt?.invoke(x, y) == true }
        hud.visibility = View.GONE
        val margin = (16 * root.resources.displayMetrics.density).roundToInt()
        root.addView(hud, index, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = margin
            topMargin = margin
        })
        graph = HudGraphSurface(root.context).also {
            root.addView(it, index + 1, FrameLayout.LayoutParams(0, 0))
            hud.graphSurface = it
            it.onLost = hud::invalidate
        }
        SessionPrefs.droidDeckHudPosition(context)?.let { (x, y) -> wantX = x; wantY = y; hud.post { keepOnScreen(hud) } }
        view = hud
        parent = root
        applyConfig()
    }

    fun applyConfig() {
        val config = DroidDeckHudConfig.load(context)
        snaps = config["hudSnap"] != "0"
        if (!snaps) anchorX = Float.NaN
        view?.applyConfig(DroidDeckHudConfig.encode(config))
        if (running && view?.visibility == View.VISIBLE) visibleRows = view?.enabledRows.orEmpty()
    }

    fun refresh() {
        applyConfig()
        if (!enabled) stop() else if (!running) start() else applyShown()
    }

    fun start() {
        if (running || !enabled || view == null) return
        running = true
        WaylandCompositor.setGameListener(listener)
        applyShown()
    }

    fun stop() {
        running = false
        visibleRows = emptyList()
        polling = false
        Choreographer.getInstance().removeFrameCallback(frameCallback)
        WaylandCompositor.clearGameListener(listener)
        feed.close()
        view?.visibility = View.GONE
        graph?.hide()
    }

    /** Whether an on-screen control lies under [area]: it shows through the HUD's panel, but not through the graph's surface. */
    internal fun controlUnder(area: Rect, nowMs: Long): Boolean {
        val takes = passesTouchAt ?: return false
        if (area == controlArea && nowMs - controlCheckedMs < CONTROL_CHECK_MS) return controlFound
        controlArea = Rect(area)
        controlCheckedMs = nowMs
        val at = IntArray(2)
        parent?.getLocationOnScreen(at)
        val step = CONTROL_STEP_DP * context.resources.displayMetrics.density
        val rows = 2 + ceil(area.height() / step).toInt()
        val columns = 2 + ceil(area.width() / step).toInt()
        controlFound = (0..rows).any { row ->
            val y = at[1] + area.top + (row - 1) * step
            (0..columns).any { column -> takes(at[0] + area.left + (column - 1) * step, y) }
        }
        return controlFound
    }

    fun setHidden(hide: Boolean) {
        hidden = hide
        applyShown()
    }

    fun setBackgrounded(stopped: Boolean) {
        backgrounded = stopped
        applyShown()
    }

    private fun reconcileGameActivity() {
        if (!SessionPrefs.hudOnlyDuringGame(context)) {
            lastVisibilityGameActive = isGameActive()
            return
        }
        if (isGameActive() != lastVisibilityGameActive) applyShown()
    }

    private fun applyShown() {
        if (!running) return
        val onlyDuringGame = SessionPrefs.hudOnlyDuringGame(context)
        val gameActive = isGameActive()
        val show = !hidden && !backgrounded && (!onlyDuringGame || gameActive)
        view?.visibility = if (show) View.VISIBLE else View.GONE
        if (!show) graph?.hide()
        visibleRows = if (show) view?.enabledRows.orEmpty() else emptyList()
        lastVisibilityGameActive = gameActive
        val shouldPoll = !hidden && !backgrounded && (show || onlyDuringGame)
        if (shouldPoll != polling) {
            polling = shouldPoll
            if (shouldPoll) Choreographer.getInstance().postFrameCallback(frameCallback)
            else Choreographer.getInstance().removeFrameCallback(frameCallback)
        }
    }

    fun exportDiagnostics(): File? = runCatching {
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "DroidDeck")
        dir.mkdirs()
        val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(java.util.Date())
        val file = File(dir, "HUD-diagnostics-$stamp.txt")
        val metrics = HudMetrics(context)
        val readings = MangoReadings(File(context.filesDir, "session"), LinuxRuntime.rootDir(context),
            gpuSampleAfterMs = System.currentTimeMillis())
        metrics.setMangoReadings(readings)
        diagnostics.incrementAndGet()
        val mango = try {
            metrics.snapshot()
            Thread.sleep(500)
            // A paused GPU counter needs two producer ticks to report a delta.
            if (com.droiddeck.launcher.session.GpuStatsComponent.sources.isNotEmpty()) {
                for (attempt in 1..4) {
                    if (readings.gpuPercent() != null) break
                    Thread.sleep(250)
                }
            }
            metrics.snapshot()
        } finally {
            diagnostics.decrementAndGet()
        }
        fun shown(value: Any?, unit: String) = if (value == null) "none" else "$value$unit"
        val readers = com.droiddeck.launcher.session.GpuStatsComponent.readerStatus()
        val vram = mango.vramText() ?: run {
            val root = LinuxRuntime.rootDir(context)
            com.droiddeck.launcher.session.GpuMemComponent(File(root, MangoReadings.VRAM_FILE), root)
                .sample()?.let { HudMetrics.formatGiB(it) }
        }
        file.writeText(metrics.also { it.setMangoReadings(null) }.buildDiagnosticsReport(context) + "\n== As the HUD shows them (MangoHud's sources) ==\n" +
            "CPU ${shown(mango.cpuPercent, "%")} ${shown(mango.cpuTempC, "°C")}, GPU ${shown(mango.gpuPercent, "%")} " +
            "${shown(mango.gpuClockMhz, "MHz")} ${shown(mango.gpuTempC, "°C")}, " +
            "RAM ${mango.ramUsedText()}/${mango.ramTotalText()}, VRAM $vram, battery ${mango.battery.percent}% " +
            "${mango.battery.watts}W charging=${mango.battery.charging}\n" +
            "GPU feeds: ${com.droiddeck.launcher.session.GpuStatsComponent.sources.ifEmpty { "none (no session, or kgsl absent)" }}\n" +
            (if (readers.isNotEmpty()) "GPU readers without root: $readers\n" else "") +
            "CPU temperature zones: ${LinuxRuntime.cpuTempZones().joinToString { it.name }}\n" +
            "Frames: ${if (feed.engine.isNotEmpty() || feed.pid > 0) "gamescope (pid ${feed.pid}, ${feed.engine})" else "compositor"}, " +
            "fps ${feed.stats.fps}\n")
        file
    }.getOrNull()

    private fun sessionResolution(): String {
        val (width, height) = SessionState.outputSize
        return "${width}x${height}"
    }

    private fun refreshLabels(hud: DroidDeckHudView) {
        if (feed.engine.isNotBlank() && !feed.steamFocused) engine = feed.engine
        hud.setEngineLabel(engine)
        hud.setDisplayServer(hudDisplayServer(presentingWindow))
        if (gpuName.isNotBlank()) hud.setGpuModel(gpuName)
        val rows = hud.enabledRows
        if ("showResolution" in rows) {
            hud.setResolution(if (feed.outputWidth > 0 && feed.outputHeight > 0) buildString {
                append(feed.outputWidth).append('x').append(feed.outputHeight)
                if (feed.refreshMilliHz > 0) append(" @ ").append((feed.refreshMilliHz + 499) / 1000).append("Hz")
            } else sessionResolution())
        }
        if ("showProton" in rows) {
            val pid = feed.pid
            if (pid > 0 && pid != protonPid) {
                protonPid = pid
                proton = protonName(pid)?.let { toolLabel(it, LinuxRuntime.rootDir(context)) } ?: proton
            }
            hud.setWineVersion(proton)
        }
        if ("showUpscale" in rows) {
            val upscale = com.droiddeck.launcher.session.UpscaleComponent.status(context)?.takeIf { it.active }
            com.droiddeck.launcher.session.UpscaleComponent.noteOutput(context, upscale)
            hud.setUpscale(upscale?.let {
                it.backendTag + " " + (if (it.render.isNotEmpty() && it.output.isNotEmpty()) "${it.render}→${it.output} " else "") +
                    (it.ms?.let { ms -> String.format(java.util.Locale.ROOT, "%.1f", ms) } ?: "—") + "ms"
            })
        }
        if ("showFPS" in rows) hud.setPresentedFps(presentedFps())
    }

    private fun presentedFps(): Float {
        if (!runCatching { WaylandCompositor.nativeFrameGenActive() }
                .getOrDefault(false)) return 0f

        val stats = runCatching {
            WaylandCompositor.nativeFrameGenStats()
        }.getOrNull() ?: return 0f

        return if (stats.size > 3 && stats[3] > 1f) stats[3] else 0f
    }

    /** The edge the HUD tucks into: one it hangs far enough over, or would once a throw at [vx], [vy] coasts out. */
    private fun dockEdgeFor(v: View, vx: Float = 0f, vy: Float = 0f): DroidDeckHudDock? {
        val over = overhang(v, vx * com.droiddeck.launcher.ui.EdgeFling.COAST_S, vy * com.droiddeck.launcher.ui.EdgeFling.COAST_S) ?: return null
        return over.key.takeIf { over.value >= DOCK_OVERHANG }
    }

    private fun overhang(v: View, dx: Float = 0f, dy: Float = 0f): Map.Entry<DroidDeckHudDock, Float>? {
        val p = v.parent as? View ?: return null
        if (p.width <= 0 || p.height <= 0 || v.width <= 0 || v.height <= 0) return null
        val strip = (v as? DroidDeckHudView)?.isStrip == true
        val density = v.resources.displayMetrics.density
        val w = if (strip) minOf(v.width.toFloat(), STRIP_PULL_ACROSS_DP * density) else v.width.toFloat()
        val h = if (strip) maxOf(v.height.toFloat(), STRIP_PULL_OFF_DP * density) else v.height.toFloat()
        val x = v.x + dx
        val y = v.y + dy
        val b = HudBounds.of(p, v.width.toFloat(), v.height.toFloat())
        return mapOf(
            DroidDeckHudDock.LEFT to (b.left - x) / w,
            DroidDeckHudDock.RIGHT to (x + v.width - b.right) / w,
            DroidDeckHudDock.TOP to (b.top - y) / h,
            DroidDeckHudDock.BOTTOM to (y + v.height - b.bottom) / h,
        ).maxByOrNull { it.value }
    }

    private fun dragTab(hud: DroidDeckHudView, x: Float, y: Float) {
        val p = hud.parent as? View ?: return
        stopMotion(hud)
        snapping = false
        val b = HudBounds.of(p, hud.width.toFloat(), hud.height.toFloat())
        hud.x = x.coerceIn(b.left, b.maxX)
        hud.y = y.coerceIn(b.top, b.maxY)
    }

    private fun dropTab(hud: DroidDeckHudView) {
        val p = hud.parent as? View ?: return
        val b = HudBounds.of(p, hud.width.toFloat(), hud.height.toFloat())
        val pulled = when (hud.dock) {
            DroidDeckHudDock.LEFT -> (hud.x - b.left) / hud.width
            DroidDeckHudDock.RIGHT -> (b.maxX - hud.x) / hud.width
            DroidDeckHudDock.TOP -> (hud.y - b.top) / hud.height
            DroidDeckHudDock.BOTTOM -> (b.maxY - hud.y) / hud.height
            DroidDeckHudDock.NONE, DroidDeckHudDock.FLOAT -> 0f
        }
        if (pulled >= 1f) { setDock(hud, DroidDeckHudDock.NONE); return }
        wantX = hud.x; wantY = hud.y
        val (x, y) = settled(p, hud.dock, hud.width.toFloat(), hud.height.toFloat())
        wantX = x; wantY = y
        SessionPrefs.setDroidDeckHudPosition(context, x, y)
        if (Motion.scale == 0f) { hud.x = x; hud.y = y; return }
        snapping = true
        hud.animate().x(x).y(y).setDuration(Motion.ms(220).toLong()).setInterpolator(EASE)
            .withEndAction { snapping = false }.start()
    }

    private fun stopMotion(hud: DroidDeckHudView) {
        throwSpring?.cancel()
        hud.animate().setUpdateListener(null)
        hud.animate().cancel()
    }

    private fun glideFrom(hud: DroidDeckHudView, fromX: Float, fromY: Float) {
        if (Motion.scale == 0f || (fromX == hud.x && fromY == hud.y && hud.scaleX == 1f && hud.scaleY == 1f)) {
            hud.scaleX = 1f; hud.scaleY = 1f
            return
        }
        val toX = hud.x; val toY = hud.y
        hud.x = fromX; hud.y = fromY
        snapping = true
        hud.animate().x(toX).y(toY).scaleX(1f).scaleY(1f).setDuration(Motion.ms(220).toLong()).setInterpolator(EASE)
            .withEndAction { snapping = false; keepOnScreen(hud) }.start()
    }

    private fun fadeDockPreview(hud: DroidDeckHudView) {
        val from = hud.dockPreviewBlend
        if (from <= 0f) return
        val edge = overhang(hud)?.key ?: DroidDeckHudDock.NONE
        if (Motion.scale == 0f) { hud.setDockPreview(DroidDeckHudDock.NONE, 0f); return }
        previewFade?.cancel()
        previewFade = ValueAnimator.ofFloat(from, 0f).apply {
            duration = Motion.ms(200).toLong()
            addUpdateListener { hud.setDockPreview(edge, it.animatedValue as Float) }
            start()
        }
    }

    /** Sends the HUD to a side the way a chat head goes: by where the throw would carry it, springing on from its speed. */
    private fun snapToAnchor(hud: DroidDeckHudView, vx: Float, vy: Float) {
        val p = hud.parent as? View ?: return
        val b = HudBounds.of(p, hud.width.toFloat(), hud.height.toFloat())
        val right = com.droiddeck.launcher.ui.EdgeFling.toRight(hud.x - b.left + hud.width / 2f, b.right - b.left, vx, context.resources.displayMetrics.density)
        anchorX = if (right) 1f else 0f
        wantX = b.anchoredX(anchorX)
        wantY = com.droiddeck.launcher.ui.EdgeFling.restY(hud.y, vy, b.top, b.maxY)
        SessionPrefs.setDroidDeckHudPosition(context, wantX, wantY)
        stopMotion(hud)
        hud.scaleX = 1f; hud.scaleY = 1f
        snapping = true
        val spring = throwSpring ?: com.droiddeck.launcher.ui.FlingSpring { sx, sy -> hud.x = sx; hud.y = sy }.also { throwSpring = it }
        spring.start(hud.x, hud.y, vx, vy, wantX, wantY) { snapping = false; keepOnScreen(hud) }
    }

    private fun shrinkPastEdge(hud: DroidDeckHudView, rawX: Float, rawY: Float) {
        if (hud.dock != DroidDeckHudDock.NONE) return
        val p = hud.parent as? View ?: return
        val edge = overhang(hud) ?: return
        val over = edge.value
        val t = (over / DOCK_OVERHANG).coerceIn(0f, 1f)
        val fade = ((t - PREVIEW_FROM) / (1f - PREVIEW_FROM)).coerceIn(0f, 1f)
        hud.setDockPreview(edge.key, fade * fade * (3f - 2f * fade))
        val (tabW, tabH) = hud.dockTabSize()
        val e = t * t * (3f - 2f * t)
        val at = IntArray(2).also { p.getLocationOnScreen(it) }
        hud.pivotX = rawX - at[0] - hud.x
        hud.pivotY = rawY - at[1] - hud.y
        if (hud.isStrip) {
            hud.scaleX = 1f + (tabW / hud.width - 1f) * e
            hud.scaleY = 1f
            return
        }
        val tabScale = maxOf(tabW / hud.width, tabH / hud.height).coerceAtMost(1f)
        val s = 1f + (tabScale - 1f) * e
        hud.scaleX = s; hud.scaleY = s
    }

    private fun setDock(hud: DroidDeckHudView, edge: DroidDeckHudDock, center: Pair<Float, Float>? = null) {
        if (edge == hud.dock) return
        animateDock(hud, edge, center) { commitDock(hud, edge) }
    }

    private fun collapseAt(hud: DroidDeckHudView, rawX: Float, rawY: Float) {
        if (hud.dock != DroidDeckHudDock.NONE) return
        val p = hud.parent as? View ?: return
        val at = IntArray(2).also { p.getLocationOnScreen(it) }
        val x = rawX - at[0]
        val y = rawY - at[1]
        val b = HudBounds.of(p, 0f, 0f)
        val edge = if (snaps) nearestEdge(x - b.left, y - b.top, b.right - b.left, b.bottom - b.top) else DroidDeckHudDock.FLOAT
        setDock(hud, edge, Pair(x, y))
    }

    private fun nearestEdge(x: Float, y: Float, width: Float, height: Float): DroidDeckHudDock = mapOf(
        DroidDeckHudDock.LEFT to x,
        DroidDeckHudDock.RIGHT to width - x,
        DroidDeckHudDock.TOP to y,
        DroidDeckHudDock.BOTTOM to height - y,
    ).minByOrNull { it.value }!!.key

    private fun commitDock(hud: DroidDeckHudView, edge: DroidDeckHudDock) {
        snapping = false
        val tabX = hud.x; val tabY = hud.y
        if (edge != DroidDeckHudDock.NONE) {
            val p = hud.parent as? View
            if (p != null) {
                val b = HudBounds.of(p, 0f, 0f)
                wantX = wantX.coerceIn(b.left, b.right)
                wantY = wantY.coerceIn(b.top, b.bottom)
            }
            SessionPrefs.setDroidDeckHudPosition(context, wantX, wantY)
        }
        DroidDeckHudConfig.set(context, "hudDock", edge.token)
        applyConfig()
        if (edge == DroidDeckHudDock.NONE) settleOutOfTab(hud, tabX, tabY)
        hud.post { keepOnScreen(hud) }
        onConfigChanged?.invoke()
    }

    private fun settleOutOfTab(hud: DroidDeckHudView, tabX: Float, tabY: Float) {
        val b = (hud.parent as? View)?.let { HudBounds.of(it, hud.contentWidth, hud.contentHeight) }
        wantX = if (b == null) tabX.coerceAtLeast(0f) else tabX.coerceIn(b.left, b.maxX)
        wantY = if (b == null) tabY.coerceAtLeast(0f) else tabY.coerceIn(b.top, b.maxY)
        anchorX = if (snaps && !hud.isStrip && b != null) b.anchorFor(wantX) else Float.NaN
        if (b != null && !anchorX.isNaN()) wantX = b.anchoredX(anchorX)
        SessionPrefs.setDroidDeckHudPosition(context, wantX, wantY)
    }

    private fun animateDock(hud: DroidDeckHudView, edge: DroidDeckHudDock, center: Pair<Float, Float>?, commit: () -> Unit) {
        stopMotion(hud)
        previewFade?.cancel(); previewFade = null
        snapping = false
        hud.alpha = 1f
        val p = hud.parent as? View
        if (edge != DroidDeckHudDock.NONE && center != null) {
            val (tabW, tabH) = hud.dockTabSize()
            wantX = center.first - tabW / 2f
            wantY = center.second - tabH / 2f
        }
        if (Motion.scale == 0f || p == null || !hud.isLaidOut || hud.width <= 0) {
            hud.scaleX = 1f; hud.scaleY = 1f
            hud.setDockPreview(DroidDeckHudDock.NONE, 0f)
            commit(); return
        }
        if (edge != DroidDeckHudDock.NONE) {
            val left = hud.x + hud.pivotX * (1f - hud.scaleX); val top = hud.y + hud.pivotY * (1f - hud.scaleY)
            val shownW = hud.width * hud.scaleX; val shownH = hud.height * hud.scaleY
            hud.pivotX = 0f; hud.pivotY = 0f
            hud.x = left; hud.y = top
            val (tabW, tabH) = hud.dockTabSize()
            if (center == null) {
                wantX = left + (shownW - tabW) / 2f
                wantY = top + (shownH - tabH) / 2f
            }
            val (tabX, tabY) = settled(p, edge, tabW, tabH)
            val sx = tabW / hud.width; val sy = tabH / hud.height
            val from = hud.dockPreviewBlend
            snapping = true
            hud.animate().x(tabX).y(tabY).scaleX(sx).scaleY(sy).setDuration(Motion.ms(220).toLong()).setInterpolator(EASE)
                .setUpdateListener { hud.setDockPreview(edge, from + (1f - from) * it.animatedFraction) }
                .withEndAction {
                    hud.animate().setUpdateListener(null)
                    commit()
                    hud.setDockPreview(DroidDeckHudDock.NONE, 0f)
                    hud.scaleX = 1f; hud.scaleY = 1f
                    hud.x = tabX; hud.y = tabY
                }.start()
        } else {
            hud.scaleX = 1f; hud.scaleY = 1f
            val was = hud.dock
            val tabX = hud.x; val tabY = hud.y
            val tabW = hud.width.toFloat(); val tabH = hud.height.toFloat()
            commit()
            val w = hud.contentWidth; val h = hud.contentHeight
            val (x, y) = settled(p, DroidDeckHudDock.NONE, w, h)
            hud.x = x; hud.y = y
            val sx = tabW / w; val sy = tabH / h
            hud.pivotX = pivotFor(x, tabX, sx) - x
            hud.pivotY = pivotFor(y, tabY, sy) - y
            hud.scaleX = sx; hud.scaleY = sy
            hud.setDockPreview(was, 1f)
            hud.animate().scaleX(1f).scaleY(1f).setDuration(Motion.ms(360).toLong()).setInterpolator(EASE)
                .setUpdateListener {
                    val f = (1f - it.animatedFraction / EXPAND_FADE).coerceIn(0f, 1f)
                    hud.setDockPreview(was, f * f * (3f - 2f * f))
                }
                .withEndAction { hud.animate().setUpdateListener(null); hud.setDockPreview(DroidDeckHudDock.NONE, 0f) }
                .start()
        }
    }

    private fun pivotFor(from: Float, to: Float, scale: Float): Float =
        if (scale > 0.999f) from else (to - from * scale) / (1f - scale)

    private fun settled(p: View, dock: DroidDeckHudDock, w: Float, h: Float): Pair<Float, Float> {
        val b = HudBounds.of(p, w, h)
        var x = wantX.coerceIn(b.left, b.maxX); var y = wantY.coerceIn(b.top, b.maxY)
        when (dock) {
            DroidDeckHudDock.LEFT -> x = b.left
            DroidDeckHudDock.RIGHT -> x = b.maxX
            DroidDeckHudDock.TOP -> y = b.top
            DroidDeckHudDock.BOTTOM -> y = b.maxY
            DroidDeckHudDock.NONE, DroidDeckHudDock.FLOAT -> {}
        }
        return Pair(x, y)
    }

    private fun keepOnScreen(v: View) {
        if (snapping) return
        val p = v.parent as? View ?: return
        if (p.width <= 0 || p.height <= 0 || v.width <= 0 || v.height <= 0) return
        if (wantX.isNaN()) { wantX = v.x; wantY = v.y }
        val b = HudBounds.of(p, v.width.toFloat(), v.height.toFloat())
        val anchored = (v as? DroidDeckHudView)?.let { it.dock == DroidDeckHudDock.NONE && !it.isStrip } == true
        if (snaps && anchored && anchorX.isNaN()) anchorX = b.anchorFor(wantX)
        if (snaps && anchored && !anchorX.isNaN()) wantX = b.anchoredX(anchorX)
        var x = wantX.coerceIn(b.left, b.maxX)
        var y = wantY.coerceIn(b.top, b.maxY)
        if ((v as? DroidDeckHudView)?.isStrip == true) y = if (y + v.height / 2f < (b.top + b.bottom) / 2f) b.top else b.maxY
        when (v.let { it as? DroidDeckHudView }?.dock) {
            DroidDeckHudDock.LEFT -> x = b.left
            DroidDeckHudDock.RIGHT -> x = b.maxX
            DroidDeckHudDock.TOP -> y = b.top
            DroidDeckHudDock.BOTTOM -> y = b.maxY
            else -> {}
        }
        if (v.x != x) v.x = x
        if (v.y != y) v.y = y
    }

    companion object {
        private const val GAME_ACTIVITY_STABLE_NS = 350_000_000L
        private const val DOCK_OVERHANG = 0.4f
        private const val CONTROL_CHECK_MS = 500L
        private const val CONTROL_STEP_DP = 10f
        private const val PREVIEW_FROM = 0.55f
        private const val STRIP_PULL_ACROSS_DP = 360f
        private const val STRIP_PULL_OFF_DP = 100f
        private const val EXPAND_FADE = 0.5f
        private val EASE = PathInterpolator(0.2f, 0.8f, 0.2f, 1f)

        @Volatile internal var visibleRows: List<String> = emptyList()
            private set
        private val diagnostics = java.util.concurrent.atomic.AtomicInteger()
        internal val collectingDiagnostics get() = diagnostics.get() > 0

        internal fun cleanGpuName(name: String): String = name.replace("(TM)", "").replace(Regex("\\s+"), " ").trim()

        internal fun protonName(pid: Int): String? = runCatching {
            val environ = File("/proc/$pid/environ").readBytes().toString(Charsets.UTF_8).split('\u0000')
            val paths = environ.firstOrNull { it.startsWith("STEAM_COMPAT_TOOL_PATHS=") }?.substringAfter('=') ?: return null
            paths.split(':').firstOrNull { it.isNotBlank() }?.trimEnd('/')?.substringAfterLast('/')
        }.getOrNull()?.takeIf { it.isNotBlank() }

        /** Machlator's tool folder (".machlator") reads as Machlator and the version MacGames staged. */
        internal fun toolLabel(folder: String, root: File): String {
            if (folder != ".machlator") return folder
            val version = runCatching {
                File(root, "${MacGames.DIR}/version").readText().trim().substringBefore(' ')
            }.getOrNull().orEmpty()
            return if (version.isEmpty()) "Machlator" else "Machlator $version"
        }
    }
}

internal class HudBounds(val left: Float, val top: Float, val right: Float, val bottom: Float, w: Float, h: Float) {
    val maxX = (right - w).coerceAtLeast(left)
    val maxY = (bottom - h).coerceAtLeast(top)

    fun anchorFor(x: Float): Float = if (x.coerceIn(left, maxX) - left < (maxX - left) / 2f) 0f else 1f

    fun anchoredX(anchor: Float): Float = left + anchor * (maxX - left)

    companion object {
        fun of(p: View, w: Float, h: Float): HudBounds {
            val left = p.paddingLeft.toFloat()
            val top = p.paddingTop.toFloat()
            return HudBounds(
                left, top,
                (p.width - p.paddingRight).toFloat().coerceAtLeast(left),
                (p.height - p.paddingBottom).toFloat().coerceAtLeast(top),
                w, h,
            )
        }
    }
}
