package com.droiddeck.launcher.session

import android.content.Context
import android.os.Build
import android.view.Display
import android.view.WindowManager

object SessionDisplay {
    const val MATCH_SCREEN = "screen"
    const val FOLLOW_SCREEN = "follow"
    const val MONITOR_DEFAULT = "monitor/default"
    const val FOLLOW_MIN_SIDE = 480
    val FOLLOW_SCALES = listOf(1.5f, 2f, 2.5f, 3f, 4f)
    const val FOLLOW_CUSTOM = "follow/custom"
    const val FOLLOW_SCALE_MAX = 8f
    private const val FOLLOW_SCALED_PREFIX = "follow/"

    const val LINK_LANDSCAPE = "link/landscape"
    const val LINK_PORTRAIT = "link/portrait"

    const val DEFAULT_RESOLUTION = "720p"
    const val LEGACY_STEAM_PORTRAIT_RESOLUTION = "1280x800"
    const val STEAM_CONTROLS_ASPECT = 16f / 10f
    private val PRESET_HEIGHTS = listOf(720, 900, 1080)

    fun presetHeight(choice: String): Int? =
        if (choice.endsWith("p")) choice.dropLast(1).toIntOrNull()?.takeIf { it > 0 } else null

    fun followScaled(scale: Float): String = FOLLOW_SCALED_PREFIX + formatScale(scale)

    fun formatScale(scale: Float): String =
        (Math.round(scale * 10) / 10f).let { if (it % 1f == 0f) it.toInt().toString() else it.toString() }

    fun parseFollowScale(text: String): Float? =
        text.trim().replace(',', '.').toFloatOrNull()
            ?.let { Math.round(it * 10) / 10f }?.takeIf { it > 1f && it <= FOLLOW_SCALE_MAX }

    fun isFollow(choice: String): Boolean = followScale(choice) != null

    fun followScale(choice: String): Float? = when {
        choice == FOLLOW_SCREEN -> 1f
        choice.startsWith(FOLLOW_SCALED_PREFIX) -> parseFollowScale(choice.removePrefix(FOLLOW_SCALED_PREFIX))
        else -> null
    }

    fun isLink(choice: String): Boolean = choice == LINK_LANDSCAPE || choice == LINK_PORTRAIT

    fun orientCustom(choice: String, portrait: Boolean): String {
        val parts = choice.split('x').map { it.toIntOrNull() }
        if (parts.size != 2 || parts.any { it == null || it <= 0 }) return choice
        val width = parts[0]!!
        val height = parts[1]!!
        return if ((portrait && width > height) || (!portrait && height > width)) "${height}x$width" else choice
    }

    fun effectiveChoice(landscape: String, portrait: String, forPortrait: Boolean): String {
        val own = if (forPortrait) portrait else landscape
        if (!isLink(own)) return own
        val other = if (forPortrait) landscape else portrait
        return if (isLink(other)) DEFAULT_RESOLUTION else orientCustom(other, forPortrait)
    }

    data class Output(val size: Pair<Int, Int>, val unscaled: Pair<Int, Int> = size)

    fun screenSize(panel: Pair<Int, Int>): Pair<Int, Int> =
        (maxOf(panel.first, panel.second) and 1.inv()) to (minOf(panel.first, panel.second) and 1.inv())

    fun resolveChoice(panel: Pair<Int, Int>, choice: String, portrait: Boolean = false, shape: String = SessionPrefs.SHAPE_AUTO): Pair<Int, Int> {
        fun orient(size: Pair<Int, Int>) = if (portrait) size.second to size.first else size
        if (choice == MATCH_SCREEN) return orient(screenSize(panel))
        followScale(choice)?.let { return orient(scaledDown(screenSize(panel), it)) }
        presetHeight(choice)?.let { return orient(resolve(panel, it, shape)) }
        val parts = choice.split('x').map { it.toIntOrNull() }
        return if (parts.size == 2 && parts.all { it != null && it > 0 }) parts[0]!! to parts[1]!!
        else orient(resolve(panel, 720, shape))
    }

