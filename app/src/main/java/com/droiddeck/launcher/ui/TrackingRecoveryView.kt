package com.droiddeck.launcher.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.widget.Button
import android.widget.FrameLayout
import androidx.compose.ui.graphics.toArgb
import com.droiddeck.launcher.R
import com.droiddeck.launcher.glasses.Glasses
import com.droiddeck.launcher.glasses.TrackingRecovery
import com.droiddeck.launcher.glasses.SpatialTracking
import kotlin.math.roundToInt

internal class TrackingRecoveryView(
    context: Context,
    private val onSettings: () -> Unit,
    private val onRetry: () -> Unit = { Glasses.retryPoseReads() },
    private val onRecenter: () -> Unit = { SpatialTracking.recenter(false) },
) : FrameLayout(context) {
    private var recovery: TrackingRecovery? = null
    private var stereo = false
    private var selectedAction = 0
    private var activation: Pair<Int, Int>? = null
    private var palette = Themes.current(context)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var blocks = emptyList<StaticLayout>()

    private val gaps = floatArrayOf(14f, 24f, 32f, 0f)
    private val eyes get() = if (stereo) 2 else 1
    private var scale = 1f
    private var cardHeight = 0f

    init {
        setWillNotDraw(false)
        visibility = GONE
        isClickable = true
        defaultFocusHighlightEnabled = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
    }

    fun update(state: TrackingRecovery?, stereo: Boolean, palette: Palette = Themes.current(context)) {
        val rebuild = recovery != state || this.stereo != stereo
        if (!rebuild && this.palette == palette) return
        recovery = state
        this.stereo = stereo
        this.palette = palette
        visibility = if (state == null) GONE else VISIBLE
        blocks = state?.let {
            val (title, body, help) = when (it) {
                TrackingRecovery.DISCONNECTED -> Triple(R.string.tracking_recovery_disconnected, R.string.tracking_recovery_connect, R.string.tracking_recovery_usb_help)
                TrackingRecovery.READ_ERROR -> Triple(R.string.tracking_recovery_lost, R.string.tracking_recovery_read_error, R.string.tracking_recovery_automatic)
                TrackingRecovery.RETRYING -> Triple(R.string.common_checking, R.string.tracking_recovery_stabilizing, R.string.tracking_recovery_automatic)
                TrackingRecovery.LOST -> Triple(R.string.tracking_recovery_lost, R.string.tracking_recovery_look, R.string.tracking_recovery_restart_help)
                TrackingRecovery.RECENTER -> Triple(R.string.tracking_recovery_recenter, R.string.tracking_recovery_recenter_steps, R.string.tracking_recovery_recenter_help)
                TrackingRecovery.STABILIZING -> Triple(R.string.tracking_recovery_stabilizing, R.string.tracking_recovery_hold, R.string.tracking_recovery_automatic)
            }
            val text = listOf(context.getString(R.string.glasses_head_tracking), context.getString(title), context.getString(body), context.getString(help))
            contentDescription = text.joinToString(". ")
            text.mapIndexed { index, value ->
                val ink = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                    textSize = floatArrayOf(16f, 38f, 24f, 19f)[index]
                    color = (when (index) { 0 -> palette.primary; 3 -> palette.onSurfaceVariant; else -> palette.onBackground }).toArgb()
                    typeface = if (index < 2) Typeface.create("sans-serif-medium", Typeface.NORMAL) else Typeface.create("sans-serif", Typeface.NORMAL)
                }
                StaticLayout.Builder.obtain(value, 0, value.length, ink, 660)
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL).setIncludePad(false).setLineSpacing(4f, 1f).build()
            }
        } ?: emptyList()
        if (state == null) contentDescription = null
        if (rebuild) {
            selectedAction = 0
            activation = null
            removeAllViews()
        }
        val actions = when (state) {
            TrackingRecovery.RECENTER -> listOf(R.string.glasses_phone_recenter to onRecenter)
            TrackingRecovery.READ_ERROR -> listOf(R.string.sync_failed_retry to onRetry, R.string.drawer_page_settings to onSettings)
            else -> emptyList()
        }
        repeat(eyes) { eye ->
            actions.forEachIndexed { index, (label, action) ->
                val button = if (rebuild) Button(context).apply {
                    setText(label)
                    isAllCaps = false
                    setPadding(0, 0, 0, 0)
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    if (eye > 0) importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
                    setOnClickListener { if (recovery == state && parent === this@TrackingRecoveryView) action() }
                    addView(this, LayoutParams(0, 0, Gravity.TOP or Gravity.LEFT))
                } else getChildAt(eye * actions.size + index) as Button
                val primary = index == 0
                val ink = if (primary) palette.onPrimary else palette.primary
                button.setTextColor(ink.toArgb())
                button.background = RippleDrawable(ColorStateList.valueOf(ink.copy(alpha = 0.18f).toArgb()),
                    GradientDrawable().apply {
                        setColor(palette.primary.copy(alpha = if (primary) 1f else 0.12f).toArgb())
                        cornerRadius = 1000f
                    }, null)
            }
        }
        requestLayout()
        invalidate()
    }

    fun navigate(event: KeyEvent) {
        val count = childCount / eyes
        if (count == 0) return
        val key = event.deviceId to event.keyCode
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_BUTTON_A -> {
                if (event.action == KeyEvent.ACTION_UP) {
                    if (activation != key) return
                    activation = null
                    if (!event.isCanceled) getChildAt(selectedAction).performClick()
                    return
                }
                if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount != 0) return
                activation = key
            }
            else -> {
                if (event.action != KeyEvent.ACTION_DOWN) return
                selectedAction = when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_UP -> (selectedAction - 1).coerceAtLeast(0)
                    KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_DOWN -> (selectedAction + 1).coerceAtMost(count - 1)
                    KeyEvent.KEYCODE_TAB -> (selectedAction + if (event.isShiftPressed) count - 1 else 1) % count
                    else -> return
                }
                activation = null
            }
        }
        getChildAt(selectedAction).requestFocusFromTouch()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val eyeWidth = MeasureSpec.getSize(widthMeasureSpec).toFloat() / eyes
        val height = MeasureSpec.getSize(heightMeasureSpec)
        val action = childCount > 0
        val textHeight = blocks.sumOf { it.height } + gaps.sum() + 80f + if (action) 28f else 0f
        val minButton = minOf(48f * resources.displayMetrics.density, height * 0.18f)
        scale = minOf(eyeWidth / 860f, height / (textHeight + 120f + if (action) 64f else 0f))
        if (action) scale = minOf(scale, (height - minButton) / (textHeight + 120f))
        val buttonHeight = if (action) maxOf(64f * scale, minButton) else 0f
        cardHeight = textHeight * scale + buttonHeight
        val columns = childCount / eyes
        for (index in 0 until childCount) {
            val button = getChildAt(index) as Button
            val eye = index / columns
            val column = index % columns
            val slot = 680f * scale / columns
            val size = minOf(26f * scale, buttonHeight * 0.44f)
            button.setTextSize(TypedValue.COMPLEX_UNIT_PX, size)
            val labelWidth = button.paint.measureText(button.text.toString())
            if (labelWidth > slot - 48f * scale && labelWidth > 0)
                button.setTextSize(TypedValue.COMPLEX_UNIT_PX, size * (slot - 48f * scale) / labelWidth)
            (button.layoutParams as LayoutParams).apply {
                width = (slot - 20f * scale).roundToInt()
                this.height = buttonHeight.roundToInt()
                leftMargin = (eye * eyeWidth + (eyeWidth - 660f * scale) / 2f + column * slot).roundToInt()
                topMargin = ((MeasureSpec.getSize(heightMeasureSpec) + cardHeight) / 2f - 40f * scale - buttonHeight).roundToInt()
            }
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (recovery == null) return
        canvas.drawColor(palette.background.toArgb())
        if (scale <= 0f) return
        val eyeWidth = width.toFloat() / eyes
        val cardHeight = this.cardHeight / scale
        repeat(eyes) { eye ->
            val saved = canvas.save()
            canvas.clipRect(eye * eyeWidth, 0f, (eye + 1) * eyeWidth, height.toFloat())
            canvas.translate(eye * eyeWidth + (eyeWidth - 740f * scale) / 2f, (height - cardHeight * scale) / 2f)
            canvas.scale(scale, scale)
            paint.style = Paint.Style.FILL; paint.color = palette.surface.toArgb()
            canvas.drawRoundRect(0f, 0f, 740f, cardHeight, 24f, 24f, paint)
            paint.style = Paint.Style.STROKE; paint.strokeWidth = 1.5f; paint.color = palette.line.toArgb()
            canvas.drawRoundRect(0f, 0f, 740f, cardHeight, 24f, 24f, paint)
            canvas.translate(40f, 40f)
            blocks.forEachIndexed { index, block ->
                block.draw(canvas)
                canvas.translate(0f, block.height + gaps[index])
            }
            canvas.restoreToCount(saved)
        }
    }
}
