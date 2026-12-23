package com.droiddeck.launcher.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * The rendered logo: one turn of the throbber as pictures, [PER_LOOP] steps of 1/60 s. The logo rests at both ends
 * of the turn, so those steps share picture 0 and only [FIRST]..[LAST] have their own.
 * Rendered from artwork/logo-3d-source.
 */
internal object LogoFrames {
    const val PER_LOOP = 114
    const val FIRST = 12
    const val LAST = 102
    const val COUNT = LAST - FIRST + 2
    const val PIXELS_WIDE = 840
    const val UNITS_WIDE = 280f
    const val UNITS_HIGH = 256f

    fun pictureAt(progress: Float): Int {
        val step = (progress * PER_LOOP).toInt().coerceIn(0, PER_LOOP - 1)
        return if (step in FIRST..LAST) step - FIRST + 1 else 0
    }

    /** Largest halving that still leaves at least [width] pixels, so the last resize stays below 2:1 and edges stay clean. */
    fun sampleFor(width: Int): Int {
        var sample = 1
        while (PIXELS_WIDE / (sample * 2) >= width) sample *= 2
        return sample
    }

    fun asset(picture: Int) = "loading-logo/%02d.webp".format(java.util.Locale.ROOT, picture)

    /** Pieces and glass are lit neutrally, so turning the hue recolours the orb and leaves the white pieces white. */
    fun tint(signal: Color): ColorFilter? {
        val from = hsv(ORB)
        val to = hsv(signal)
        val turn = to[0] - from[0]
        val strength = (to[1] / from[1]).coerceIn(0f, 1.2f)
        if (abs(turn) < 2f && abs(strength - 1f) < 0.05f) return null
        val matrix = hue(turn)
        matrix.timesAssign(ColorMatrix().apply { setToSaturation(strength) })
        return ColorFilter.colorMatrix(matrix)
    }

    private val ORB = Color(0xFF1A9FFF)

    private fun hsv(color: Color) = FloatArray(3).also { android.graphics.Color.colorToHSV(color.toArgb(), it) }

    internal fun hue(degrees: Float): ColorMatrix {
        val a = Math.toRadians(degrees.toDouble())
        val c = cos(a).toFloat()
        val s = sin(a).toFloat()
        return ColorMatrix(floatArrayOf(
            0.213f + c * 0.787f - s * 0.213f, 0.715f - c * 0.715f - s * 0.715f, 0.072f - c * 0.072f + s * 0.928f, 0f, 0f,
            0.213f - c * 0.213f + s * 0.143f, 0.715f + c * 0.285f + s * 0.140f, 0.072f - c * 0.072f - s * 0.283f, 0f, 0f,
            0.213f - c * 0.213f - s * 0.787f, 0.715f - c * 0.715f + s * 0.715f, 0.072f + c * 0.928f + s * 0.072f, 0f, 0f,
            0f, 0f, 0f, 1f, 0f,
        ))
    }
}

/** The pictures decoded so far at the size they are drawn. They arrive in order, faster than the logo turns. */
@Stable
internal class LogoFramesState {
    private val pictures = arrayOfNulls<ImageBitmap>(LogoFrames.COUNT)
    var ready by mutableIntStateOf(0)
        private set
    var width by mutableIntStateOf(0)

    operator fun get(picture: Int): ImageBitmap? = pictures[picture]

    private fun decode(context: Context, asset: String, width: Int): Bitmap? {
        val options = BitmapFactory.Options().apply {
            inSampleSize = LogoFrames.sampleFor(width)
            inScaled = false
        }
        return context.assets.open(asset).use { BitmapFactory.decodeStream(it, null, options) }
    }

    suspend fun load(context: Context, width: Int, all: Boolean) {
        val height = (width * LogoFrames.UNITS_HIGH / LogoFrames.UNITS_WIDE).toInt().coerceAtLeast(1)
        withContext(Dispatchers.IO) {
            for (picture in 0 until if (all) LogoFrames.COUNT else 1) {
                yield()
                val decoded = runCatching { decode(context, LogoFrames.asset(picture), width) }.getOrNull() ?: return@withContext
                val sized = if (decoded.width == width) decoded else Bitmap.createScaledBitmap(decoded, width, height, true)
                if (sized !== decoded) decoded.recycle()
                val drawn = sized.copy(Bitmap.Config.HARDWARE, false)?.also { sized.recycle() } ?: sized
                pictures[picture] = drawn.asImageBitmap()
                ready = picture + 1
            }
        }
    }
}

@Composable
internal fun rememberLogoFrames(turning: Boolean): LogoFramesState {
    val context = LocalContext.current
    val state = remember { LogoFramesState() }
    LaunchedEffect(state.width, turning) {
        if (state.width > 0) state.load(context, state.width, all = turning)
    }
    return state
}