    fun resolveOutput(panel: Pair<Int, Int>, choice: String, portrait: Boolean = false): Output {
        val size = resolveChoice(panel, choice, portrait)
        return if (isFollow(choice)) Output(size, resolveChoice(panel, MATCH_SCREEN, portrait)) else Output(size)
    }

    fun resolutionOptions(panel: Pair<Int, Int>, shape: String = SessionPrefs.SHAPE_AUTO): List<String> {
        val panelHeight = minOf(panel.first, panel.second)
        return PRESET_HEIGHTS.filter { it <= panelHeight }.map { "${it}p" }
            .filter { resolveChoice(panel, it, shape = shape) != screenSize(panel) } + MATCH_SCREEN + FOLLOW_SCREEN + FOLLOW_SCALES.map(::followScaled)
    }

    fun monitorChoices(panel: Pair<Int, Int>): List<String> =
        resolutionOptions(panel, SessionPrefs.SHAPE_EXACT).filter { presetHeight(it) != null } + MONITOR_DEFAULT

    fun monitorKey(display: Display): String {
        val product = if (Build.VERSION.SDK_INT >= 31) display.deviceProductInfo else null
        val modes = display.supportedModes.map { it.physicalWidth to it.physicalHeight }
        return monitorKey(display.name, product?.manufacturerPnpId, product?.productId, modes)
    }

    internal fun monitorKey(name: String, manufacturer: String?, product: String?, modes: List<Pair<Int, Int>>): String {
        // Product information distinguishes displays reporting the same generic label; the mode
        // inventory provides a stable fallback when Android does not expose product information.
        val sizes = modes.distinct().sortedWith(compareBy({ it.first }, { it.second }))
            .joinToString(",") { "${it.first}x${it.second}" }
        val identity = if (!manufacturer.isNullOrBlank() && !product.isNullOrBlank())
            listOf("product", manufacturer, product) else listOf("display", name, sizes)
        return identity.joinToString("|") { "${it.length}:$it" }
    }

    internal fun monitorSelection(monitor: Pair<Int, Int>, savedChoice: String?): String =
        savedChoice?.takeIf { it in monitorChoices(monitor) } ?: MONITOR_DEFAULT

    internal fun externalMonitorSize(monitor: Pair<Int, Int>, savedChoice: String?): Pair<Int, Int> {
        val choice = monitorSelection(monitor, savedChoice)
        return resolveChoice(monitor, if (choice == MONITOR_DEFAULT) MATCH_SCREEN else choice,
            portrait = monitor.second > monitor.first, shape = SessionPrefs.SHAPE_EXACT)
    }

    /** The game size droiddeck-steam-ui-scale seeds on the phone ("-" for none), then the one for [monitor]. */
    internal fun monitorGameSizes(phone: Pair<Int, Int>, monitor: Pair<Int, Int>): String? {
        fun scaled(lines: Int, long: Int, short: Int) = Math.rint(lines.toDouble() * long / short / 2).toInt() * 2
        val (width, height) = monitor
        if (width < height || height < 720) return null
        val seeded = if (phone.first < phone.second || phone.second <= 720) "-"
            else "${maxOf(scaled(720, phone.first, phone.second), 1280)}x720"
        return "$seeded " + if (width * 9 >= height * 16) "${scaled(720, width, height)}x720" else "1280x${scaled(1280, height, width)}"
    }

    internal fun attachedOutput(
        live: Output?, previous: Output, running: Boolean, restoringAfterMonitor: Boolean, default: () -> Output,
    ): Output = live ?: if (running && !restoringAfterMonitor) previous else default()

    fun followSize(width: Int, height: Int, controlsBelow: Boolean = false, scale: Float = 1f): Pair<Int, Int>? =
        if (width <= 0 || height <= 0 ||
            (if (controlsBelow) width else minOf(width, height)) < FOLLOW_MIN_SIDE) null
        else scaledDown(width to height, scale)

