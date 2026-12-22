package com.droiddeck.launcher.ui

import com.droiddeck.launcher.R

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.ViewConfiguration
import android.view.MotionEvent
import com.droiddeck.launcher.input.TouchpadGestures
import com.droiddeck.launcher.input.PointerGestures
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.droiddeck.launcher.input.InputRole
import com.droiddeck.launcher.input.InputControl
import com.droiddeck.launcher.input.InputSurfaceElement
import com.droiddeck.launcher.input.InputSurfaceStyle
import com.droiddeck.launcher.input.pointerSubset
import com.droiddeck.launcher.input.InputSurfaceSource
import com.droiddeck.launcher.input.InputElementKind
import com.droiddeck.launcher.input.InputAction
import com.droiddeck.launcher.input.VirtualHaptics
import com.droiddeck.launcher.input.ControllerPrefs
import com.droiddeck.launcher.input.InputButtonIcons
import com.droiddeck.launcher.input.InputButtonShape
import com.droiddeck.launcher.input.InputButtonStyle
import com.droiddeck.launcher.input.InputDpadStyle
import com.droiddeck.launcher.input.InputDpadWays
import com.droiddeck.launcher.input.InputStickShape
import com.droiddeck.launcher.input.InputButtonImages
import com.droiddeck.launcher.input.PadBridge
import com.droiddeck.launcher.input.PadKit
import com.droiddeck.launcher.input.ThrottledRedraw
import com.droiddeck.launcher.input.pcKeyLabel
import com.droiddeck.launcher.session.SessionPrefs
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

