package com.droiddeck.launcher.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.view.View
import android.widget.FrameLayout
import com.droiddeck.launcher.input.AirTrigger
import java.util.EnumSet

@SuppressLint("ViewConstructor")
class AirTriggerGlow(context: Context) : View(context) {
    private val lit = EnumSet.noneOf(AirTrigger::class.java)
    private val paint = Paint()
    private val density = resources.displayMetrics.density

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        val top = TOP_DP * density
        paint.shader = LinearGradient(0f, top, 0f, top + HEIGHT_DP * density,
            intArrayOf(RED, RED, Color.argb(150, 230, 23, 57), Color.argb(60, 230, 23, 57), Color.argb(0, 230, 23, 57)),
            floatArrayOf(0f, 0.04f, 0.05f, 0.4f, 1f), Shader.TileMode.CLAMP)
    }

    fun show(trigger: AirTrigger, on: Boolean) {
        if (if (on) lit.add(trigger) else lit.remove(trigger)) invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val width = WIDTH_DP * density
        val margin = SIDE_DP * density
        val top = TOP_DP * density
        for (trigger in lit) {
            val left = if (trigger == AirTrigger.LEFT) margin else this.width - margin - width
            canvas.drawRect(left, top, left + width, top + HEIGHT_DP * density, paint)
        }
    }

    private companion object {
        // Game Space's tgk_*_top_pressed images and their landscape placement on a 2688 x 1216 RedMagic screen.
        const val WIDTH_DP = 78f
        const val HEIGHT_DP = 33f
        const val SIDE_DP = 37f
        const val TOP_DP = 2f
        val RED = Color.rgb(230, 23, 57)
    }
}
