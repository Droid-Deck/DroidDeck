package com.droiddeck.launcher.ui

import androidx.annotation.StringRes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.material3.darkColorScheme
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import android.content.Context
import android.os.Build
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import com.droiddeck.launcher.R
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import com.droiddeck.launcher.core.AppUiPrefs
import com.droiddeck.launcher.session.SessionPrefs

class Palette(
    val id: String, @StringRes val label: Int, @StringRes val detail: Int,
    val background: Color, val surface: Color, val surfaceVariant: Color, val line: Color, val line2: Color,
    val onBackground: Color, val onSurfaceVariant: Color,
    val primary: Color, val primary2: Color, val onPrimary: Color, val signal: Color,
    val good: Color, val error: Color = Color(0xFFFF8A80), val warning: Color = Color(0xFFFFB547),
)

data class CustomThemeColors(
    val background: Int = 0xFF0A0B0D.toInt(),
    val surface: Int = 0xFF121417.toInt(),
    val surfaceVariant: Int = 0xFF1A1D22.toInt(),
    val line: Int = 0xFF262A31.toInt(),
    val line2: Int = 0xFF343A43.toInt(),
    val onBackground: Int = 0xFFF2F4F7.toInt(),
    val onSurfaceVariant: Int = 0xFF9AA3AF.toInt(),
    val primary: Int = 0xFF1A9FFF.toInt(),
    val onPrimary: Int = 0xFF03111F.toInt(),
    val signal: Int = 0xFF1A9FFF.toInt(),
    val good: Int = 0xFF4CD37F.toInt(),
    val error: Int = 0xFFFF8A80.toInt(),
    val warning: Int = 0xFFFFB547.toInt(),
)

object Themes {
    const val GRAPHITE = "graphite"
    const val CARBON_SLATE = "carbon_slate"
    const val PAPER = "paper"
    const val ICON_BLUE = "blue"
    const val ELECTRIC = "electric"
    const val INNER_GAMER = "inner_gamer"
    const val GRADIENT = "gradient"
    const val CUSTOM = "custom"

    const val DEFAULT_PRIMARY = 0xFF8B5CF6.toInt()
    const val DEFAULT_SECONDARY = 0xFF22D3EE.toInt()

    var gradientColors by mutableStateOf(DEFAULT_PRIMARY to DEFAULT_SECONDARY)
        private set

    var gradientFromSystem by mutableStateOf(false)
        private set

    var systemColors by mutableStateOf<Pair<Int, Int>?>(null)
        private set

    var customColors by mutableStateOf(CustomThemeColors())
        private set

    const val RGB_SPEEDS = 10
    const val DEFAULT_RGB_SPEED = 3
    const val RGB_HUE_STEP = 3f
    const val WHITE_RED = "white_red"
    const val TRUE_BLACK = "true_black"
    const val DEFAULT_HIGHLIGHT = 0xFF1A9FFF.toInt()

    var trueBlackHighlight by mutableStateOf(DEFAULT_HIGHLIGHT)
        private set

    var rgbSpeed by mutableStateOf(DEFAULT_RGB_SPEED)
        private set

    var customRgbEnabled by mutableStateOf(false)
        private set

    @Volatile var rgbHue = 0f
        private set

    fun moveRgbHue(hue: Float) {
        rgbHue = hue
    }

    fun setRgbSpeed(context: Context, speed: Int) {
        val value = speed.coerceIn(1, RGB_SPEEDS)
        SessionPrefs.setRgbSpeed(context, value)
        rgbSpeed = value
    }

    fun setCustomRgbEnabled(context: Context, enabled: Boolean) {
        SessionPrefs.setCustomRgbEnabled(context, enabled)
        customRgbEnabled = enabled
    }

    fun rgbCycleMillis(speed: Int): Int = 30_000 / speed.coerceIn(1, RGB_SPEEDS)

    fun loadGradient(context: Context) {
        gradientColors = SessionPrefs.gradientColors(context)
        gradientFromSystem = SessionPrefs.gradientFromSystem(context)
        systemColors = if (Build.VERSION.SDK_INT < 31) null
            else context.getColor(android.R.color.system_accent1_400) to context.getColor(android.R.color.system_accent3_400)
        rgbSpeed = SessionPrefs.rgbSpeed(context)
        customRgbEnabled = SessionPrefs.customRgbEnabled(context)
        trueBlackHighlight = SessionPrefs.trueBlackHighlight(context)
        customColors = SessionPrefs.customThemeColors(context)
    }