    fun followOutput(width: Int, height: Int, controlsBelow: Boolean = false, scale: Float = 1f): Output? =
        followSize(width, height, controlsBelow, scale)?.let { Output(it, width to height) }

    private fun scaledDown(size: Pair<Int, Int>, scale: Float): Pair<Int, Int> =
        (Math.round(size.first / scale) and 1.inv()) to (Math.round(size.second / scale) and 1.inv())

    const val UNFOLDED_MAX_GAME_SHARE = 0.8f

    fun foldable(context: Context): Boolean =
        context.packageManager.hasSystemFeature("android.hardware.sensor.hinge_angle")

    const val UNFOLDED_MIN_DP = 600

    fun unfoldedGameHeight(width: Int, height: Int, tabRow: Int = 0, aspect: Float = 0f): Int {
        val row = tabRow.coerceAtLeast(0)
        val cap = (height * UNFOLDED_MAX_GAME_SHARE).toInt()
        if (aspect > 0f && aspect < 16f / 9f) return minOf((width / aspect).toInt(), cap - row).coerceAtLeast(0) and 1.inv()
        return (minOf(width * 9 / 16, cap) - row).coerceAtLeast(0) and 1.inv()
    }

    fun unfoldedControlsWanted(
        enabled: Boolean,
        foldable: Boolean,
        controllerConnected: Boolean,
        keepWithController: Boolean,
        gamepadAvailable: Boolean,
        pip: Boolean,
        width: Int,
        height: Int,
        smallestWidthDp: Int,
    ): Boolean = enabled && (keepWithController || !controllerConnected) && gamepadAvailable &&
        !pip && width > 0 && height > 0 &&
        (height > width || (foldable && smallestWidthDp >= UNFOLDED_MIN_DP))


    fun panelSize(context: Context): Pair<Int, Int> {
        val manager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        @Suppress("DEPRECATION")
        return panelSize(manager.defaultDisplay)
    }

    fun panelSize(display: Display, portrait: Boolean = false): Pair<Int, Int> =
        resolveChoice(displaySize(display), MATCH_SCREEN, portrait)

    fun orientedPanelSize(display: Display): Pair<Int, Int> = displaySize(display).let {
        resolveChoice(it, MATCH_SCREEN, portrait = it.second > it.first)
    }

    @Suppress("DEPRECATION")
    private fun displaySize(display: Display): Pair<Int, Int> {
        val size = android.graphics.Point().also(display::getRealSize)
        return if (size.x > 0 && size.y > 0) size.x to size.y
        else display.mode.let { it.physicalWidth to it.physicalHeight }
    }

    fun steamControlsSize(width: Int, height: Int): Pair<Int, Int> =
        (width and 1.inv()) to unfoldedGameHeight(width, height, aspect = STEAM_CONTROLS_ASPECT)

    fun resolve(panel: Pair<Int, Int>, cap: Int, shape: String, custom: Pair<Int, Int>? = null): Pair<Int, Int> {
        custom?.let { return it }
        val panelW = maxOf(panel.first, panel.second).toFloat()
        val panelH = minOf(panel.first, panel.second).toFloat().coerceAtLeast(1f)
        val aspect = when (shape) {
            SessionPrefs.SHAPE_WIDE -> 16f / 9f
            SessionPrefs.SHAPE_EXACT -> panelW / panelH
            else -> maxOf(panelW / panelH, 16f / 9f)
        }
        val height = (if (cap <= 0) panelH else minOf(panelH, cap.toFloat())).toInt()
        return ((height * aspect).toInt() and 1.inv()) to (height and 1.inv())
    }

    fun canStretch16x9(size: Pair<Int, Int>): Boolean =
        (size.second * 16 + 4) / 9 / 2 * 2 > size.first || (size.first * 9 + 8) / 16 / 2 * 2 > size.second
}
