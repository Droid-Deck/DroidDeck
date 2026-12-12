package com.droiddeck.launcher.ui

import android.app.Activity
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.PowerManager
import android.view.WindowManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import java.util.function.Consumer

internal val LocalFrost = staticCompositionLocalOf<Color?> { null }

internal const val FROST_MAX = 100
internal const val FROST_STEP = 10
internal const val FROST_DEFAULT = 50
internal const val FROST_WALLPAPER_DEFAULT = 80
private const val FROST_TEXT_LIFT = 0.5f
private const val FROST_LIFT_STEPS = 5
private const val FROST_TINT_MAX = 0.9f
private const val FROST_SEARCH_STEPS = 12
private const val FROST_BLUR_DP = 44

private class FrostScale(val solid: Float, val default: Float, val clear: Float) {
    fun at(percent: Int): Float {
        val t = percent.coerceIn(0, FROST_MAX) / FROST_DEFAULT.toFloat()
        return if (t <= 1f) solid + (default - solid) * t else default + (clear - default) * (t - 1f)
    }
}

private val TINT_DARK = FrostScale(0.9f, 0.58f, 0.32f)
private val TINT_LIGHT = FrostScale(0.94f, 0.7f, 0.48f)
private val CARD_DARK = FrostScale(1f, 0.6f, 0.3f)
private val CARD_LIGHT = FrostScale(1f, 0.74f, 0.45f)
private val TEXT_LIFT_MAX = FrostScale(FROST_TEXT_LIFT, FROST_TEXT_LIFT, 1f)

class FrostChoice(
    val transparency: Int = FROST_WALLPAPER_DEFAULT,
    val cards: Boolean = false,
    val cardTransparency: Int = FROST_DEFAULT,
)

internal class FrostLook(val veil: Color, val lift: Float, val cardAlpha: Float)

internal fun frostLook(palette: Palette, choice: FrostChoice): FrostLook {
    val light = palette.background.luminance() > 0.5f
    val cardAlpha = if (!choice.cards) 1f else (if (light) CARD_LIGHT else CARD_DARK).at(choice.cardTransparency)
    val maxLift = maxOf(TEXT_LIFT_MAX.at(choice.transparency), if (choice.cards) TEXT_LIFT_MAX.at(choice.cardTransparency) else 0f)
    // Android reports only the wallpaper's main colours, and any part of it can sit behind text.
    fun readable(alpha: Float, lift: Float): Boolean = listOf(Color.Black, Color.White).all { behind ->
        val page = palette.background.copy(alpha = alpha).compositeOver(behind)
        val card = palette.surface.copy(alpha = cardAlpha).compositeOver(page)
        val hint = lerp(palette.onSurfaceVariant, palette.onBackground, lift)
        minOf(ThemeColors.contrast(hint, page), ThemeColors.contrast(hint, card)) >= ThemeColors.MIN_CONTRAST
    }
    var low = 0f
    var high = FROST_TINT_MAX
    if (readable(low, maxLift)) high = low
    else if (!readable(high, maxLift)) high = 1f
    else repeat(FROST_SEARCH_STEPS) {
        val mid = (low + high) / 2
        if (readable(mid, maxLift)) high = mid else low = mid
    }
    val lifts = (0..FROST_LIFT_STEPS).map { FROST_TEXT_LIFT + (maxLift - FROST_TEXT_LIFT) * it / FROST_LIFT_STEPS }
    val tint = maxOf((if (light) TINT_LIGHT else TINT_DARK).at(choice.transparency), kotlin.math.ceil(high * 255f) / 255f)
    val alpha = if (lifts.any { readable(tint, it) }) tint else 1f
    val lift = lifts.firstOrNull { readable(alpha, it) } ?: maxLift
    return FrostLook(palette.background.copy(alpha = alpha), lift, cardAlpha)
}