    fun setTrueBlackHighlight(context: Context, highlight: Int) {
        SessionPrefs.setTrueBlackHighlight(context, highlight)
        trueBlackHighlight = highlight
    }

    fun innerGamer(hue: Float): Palette = ThemeColors.palette(
        Color.hsv(hue % 360f, 0.9f, 1f).toArgb(), Color.hsv((hue + 60f) % 360f, 0.9f, 1f).toArgb(),
        R.string.theme_inner_gamer, R.string.theme_inner_gamer_detail, INNER_GAMER,
    )

    fun setGradient(context: Context, primary: Int, secondary: Int) {
        SessionPrefs.setGradientColors(context, primary, secondary)
        gradientColors = primary to secondary
    }

    fun setGradientFromSystem(context: Context, on: Boolean) {
        SessionPrefs.setGradientFromSystem(context, on)
        gradientFromSystem = on
    }

    fun setCustomColors(context: Context, colors: CustomThemeColors) {
        SessionPrefs.setCustomThemeColors(context, colors)
        customColors = colors
    }

    fun setCustomColor(context: Context, key: String, color: Int) {
        val current = customColors
        val updated = when (key) {
            "background" -> current.copy(background = color)
            "surface" -> current.copy(surface = color)
            "surfaceVariant" -> current.copy(surfaceVariant = color)
            "line" -> current.copy(line = color)
            "line2" -> current.copy(line2 = color)
            "onBackground" -> current.copy(onBackground = color)
            "onSurfaceVariant" -> current.copy(onSurfaceVariant = color)
            "primary" -> current.copy(primary = color)
            "onPrimary" -> current.copy(onPrimary = color)
            "signal" -> current.copy(signal = color)
            "good" -> current.copy(good = color)
            "error" -> current.copy(error = color)
            "warning" -> current.copy(warning = color)
            else -> return
        }
        setCustomColors(context, updated)
    }

    private fun customPalette(colors: CustomThemeColors, hue: Float? = null): Palette {
        val rgbPrimary = hue?.let { Color.hsv(it % 360f, 0.9f, 1f) }
        return Palette(
            CUSTOM, R.string.theme_custom, R.string.theme_custom_detail,
            background = Color(colors.background),
            surface = Color(colors.surface),
            surfaceVariant = Color(colors.surfaceVariant),
            line = Color(colors.line),
            line2 = Color(colors.line2),
            onBackground = Color(colors.onBackground),
            onSurfaceVariant = Color(colors.onSurfaceVariant),
            primary = rgbPrimary ?: Color(colors.primary),
            primary2 = hue?.let { Color.hsv((it + 60f) % 360f, 0.9f, 1f) } ?: Color(colors.primary),
            onPrimary = rgbPrimary?.let { if (it.luminance() > 0.18f) Color(0xFF03111F) else Color.White } ?: Color(colors.onPrimary),
            signal = rgbPrimary ?: Color(colors.signal),
            good = Color(colors.good),
            error = Color(colors.error),
            warning = Color(colors.warning),
        )
    }

    fun customRgb(hue: Float): Palette = customPalette(customColors, hue)

    fun current(context: Context): Palette {
        val id = SessionPrefs.theme(context)
        if (id == GRADIENT || id == INNER_GAMER || id == TRUE_BLACK || id == CUSTOM) loadGradient(context)
        return byId(id)
    }

