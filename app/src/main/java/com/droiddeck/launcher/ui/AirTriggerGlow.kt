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
import java.util.EnumMap
import java.util.EnumSet

@SuppressLint("ViewConstructor")
class AirTriggerGlow(context: Context) : View(context) {
    private val lit = EnumSet.noneOf(AirTrigger::class.java)
    private val density = resources.displayMetrics.density
    private val paints = EnumMap<AirTrigger, Paint>(AirTrigger::class.java)

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        val top = TOP_DP * density
        for ((trigger, look) in mapOf(AirTrigger.LEFT to LEFT, AirTrigger.RIGHT to RIGHT)) {
            val (color, fade) = look
            paints[trigger] = Paint().apply {
                shader = LinearGradient(0f, top, 0f, top + HEIGHT_DP * density,
                    fade.map { Color.argb(it, Color.red(color), Color.green(color), Color.blue(color)) }.toIntArray(),
                    STOPS, Shader.TileMode.CLAMP)
            }
        }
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
            canvas.drawRect(left, top, left + width, top + HEIGHT_DP * density, paints.getValue(trigger))
        }
    }

    private companion object {
        // Game Space's tgk_*_top_pressed images and their landscape placement on a 2688 x 1216 RedMagic screen.
        const val WIDTH_DP = 78f
        const val HEIGHT_DP = 33f
        const val SIDE_DP = 37f
        const val TOP_DP = 2f
        val STOPS = floatArrayOf(0f, 0.04f, 0.05f, 0.2f, 0.4f, 0.6f, 0.8f, 1f)
        val LEFT = Color.rgb(230, 23, 57) to listOf(255, 255, 150, 102, 55, 36, 18, 0)
        val RIGHT = Color.rgb(23, 91, 230) to listOf(255, 255, 151, 94, 41, 27, 14, 0)
    }
}