@SuppressLint("ViewConstructor")
class InputSurfaceView(
    context: Context,
    private val pad: PadBridge? = null,
    private var customLayout: List<InputSurfaceElement> = emptyList(),
    val inputRole: InputRole = InputRole.SECONDARY,
    private var surfaceStyle: InputSurfaceStyle = InputSurfaceStyle(),
    private val haptics: Boolean = inputRole != InputRole.PRIMARY,
) : FrameLayout(context) {
    private val content = FrameLayout(context)
    private val elementSources = ArrayList<InputSurfaceSource>()
    private var customCanvas: ViewGroup? = null
    private val owners = HashMap<Int, View>()
    private val partners = HashMap<Int, HoldButton>()
    private var artwork: PadKit? = null
    private val art by lazy(LazyThreadSafetyMode.NONE) { PadArt(context) }
    private var artworkDpad = emptyList<HoldButton>()
    private val artworkDpadBounds = RectF()
    private var crossDpads = emptyList<Pair<List<HoldButton>, RectF>>()
    private var requestedLayout = customLayout
    init { customLayout = surfaceStyle.shown(customLayout); addView(content, LayoutParams(-1, -1)); renderCustom(pad) }

    val shownElements: List<InputSurfaceElement> get() = customLayout
    var onTouchMiss: ((MotionEvent) -> Unit)? = null
    /** Sees input before the pad does, with whether it was cancelled; true keeps it from the pad. */
    var onInput: ((InputSurfaceElement, Float, Float, Boolean) -> Boolean)? = null
    /** True keeps stick and D-pad clicks from the pad. */
    var blocksClicks: (() -> Boolean)? = null
    private var forwardedPointers = 0

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) { forwardedPointers = 0; cancelOwners(event) }
        if (event.actionMasked == MotionEvent.ACTION_DOWN || event.actionMasked == MotionEvent.ACTION_POINTER_DOWN) {
            val index = event.actionIndex
            if (event.getToolType(index) == MotionEvent.TOOL_TYPE_MOUSE || !takesTouchAt(event.getX(index), event.getY(index)))
                forwardedPointers = forwardedPointers or (1 shl event.getPointerId(index))
            else if (onTouchMiss != null && SessionPrefs.lowLatency(context)) requestUnbufferedDispatch(event)
        }
        if (forwardedPointers == 0) return route(event)
        var all = 0
        for (index in 0 until event.pointerCount) all = all or (1 shl event.getPointerId(index))
        val routed = event.pointerSubset(all and forwardedPointers.inv())?.let { split ->
            try { route(split) } finally { split.recycle() }
        } ?: false
        event.pointerSubset(all and forwardedPointers)?.let { split ->
            try { onTouchMiss?.invoke(split) } finally { split.recycle() }
        }
        if (event.actionMasked == MotionEvent.ACTION_POINTER_UP) forwardedPointers = forwardedPointers and (1 shl event.getPointerId(event.actionIndex)).inv()
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) forwardedPointers = 0
        return onTouchMiss != null || routed
    }

    private fun route(event: MotionEvent): Boolean {
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_CANCEL) { cancelOwners(event); return true }
        val index = event.actionIndex
        val pointer = event.getPointerId(index)
        var taken = true
        if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) {
            val x = event.getX(index)
            val y = event.getY(index)
            val target = elementAt(x, y)
            taken = target != null
            when {
                target is HoldButton -> {
                    owners[pointer] = target
                    target.press(pointer, true)
                    comboPartner(target, x, y)?.let { partner -> partners[pointer] = partner; partner.press(pointer, true) }
                }
                target != null && !(target is StickView && target in owners.values) -> owners[pointer] = target
            }
        }
        if (action == MotionEvent.ACTION_MOVE) for (i in 0 until event.pointerCount) slide(event.getPointerId(i), event.getX(i), event.getY(i))
        for (view in owners.values.distinct()) {
            if (view is HoldButton) continue
            var bits = 0
            for ((id, owner) in owners) if (owner === view) bits = bits or (1 shl id)
            event.pointerSubset(bits)?.let { split ->
                try { split.offsetLocation(-originX(view), -originY(view)); view.dispatchTouchEvent(split) } finally { split.recycle() }
            }
        }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP) {
            val cancelled = event.flags and MotionEvent.FLAG_CANCELED != 0
            (owners.remove(pointer) as? HoldButton)?.press(pointer, false, cancelled)
            partners.remove(pointer)?.press(pointer, false, cancelled)
        }
        return taken
    }

    private fun slide(pointer: Int, x: Float, y: Float) {
        val owner = owners[pointer]
        if (owner != null && owner !is HoldButton) return
        val over = elementAt(x, y) as? HoldButton
        val overPartner = over?.let { comboPartner(it, x, y) }
        val partner = partners[pointer]
        if (over === owner && overPartner === partner) return
        val before = listOfNotNull(owner as? HoldButton, partner)
        val after = listOfNotNull(over, overPartner)
        for (button in before) if (button !in after) button.press(pointer, false, cancelled = true)
        if (over == null) owners.remove(pointer) else owners[pointer] = over
        if (overPartner == null) partners.remove(pointer) else partners[pointer] = overPartner
        for (button in after) if (button !in before) button.press(pointer, true)
    }

    private fun comboPartner(button: HoldButton, x: Float, y: Float): HoldButton? {
        val neighbours = COMBO_NEIGHBOURS[button.control] ?: return null
        val canvas = customCanvas ?: return null
        return (0 until canvas.childCount).map(canvas::getChildAt)
            .filter { it is HoldButton && it !== button && it.visibility == VISIBLE && it.control in neighbours && inComboZone(button, it, x, y) }
            .minByOrNull { distance(it, x, y) } as HoldButton?
    }

    private fun inComboZone(a: View, b: View, x: Float, y: Float): Boolean {
        val ax = originX(a) + a.width / 2f
        val ay = originY(a) + a.height / 2f
        val bx = originX(b) + b.width / 2f
        val by = originY(b) + b.height / 2f
        val spacing = hypot(bx - ax, by - ay)
        if (spacing <= 0f) return false
        val ra = extent(a, bx - ax, by - ay)
        val rb = extent(b, ax - bx, ay - by)
        val da = hypot(x - ax, y - ay)
        val db = hypot(x - bx, y - by)
        val gap = (spacing + ra - rb) / 2f / spacing
        return da <= ra * COMBO_REACH && db <= rb * COMBO_REACH && abs(da - ra - (db - rb)) <= min(ra, rb) * COMBO_BAND &&
            hypot(x - ax - (bx - ax) * gap, y - ay - (by - ay) * gap) <= spacing / 2f * COMBO_GAP
    }

    private fun extent(view: View, dx: Float, dy: Float): Float {
        if ((view as? HoldButton)?.round == true) return min(view.width, view.height) / 2f
        val length = hypot(dx, dy)
        return min(view.width / 2f * length / abs(dx), view.height / 2f * length / abs(dy))
    }

    private fun comboAt(views: List<View>, x: Float, y: Float): View? =
        views.filter { it is HoldButton && comboPartner(it, x, y) != null }.minByOrNull { distance(it, x, y) }

    private fun cancelOwners(event: MotionEvent) {
        if (owners.isEmpty()) return
        val views = (owners.values + partners.values).distinct()
        owners.clear()
        partners.clear()
        for (view in views) {
            if (view is HoldButton) { view.cancelTouches(); continue }
            val cancel = MotionEvent.obtain(event.downTime, event.eventTime, MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
            try { view.dispatchTouchEvent(cancel) } finally { cancel.recycle() }
        }
    }

    internal fun updateStyle(style: InputSurfaceStyle, artwork: PadKit? = null) {
        if (surfaceStyle == style && this.artwork == artwork) return
        val relayout = surfaceStyle.hidden != style.hidden
        surfaceStyle = style
        this.artwork = artwork
        if (relayout) updateCustomLayout(requestedLayout)
        customCanvas?.let { canvas ->
            for (i in 0 until canvas.childCount) styleElement(canvas.getChildAt(i))
            canvas.invalidate()
        }
    }

    private fun styleElement(view: View) {
        val element = view.tag as InputSurfaceElement
        val kit = artwork
        view.contentDescription = if (view is HoldButton && kit != null && element.image.isEmpty() && element.showLabel && kit.native(element)) {
            kit.name(element.control)
        } else element.name
        view.alpha = surfaceStyle.opacity / 100f * element.opacity
        (view as? Surface)?.tint = surfaceStyle.tint
        view.invalidate()
    }

    fun updateCustomLayout(requested: List<InputSurfaceElement>) {
        requestedLayout = requested
        val layout = surfaceStyle.shown(requested)
        val sameElements = customLayout.map { it.copy(x = 0f, y = 0f, width = 1f, height = 1f) } == layout.map { it.copy(x = 0f, y = 0f, width = 1f, height = 1f) }
        customLayout = layout
        if (sameElements) customCanvas?.requestLayout() else {
            elementSources.forEach { it.close() }; elementSources.clear()
            owners.clear(); partners.clear(); content.removeAllViews(); renderCustom(pad)
        }
    }

    fun releaseInputs() {
        val now = android.os.SystemClock.uptimeMillis()
        val cancel = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
        try { cancelOwners(cancel) } finally { cancel.recycle() }
        customCanvas?.let { canvas -> for (i in 0 until canvas.childCount) (canvas.getChildAt(i) as? HoldButton)?.cancel() }
        forwardedPointers = 0
        elementSources.forEach { it.release() }
    }

    /** Presses a button as a finger would, for input from outside the screen; [holder] tells holds apart. */
    fun hold(elementId: String, holder: Int, held: Boolean, cancelled: Boolean = false): Boolean {
        val canvas = customCanvas ?: return false
        for (i in 0 until canvas.childCount) {
            val button = canvas.getChildAt(i) as? HoldButton ?: continue
            if ((button.tag as? InputSurfaceElement)?.id != elementId) continue
            button.press(-1 - holder, held, cancelled)
            return true
        }
        return false
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility != VISIBLE) releaseInputs()
    }

    private fun renderCustom(pad: PadBridge?) {
        artworkDpad = emptyList()
        crossDpads = emptyList()
        val canvas = object : ViewGroup(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val layout = customLayout
                val w = MeasureSpec.getSize(widthMeasureSpec)
                val h = MeasureSpec.getSize(heightMeasureSpec)
                setMeasuredDimension(w, h)
                for (i in layout.indices) getChildAt(i).measure(MeasureSpec.makeMeasureSpec((w * layout[i].width).toInt(), MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec((h * layout[i].height).toInt(), MeasureSpec.EXACTLY))
            }
            override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
                val layout = customLayout
                for (i in layout.indices) {
                    val e = layout[i]
                    val child = getChildAt(i)
                    val x = (width * e.x).toInt(); val y = (height * e.y).toInt()
                    child.layout(x, y, x + child.measuredWidth, y + child.measuredHeight)
                }
                updateArtworkDpad(this)
                updateCrossDpad(this)
            }

            override fun dispatchDraw(canvas: Canvas) {
                val kit = artwork
                if (kit != null && artworkDpad.isNotEmpty()) {
                    val alpha = (artworkDpad.first().alpha * 255f).toInt()
                    val saved = if (alpha == 255) canvas.save()
                        else canvas.saveLayerAlpha(artworkDpadBounds, alpha)
                    canvas.translate(artworkDpadBounds.left, artworkDpadBounds.top)
                    val held = artworkDpad.foldIndexed(0) { i, bits, button -> if (button.highlighted) bits or (1 shl i) else bits }
                    art.dpad(canvas, artworkDpadBounds.width(), artworkDpadBounds.height(), kit, held)
                    canvas.restoreToCount(saved)
                }
                super.dispatchDraw(canvas)
            }
        }
        canvas.clipChildren = customLayout.none { it.kind == InputElementKind.STICK && it.stickShape == InputStickShape.STICK && (classic(it) || it.adaptiveStick) }
        for (element in customLayout) {
            val source = pad?.let { InputSurfaceSource(it, inputRole, element).also { s -> elementSources += s } }
            canvas.addView(when (element.kind) {
                InputElementKind.STICK -> if (element.stickShape == InputStickShape.DPAD) DirectionPad(context, element, source)
                else StickView(context, element, source, element.floating, element.hideStickAtRest && pad != null)
                InputElementKind.TRACKPAD -> TrackpadView(context, element.control == InputControl.RIGHT_PAD, captioned = element.showLabel,
                    stock = element.id == "legacy:${element.control.id}", source = source)
                InputElementKind.DPAD -> DirectionPad(context, element, source)
                else -> HoldButton(context, element, source)
            }.apply { tag = element; styleElement(this); source?.onStateChanged = { postInvalidate() } })
        }
        content.addView(canvas, FrameLayout.LayoutParams(-1, -1))
        customCanvas = canvas
    }

    private fun updateArtworkDpad(canvas: ViewGroup) {
        val buttons = DIRECTIONS.mapNotNull { direction ->
            val index = customLayout.indexOfFirst { element ->
                element.control == direction && classic(element) && element.buttonShape == InputButtonShape.CIRCLE &&
                    element.name == direction.label && element.icon == 0 && element.image.isEmpty() &&
                    element.showLabel && !element.toggle && element.opacity == 1f && element.buttonStyle != InputButtonStyle.OUTLINE
            }
            canvas.getChildAt(index) as? HoldButton
        }
        val previous = artworkDpad
        artworkDpad = if (crossed(buttons, artworkDpadBounds)) buttons else emptyList()
        if (artworkDpad != previous) (previous + artworkDpad).forEach { it.invalidate() }
    }

    private fun updateCrossDpad(canvas: ViewGroup) {
        val buttons = (0 until canvas.childCount).map(canvas::getChildAt).filterIsInstance<HoldButton>()
        val (ups, rights, downs, lefts) = DIRECTIONS.map { direction -> buttons.filter { (it.tag as? InputSurfaceElement)?.control == direction } }
        crossDpads = ups.flatMap { up -> rights.flatMap { right -> downs.flatMap { down ->
            lefts.mapNotNull { left -> listOf(up, right, down, left).let { arms -> hole(arms)?.let { arms to it } } } } } }
    }

    private fun hole(buttons: List<HoldButton>): RectF? {
        val (up, right, down, left) = buttons
        val hole = RectF(left.right.toFloat(), up.bottom.toFloat(), right.left.toFloat(), down.top.toFloat())
        val across = max(up.left, down.left) to min(up.right, down.right)
        val along = max(left.top, right.top) to min(left.bottom, right.bottom)
        return hole.takeIf {
            !it.isEmpty && across.first < across.second && along.first < along.second &&
                across.first < it.right && across.second > it.left && along.first < it.bottom && along.second > it.top
        }
    }

    private fun crossTarget(x: Float, y: Float): HoldButton? {
        val first = crossDpads.firstOrNull()?.first?.first() ?: return null
        val hx = x - (originX(first) - first.left)
        val hy = y - (originY(first) - first.top)
        return crossDpads.filter { (arms, hole) -> arms.all { it.visibility == VISIBLE } && hole.contains(hx, hy) }
            .flatMap { it.first }.distinct().minByOrNull { arm ->
                hypot(max(max(arm.left - hx, hx - arm.right), 0f), max(max(arm.top - hy, hy - arm.bottom), 0f))
            }
    }

    private fun crossed(buttons: List<HoldButton>, bounds: RectF): Boolean {
        if (buttons.size != DIRECTIONS.size) return false
        val (up, right, down, left) = buttons
        val centerX = (left.left + right.right) / 2f
        val centerY = (up.top + down.bottom) / 2f
        if (kotlin.math.abs((up.left + up.right) / 2f - centerX) > 2f ||
            kotlin.math.abs((down.left + down.right) / 2f - centerX) > 2f ||
            kotlin.math.abs((left.top + left.bottom) / 2f - centerY) > 2f ||
            kotlin.math.abs((right.top + right.bottom) / 2f - centerY) > 2f ||
            up.bottom >= down.top || left.right >= right.left) return false
        bounds.set(left.left.toFloat(), up.top.toFloat(), right.right.toFloat(), down.bottom.toFloat())
        return true
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (pad != null && elementSources.isEmpty()) {
            owners.clear(); partners.clear(); content.removeAllViews()
            renderCustom(pad)
        }
    }

    override fun onDetachedFromWindow() {
        elementSources.forEach { it.close() }
        elementSources.clear()
        super.onDetachedFromWindow()
    }

    fun takesTouchAt(x: Float, y: Float): Boolean = elementAt(x, y) != null

    private fun elementAt(x: Float, y: Float): View? {
        val canvas = customCanvas ?: return null
        if (visibility != VISIBLE || x < 0f || y < 0f || x >= width || y >= height) return null
        val views = (canvas.childCount - 1 downTo 0).map(canvas::getChildAt).filter { it.visibility == VISIBLE }
        views.firstOrNull { !(it is StickView && it.adaptive) && hits(it, x, y, 0f) }?.let { return it }
        views.filter { it is HoldButton && hits(it, x, y, slack(it)) }.minByOrNull { distance(it, x, y) }?.let { return it }
        comboAt(views, x, y)?.let { return it }
        crossTarget(x, y)?.let { return it }
        if (views.any { it is HoldButton && hits(it, x, y, slack(it) + ADAPTIVE_CLEARANCE_PX) }) return null
        return views.filter { it is StickView && it.adaptive && it !in owners.values && (hits(it, x, y, 0f) || it.captures(x - originX(it), y - originY(it))) }
            .minByOrNull { distance(it, x, y) }
    }

    private fun hits(view: View, x: Float, y: Float, slack: Float): Boolean {
        val left = originX(view)
        val top = originY(view)
        if ((view as? HoldButton)?.round == true && slack > 0f) {
            val reach = min(view.width, view.height) / 2f + slack
            return hypot(x - left - view.width / 2f, y - top - view.height / 2f) <= reach
        }
        return x >= left - slack && x < left + view.width + slack && y >= top - slack && y < top + view.height + slack
    }

    private fun slack(view: View) = if ((view as? HoldButton)?.gamepad == true) min(view.width, view.height) / 2f * HIT_SLACK else 0f

    private fun distance(view: View, x: Float, y: Float): Float {
        val cx = originX(view) + ((view as? StickView)?.centreX() ?: (view.width / 2f))
        return hypot(x - cx, y - originY(view) - view.height / 2f)
    }

    private fun originX(view: View): Float {
        var x = 0f
        var at: View = view
        while (at !== this) { x += at.left - ((at.parent as? View)?.scrollX ?: 0); at = at.parent as? View ?: break }
        return x
    }

    private fun originY(view: View): Float {
        var y = 0f
        var at: View = view
        while (at !== this) { y += at.top - ((at.parent as? View)?.scrollY ?: 0); at = at.parent as? View ?: break }
        return y
    }

    private fun feedback(view: View, type: Int, click: Boolean = false) {
        val element = view.tag as? InputSurfaceElement
        if (ControllerPrefs.virtualHapticsEnabled(context) || haptics && element != null && VirtualHaptics.tuned(element, click))
            VirtualHaptics.playForElement(context, view, element, click = click, fallbackType = type)
        else if (haptics) view.performHapticFeedback(type)
    }

    private abstract class Surface(context: Context) : View(context) {
        var tint: Int? = null
        protected val density = resources.displayMetrics.density
        protected val rect = RectF()
        protected val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        protected val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        protected val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        protected val captionPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            color = TEXT_DIM
        }

        protected fun drawSurface(canvas: Canvas, lit: Boolean, shape: InputButtonShape = InputButtonShape.ROUNDED, classic: Boolean = false, outline: Boolean = false) {
            val inset = if (classic && tint != null) 0.75f * density else density
            rect.set(inset, inset, width - inset, height - inset)
            val radius = when (shape) { InputButtonShape.CIRCLE, InputButtonShape.PILL -> min(width, height) / 2f; InputButtonShape.RECTANGLE -> 2 * density; else -> CORNER * density }
            val color = tint
            if (classic && color != null) {
                val corner = if (shape == InputButtonShape.PILL) radius * 0.55f else radius
                if (!outline) {
                    fill.color = if (lit) shade(color, 160, 1f) else shade(color, 80, 0.12f)
                    canvas.drawRoundRect(rect, corner, corner, fill)
                }
                stroke.color = if (lit) light(color, 230, 0.7f) else light(color, 150, if (outline) 0.5f else 0.25f)
                stroke.strokeWidth = (if (lit) 2f else if (outline) 1.5f else 1.5f) * density
                canvas.drawRoundRect(rect, corner, corner, stroke)
                return
            }
            if (!outline) {
                fill.color = tint?.let { color -> (color and 0x00ffffff) or ((if (lit) 140 else 48) shl 24) } ?: if (lit) ACCENT_WASH else SURFACE
                canvas.drawRoundRect(rect, radius, radius, fill)
            }
            stroke.color = tint?.let { color -> (color and 0x00ffffff) or ((if (lit) 255 else if (outline) 210 else 160) shl 24) } ?: if (lit) ACCENT else if (outline) light(ACCENT, 190, 0.6f) else LINE
            stroke.strokeWidth = (if (lit) 2f else 1f) * density
            canvas.drawRoundRect(rect, radius, radius, stroke)
        }

        protected fun drawCircle(canvas: Canvas, x: Float, y: Float, radius: Float, fillColor: Int, strokeColor: Int) {
            fill.color = fillColor
            canvas.drawCircle(x, y, radius, fill)
            stroke.color = strokeColor
            stroke.strokeWidth = 1.5f * density
            canvas.drawCircle(x, y, radius, stroke)
        }

        protected fun drawKeyboard(canvas: Canvas, x: Float, y: Float, lit: Boolean) {
            val color = tint ?: return
            stroke.color = if (lit) light(color, 230, 0.7f) else light(color, 150, 0.25f)
            stroke.strokeWidth = 1.5f * density
            rect.set(x - 10 * density, y - 7 * density, x + 10 * density, y + 7 * density)
            canvas.drawRoundRect(rect, 2 * density, 2 * density, stroke)
            for (row in 0..1) for (col in 0..2) {
                val kx = x + (-6f + col * 5f) * density
                val ky = y + (-3f + row * 4f) * density
                canvas.drawLine(kx, ky, kx + 2 * density, ky, stroke)
            }
            canvas.drawLine(x - 5 * density, y + 4 * density, x + 5 * density, y + 4 * density, stroke)
        }

        protected fun textColor(lit: Boolean) = if (lit) Color.WHITE else tint?.let { light(it, 210, 0.75f) } ?: TEXT
    }

    private inner class HoldButton(context: Context, private val element: InputSurfaceElement, private val source: InputSurfaceSource?) : Surface(context) {
        private var down = false
        private val pointers = HashSet<Int>()
        val control get() = element.control
        val round get() = element.buttonShape == InputButtonShape.CIRCLE
        val gamepad get() = round || element.buttonShape == InputButtonShape.PILL
        private val symbol = InputButtonIcons.drawable(context, element.icon)
        private val bitmap = InputButtonImages.file(context, element.image)?.let { file ->
            val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.path, size)
            val options = BitmapFactory.Options().apply {
                while (size.outWidth / inSampleSize.coerceAtLeast(1) > 512 || size.outHeight / inSampleSize.coerceAtLeast(1) > 512)
                    inSampleSize = inSampleSize.coerceAtLeast(1) * 2
            }
            if (file.isFile) BitmapFactory.decodeFile(file.path, options) else null
        }
        private val imageRect = RectF()

        val highlighted get() = if (element.toggle) source?.latched == true else down

        override fun onDraw(canvas: Canvas) {
            val lit = highlighted
            val classic = classic(element)
            val kit = artwork
            if (kit != null && element.image.isEmpty() && element.showLabel && element.buttonStyle != InputButtonStyle.OUTLINE) {
                if (this in artworkDpad) return
                if (element.id == "builtin:keyboard" && element.icon == InputButtonIcons.KEYBOARD) {
                    art.system(canvas, width.toFloat(), height.toFloat(), PadArt.Shape.ROUND, PadArt.Icon.KEYBOARD, lit)
                    return
                }
                if (kit.native(element) && art.button(canvas, width, height, element.control, kit, lit)) return
            }
            drawSurface(canvas, lit, element.buttonShape, classic, element.buttonStyle == InputButtonStyle.OUTLINE)
            val cx = width / 2f
            labelPaint.color = if (classic && tint != null) textColor(lit) else if (lit) ACCENT else TEXT
            bitmap?.let {
                val scale = min(width * .84f / it.width, height * .84f / it.height)
                imageRect.set(cx - it.width * scale / 2, (height - it.height * scale) / 2,
                    cx + it.width * scale / 2, (height + it.height * scale) / 2)
                canvas.drawBitmap(it, null, imageRect, labelPaint)
                return
            }
            if (classic && element.id == "builtin:keyboard" && element.icon == InputButtonIcons.KEYBOARD) { drawKeyboard(canvas, cx, height / 2f, lit); return }
            if (element.icon != 0 && InputButtonIcons.draw(canvas, element.icon, cx, height / 2f, min(width, height) * .68f, labelPaint, symbol)) return
            if (!element.showLabel) return
            labelPaint.style = Paint.Style.FILL
            if (classic && element.name == element.control.label) {
                val radius = min(width, height) / 2f
                val direction = DIRECTIONS.indexOf(element.control)
                if (direction >= 0) { drawArrow(canvas, cx, height / 2f, radius * .34f, direction, labelPaint); return }
                val glyph = glyph(element.control)
                labelPaint.textSize = when {
                    element.buttonShape == InputButtonShape.PILL -> height / 2f * 0.8f
                    glyph.length > 2 -> 11 * density
                    else -> radius * if (glyph.length == 2) 0.62f else 0.85f
                }
                canvas.drawText(glyph, cx, height / 2f + labelPaint.textSize * .35f, labelPaint)
                return
            }
            labelPaint.textSize = min(height * .3f, 30 * density)
            val labelWidth = labelPaint.measureText(element.name)
            if (labelWidth > width * .84f) labelPaint.textSize *= width * .84f / labelWidth
            canvas.drawText(element.name, cx, height / 2f + labelPaint.textSize * .35f, labelPaint)
        }

        fun press(pointer: Int, pressed: Boolean, cancelled: Boolean = false) {
            if (pressed) pointers.add(pointer) else pointers.remove(pointer)
            set(pointers.isNotEmpty(), cancelled, touch = pointer >= 0)
        }

        fun cancel() { pointers.clear(); set(false, cancelled = true); source?.release() }

        fun cancelTouches() {
            pointers.removeAll { it >= 0 }
            if (pointers.isEmpty()) cancel()
        }

        override fun onDetachedFromWindow() { cancel(); super.onDetachedFromWindow() }

        private fun set(pressed: Boolean, cancelled: Boolean = false, touch: Boolean = true) {
            if (down == pressed) return
            down = pressed
            if (pressed && touch) feedback(this, HapticFeedbackConstants.VIRTUAL_KEY)
            val taken = onInput?.invoke(element, if (pressed) 1f else 0f, 0f, cancelled) == true
            if (!pressed && cancelled) source?.cancel() else if (!taken) source?.update(if (pressed) 1f else 0f)
            invalidate()
            if (artwork != null && this in artworkDpad) customCanvas?.invalidate()
        }
    }

    private inner class TrackpadView(context: Context, private val right: Boolean, private val captioned: Boolean,
        private val stock: Boolean,
        private val source: InputSurfaceSource? = null) : Surface(context) {
        private var gestureX = 0f
        private var gestureY = 0f
        private val mouse = TouchpadGestures(ViewConfiguration.get(context).scaledTouchSlop.toFloat(), object : PointerGestures.Listener {
            override fun onMove(x: Float, y: Float) {
                val span = min(width, height).coerceAtLeast(1)
                source?.pointerDelta(2 * (x - gestureX) / span, 2 * (y - gestureY) / span)
                gestureX = x; gestureY = y
            }
            override fun onButton(button: Int, pressed: Boolean, x: Float, y: Float) { source?.gestureButton(button, pressed) }
            override fun onWheel(steps: Int) { source?.gestureWheel(steps) }
            override fun onLongPress() { feedback(this@TrackpadView, HapticFeedbackConstants.LONG_PRESS, click = true) }
        }).apply { bounds = RectF(-1e9f, -1e9f, 1e9f, 1e9f) }

        private var touching = false
        private var clicked = false
        private var fingerX = 0f
        private var fingerY = 0f
        private val guide = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = GUIDE }
        private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ACCENT }
        private val glow = Paint(Paint.ANTI_ALIAS_FLAG)

        override fun onDraw(canvas: Canvas) {
            if (!captioned || stock && artwork?.steam == true) {
                art.trackpad(canvas, width.toFloat(), height.toFloat(), touching || clicked, fingerX, fingerY)
                return
            }
            drawSurface(canvas, clicked)
            val cx = width / 2f
            val cy = height / 2f
            guide.strokeWidth = density
            val reach = (min(width, height) / 2f - 24 * density).coerceAtLeast(0f)
            canvas.drawCircle(cx, cy, reach, guide)
            canvas.drawCircle(cx, cy, reach / 2f, guide)
            canvas.drawLine(cx - reach, cy, cx + reach, cy, guide)
            canvas.drawLine(cx, cy - reach, cx, cy + reach, guide)
            captionPaint.textSize = 12 * density
            captionPaint.color = if (touching) ACCENT else TEXT_DIM
            canvas.drawText((contentDescription?.toString() ?: if (right) context.getString(R.string.deck_right_trackpad) else context.getString(R.string.deck_left_trackpad)).uppercase(), cx, 28 * density, captionPaint)
            if (touching) {
                val radius = 56 * density
                glow.shader = RadialGradient(fingerX, fingerY, radius, ACCENT_GLOW, Color.TRANSPARENT, Shader.TileMode.CLAMP)
                canvas.drawCircle(fingerX, fingerY, radius, glow)
                canvas.drawCircle(fingerX, fingerY, (if (clicked) 16 else 12) * density, dot)
            }
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (source?.mouseGestures == true) {
                if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                    gestureX = 0f; gestureY = 0f; mouse.place(0f, 0f)
                    source.gestureContact(true)
                }
                val cancelled = event.actionMasked == MotionEvent.ACTION_CANCEL || event.flags and MotionEvent.FLAG_CANCELED != 0
                touching = event.actionMasked != MotionEvent.ACTION_UP && event.actionMasked != MotionEvent.ACTION_CANCEL
                fingerX = event.x; fingerY = event.y
                mouse.onTouch(event)
                if (!touching) {
                    if (cancelled) {
                        clicked = false
                        source.release()
                    } else {
                        source.gestureContact(false)
                    }
                }
                invalidate()
                return true
            }
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    touch(event.getX(0), event.getY(0), down = true)
                    click(event.pointerCount > 1)
                }
                MotionEvent.ACTION_MOVE -> {
                    touch(event.getX(0), event.getY(0))
                    click(event.pointerCount > 1)
                }
                MotionEvent.ACTION_POINTER_DOWN -> click(true)
                MotionEvent.ACTION_POINTER_UP -> {
                    val stays = if (event.actionIndex == 0) 1 else 0
                    touch(event.getX(stays), event.getY(stays), reanchor = true)
                    click(event.pointerCount - 1 > 1)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    click(false)
                    touching = false
                    val cancelled = event.actionMasked == MotionEvent.ACTION_CANCEL || event.flags and MotionEvent.FLAG_CANCELED != 0
                    if (cancelled) source?.release() else source?.update(0f, 0f, false)
                    invalidate()
                }
            }
            return true
        }

        override fun onDetachedFromWindow() {
            touching = false
            clicked = false
            mouse.cancel()
            source?.release()
            super.onDetachedFromWindow()
        }

        private fun touch(x: Float, y: Float, down: Boolean = false, reanchor: Boolean = false) {
            val prevX = fingerX
            val prevY = fingerY
            val wasTouching = touching
            fingerX = x.coerceIn(0f, width.toFloat())
            fingerY = y.coerceIn(0f, height.toFloat())
            touching = true
            if (source?.pointer == true) {
                if (down || !wasTouching) source.gestureContact(true)
                else if (!reanchor) {
                    val dx = fingerX - prevX
                    val dy = fingerY - prevY
                    if (dx != 0f || dy != 0f) {
                        val span = min(width, height).coerceAtLeast(1)
                        source.pointerDelta(2 * dx / span, 2 * dy / span)
                    }
                }
            } else {
                val xAxis = (fingerX - width / 2f) / (width / 2f).coerceAtLeast(1f)
                val yAxis = -(fingerY - height / 2f) / (height / 2f).coerceAtLeast(1f)
                source?.update(xAxis, yAxis, true)
            }
            invalidate()
        }

        private fun click(down: Boolean) {
            if (clicked == down) return
            clicked = down
            if (down) feedback(this, HapticFeedbackConstants.VIRTUAL_KEY, click = true)
            source?.click(down)
            invalidate()
        }
    }

    private inner class StickView(context: Context, private val element: InputSurfaceElement, private val source: InputSurfaceSource? = null, private val floating: Boolean = true, private val hideWhenIdle: Boolean = false) : Surface(context) {
        private var touching = false
        private var clicking = false
        private var lastUp = 0L
        private var downAt = 0L
        private var downX = 0f
        private var downY = 0f
        private var travel = 0f
        private val tapSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
        private var originX = 0f
        private var originY = 0f
        private var knobX = 0f
        private var knobY = 0f
        private var drawnX = 0f
        private var drawnY = 0f
        private var atRim = false
        private val redraw = ThrottledRedraw(this, STICK_REDRAW_MS)
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val knob = Paint(Paint.ANTI_ALIAS_FLAG)

        val adaptive get() = element.adaptiveStick

        fun reach() = min(width, height) * if (classic(element)) CLASSIC_REACH else PANEL_REACH

        fun captures(x: Float, y: Float): Boolean {
            val cx = centreX()
            val dx = if (element.control == InputControl.LS) maxOf(0f, x - cx) else x - cx
            val limit = reach() * ADAPTIVE_REACH
            return dx * dx + (y - height / 2f) * (y - height / 2f) <= limit * limit
        }

        fun centreX() = when {
            !classic(element) || width <= height -> width / 2f
            element.control == InputControl.LS -> width - height / 2f
            else -> height / 2f
        }

        override fun onDraw(canvas: Canvas) {
            if (hideWhenIdle && !touching) return
            val cx = if (touching) originX else centreX()
            val cy = if (touching) originY else height / 2f
            val kit = artwork
            if (kit != null && classic(element)) {
                val radius = min(width, height) / 2f - 2f * density
                if (radius > 0f) {
                    art.stick(canvas, cx, cy, radius, kit, knobX, knobY, touching || clicking)
                    if (element.showLabel) {
                        labelPaint.color = TEXT
                        drawDirectionLabels(canvas, source, false, cx, cy, radius * .66f, radius * .34f, labelPaint)
                    }
                    return
                }
            }
            val color = tint
            if (classic(element) && color != null) {
                val radius = min(width, height) / 2f - 0.75f * density
                drawCircle(canvas, cx, cy, radius,
                    if (touching) shade(color, 160, 1f) else shade(color, 60, 0.12f), if (touching) light(color, 230, 0.7f) else light(color, 150, 0.25f))
                val knobRadius = radius * 0.46f
                drawCircle(canvas, cx + knobX, cy + knobY, knobRadius,
                    if (touching || clicking) shade(color, 160, 1f) else shade(color, 120, 0.35f), if (touching) light(color, 230, 0.7f) else light(color, 150, 0.25f))
                if (!element.showLabel) return
                labelPaint.color = textColor(touching)
                if (drawDirectionLabels(canvas, source, false, cx, cy, radius * 0.66f, radius * 0.34f, labelPaint)) return
                labelPaint.textSize = knobRadius * 0.8f
                val label = if (element.name == element.control.label) glyph(element.control) else element.name
                canvas.drawText(label, cx + knobX, cy + knobY + labelPaint.textSize * 0.35f, labelPaint)
                return
            }
            drawSurface(canvas, clicking)
            ring.strokeWidth = 2 * density
            ring.color = if (touching) ACCENT else LINE
            canvas.drawCircle(cx, cy, reach(), ring)
            knob.color = if (touching) ACCENT else KNOB
            canvas.drawCircle(cx + knobX, cy + knobY, reach() * 0.45f, knob)
            if (!element.showLabel) return
            labelPaint.color = if (touching) ACCENT else TEXT
            drawDirectionLabels(canvas, source, false, cx, cy, reach() * 1.32f, reach() * 0.68f, labelPaint)
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            val r = reach().coerceAtLeast(1f)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downAt = event.eventTime
                    downX = event.x
                    downY = event.y
                    travel = 0f
                    originX = if (floating) event.x else centreX()
                    originY = if (floating) event.y else height / 2f
                    touching = true
                    feedback(this, HapticFeedbackConstants.VIRTUAL_KEY)
                    if (lastUp != 0L && event.eventTime - lastUp < CLICK_MS) setClick(true)
                    follow(event.x, event.y, r, force = true)
                }
                MotionEvent.ACTION_MOVE -> follow(event.getX(0), event.getY(0), r)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    touching = false
                    atRim = false
                    val cancelled = event.actionMasked == MotionEvent.ACTION_CANCEL || event.flags and MotionEvent.FLAG_CANCELED != 0
                    travel = maxOf(travel, hypot(event.x - downX, event.y - downY))
                    lastUp = if (!clicking && !cancelled && event.eventTime - downAt <= STICK_TAP_MS && travel <= tapSlop) event.eventTime else 0L
                    setClick(false)
                    move(0f, 0f, 1f)
                }
            }
            return true
        }

        private fun follow(x: Float, y: Float, r: Float, force: Boolean = false) {
            travel = maxOf(travel, hypot(x - downX, y - downY))
            var dx = x - originX
            var dy = y - originY
            val length = hypot(dx, dy)
            val rim = length > r
            if (rim) { dx *= r / length; dy *= r / length }
            val reachedRim = rim && !atRim
            atRim = rim
            if (force || dx != knobX || dy != knobY) move(dx, dy, r, throttled = !force && !reachedRim, rim = rim)
        }

        private fun move(dx: Float, dy: Float, r: Float, throttled: Boolean = false, rim: Boolean = false) {
            knobX = dx
            knobY = dy
            if (onInput?.invoke(element, dx / r, dy / r, false) != true) source?.update(dx / r, dy / r)
            if (!throttled) {
                redraw.cancel()
                drawnX = dx
                drawnY = dy
                invalidate()
            } else if (rim || abs(dx - drawnX) >= MIN_STICK_MOVE_PX || abs(dy - drawnY) >= MIN_STICK_MOVE_PX) {
                drawnX = dx
                drawnY = dy
                redraw.request()
            }
        }

        private fun setClick(down: Boolean) {
            if (clicking == down) return
            clicking = down
            if (down) feedback(this, HapticFeedbackConstants.VIRTUAL_KEY, click = true)
            if (!down || blocksClicks?.invoke() != true) source?.click(down)
        }

        override fun onDetachedFromWindow() {
            setClick(false)
            if (knobX != 0f || knobY != 0f) move(0f, 0f, 1f)
            redraw.cancel()
            super.onDetachedFromWindow()
        }
    }

    private inner class DirectionPad(context: Context, private val element: InputSurfaceElement, private val source: InputSurfaceSource? = null) : Surface(context) {
        private var held = 0
        private var clicking = false
        private var lastUp = 0L
        private var downAt = 0L
        private var downX = 0f
        private var downY = 0f
        private var travel = 0f
        private val tapSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
        private val cross = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = KNOB }
        private val arm = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val arrow = Paint(Paint.ANTI_ALIAS_FLAG)
        private val silhouette = Path()
        private val armPaths = Array(4) { Path() }
        private var builtFor = 0 to 0
        private var builtStyle: InputDpadStyle? = null
        private var activePointer = -1
        private var tapBlocked = false
        private var gradient: LinearGradient? = null

        override fun onDraw(canvas: Canvas) {
            val size = min(width, height) * 0.86f
            val cx = width / 2f
            val cy = height / 2f
            val half = size / 2f
            val thick = size / 6f
            val color = tint
            if (builtFor != width to height || builtStyle != element.dpadStyle) {
                builtFor = width to height
                builtStyle = element.dpadStyle
                if (element.dpadStyle == InputDpadStyle.BUTTONS) {
                    buildButtons(cx, cy, half, thick)
                    gradient = null
                } else {
                    buildPath(cx, cy, half, thick)
                    gradient = LinearGradient(cx, cy - half, cx, cy + half, light(KNOB, 255, 0.14f), KNOB, Shader.TileMode.CLAMP)
                }
            }
            if (element.dpadStyle == InputDpadStyle.BUTTONS) {
                if (color != null) {
                    fill.color = shade(color, 80, 0.12f)
                    canvas.drawRect(cx - thick, cy - thick, cx + thick, cy + thick, fill)
                    stroke.color = light(color, 150, 0.25f)
                    stroke.strokeWidth = 1.5f * density
                    canvas.drawRect(cx - thick, cy - thick, cx + thick, cy + thick, stroke)
                    for (i in 0..3) {
                        val lit = held and (1 shl i) != 0
                        fill.color = if (lit) shade(color, 160, 1f) else shade(color, 80, 0.12f)
                        canvas.drawPath(armPaths[i], fill)
                        stroke.color = if (lit) light(color, 230, 0.7f) else light(color, 150, 0.25f)
                        stroke.strokeWidth = (if (lit) 2f else 1.5f) * density
                        canvas.drawPath(armPaths[i], stroke)
                    }
                } else {
                    arm.color = KNOB
                    canvas.drawRect(cx - thick, cy - thick, cx + thick, cy + thick, arm)
                    for (i in 0..3) canvas.drawPath(armPaths[i], arm)
                    arm.color = ACCENT
                    for (i in 0..3) if (held and (1 shl i) != 0) canvas.drawPath(armPaths[i], arm)
                }
                drawKeys(canvas, cx, cy, half, thick)
                return
            }
            if (color != null) {
                drawCircle(canvas, cx, cy, half + 2 * density,
                (color and 0x00ffffff) or (48 shl 24),
                light(color, 150, 0.25f))
                fill.color = shade(color, 80, 0.12f)
                canvas.drawPath(silhouette, fill)
                stroke.color = light(color, 150, 0.25f)
                stroke.strokeWidth = 1.5f * density
                canvas.drawPath(silhouette, stroke)
                arm.color = shade(color, 160, 1f)
                for (i in 0..3) if (held and (1 shl i) != 0) canvas.drawPath(armPaths[i], arm)
            } else {
                drawCircle(canvas, cx, cy, half + 2 * density, SURFACE, LINE)
                cross.shader = gradient
                canvas.drawPath(silhouette, cross)
                rim.strokeWidth = density
                rim.color = light(KNOB, 120, 0.3f)
                canvas.drawPath(silhouette, rim)
                arm.color = ACCENT
                for (i in 0..3) if (held and (1 shl i) != 0) canvas.drawPath(armPaths[i], arm)
            }
            drawKeys(canvas, cx, cy, half, thick)
        }

        private fun drawKeys(canvas: Canvas, cx: Float, cy: Float, half: Float, thick: Float) {
            if (!element.showLabel) return
            val labelColors: (Pair<Float, Float>) -> Int = fun(unit: Pair<Float, Float>): Int {
                val index = CARDINAL.indexOfFirst { it.first == unit.first && it.second == unit.second }
                val pressed = index >= 0 && (held and (1 shl index)) != 0
                if (tint == null) return if (pressed) ACCENT else TEXT
                return textColor(pressed)
            }
            labelPaint.color = if (tint != null) textColor(false) else TEXT
            if (drawDirectionLabels(canvas, source, element.dpadWays == InputDpadWays.FOUR, cx, cy, (half + thick) / 2f, thick * 1.7f, labelPaint, labelColors)) return
            val reach = (half + thick) / 2f
            for (i in 0..3) {
                val (ux, uy) = CARDINAL[i]
                arrow.color = if (held and (1 shl i) != 0) ON_ACCENT else TEXT_DIM
                drawArrow(canvas, cx + ux * reach, cy + uy * reach, thick * 0.55f, i, arrow)
            }
        }

        private fun buildPath(cx: Float, cy: Float, half: Float, thick: Float) {
            armPaths.forEach { it.rewind() }
            val outer = thick * 0.42f
            val inner = thick * 0.34f
            fun tip(l: Float, t: Float, r: Float, b: Float, start: Float) {
                rect.set(l, t, r, b)
                silhouette.arcTo(rect, start, 90f)
            }
            fun fillet(l: Float, t: Float, r: Float, b: Float, start: Float) {
                rect.set(l, t, r, b)
                silhouette.arcTo(rect, start, -90f)
            }
            silhouette.reset()
            silhouette.moveTo(cx - thick + outer, cy - half)
            silhouette.lineTo(cx + thick - outer, cy - half)
            tip(cx + thick - 2 * outer, cy - half, cx + thick, cy - half + 2 * outer, 270f)
            silhouette.lineTo(cx + thick, cy - thick - inner)
            fillet(cx + thick, cy - thick - 2 * inner, cx + thick + 2 * inner, cy - thick, 180f)
            silhouette.lineTo(cx + half - outer, cy - thick)
            tip(cx + half - 2 * outer, cy - thick, cx + half, cy - thick + 2 * outer, 270f)
            silhouette.lineTo(cx + half, cy + thick - outer)
            tip(cx + half - 2 * outer, cy + thick - 2 * outer, cx + half, cy + thick, 0f)
            silhouette.lineTo(cx + thick + inner, cy + thick)
            fillet(cx + thick, cy + thick, cx + thick + 2 * inner, cy + thick + 2 * inner, 270f)
            silhouette.lineTo(cx + thick, cy + half - outer)
            tip(cx + thick - 2 * outer, cy + half - 2 * outer, cx + thick, cy + half, 0f)
            silhouette.lineTo(cx - thick + outer, cy + half)
            tip(cx - thick, cy + half - 2 * outer, cx - thick + 2 * outer, cy + half, 90f)
            silhouette.lineTo(cx - thick, cy + thick + inner)
            fillet(cx - thick - 2 * inner, cy + thick, cx - thick, cy + thick + 2 * inner, 0f)
            silhouette.lineTo(cx - half + outer, cy + thick)
            tip(cx - half, cy + thick - 2 * outer, cx - half + 2 * outer, cy + thick, 90f)
            silhouette.lineTo(cx - half, cy - thick + outer)
            tip(cx - half, cy - thick, cx - half + 2 * outer, cy - thick + 2 * outer, 180f)
            silhouette.lineTo(cx - thick - inner, cy - thick)
            fillet(cx - thick - 2 * inner, cy - thick - 2 * inner, cx - thick, cy - thick, 90f)
            silhouette.lineTo(cx - thick, cy - half + outer)
            tip(cx - thick, cy - half, cx - thick + 2 * outer, cy - half + 2 * outer, 180f)
            silhouette.close()
            val ro = outer
            val ri = inner
            armPaths[0].addRoundRect(RectF(cx - thick, cy - half, cx + thick, cy - thick), floatArrayOf(ro, ro, ro, ro, ri, ri, ri, ri), Path.Direction.CW)
            armPaths[1].addRoundRect(RectF(cx + thick, cy - thick, cx + half, cy + thick), floatArrayOf(ri, ri, ro, ro, ro, ro, ri, ri), Path.Direction.CW)
            armPaths[2].addRoundRect(RectF(cx - thick, cy + thick, cx + thick, cy + half), floatArrayOf(ri, ri, ri, ri, ro, ro, ro, ro), Path.Direction.CW)
            armPaths[3].addRoundRect(RectF(cx - half, cy - thick, cx - thick, cy + thick), floatArrayOf(ro, ro, ri, ri, ri, ri, ro, ro), Path.Direction.CW)
        }

        private fun buildButtons(cx: Float, cy: Float, half: Float, thick: Float) {
            armPaths.forEach { it.rewind() }
            val r = 8 * density
            armPaths[0].addRoundRect(RectF(cx - thick, cy - half, cx + thick, cy - thick), r, r, Path.Direction.CW)
            armPaths[1].addRoundRect(RectF(cx + thick, cy - thick, cx + half, cy + thick), r, r, Path.Direction.CW)
            armPaths[2].addRoundRect(RectF(cx - thick, cy + thick, cx + thick, cy + half), r, r, Path.Direction.CW)
            armPaths[3].addRoundRect(RectF(cx - half, cy - thick, cx - thick, cy + thick), r, r, Path.Direction.CW)
        }

        private fun sectors(dx: Float, dy: Float): Int {
            if (hypot(dx, dy) < min(width, height) * 0.08f) return 0
            val degrees = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble()))
            return if (element.dpadWays == InputDpadWays.FOUR)
                intArrayOf(2, 4, 8, 1)[((degrees + 360 + 45) % 360 / 90).toInt()]
            else
                intArrayOf(2, 2 or 4, 4, 4 or 8, 8, 8 or 1, 1, 1 or 2)[((degrees + 360 + 22.5) % 360 / 45).toInt()]
        }

        private val fingers = LinkedHashMap<Int, Int>()

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            val index = if (activePointer >= 0) event.findPointerIndex(activePointer) else -1
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_POINTER_UP -> {
                    if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                        fingers.clear()
                        activePointer = event.getPointerId(0)
                        tapBlocked = false
                        downAt = event.eventTime; downX = event.x; downY = event.y; travel = 0f
                        if (lastUp != 0L && event.eventTime - lastUp < CLICK_MS) setClick(true)
                    } else if (index >= 0) trackTravel(event, index)
                    val lifted = if (event.actionMasked == MotionEvent.ACTION_POINTER_UP) event.actionIndex else -1
                    for (i in 0 until event.pointerCount) {
                        if (i == lifted) fingers.remove(event.getPointerId(i))
                        else fingers[event.getPointerId(i)] = sectors(event.getX(i) - width / 2f, event.getY(i) - height / 2f)
                    }
                    val bits = fingers.values.fold(0) { bits, finger -> bits or (finger and opposite(bits).inv()) }
                    if (lifted >= 0 && lifted == index) {
                        activePointer = fingers.keys.firstOrNull() ?: -1
                        tapBlocked = true
                        cancelClick()
                        if (bits == 0) cancelDirection() else set(bits)
                    } else set(bits)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val cancelled = event.actionMasked == MotionEvent.ACTION_CANCEL || event.flags and MotionEvent.FLAG_CANCELED != 0
                    if (index >= 0) trackTravel(event, index)
                    lastUp = if (element.hasClick && !clicking && !cancelled && !tapBlocked && event.eventTime - downAt <= STICK_TAP_MS && travel <= tapSlop) event.eventTime else 0L
                    if (cancelled) {
                        cancelClick()
                        cancelDirection()
                    } else {
                        setClick(false)
                        set(0)
                    }
                    fingers.clear()
                    activePointer = -1
                }
            }
            return true
        }

        private fun opposite(bits: Int) = (if (bits and 1 != 0) 4 else 0) or (if (bits and 4 != 0) 1 else 0) or
            (if (bits and 2 != 0) 8 else 0) or (if (bits and 8 != 0) 2 else 0)

        private fun trackTravel(event: MotionEvent, index: Int) {
            for (sample in 0 until event.historySize) {
                travel = maxOf(travel, hypot(event.getHistoricalX(index, sample) - downX, event.getHistoricalY(index, sample) - downY))
            }
            travel = maxOf(travel, hypot(event.getX(index) - downX, event.getY(index) - downY))
        }

        private fun set(bits: Int) {
            if (bits == held) return
            if (bits and held.inv() != 0) feedback(this, HapticFeedbackConstants.VIRTUAL_KEY)
            held = bits
            val x = (if (bits and 2 != 0) 1f else 0f) - (if (bits and 8 != 0) 1f else 0f)
            val y = (if (bits and 4 != 0) 1f else 0f) - (if (bits and 1 != 0) 1f else 0f)
            if (onInput?.invoke(element, x, y, false) != true) source?.update(x, y)
            invalidate()
        }

        private fun cancelDirection() {
            if (held == 0) return
            held = 0
            source?.cancel()
            onInput?.invoke(element, 0f, 0f, true)
            invalidate()
        }

        private fun setClick(down: Boolean) {
            if (clicking == down) return
            clicking = down
            if (down) feedback(this, HapticFeedbackConstants.VIRTUAL_KEY)
            if (!down || blocksClicks?.invoke() != true) source?.click(down)
        }

        private fun cancelClick() {
            if (!clicking) return
            clicking = false
            source?.cancelClick()
        }

        override fun onVisibilityChanged(changedView: View, visibility: Int) {
            super.onVisibilityChanged(changedView, visibility)
            if (visibility == VISIBLE) return
            lastUp = 0L
            fingers.clear()
            activePointer = -1
            cancelDirection()
            cancelClick()
        }

        override fun onDetachedFromWindow() {
            fingers.clear()
            activePointer = -1
            cancelDirection()
            cancelClick()
            super.onDetachedFromWindow()
        }
    }

    companion object {
        private const val CLICK_MS = 300L
        private const val STICK_TAP_MS = 200L
        private const val STICK_REDRAW_MS = 33L
        private const val MIN_STICK_MOVE_PX = 1f
        private const val CLASSIC_REACH = 0.5f
        private const val PANEL_REACH = 0.30f
        private const val HIT_SLACK = 0.25f
        private const val COMBO_REACH = 1.6f
        private const val COMBO_BAND = 0.5f
        private const val COMBO_GAP = 0.5f
        private val COMBO_NEIGHBOURS = mapOf(
            InputControl.UP to setOf(InputControl.LEFT, InputControl.RIGHT),
            InputControl.RIGHT to setOf(InputControl.UP, InputControl.DOWN),
            InputControl.DOWN to setOf(InputControl.RIGHT, InputControl.LEFT),
            InputControl.LEFT to setOf(InputControl.DOWN, InputControl.UP),
            InputControl.Y to setOf(InputControl.X, InputControl.B),
            InputControl.B to setOf(InputControl.Y, InputControl.A),
            InputControl.A to setOf(InputControl.B, InputControl.X),
            InputControl.X to setOf(InputControl.A, InputControl.Y),
        )
        private const val ADAPTIVE_CLEARANCE_PX = 5f
        private val ADAPTIVE_REACH = 1.4f * kotlin.math.sqrt(1.5f)


        private const val CORNER = 20f
        private const val CORNER_PILL = 22f
        private val ACCENT = Color.rgb(0x1A, 0x9F, 0xFF)
        private val ACCENT_WASH = Color.argb(0x2E, 0x1A, 0x9F, 0xFF)
        private val ACCENT_GLOW = Color.argb(0x66, 0x1A, 0x9F, 0xFF)
        private val ON_ACCENT = Color.rgb(0x03, 0x11, 0x1F)
        internal val SURFACE = Color.rgb(0x0A, 0x0B, 0x0D)
        internal val LINE = Color.rgb(0x26, 0x29, 0x2E)
        private val GUIDE = Color.rgb(0x16, 0x18, 0x1B)
        internal val TEXT = Color.rgb(0xF2, 0xF4, 0xF7)
        private val TEXT_DIM = Color.rgb(0x7A, 0x80, 0x8A)
        private val KNOB = Color.rgb(0x2A, 0x2D, 0x33)

        private fun classic(element: InputSurfaceElement) = (element.id == "legacy:${element.control.id}" || element.id == "builtin:keyboard") &&
            (element.buttonShape == InputButtonShape.CIRCLE || element.buttonShape == InputButtonShape.PILL)

        private val DIRECTIONS = listOf(InputControl.UP, InputControl.RIGHT, InputControl.DOWN, InputControl.LEFT)

        internal fun shade(tint: Int, alpha: Int, f: Float) =
            Color.argb(alpha, (Color.red(tint) * f).toInt(), (Color.green(tint) * f).toInt(), (Color.blue(tint) * f).toInt())

        internal fun light(tint: Int, alpha: Int, f: Float) = Color.argb(alpha, (Color.red(tint) + (255 - Color.red(tint)) * f).toInt(),
            (Color.green(tint) + (255 - Color.green(tint)) * f).toInt(), (Color.blue(tint) + (255 - Color.blue(tint)) * f).toInt())

        private fun glyph(control: InputControl) = when (control) {
            InputControl.LS -> "L"
            InputControl.RS -> "R"
            InputControl.SELECT -> "⧉"
            InputControl.START -> "☰"
            InputControl.GUIDE -> "◉"
            InputControl.QAM -> "⋯"
            else -> control.id.uppercase()
        }

        private val CARDINAL = listOf(0f to -1f, 1f to 0f, 0f to 1f, -1f to 0f)
        private val DIAGONAL = listOf(.7071f to -.7071f, .7071f to .7071f, -.7071f to .7071f, -.7071f to -.7071f)

        internal fun directionLabels(context: Context, action: InputAction.Directions?, cardinalOnly: Boolean): List<Pair<Pair<Float, Float>, String>> {
            if (action == null) return emptyList()
            val codes = listOf(action.up, action.right, action.down, action.left).zip(CARDINAL) +
                if (cardinalOnly) emptyList() else action.diagonals.orEmpty().zip(DIAGONAL)
            return codes.filter { it.first != 0 }.map { (code, unit) -> unit to pcKeyLabel(context, code) }
        }

        private fun View.drawDirectionLabels(canvas: Canvas, source: InputSurfaceSource?, cardinalOnly: Boolean, cx: Float, cy: Float,
            distance: Float, box: Float, paint: Paint, colorFor: ((Pair<Float, Float>) -> Int)? = null): Boolean {
            val labels = directionLabels(context, source?.directions, cardinalOnly)
            paint.style = Paint.Style.FILL
            for ((unit, text) in labels) {
                colorFor?.let { paint.color = it(unit) }
                paint.textSize = box * .6f
                val measured = paint.measureText(text)
                if (measured > box) paint.textSize *= box / measured
                canvas.drawText(text, cx + unit.first * distance, cy + unit.second * distance - (paint.ascent() + paint.descent()) / 2f, paint)
            }
            return labels.isNotEmpty()
        }

        private fun drawArrow(canvas: Canvas, x: Float, y: Float, size: Float, direction: Int, paint: Paint) {
            val (fx, fy) = when (direction) { 0 -> 0f to -1f; 1 -> 1f to 0f; 2 -> 0f to 1f; else -> -1f to 0f }
            val path = Path()
            path.moveTo(x + fx * size, y + fy * size)
            path.lineTo(x - fx * size * 0.7f - fy * size, y - fy * size * 0.7f + fx * size)
            path.lineTo(x - fx * size * 0.7f + fy * size, y - fy * size * 0.7f - fx * size)
            path.close()
            canvas.drawPath(path, paint)
        }

        internal fun dp(context: Context, value: Int): Int = (value * context.resources.displayMetrics.density + 0.5f).toInt()

        internal fun outline(context: Context, radius: Float, fill: Int) = GradientDrawable().apply {
            cornerRadius = radius * context.resources.displayMetrics.density
            setColor(fill)
            setStroke(dp(context, 1), LINE)
        }

        internal fun roundButton(context: Context, label: String, description: String, onClick: () -> Unit, wide: Boolean = false) =
            TextView(context).apply {
                text = label
                contentDescription = description
                textSize = if (wide) 13f else 20f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                letterSpacing = if (wide) 0.08f else 0f
                gravity = Gravity.CENTER
                setTextColor(TEXT)
                background = outline(context, CORNER_PILL, SURFACE)
                setPadding(if (wide) dp(context, 16) else 0, 0, if (wide) dp(context, 16) else 0, 0)
                minWidth = dp(context, 44)
                layoutParams = LinearLayout.LayoutParams(if (wide) LinearLayout.LayoutParams.WRAP_CONTENT else dp(context, 44), dp(context, 44))
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    onClick()
                }
            }

    }
}