    val all: List<Palette> = listOf(
        Palette(
            GRAPHITE, R.string.theme_graphite, R.string.theme_graphite_detail,
            background = Color(0xFF0A0B0D), surface = Color(0xFF121417), surfaceVariant = Color(0xFF1A1D22), line = Color(0xFF262A31), line2 = Color(0xFF343A43),
            onBackground = Color(0xFFF2F4F7), onSurfaceVariant = Color(0xFF9AA3AF),
            primary = Color(0xFF1A9FFF), primary2 = Color(0xFF1487DB), onPrimary = Color(0xFF03111F), signal = Color(0xFF1A9FFF),
            good = Color(0xFF4CD37F),
        ),
        Palette(
            CARBON_SLATE, R.string.theme_carbon_slate, R.string.theme_carbon_slate_detail,
            background = Color(0xFF0E141B), surface = Color(0xFF1A2029), surfaceVariant = Color(0xFF232B38), line = Color(0xFF2E3846), line2 = Color(0xFF3E4A5E),
            onBackground = Color(0xFFF4F6F8), onSurfaceVariant = Color(0xFFA8B3C2),
            primary = Color(0xFF1A9FFF), primary2 = Color(0xFF33B1FF), onPrimary = Color(0xFF03111F), signal = Color(0xFF1A9FFF),
            good = Color(0xFF42BE65), error = Color(0xFFFA4D56), warning = Color(0xFFF1C21B),
        ),
        Palette(
            PAPER, R.string.theme_paper, R.string.theme_paper_detail,
            background = Color(0xFF000000), surface = Color(0xFF0F0F10), surfaceVariant = Color(0xFF191A1C), line = Color(0xFF262729), line2 = Color(0xFF343638),
            onBackground = Color(0xFFF9F9F9), onSurfaceVariant = Color(0xFF8E9196),
            primary = Color(0xFFF9F9F9), primary2 = Color(0xFFD9DADD), onPrimary = Color(0xFF000000), signal = Color(0xFFF9F9F9),
            good = Color(0xFF4CD37F),
        ),
        Palette(
            ICON_BLUE, R.string.theme_icon_blue, R.string.theme_icon_blue_detail,
            background = Color(0xFF050608), surface = Color(0xFF0E1116), surfaceVariant = Color(0xFF161B23), line = Color(0xFF1F2630), line2 = Color(0xFF2A3340),
            onBackground = Color(0xFFF2F4F7), onSurfaceVariant = Color(0xFF8A93A0),
            primary = Color(0xFF136CE0), primary2 = Color(0xFF0B4FB0), onPrimary = Color(0xFFFFFFFF), signal = Color(0xFF136CE0),
            good = Color(0xFF4CD37F),
        ),
        Palette(
            ELECTRIC, R.string.theme_electric, R.string.theme_electric_detail,
            background = Color(0xFF070A10), surface = Color(0xFF0F1522), surfaceVariant = Color(0xFF16203A), line = Color(0xFF1E2A47), line2 = Color(0xFF2A3A5E),
            onBackground = Color(0xFFEEF3FF), onSurfaceVariant = Color(0xFF8B9AB8),
            primary = Color(0xFF2E86FF), primary2 = Color(0xFF2684FF), onPrimary = Color(0xFF03111F), signal = Color(0xFF2E86FF),
            good = Color(0xFF4CD37F),
        ),
        ThemeColors.trueBlack(DEFAULT_HIGHLIGHT),
        Palette(
            WHITE_RED, R.string.theme_white_red, R.string.theme_white_red_detail,
            background = Color(0xFFF8F8F8), surface = Color(0xFFFFFFFF), surfaceVariant = Color(0xFFF0F0F0), line = Color(0xFFDDDDDD), line2 = Color(0xFFC8C8C8),
            onBackground = Color(0xFF191919), onSurfaceVariant = Color(0xFF555555),
            primary = Color(0xFFD62828), primary2 = Color(0xFFB71C1C), onPrimary = Color(0xFFFFFFFF), signal = Color(0xFFD62828),
            good = Color(0xFF248548),
        ),
        innerGamer(0f),
        ThemeColors.palette(DEFAULT_PRIMARY, DEFAULT_SECONDARY, R.string.theme_gradient, R.string.theme_gradient_detail),
        customPalette(customColors),
    )

    fun byId(id: String): Palette {
        if (id == INNER_GAMER) return innerGamer(rgbHue)
        if (id == TRUE_BLACK) return ThemeColors.trueBlack(trueBlackHighlight)
        if (id == CUSTOM) return if (customRgbEnabled) customPalette(customColors, rgbHue) else customPalette(customColors)
        if (id == GRADIENT) {
            val (primary, secondary) = systemColors.takeIf { gradientFromSystem } ?: gradientColors
            return ThemeColors.palette(primary, secondary, R.string.theme_gradient, R.string.theme_gradient_detail)
        }
        return all.firstOrNull { it.id == id } ?: all[0]
    }
}

val LocalPalette = staticCompositionLocalOf { Themes.byId(Themes.GRAPHITE) }

val Palette.onSignal: Color get() = if (signal.luminance() > 0.18f) Color(0xFF03111F) else Color.White

internal val LocalSolidPalette = staticCompositionLocalOf<Palette?> { null }

