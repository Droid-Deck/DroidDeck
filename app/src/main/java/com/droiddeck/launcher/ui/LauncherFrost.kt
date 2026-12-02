package com.droiddeck.launcher.ui

import android.app.Activity
import android.app.WallpaperManager
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import java.util.function.Consumer

internal val LocalFrost = staticCompositionLocalOf<Color?> { null }

internal const val FROST_MAX = 100
internal const val FROST_STEP = 10
internal const val FROST_DEFAULT = 50
private const val FROST_TEXT_LIFT = 0.5f
private const val FROST_LIFT_STEPS = 5
private const val FROST_TINT_MAX = 0.9f
private const val FROST_SEARCH_STEPS = 12
private const val FROST_PANE_DARK = 0.46f
private const val FROST_PANE_LIGHT = 0.62f
private const val FROST_BLUR_DP = 28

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
    val wallpaper: Color?,
    val transparency: Int = FROST_DEFAULT,
    val cards: Boolean = false,
    val cardTransparency: Int = FROST_DEFAULT,
)

internal class FrostLook(val veil: Color, val lift: Float, val cardAlpha: Float)

internal fun frostLook(palette: Palette, choice: FrostChoice): FrostLook {
    val light = palette.background.luminance() > 0.5f
    val behind = choice.wallpaper ?: if (light) Color.Black else Color.White
    val cardAlpha = if (!choice.cards) 1f else (if (light) CARD_LIGHT else CARD_DARK).at(choice.cardTransparency)
    val maxLift = maxOf(TEXT_LIFT_MAX.at(choice.transparency), if (choice.cards) TEXT_LIFT_MAX.at(choice.cardTransparency) else 0f)
    fun readable(alpha: Float, lift: Float): Boolean {
        val page = palette.background.copy(alpha = alpha).compositeOver(behind)
        val card = palette.surface.copy(alpha = cardAlpha).compositeOver(page)
        val pane = palette.surface.copy(alpha = paneAlpha(palette.surface)).compositeOver(page)
        val hint = lerp(palette.onSurfaceVariant, palette.onBackground, lift)
        return minOf(ThemeColors.contrast(hint, page), ThemeColors.contrast(hint, card), ThemeColors.contrast(hint, pane)) >= ThemeColors.MIN_CONTRAST
    }
    var low = 0f
    var high = FROST_TINT_MAX
    if (readable(low, maxLift)) high = low
    else if (readable(high, maxLift)) repeat(FROST_SEARCH_STEPS) {
        val mid = (low + high) / 2
        if (readable(mid, maxLift)) high = mid else low = mid
    }
    val alpha = maxOf((if (light) TINT_LIGHT else TINT_DARK).at(choice.transparency), kotlin.math.ceil(high * 255f) / 255f)
    val lift = (0..FROST_LIFT_STEPS).map { FROST_TEXT_LIFT + (maxLift - FROST_TEXT_LIFT) * it / FROST_LIFT_STEPS }
        .firstOrNull { readable(alpha, it) } ?: maxLift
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

internal fun paneAlpha(color: Color): Float = if (color.luminance() > 0.5f) FROST_PANE_LIGHT else FROST_PANE_DARK

@Composable
internal fun frostedPane(color: Color): Color =
    if (LocalFrost.current == null) color else color.copy(alpha = paneAlpha(color))

internal class LauncherFrost(private val activity: Activity) {
    var available by mutableStateOf(false)
        private set
    var wallpaper by mutableStateOf<Color?>(null)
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
        val walls = WallpaperManager.getInstance(activity)
        val blur = Consumer<Boolean> { available = it }
        val colors = WallpaperManager.OnColorsChangedListener { changed, which ->
            if (which and WallpaperManager.FLAG_SYSTEM != 0) wallpaper = changed?.primaryColor?.let { Color(it.toArgb()) }
        }
        available = windows.isCrossWindowBlurEnabled
        windows.addCrossWindowBlurEnabledListener(blur)
        walls.addOnColorsChangedListener(colors, Handler(Looper.getMainLooper()))
        wallpaper = runCatching { walls.getWallpaperColors(WallpaperManager.FLAG_SYSTEM) }.getOrNull()?.primaryColor?.let { Color(it.toArgb()) }
        stopListening = {
            windows.removeCrossWindowBlurEnabledListener(blur)
            walls.removeOnColorsChangedListener(colors)
        }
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