internal fun Palette.frosted(look: FrostLook): Palette = Palette(
    id, label, detail,
    background = background,
    surface = if (look.cardAlpha < 1f) surface.copy(alpha = look.cardAlpha) else surface,
    surfaceVariant = if (look.cardAlpha < 1f) surfaceVariant.copy(alpha = look.cardAlpha) else surfaceVariant,
    line = line, line2 = line2,
    onBackground = onBackground, onSurfaceVariant = lerp(onSurfaceVariant, onBackground, look.lift),
    primary = primary, primary2 = primary2, onPrimary = onPrimary, signal = signal,
    good = good, error = error, warning = warning,
)


internal class LauncherFrost(private val activity: Activity) {
    var available by mutableStateOf(false)
        private set
    var prepared = false
        private set

    private var stopListening: (() -> Unit)? = null

    val supported: Boolean
        get() = Build.VERSION.SDK_INT >= 31 &&
            (available || activity.getSystemService(PowerManager::class.java)?.isPowerSaveMode == true)

    fun start() {
        if (Build.VERSION.SDK_INT < 31 || stopListening != null) return
        val windows = activity.windowManager
        val blur = Consumer<Boolean> { available = it }
        available = windows.isCrossWindowBlurEnabled
        windows.addCrossWindowBlurEnabledListener(blur)
        stopListening = { windows.removeCrossWindowBlurEnabledListener(blur) }
    }

    fun stop() {
        stopListening?.invoke()
        stopListening = null
    }

    // A window made see-through after its first frame keeps drawing over its old frames, so this runs before setContent.
    fun prepare(on: Boolean) {
        prepared = on && Build.VERSION.SDK_INT >= 31
        if (prepared) activity.window.setBackgroundDrawable(ColorDrawable(android.graphics.Color.TRANSPARENT))
    }

    fun show(on: Boolean) {
        if (!prepared || Build.VERSION.SDK_INT < 31) return
        val window = activity.window
        val flags = WindowManager.LayoutParams.FLAG_SHOW_WALLPAPER or WindowManager.LayoutParams.FLAG_BLUR_BEHIND
        if (on) window.addFlags(flags) else window.clearFlags(flags)
        window.attributes = window.attributes.apply {
            blurBehindRadius = if (on) (FROST_BLUR_DP * activity.resources.displayMetrics.density).toInt() else 0
        }
    }
}

private const val GRAIN_SIZE = 192
private const val GRAIN_SCALE = 2f
private const val GRAIN_DARK = 0.08f
private const val GRAIN_LIGHT = 0.06f

private val grainShader: android.graphics.BitmapShader by lazy {
    val random = java.util.Random(7)
    val pixels = IntArray(GRAIN_SIZE * GRAIN_SIZE) {
        val v = random.nextFloat() * 2f - 1f
        val a = (kotlin.math.abs(v) * 255f).toInt()
        if (v > 0f) android.graphics.Color.argb(a, 255, 255, 255) else android.graphics.Color.argb(a, 0, 0, 0)
    }
    val bitmap = android.graphics.Bitmap.createBitmap(pixels, GRAIN_SIZE, GRAIN_SIZE, android.graphics.Bitmap.Config.ARGB_8888)
    android.graphics.BitmapShader(bitmap, android.graphics.Shader.TileMode.REPEAT, android.graphics.Shader.TileMode.REPEAT).apply {
        setLocalMatrix(android.graphics.Matrix().apply { setScale(GRAIN_SCALE, GRAIN_SCALE) })
    }
}

internal fun androidx.compose.ui.Modifier.frostGrain(light: Boolean): androidx.compose.ui.Modifier = drawBehind {
    val paint = android.graphics.Paint().apply {
        shader = grainShader
        alpha = ((if (light) GRAIN_LIGHT else GRAIN_DARK) * 255f).toInt()
        isFilterBitmap = false
    }
    drawContext.canvas.nativeCanvas.drawRect(0f, 0f, size.width, size.height, paint)
}