@Composable
fun DroidDeckTheme(theme: String? = null, appScale: Int = AppUiPrefs.DEFAULT_SCALE, frost: FrostChoice? = null, content: @Composable () -> Unit) {
    val context = LocalContext.current
    remember(context) { Themes.loadGradient(context) }
    val id = theme ?: SessionPrefs.theme(context)
    val animatedHue = when {
        id == Themes.INNER_GAMER -> AnimatedThemeHue(Themes.rgbSpeed, "innerGamer")
        id == Themes.CUSTOM && Themes.customRgbEnabled -> AnimatedThemeHue(Themes.rgbSpeed, "customThemeRgb")
        else -> null
    }
    val palette = when (id) {
        Themes.INNER_GAMER -> Themes.innerGamer(animatedHue ?: Themes.rgbHue)
        Themes.CUSTOM -> if (Themes.customRgbEnabled) Themes.customRgb(animatedHue ?: Themes.rgbHue) else Themes.byId(id)
        else -> Themes.byId(id)
    }
    DroidDeckThemePalette(palette, appScale, frost, content)
}

@Composable
private fun AnimatedThemeHue(speed: Int, label: String): Float = key(speed) {
    val start = remember { Themes.rgbHue }
    val animatedHue by rememberInfiniteTransition(label = label).animateFloat(
        start, start + 360f,
        infiniteRepeatable(
            tween(Themes.rgbCycleMillis(speed).coerceAtLeast(1), easing = LinearEasing),
            RepeatMode.Restart,
        ),
        label = "hue",
    )
    val steppedHue by remember {
        derivedStateOf {
            ((animatedHue % 360f) / Themes.RGB_HUE_STEP).toInt() * Themes.RGB_HUE_STEP
        }
    }
    SideEffect { Themes.moveRgbHue(steppedHue) }
    steppedHue
}

@Composable
private fun DroidDeckThemePalette(solid: Palette, appScale: Int, frost: FrostChoice?, content: @Composable () -> Unit) {
    val look = frost?.let { frostLook(solid, it) }
    val p = if (look == null) solid else solid.frosted(look)
    val baseDensity = LocalDensity.current
    val baseConfiguration = LocalConfiguration.current
    val density = remember(baseDensity, appScale) { scaledAppDensity(baseDensity, appScale) }
    val configuration = remember(baseConfiguration, appScale) { scaledAppConfiguration(baseConfiguration, appScale) }
    CompositionLocalProvider(
        LocalPalette provides p,
        LocalSolidPalette provides solid.takeIf { look != null },
        LocalFrost provides look?.veil,
        LocalDensity provides density,
        LocalConfiguration provides configuration,
    ) {
        MaterialTheme(colorScheme = p.scheme(), typography = ContentDirected) {
            FocusGlideHost { ProvideTextStyle(TextStyle(textDirection = TextDirection.Content), content) }
        }
    }
}

private fun Palette.scheme() = darkColorScheme(
    primary = primary, onPrimary = onPrimary, secondary = onSurfaceVariant,
    background = background, onBackground = onBackground,
    surface = surface, onSurface = onBackground,
    surfaceVariant = surfaceVariant, onSurfaceVariant = onSurfaceVariant,
    error = error,
)

@Composable
internal fun SolidSurfaces(content: @Composable () -> Unit) {
    val solid = LocalSolidPalette.current
    if (solid == null) content()
    else CompositionLocalProvider(LocalPalette provides solid, LocalSolidPalette provides null, LocalFrost provides null) {
        MaterialTheme(colorScheme = solid.scheme(), typography = MaterialTheme.typography, content = content)
    }
}

private val ContentDirected = Typography().run {
    fun TextStyle.byContent() = copy(textDirection = TextDirection.Content)
    Typography(
        displayLarge.byContent(), displayMedium.byContent(), displaySmall.byContent(),
        headlineLarge.byContent(), headlineMedium.byContent(), headlineSmall.byContent(),
        titleLarge.byContent(), titleMedium.byContent(), titleSmall.byContent(),
        bodyLarge.byContent(), bodyMedium.byContent(), bodySmall.byContent(),
        labelLarge.byContent(), labelMedium.byContent(), labelSmall.byContent(),
    )
}

@Composable
private fun InnerGamerHue(speed: Int) {
    key(speed) { InnerGamerCycle(speed) }
}

@Composable
private fun InnerGamerCycle(speed: Int) {
    val start = remember { Themes.rgbHue }
    val hue by rememberInfiniteTransition(label = "innerGamer").animateFloat(
        start, start + 360f, infiniteRepeatable(tween(Themes.rgbCycleMillis(speed).coerceAtLeast(1), easing = LinearEasing), RepeatMode.Restart), label = "hue",
    )
    val stepped = ((hue % 360f) / Themes.RGB_HUE_STEP).toInt() * Themes.RGB_HUE_STEP
    SideEffect { Themes.moveRgbHue(stepped) }
}
