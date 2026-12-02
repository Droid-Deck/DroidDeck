package com.droiddeck.launcher.input

import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import kotlin.math.abs
import kotlin.math.hypot

class TouchpadGestures(
    private val slopPx: Float,
    private val listener: PointerGestures.Listener,
    private val holdDrags: Boolean = true,
) {
    var x = 0f
        private set
    var y = 0f
        private set
    var bounds: android.graphics.RectF = android.graphics.RectF(0f, 0f, 1f, 1f)
    var sensitivity = 1.15f
    var desktop = false
    var clicks = true
        set(value) {
            if (field != value) lastTapAt = 0L
            field = value
        }

    private val handler = Handler(Looper.getMainLooper())
    private var lastX = 0f
    private var lastY = 0f
    private var downAt = 0L
    private var lastTapAt = 0L
    private var travelled = 0f
    private var dragging = false
    private var held = false
    private var secondDownAt = 0L
    private var secondWasTap = false
    private var pressed = false
    private var twoFingers = false
    private var scrollAnchorX = 0f
    private var scrollAnchorY = 0f
    private var fingers = 0
    private var pinching = false
    private var pinchSpan = 0f
    private var pinchCenterX = 0f
    private var pinchCenterY = 0f
    private var scrolled = false
    private var anchorId = -1
    private var anchorStartX = 0f
    private var anchorStartY = 0f
    private var moverId = -1
    private var moverStartX = 0f
    private var moverStartY = 0f
    private var moverLastX = 0f
    private var moverLastY = 0f
    private var holdDrag = false
    private var scrollLocked = false
    private var clicked = 0
    private val longPress = Runnable {
        held = true
        dragging = true
        listener.onLongPress()
        press(PointerGestures.BTN_LEFT)
    }
    private val clickUp = Runnable { releaseClick() }
    private val actions = GestureActionExecutor(object : GestureActionExecutor.Output {
        override fun key(code: Int, down: Boolean) = listener.onKey(code, down)
        override fun button(code: Int, down: Boolean) = listener.onButton(code, down, x, y)
        override fun keyboard() = listener.onKeyboard()
    })
    private val multi = MultiFingerInput(slopPx, object : MultiFingerInput.Output {
        override fun cancelLower() = cancelLowerInput()
        override fun click(action: String) {
            if (action != TouchGestureConfig.ACTION_SHOW_KEYBOARD || !listener.onThreeFingerTap())
                actions.click(action)
        }
        override fun hold(action: String, down: Boolean) = actions.hold(action, down)
        override fun swipeBegin(fingers: Int) = listener.onSwipeBegin(fingers)
        override fun swipeUpdate(dx: Float, dy: Float) = listener.onSwipeUpdate(dx, dy)
        override fun swipeEnd(cancelled: Boolean) = listener.onSwipeEnd(cancelled)
    })

    fun configure(config: TouchGestureConfig) {
        cancel()
        multi.configure(config)
    }

    private fun press(button: Int) {
        if (clicks) listener.onButton(button, true, x, y)
    }

    private fun click(button: Int) {
        releaseClick()
        if (!clicks) return
        listener.onButton(button, true, x, y)
        clicked = button
        handler.postDelayed(clickUp, TouchTiming.CLICK_MS)
    }

    private fun releaseClick() {
        handler.removeCallbacks(clickUp)
        if (clicked != 0) listener.onButton(clicked, false, x, y)
        clicked = 0
    }

    fun cancel() {
        multi.cancel()
        actions.cancel()
        cancelLowerInput()
    }

    private fun cancelLowerInput() {
        endGestures(true)
        handler.removeCallbacks(longPress)
        releaseClick()
        if (dragging) listener.onButton(PointerGestures.BTN_LEFT, false, x, y)
        dragging = false
        held = false
        holdDrag = false
        scrollLocked = false
        anchorId = -1
        moverId = -1
        lastTapAt = 0L
        twoFingers = false
        fingers = 0
    }

    private fun endGestures(cancelled: Boolean) {
        if (desktop && scrolled) listener.onScrollEnd()
        if (pinching) listener.onPinchEnd(cancelled)
        scrolled = false
        pinching = false
    }

    fun buttonPressed() {
        pressed = true
        handler.removeCallbacks(longPress)
        releaseClick()
        travelled = slopPx + 1f
        secondWasTap = false
        lastTapAt = 0L
    }

    fun place(px: Float, py: Float) {
        x = px.coerceIn(bounds.left, bounds.right)
        y = py.coerceIn(bounds.top, bounds.bottom)
    }

    private fun trackMove(px: Float, py: Float) {
        val dx = px - lastX
        val dy = py - lastY
        lastX = px; lastY = py
        travelled += abs(dx) + abs(dy)
        if (travelled > slopPx) {
            handler.removeCallbacks(longPress)
            val speed = abs(dx) + abs(dy)
            val gain = sensitivity * (1f + minOf(speed / 40f, 1.5f))
            place(x + dx * gain, y + dy * gain)
            listener.onMove(x, y)
        }
    }

    fun onTouch(event: MotionEvent): Boolean {
        if (multi.onTouch(event, scrolled || pinching || dragging || holdDrag)) return true
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                endGestures(true)
                releaseClick()
                lastX = event.x; lastY = event.y
                downAt = event.eventTime
                travelled = 0f; held = false; twoFingers = false; scrolled = false; secondWasTap = false; pressed = false
                fingers = 1; pinching = false
                anchorId = event.getPointerId(0); moverId = -1; holdDrag = false; scrollLocked = false
                if (clicks && event.eventTime - lastTapAt < TouchTiming.DOUBLE_TAP_MS) {
                    dragging = true
                    press(PointerGestures.BTN_LEFT)
                } else {
                    dragging = false
                    if (clicks && holdDrags) handler.postDelayed(longPress, TouchTiming.HOLD_MS)
                }
                return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                handler.removeCallbacks(longPress)
                fingers = maxOf(fingers, event.pointerCount)
                val i = event.actionIndex
                if (moverId == -1 && event.getPointerId(i) != anchorId) {
                    moverId = event.getPointerId(i)
                    moverStartX = event.getX(i); moverStartY = event.getY(i)
                    moverLastX = moverStartX; moverLastY = moverStartY
                    event.findPointerIndex(anchorId).takeIf { it >= 0 }?.let {
                        anchorStartX = event.getX(it); anchorStartY = event.getY(it)
                    }
                }
                if (holdDrag) return true
                twoFingers = true
                secondDownAt = event.eventTime
                secondWasTap = !pressed
                scrollAnchorX = (event.getX(0) + event.getX(1)) / 2f
                scrollAnchorY = (event.getY(0) + event.getY(1)) / 2f
                pinchSpan = span(event)
                pinchCenterX = scrollAnchorX
                pinchCenterY = scrollAnchorY
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val ai = event.findPointerIndex(anchorId)
                val mi = if (moverId == -1) -1 else event.findPointerIndex(moverId)
                if (ai >= 0 && mi >= 0) {
                    val mx = event.getX(mi); val my = event.getY(mi)
                    if (holdDrags && !holdDrag && !scrolled && !scrollLocked) {
                        val anchorMoved = abs(event.getX(ai) - anchorStartX) + abs(event.getY(ai) - anchorStartY)
                        val moverMoved = abs(mx - moverStartX) + abs(my - moverStartY)
                        if (anchorMoved >= slopPx) {
                            scrollLocked = true
                        } else if (moverMoved > slopPx * HOLD_DRAG_MOVER_SLOPS && anchorMoved < slopPx * HOLD_DRAG_ANCHOR_SLOPS) {
                            holdDrag = true
                            secondWasTap = false
                            if (!dragging) {
                                dragging = true
                                press(PointerGestures.BTN_LEFT)
                            }
                        }
                    }
                    if (holdDrag) {
                        val dx = mx - moverLastX
                        val dy = my - moverLastY
                        moverLastX = mx; moverLastY = my
                        val speed = abs(dx) + abs(dy)
                        val gain = sensitivity * (1f + minOf(speed / 40f, 1.5f))
                        place(x + dx * gain, y + dy * gain)
                        listener.onMove(x, y)
                        return true
                    }
                } else if (holdDrag) {
                    return true
                }
                if (twoFingers && event.pointerCount >= 2 && desktop) {
                    val span = span(event)
                    if (!scrolled && !pinching && abs(span - pinchSpan) > slopPx * PINCH_SLOPS) {
                        pinching = true
                        secondWasTap = false
                        listener.onPinchBegin(2)
                    }
                    if (pinching) {
                        val cx = (event.getX(0) + event.getX(1)) / 2f
                        val cy = (event.getY(0) + event.getY(1)) / 2f
                        if (pinchSpan > 0f) listener.onPinchUpdate(cx - pinchCenterX, cy - pinchCenterY, span / pinchSpan)
                        pinchCenterX = cx
                        pinchCenterY = cy
                        return true
                    }
                    val midX = (event.getX(0) + event.getX(1)) / 2f
                    val midY = (event.getY(0) + event.getY(1)) / 2f
                    val dx = scrollAnchorX - midX
                    val dy = scrollAnchorY - midY
                    if (scrolled || abs(dx) + abs(dy) > slopPx) {
                        listener.onScroll(dx, dy)
                        scrollAnchorX = midX; scrollAnchorY = midY
                        scrolled = true
                        secondWasTap = false
                    }
                    return true
                }
                if (twoFingers && event.pointerCount >= 2) {
                    val mid = (event.getY(0) + event.getY(1)) / 2f
                    val dy = mid - scrollAnchorY
                    val steps = (dy / TouchTiming.SCROLL_STEP_PX).toInt()
                    if (steps != 0) {
                        listener.onWheel(-steps)
                        scrollAnchorY += steps * TouchTiming.SCROLL_STEP_PX
                        scrolled = true
                        secondWasTap = false
                    }
                    return true
                }
                for (h in 0 until event.historySize)
                    trackMove(event.getHistoricalX(0, h), event.getHistoricalY(0, h))
                trackMove(event.x, event.y)
                return true
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val gone = event.getPointerId(event.actionIndex)
                if (holdDrag) {
                    if (gone == anchorId) {
                        listener.onButton(PointerGestures.BTN_LEFT, false, x, y)
                        dragging = false; holdDrag = false; twoFingers = false
                        anchorId = moverId; moverId = -1
                        event.findPointerIndex(anchorId).takeIf { it >= 0 }?.let {
                            lastX = event.getX(it); lastY = event.getY(it)
                        }
                        travelled = slopPx + 1f
                    } else if (gone == moverId) {
                        moverId = -1
                    }
                    return true
                }
                if (gone == moverId) moverId = -1
                if (gone == anchorId) {
                    anchorId = event.getPointerId(if (event.actionIndex == 0) 1 else 0)
                }
                event.findPointerIndex(anchorId).takeIf { it >= 0 && it != event.actionIndex }?.let {
                    lastX = event.getX(it); lastY = event.getY(it)
                }
                if (event.pointerCount == 2) endGestures(false)
                if (twoFingers && secondWasTap && event.eventTime - secondDownAt < TouchTiming.TAP_MS && !scrolled) {
                    click(PointerGestures.BTN_RIGHT)
                    secondWasTap = false
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                handler.removeCallbacks(longPress)
                val cancelled = event.actionMasked == MotionEvent.ACTION_CANCEL
                val hadGesture = scrolled || pinching
                endGestures(cancelled)
                when {
                    dragging -> listener.onButton(PointerGestures.BTN_LEFT, false, x, y)
                    twoFingers -> {
                        if (secondWasTap && !hadGesture && !cancelled && event.eventTime - downAt < TouchTiming.TAP_MS * 2) {
                            click(PointerGestures.BTN_RIGHT)
                        }
                    }
                    !cancelled && travelled <= slopPx && event.eventTime - downAt < TouchTiming.TAP_MS -> {
                        click(PointerGestures.BTN_LEFT)
                        lastTapAt = event.eventTime
                    }
                }
                dragging = false; held = false; twoFingers = false
                holdDrag = false; scrollLocked = false; anchorId = -1; moverId = -1
                pinching = false; fingers = 0
                return true
            }
        }
        return false
    }

    private fun span(event: MotionEvent): Float =
        if (event.pointerCount < 2) 0f else hypot(event.getX(0) - event.getX(1), event.getY(0) - event.getY(1))

    companion object {
        private const val PINCH_SLOPS = 3f
        private const val HOLD_DRAG_MOVER_SLOPS = 2f
        private const val HOLD_DRAG_ANCHOR_SLOPS = 0.5f
    }
}
