package com.droiddeck.launcher.input

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.os.Build
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.widget.FrameLayout
import com.droiddeck.launcher.ui.InputSurfaceView

class OnScreenControls(context: Context, pad: PadBridge?, val dock: OnScreenLayout.Dock? = null) : FrameLayout(context) {
    private val surface = InputSurfaceView(context, pad, inputRole = InputRole.PRIMARY, haptics = dock != null)
    private var layout: SavedInputLayout? = null
    private val safe = Rect()
    private var viewWidth = 0
    private var viewHeight = 0
    private val placements = object : LinkedHashMap<Placement, List<InputSurfaceElement>>(4, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Placement, List<InputSurfaceElement>>) = size > PLACEMENT_CACHE
    }
    private val quickToggle = QuickToggle(context)
    private var dockActions: View? = null
    private var dockActionsPosition = 0 to 0
    private var separateActions = false

    internal fun addDockActions(actions: View) {
        dockActions = actions
        addView(actions, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
    }
    var isButtonsOnly = false
        private set
    var isQuickHidden = false
        private set
    var isPinnedOnly = false
        private set
    val hasPinned get() = layout?.elements?.any { it.alwaysShown } == true
    val inputSurface: com.droiddeck.launcher.ui.InputSurfaceView get() = surface
    var onTouchMiss: ((MotionEvent) -> Unit)?
        get() = surface.onTouchMiss
        set(value) { surface.onTouchMiss = value }

    init {
        addView(surface, LayoutParams(-1, -1))
        val size = (QUICK_HIT_DP * 2 * resources.displayMetrics.density).toInt()
        addView(quickToggle, LayoutParams(size, size, Gravity.START or Gravity.BOTTOM))
    }

    fun updateLayout(value: SavedInputLayout?) {
        if (layout == value) return
        releaseAll()
        layout = value
        render()
    }

    fun setButtonsOnly(enabled: Boolean) {
        if (isButtonsOnly == enabled) return
        releaseAll()
        isButtonsOnly = enabled
        isQuickHidden = false
        render()
    }

    fun setQuickHidden(hidden: Boolean) {
        if (isButtonsOnly || isQuickHidden == hidden) return
        releaseAll()
        isQuickHidden = hidden
        render()
    }

    fun setPinnedOnly(enabled: Boolean) {
        if (isPinnedOnly == enabled) return
        releaseAll()
        isPinnedOnly = enabled
        render()
    }

    private data class Placement(val layout: SavedInputLayout?, val width: Int, val height: Int, val safe: Rect, val buttonsOnly: Boolean,
        val kit: PadKit?, val optional: Pair<Boolean?, Boolean?>)

    private fun visibleElements(width: Int, height: Int, insets: Rect): List<InputSurfaceElement> {
        val optional = OnScreenLayout.optionalControls(context)
        val key = Placement(layout, width, height, Rect(insets), isButtonsOnly, PadKit.forOverlay(context, layout), optional)
        val elements = placements.getOrPut(key) {
            OnScreenLayout.elements(context, layout, width, height, insets, isButtonsOnly, dock,
                rearButtons = optional.first, trackpads = optional.second)
        }
        return when {
            isPinnedOnly -> elements.filter { it.alwaysShown }
            isQuickHidden -> elements.filter { it.id == "builtin:keyboard" || it.alwaysShown }
            else -> elements
        }
    }

    private fun render() {
        val insets = if (separateActions) Rect(safe.left, safe.top, safe.right, 0) else safe
        surface.updateCustomLayout(visibleElements(viewWidth, viewHeight, insets))
        quickToggle.visibility = if (isButtonsOnly || isPinnedOnly || layout == null || dock != null) GONE else VISIBLE
        refreshAppearance()
        if (dockActions != null) requestLayout()
    }

    private fun refreshAppearance() {
        val style = layout?.style ?: InputSurfaceStyle()
        val artwork = PadKit.forOverlay(context, layout)
        surface.updateStyle(style, artwork)
        quickToggle.tint = style.tint.takeUnless { artwork != null }
        quickToggle.alpha = style.opacity / 100f
        quickToggle.invalidate()
    }

    fun takesTouchAt(x: Float, y: Float) = surface.takesTouchAt(x, y) ||
        hits(quickToggle, x, y) || dockActions?.let { hits(it, x, y) } == true

    private fun hits(view: View, x: Float, y: Float): Boolean =
        view.visibility == VISIBLE && x >= view.left && x < view.right && y >= view.top && y < view.bottom

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        val actions = dockActions ?: return
        val (x, y) = dockActionsPosition
        actions.layout(x, y, x + actions.measuredWidth, y + actions.measuredHeight)
    }
    fun releaseAll() = surface.releaseInputs()
    fun reload() { releaseAll(); placements.clear(); render() }

    private fun resizeSurface(width: Int, height: Int, separate: Boolean = false) {
        if (width == viewWidth && height == viewHeight && separate == separateActions) return
        viewWidth = width
        viewHeight = height
        separateActions = separate
        render()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val actions = dockActions
        if (actions == null) {
            resizeSurface(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.getSize(heightMeasureSpec))
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            return
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val w = measuredWidth
        val h = measuredHeight
        val safeWidth = (w - safe.left - safe.right).coerceAtLeast(0)
        val safeHeight = (h - safe.top - safe.bottom).coerceAtLeast(0)
        actions.measure(MeasureSpec.makeMeasureSpec(safeWidth, MeasureSpec.AT_MOST),
            MeasureSpec.makeMeasureSpec(safeHeight, MeasureSpec.AT_MOST))
        val gap = (4 * resources.displayMetrics.density).toInt()
        val elements = visibleElements(w, h, safe)
        val shown = layout?.style?.shown(elements) ?: elements
        val inline = OnScreenLayout.dockActionsPosition(shown, w, h, safe,
            actions.measuredWidth, actions.measuredHeight, gap)
        val rowTop = (h - safe.bottom - actions.measuredHeight).coerceAtLeast(0)
        dockActionsPosition = inline ?: (safe.left + (safeWidth - actions.measuredWidth) / 2 to rowTop)
        resizeSurface(w, if (inline != null) h else (rowTop - gap).coerceAtLeast(0), separate = inline == null)
        surface.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(viewHeight, MeasureSpec.EXACTLY))
    }

    override fun onDetachedFromWindow() { releaseAll(); super.onDetachedFromWindow() }

    override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
        val cutout = if (Build.VERSION.SDK_INT >= 28) insets.displayCutout else null
        val offset = ((QUICK_CENTER_DP - QUICK_HIT_DP) * resources.displayMetrics.density).toInt()
        val params = quickToggle.layoutParams as LayoutParams
        val left = (cutout?.safeInsetLeft ?: 0) + offset
        val bottom = (cutout?.safeInsetBottom ?: 0) + offset
        if (params.leftMargin != left || params.bottomMargin != bottom) {
            params.leftMargin = left
            params.bottomMargin = bottom
            quickToggle.layoutParams = params
        }
        val fresh = OnScreenLayout.safeInsets(insets, dock != null)
        if (fresh != safe) {
            safe.set(fresh)
            render()
        }
        return super.onApplyWindowInsets(insets)
    }

    private inner class QuickToggle(context: Context) : View(context) {
        var tint: Int? = ControllerPrefs.STEAM_BLUE
        private val density = resources.displayMetrics.density
        private var armed = false
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.5f * density }
        private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textSize = 22 * density
        }

        override fun onDraw(canvas: Canvas) {
            val x = width / 2f
            val y = height / 2f
            val radius = QUICK_RADIUS_DP * density
            val color = tint
            fill.color = if (color != null) InputSurfaceView.shade(color, 190, 0.12f) else (InputSurfaceView.SURFACE and 0x00ffffff) or (190 shl 24)
            canvas.drawCircle(x, y, radius, fill)
            stroke.color = if (color != null) InputSurfaceView.light(color, 150, 0.25f) else InputSurfaceView.LINE
            canvas.drawCircle(x, y, radius, stroke)
            text.color = if (color != null) InputSurfaceView.light(color, 210, 0.75f) else InputSurfaceView.TEXT
            canvas.drawText(if (isQuickHidden) "+" else "−", x, y + text.textSize * 0.35f, text)
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> armed = true
                MotionEvent.ACTION_CANCEL -> armed = false
                MotionEvent.ACTION_UP -> {
                    if (armed && event.x in 0f..width.toFloat() && event.y in 0f..height.toFloat()) {
                        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        setQuickHidden(!isQuickHidden)
                    }
                    armed = false
                }
            }
            return true
        }
    }

    private companion object {
        const val QUICK_CENTER_DP = 34f
        const val QUICK_HIT_DP = 26f
        const val QUICK_RADIUS_DP = 18f
        const val PLACEMENT_CACHE = 4
    }
}
