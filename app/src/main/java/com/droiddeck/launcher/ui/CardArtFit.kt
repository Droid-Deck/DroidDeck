package com.droiddeck.launcher.ui

import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.roundToInt

internal val CardGround = Color(0xFF101318)
internal val CardFillBlur = 32.dp

/** How a card shows art of another shape than its own: cropped, or whole on a blurred copy of itself. */
internal class CardArtFit(val trim: Boolean, val offRatio: Boolean)

internal fun cardArtFit(shape: Float, ratio: Float, capsule: Boolean): CardArtFit {
    val trim = !capsule && shape > ratio * 1.25f
    return CardArtFit(trim, !trim && abs(shape / ratio - 1f) > 0.03f)
}

internal fun cardFillShade(): Color = Color.Black.copy(alpha = if (Build.VERSION.SDK_INT >= 31) 0.18f else 0.6f)

/** The size of whole art in a card, relative to art that fills it. */
internal fun wholeScale(shape: Float, ratio: Float): Float = if (shape > ratio) ratio / shape else shape / ratio

/** Draws the blurred copy behind whole art, recorded once per flight at the card's size. */
internal class CardFill {
    private var node: Any? = null
    private var of: Painter? = null
    private var at = Size.Zero

    fun draw(scope: DrawScope, art: Painter, card: Size, left: Float, top: Float, w: Float, h: Float) = with(scope) {
        if (Build.VERSION.SDK_INT >= 31 && drawContext.canvas.nativeCanvas.isHardwareAccelerated) blurred(this, art, card, left, top, w, h)
        else clipRect(left, top, left + w, top + h) { translate(left, top) { cropped(art, Size(w, h)) } }
    }

    @RequiresApi(31)
    private fun blurred(scope: DrawScope, art: Painter, card: Size, left: Float, top: Float, w: Float, h: Float) = with(scope) {
        val width = card.width.roundToInt().coerceAtLeast(1)
        val height = card.height.roundToInt().coerceAtLeast(1)
        val held = node as? RenderNode
        val ready = if (held != null && held.hasDisplayList() && of === art && at == card) held else RenderNode("cardFill").also {
            it.setPosition(0, 0, width, height)
            it.setClipToBounds(true)
            val r = CardFillBlur.toPx()
            it.setRenderEffect(RenderEffect.createBlurEffect(r, r, Shader.TileMode.CLAMP))
            val canvas = it.beginRecording()
            try {
                CanvasDrawScope().draw(this, layoutDirection, Canvas(canvas), Size(width.toFloat(), height.toFloat())) { cropped(art, size) }
            } finally {
                it.endRecording()
            }
            node = it
            of = art
            at = card
        }
        val canvas = drawContext.canvas.nativeCanvas
        val saved = canvas.save()
        canvas.translate(left, top)
        canvas.scale(w / width, h / height)
        canvas.drawRenderNode(ready)
        canvas.restoreToCount(saved)
    }

    private fun DrawScope.cropped(art: Painter, area: Size) {
        val pic = art.intrinsicSize.takeIf { it.isSpecified && it.width > 0f && it.height > 0f } ?: return
        val k = maxOf(area.width / pic.width, area.height / pic.height)
        val drawn = Size(pic.width * k, pic.height * k)
        translate((area.width - drawn.width) / 2f, (area.height - drawn.height) / 2f) { with(art) { draw(drawn) } }
    }
}
