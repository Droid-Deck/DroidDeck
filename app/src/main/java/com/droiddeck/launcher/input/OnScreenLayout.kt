package com.droiddeck.launcher.input

import android.content.Context
import android.graphics.Rect
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.session.SessionService
import com.droiddeck.launcher.session.SessionState
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

object OnScreenLayout {
    internal fun supportsFloatingSteamControls(controller: String, layout: SavedInputLayout?) =
        layout?.overlay == true &&
            (controller == SessionPrefs.CONTROLLER_DECK || controller == SessionPrefs.CONTROLLER_STEAM)

    data class Dock(val portrait: Boolean, val grips: Boolean, val left: InputControl = InputControl.LS, val right: InputControl = InputControl.RS,
        val overlayFrame: Pair<Int, Int>? = null,
    ) {
        companion object {
            fun deck(portrait: Boolean, gamepad: SavedInputLayout?): Dock {
                fun side(right: Boolean) = gamepad?.elements?.firstOrNull {
                    (it.kind == InputElementKind.STICK || it.kind == InputElementKind.TRACKPAD) && (it.x + it.width / 2f >= .5f) == right
                }?.kind
                val left = if (side(false) == InputElementKind.TRACKPAD) InputControl.LEFT_PAD else InputControl.LS
                val right = if (side(true) == InputElementKind.STICK) InputControl.RS else InputControl.RIGHT_PAD
                return Dock(portrait, true, left, right)
            }
        }
    }

    internal fun dockActionsPosition(elements: List<InputSurfaceElement>, width: Int, height: Int,
        safe: Rect, actionsWidth: Int, actionsHeight: Int, gap: Int,
    ): Pair<Int, Int> {
        val minX = safe.left
        val maxX = (width - safe.right - actionsWidth).coerceAtLeast(minX)
        val minY = safe.top
        val maxY = (height - safe.bottom - actionsHeight).coerceAtLeast(minY)
        val centerX = ((width - actionsWidth) / 2).coerceIn(minX, maxX)
        val shoulder = elements.firstOrNull { isGamepad(it) && it.control in setOf(InputControl.LB, InputControl.RB, InputControl.LT, InputControl.RT) }
        val rowY = (shoulder?.let { ((it.y + it.height / 2f) * height).roundToInt() - actionsHeight / 2 }
            ?: (minY + gap)).coerceIn(minY, maxY)
        val occupied = elements.map {
            Rect((it.x * width).roundToInt() - gap, (it.y * height).roundToInt() - gap,
                ((it.x + it.width) * width).roundToInt() + gap, ((it.y + it.height) * height).roundToInt() + gap)
        }
        val xs = (listOf(centerX, minX, maxX) + occupied.flatMap { listOf(it.left - actionsWidth, it.right) })
            .filter { it in minX..maxX }.sortedBy { abs(it - centerX) }
        val ys = (listOf(rowY, minY, maxY) + occupied.flatMap { listOf(it.top - actionsHeight, it.bottom) })
            .filter { it in minY..maxY }.sortedBy { abs(it - rowY) }
        for (y in ys) for (x in xs) {
            if (occupied.none { it.intersects(x, y, x + actionsWidth, y + actionsHeight) }) return x to y
        }
        return centerX to minY
    }

    private const val TOLERANCE = .01f
    private const val KEYBOARD_ID = "builtin:keyboard"
    private val REAR = setOf(InputControl.L4, InputControl.L5, InputControl.R4, InputControl.R5)
    private val BAR = setOf(InputControl.GUIDE, InputControl.QAM)

    fun elements(context: Context, saved: SavedInputLayout?, width: Int, height: Int, safe: Rect,
        buttonsOnly: Boolean = false, dock: Dock? = null, rearButtons: Boolean? = null,
        trackpads: Boolean? = null): List<InputSurfaceElement> {
        val frame = dock?.overlayFrame
        val placed = if (frame != null && width > 0 && height > 0 && saved != null) {
            val (frameWidth, frameHeight) = frame
            val overlay = placeElements(context, saved, frameWidth, frameHeight, Rect(), buttonsOnly, null, rearButtons, trackpads)
            fitOverlayInDock(saved.style.shown(overlay), frameWidth, frameHeight, width, height, safe)
        } else placeElements(context, saved, width, height, safe, buttonsOnly, dock, rearButtons, trackpads)
        // Docked sticks stay visible and only pick up touches inside their own bounds.
        return if (dock == null) placed else placed.map {
            if (it.kind == InputElementKind.STICK) it.copy(hideWhenIdle = false, adaptiveCapture = false) else it
        }
    }

    internal fun fixedDeckGamepad(width: Int, height: Int): List<InputSurfaceElement> {
        if (width <= 0 || height <= 0) return emptyList()
        fun box(control: InputControl, x: Int, y: Int, w: Int, h: Int = w,
            shape: InputButtonShape = InputButtonShape.ROUNDED) = InputSurfaceElement(control,
            (x - w / 2f) / 1000, (y - h / 2f) / 400, w / 1000f, h / 400f,
            floating = false, buttonShape = shape)
        fun round(control: InputControl, x: Int, y: Int, size: Int = 36) = box(control, x, y, size, shape = InputButtonShape.CIRCLE)
        fun shoulder(control: InputControl, x: Int) = box(control, x, 46, 104, 36, InputButtonShape.PILL)
        return fitOverlayInDock(listOf(
            shoulder(InputControl.LT, 80), shoulder(InputControl.LB, 198),
            shoulder(InputControl.RB, 802), shoulder(InputControl.RT, 920),
            box(InputControl.SELECT, 438, 66, 60, 32, InputButtonShape.PILL),
            box(InputControl.START, 562, 66, 60, 32, InputButtonShape.PILL),
            round(InputControl.LS, 237, 286, 136), round(InputControl.RS, 763, 286, 136),
            round(InputControl.UP, 142, 123), round(InputControl.LEFT, 105, 160),
            round(InputControl.RIGHT, 179, 160), round(InputControl.DOWN, 142, 197),
            round(InputControl.Y, 858, 123), round(InputControl.X, 821, 160),
            round(InputControl.B, 895, 160), round(InputControl.A, 858, 197),
            box(InputControl.LEFT_PAD, 419, 206, 140), box(InputControl.RIGHT_PAD, 581, 206, 140),
        ), 1000, 400, width, height, Rect())
    }

    // Compress the spacing to fit the strip, but scale each control uniformly so sticks stay round.
    private fun fitOverlayInDock(elements: List<InputSurfaceElement>, frameWidth: Int, frameHeight: Int,
        width: Int, height: Int, safe: Rect,
    ): List<InputSurfaceElement> {
        if (elements.isEmpty()) return elements
        val left = elements.minOf { it.x }
        val right = elements.maxOf { it.x + it.width }
        val top = elements.minOf { it.y }
        val bottom = elements.maxOf { it.y + it.height }
        val spanX = (max(1f, right) - min(0f, left)).coerceAtLeast(.001f)
        val spanY = (bottom - top).coerceAtLeast(.001f)
        val w = (width - safe.left - safe.right).coerceAtLeast(0).toFloat()
        val h = (height - safe.top - safe.bottom).coerceAtLeast(0).toFloat()
        val sx = w / spanX
        val sy = min(h / spanY, frameHeight.toFloat())
        val scale = min(sx / frameWidth, sy / frameHeight)
        val x0 = safe.left - min(0f, left) * sx
        val y0 = safe.top + (h - spanY * sy) / 2f - top * sy
        return elements.map { e ->
            val ew = e.width * frameWidth * scale
            val eh = e.height * frameHeight * scale
            e.copy(x = (x0 + (e.x + e.width / 2f) * sx - ew / 2f) / width,
                y = (y0 + (e.y + e.height / 2f) * sy - eh / 2f) / height,
                width = ew / width, height = eh / height)
        }
    }

    private fun placeElements(context: Context, saved: SavedInputLayout?, width: Int, height: Int, safe: Rect,
        buttonsOnly: Boolean, dock: Dock?, rearButtons: Boolean?, trackpads: Boolean?): List<InputSurfaceElement> {
        if (saved == null) return emptyList()
        if (width <= 0 || height <= 0) return saved.elements
        val portrait = dock?.portrait ?: (height > width)
        val layout = oriented(saved, portrait)
        val stored = layout.elements
        val generator = LegacyGamepadLayout(context, width, height, safe, layout.scale)
        val (reference, matched) = reference(context, layout, width, height)
        if (buttonsOnly && dock == null) return generator.buttonsOnly(stored) + fit(stored.filter { it.alwaysShown }, reference.first, reference.second, width, height, safe)
        if (dock?.portrait == true && !dock.grips && !matched && layout.aspect > 0f && layout.aspect < 1f && stored.any(::isGamepad))
            return scaleDocked(context, cluster(stored.filterNot { it.alwaysShown || isGamepad(it) && (it.id == KEYBOARD_ID || it.control in BAR) }, layout.aspect, width, height, safe), ControllerPrefs.read(context).size / 100f, width, height, safe)
        val generated = matched || PadKit.forOverlay(context, layout) != null && stored.any(::isGamepad) &&
            (dock != null || height > width && layout.aspect >= 1f || height <= width && layout.aspect > 0f && layout.aspect < 1f)
        val gamepad = if (generated) stored.filter(::isGamepad) else emptyList()
        val others = fit(stored.filterNot { generated && isGamepad(it) || dock != null && it.alwaysShown }, reference.first, reference.second, width, height, safe)
        val regenerated = when {
            gamepad.isEmpty() -> emptyList()
            dock != null -> generator.dock(gamepad, dock.portrait, dock.grips, dock.left, dock.right)
            else -> generator.regenerate(gamepad)
        }
        val placed = regenerated + gamepad.filter { g -> dock == null && optional(g) && regenerated.none { it.id == g.id } }
        val byId = (placed + others).associateBy { it.id }
        val ordered = stored.mapNotNull { byId[it.id] } + placed.filter { p -> stored.none { it.id == p.id } }
        val size = ControllerPrefs.read(context).size / 100f
        val defaultGeometry = generated &&
            ControllerPrefs.layout(context, reference.first.toInt(), reference.second.toInt()).isEmpty() &&
            ControllerPrefs.layout(context, width, height).isEmpty()
        val kit = PadKit.forOverlay(context, layout)
        if (kit == null) {
            val sized = if (dock == null) ordered else scaleDocked(context, ordered, size, width, height, safe)
            return if (portrait && defaultGeometry) sized.map(::shrinkDefaultPortraitStick) else sized
        }
        val controllerScale = layout.scale * size
        if (defaultGeometry) {
            if (dock != null || height > width) {
                val placed = ControllerPortraitGeometry(width.toFloat(), height.toFloat(), safe, context.resources.displayMetrics.density)
                    .place(ordered, kit, dock != null, controllerScale, rearButtons == true, trackpads == true)
                val sized = if (dock != null) {
                    scaleDocked(context, placed, size, width, height, safe)
                } else placed
                return if (portrait) sized.map(::shrinkDefaultPortraitStick) else sized
            }
            return ControllerOverlayGeometry(width, height, safe, context.resources.displayMetrics, controllerScale)
                .place(ordered, kit, rearButtons == true, trackpads == true)
        }
        if (dock != null || !kit.steam) {
            if (dock == null) return ordered
            return scaleDocked(context, ordered, size, width, height, safe)
        }
        return FloatingSteamOverlay(width, height, safe, context.resources.displayMetrics.density)
            .place(ordered, lowerShortcuts = generated, rearButtons = rearButtons, trackpads = trackpads)
    }

    private fun shrinkDefaultPortraitStick(element: InputSurfaceElement): InputSurfaceElement {
        if (element.kind != InputElementKind.STICK || element.id != "legacy:${element.control.id}") return element
        val width = element.width * .88f
        val height = element.height * .88f
        return element.copy(x = element.x + (element.width - width) / 2f, y = element.y + (element.height - height) / 2f,
            width = width, height = height)
    }

    private fun scaleDocked(context: Context, elements: List<InputSurfaceElement>, scale: Float, width: Int, height: Int, safe: Rect): List<InputSurfaceElement> {
        val usableWidth = (width - safe.left - safe.right).coerceAtLeast(1).toFloat() / width
        val usableHeight = (height - safe.top - safe.bottom).coerceAtLeast(1).toFloat() / height
        val leftBound = safe.left.toFloat() / width
        val rightBound = (width - safe.right).toFloat() / width
        val topBound = safe.top.toFloat() / height
        val bottomBound = (height - safe.bottom).toFloat() / height
        val scaled = elements.map { element ->
            if (!isGamepad(element)) return@map element
            val w = (element.width * scale).coerceIn(min(.001f, usableWidth), usableWidth)
            val h = (element.height * scale).coerceIn(min(.001f, usableHeight), usableHeight)
            val x = (element.x + element.width / 2f - w / 2f)
                .coerceIn(leftBound, (rightBound - w).coerceAtLeast(leftBound))
            val y = (element.y + element.height / 2f - h / 2f)
                .coerceIn(topBound, (bottomBound - h).coerceAtLeast(topBound))
            element.copy(x = x, y = y, width = w, height = h)
        }.toMutableList()
        if (scale > 1f) {
            val gap = 4f / width
            fun spacePair(leftControl: InputControl, rightControl: InputControl) {
                val li = scaled.indexOfFirst { isGamepad(it) && it.control == leftControl }
                val ri = scaled.indexOfFirst { isGamepad(it) && it.control == rightControl }
                if (li < 0 || ri < 0) return
                var left = scaled[li]
                var right = scaled[ri]
                val available = (rightBound - leftBound).coerceAtLeast(.001f)
                var gapSize = gap.coerceAtMost(available / 4f)
                if (left.width + right.width + gapSize > available) {
                    val factor = ((available - gapSize).coerceAtLeast(0f) / (left.width + right.width)).coerceAtMost(1f)
                    left = left.copy(width = left.width * factor)
                    right = right.copy(width = right.width * factor)
                }
                val total = left.width + gapSize + right.width
                val center = ((left.x + left.width / 2f) + (right.x + right.width / 2f)) / 2f
                val start = (center - total / 2f).coerceIn(leftBound, (rightBound - total).coerceAtLeast(leftBound))
                scaled[li] = left.copy(x = start)
                scaled[ri] = right.copy(x = start + left.width + gapSize)
            }
            spacePair(InputControl.LT, InputControl.LB)
            spacePair(InputControl.RB, InputControl.RT)
        }
        if (scale > 1f && ControllerPrefs.layout(context, width, height).isEmpty()) {
            repeat(scaled.size) {
                for (i in scaled.indices) {
                    if (!isGamepad(scaled[i])) continue
                    for (j in i + 1 until scaled.size) {
                        if (!isGamepad(scaled[j])) continue
                        val a = scaled[i]
                        val b = scaled[j]
                        val overlapX = min(a.x + a.width, b.x + b.width) - max(a.x, b.x)
                        val overlapY = min(a.y + a.height, b.y + b.height) - max(a.y, b.y)
                        if (overlapX <= 0f || overlapY <= 0f) continue

                        val centerAX = a.x + a.width / 2f
                        val centerBX = b.x + b.width / 2f
                        val centerAY = a.y + a.height / 2f
                        val centerBY = b.y + b.height / 2f
                        if (overlapX / min(a.width, b.width) <= overlapY / min(a.height, b.height)) {
                            val gapX = 2f / width
                            val available = (rightBound - leftBound).coerceAtLeast(.001f)
                            val leftFirst = centerAX <= centerBX
                            val factor = ((available - gapX).coerceAtLeast(0f) / (a.width + b.width)).coerceIn(0f, 1f)
                            val aw = a.width * factor
                            val ah = a.height * factor
                            val bw = b.width * factor
                            val bh = b.height * factor
                            val total = aw + gapX + bw
                            val center = ((centerAX + centerBX) / 2f).coerceIn(
                                leftBound + total / 2f,
                                (rightBound - total / 2f).coerceAtLeast(leftBound + total / 2f))
                            val firstX = center - total / 2f
                            val secondX = firstX + (if (leftFirst) aw else bw) + gapX
                            scaled[i] = if (leftFirst) {
                                a.copy(x = firstX, y = centerAY - ah / 2f, width = aw, height = ah)
                            } else {
                                a.copy(x = secondX, y = centerAY - ah / 2f, width = aw, height = ah)
                            }
                            scaled[j] = if (leftFirst) {
                                b.copy(x = secondX, y = centerBY - bh / 2f, width = bw, height = bh)
                            } else {
                                b.copy(x = firstX, y = centerBY - bh / 2f, width = bw, height = bh)
                            }
                        } else {
                            val gapY = 2f / height
                            val available = (bottomBound - topBound).coerceAtLeast(.001f)
                            val topFirst = centerAY <= centerBY
                            val factor = ((available - gapY).coerceAtLeast(0f) / (a.height + b.height)).coerceIn(0f, 1f)
                            val aw = a.width * factor
                            val ah = a.height * factor
                            val bw = b.width * factor
                            val bh = b.height * factor
                            val total = ah + gapY + bh
                            val center = ((centerAY + centerBY) / 2f).coerceIn(
                                topBound + total / 2f,
                                (bottomBound - total / 2f).coerceAtLeast(topBound + total / 2f))
                            val firstY = center - total / 2f
                            val secondY = firstY + (if (topFirst) ah else bh) + gapY
                            scaled[i] = if (topFirst) {
                                a.copy(x = centerAX - aw / 2f, y = firstY, width = aw, height = ah)
                            } else {
                                a.copy(x = centerAX - aw / 2f, y = secondY, width = aw, height = ah)
                            }
                            scaled[j] = if (topFirst) {
                                b.copy(x = centerBX - bw / 2f, y = secondY, width = bw, height = bh)
                            } else {
                                b.copy(x = centerBX - bw / 2f, y = firstY, width = bw, height = bh)
                            }
                        }
                    }
                }
            }
        }
        return scaled
    }

    fun oriented(layout: SavedInputLayout, width: Int, height: Int): SavedInputLayout = oriented(layout, height > width)

    private fun oriented(layout: SavedInputLayout, portrait: Boolean): SavedInputLayout {
        if (layout.rotated.isEmpty() || layout.aspect <= 0f || (layout.aspect < 1f) == portrait || (layout.rotatedAspect < 1f) != portrait) return layout
        val rotated = layout.rotated.associateBy { it.id }
        return layout.copy(elements = layout.elements.map { e -> rotated[e.id]?.let { e.copy(x = it.x, y = it.y, width = it.width, height = it.height) } ?: e } +
            layout.rotated.filter { r -> optional(r) && layout.elements.none { it.id == r.id } },
            aspect = layout.rotatedAspect, scale = layout.rotatedScale, rotated = emptyList(), rotatedAspect = 0f, rotatedScale = 1f)
    }

    fun withFrame(context: Context, saved: SavedInputLayout, elements: List<InputSurfaceElement>, aspect: Float,
        scale: Float = saved.scale, frame: Pair<Int, Int>? = null): SavedInputLayout {
        val (_, metrics) = InputLibraries.primaryDisplay(context)
        val generated = generatedSize(context, saved, metrics.widthPixels, metrics.heightPixels) != null
        val portraitMain = saved.aspect > 0f && saved.aspect < 1f
        if (aspect <= 0f || aspect >= 1f || portraitMain && !generated) {
            val rotated = if (aspect >= 1f && portraitMain && !generated) Triple(saved.elements, saved.aspect, saved.scale) else Triple(saved.rotated, saved.rotatedAspect, saved.rotatedScale)
            return saved.copy(elements = elements, aspect = aspect, scale = scale, rotated = rotated.first,
                frameWidth = frame?.first ?: saved.frameWidth, frameHeight = frame?.second ?: saved.frameHeight,
                rotatedAspect = if (rotated.first.isEmpty()) 0f else rotated.second, rotatedScale = if (rotated.first.isEmpty()) 1f else rotated.third)
        }
        val main = if (portraitMain) 1f / saved.aspect else saved.aspect.takeIf { it > 0f } ?: (1f / aspect)
        val ids = elements.associateBy { it.id }
        val kept = saved.elements.mapNotNull { e -> ids[e.id]?.copy(x = e.x, y = e.y, width = e.width, height = e.height) }
        val added = fit(elements.filter { d -> !optional(d) && saved.elements.none { it.id == d.id } }, aspect, 1f, (main * 1000).roundToInt().coerceAtLeast(1), 1000, Rect())
        return saved.copy(elements = kept + added, aspect = main, rotated = elements, rotatedAspect = aspect, rotatedScale = scale)
    }

    fun optionalControls(context: Context): Pair<Boolean?, Boolean?> {
        val steam = SessionState.mode == SessionService.MODE_STEAM && SessionState.deckPad
        return SessionPrefs.oscRearButtons(context).takeIf { steam } to SessionPrefs.oscTrackpads(context).takeIf { steam }
    }

    fun editorElements(context: Context, layout: SavedInputLayout, width: Int, height: Int, edited: Boolean = false, safe: Rect = Rect()): List<InputSurfaceElement> {
        val (rear, pads) = optionalControls(context)
        return elements(context, if (edited && width > 0 && height > 0) layout.copy(aspect = width.toFloat() / height) else layout, width, height, safe,
            rearButtons = rear, trackpads = pads)
    }

    fun editorFrame(layout: SavedInputLayout, displayed: List<InputSurfaceElement>): List<InputSurfaceElement> {
        val byId = displayed.associateBy { it.id }
        return layout.elements.map { byId[it.id] ?: it } + displayed.filter { d ->
            optional(d) && layout.elements.none { it.id == d.id }
        }
    }

    fun safeInsets(insets: android.view.WindowInsets?, docked: Boolean): Rect {
        val cutout = if (android.os.Build.VERSION.SDK_INT >= 28) insets?.displayCutout else null
        return Rect(cutout?.safeInsetLeft ?: 0, if (docked) 0 else cutout?.safeInsetTop ?: 0, cutout?.safeInsetRight ?: 0, cutout?.safeInsetBottom ?: 0)
    }

    fun fit(elements: List<InputSurfaceElement>, referenceWidth: Float, referenceHeight: Float, width: Int, height: Int, safe: Rect): List<InputSurfaceElement> {
        val w = width.toFloat()
        val h = height.toFloat()
        val screenScale = min(w / referenceWidth, h / referenceHeight)
        val safeWidth = (w - safe.left - safe.right).coerceAtLeast(0f)
        val safeHeight = (h - safe.top - safe.bottom).coerceAtLeast(0f)
        val placed = arrayOfNulls<InputSurfaceElement>(elements.size)
        // Touching controls (a D-pad's arms, a face cluster) move as one so a screen of another shape can't pull them apart.
        for (group in touchingGroups(elements, referenceWidth, referenceHeight)) {
            val gx = group.minOf { elements[it].x }
            val gy = group.minOf { elements[it].y }
            val gw = group.maxOf { elements[it].x + elements[it].width } - gx
            val gh = group.maxOf { elements[it].y + elements[it].height } - gy
            val scale = minOf(screenScale,
                if (gw > 0f) safeWidth / (gw * referenceWidth) else screenScale,
                if (gh > 0f) safeHeight / (gh * referenceHeight) else screenScale)
            val left = anchor(gx, gw, referenceWidth, w, scale)
                .coerceIn(safe.left.toFloat(), max(safe.left.toFloat(), w - safe.right - gw * referenceWidth * scale))
            val top = anchor(gy, gh, referenceHeight, h, scale)
                .coerceIn(safe.top.toFloat(), max(safe.top.toFloat(), h - safe.bottom - gh * referenceHeight * scale))
            for (i in group) {
                val e = elements[i]
                val ew = e.width * referenceWidth * scale
                val eh = e.height * referenceHeight * scale
                val fitted = e.copy(x = (left + (e.x - gx) * referenceWidth * scale) / w, y = (top + (e.y - gy) * referenceHeight * scale) / h,
                    width = ew / w, height = eh / h)
                // The editor's minimum size would expand a shrunken member out of the safe area.
                placed[i] = if (scale < screenScale) fitted else fitted.bounded()
            }
        }
        return placed.map { it!! }
    }

    private fun touchingGroups(elements: List<InputSurfaceElement>, referenceWidth: Float, referenceHeight: Float): List<List<Int>> {
        val parent = IntArray(elements.size) { it }
        fun root(i: Int): Int = if (parent[i] == i) i else root(parent[i]).also { parent[i] = it }
        for (i in elements.indices) for (j in i + 1 until elements.size) {
            val a = elements[i]
            val b = elements[j]
            val gap = minOf(a.width * referenceWidth, a.height * referenceHeight, b.width * referenceWidth, b.height * referenceHeight) * .25f
            val apartX = max(a.x, b.x) * referenceWidth - min(a.x + a.width, b.x + b.width) * referenceWidth
            val apartY = max(a.y, b.y) * referenceHeight - min(a.y + a.height, b.y + b.height) * referenceHeight
            if (apartX <= gap && apartY <= gap) parent[root(i)] = root(j)
        }
        return elements.indices.groupBy(::root).values.toList()
    }

    private fun cluster(elements: List<InputSurfaceElement>, aspect: Float, width: Int, height: Int, safe: Rect): List<InputSurfaceElement> {
        if (elements.isEmpty()) return elements
        val left = elements.minOf { it.x } * aspect
        val top = elements.minOf { it.y }
        val spanX = (elements.maxOf { it.x + it.width } * aspect - left).coerceAtLeast(.0001f)
        val spanY = (elements.maxOf { it.y + it.height } - top).coerceAtLeast(.0001f)
        val w = (width - safe.left - safe.right).toFloat().coerceAtLeast(1f)
        val h = (height - safe.top - safe.bottom).toFloat().coerceAtLeast(1f)
        val scale = minOf(w / aspect, w / spanX, h / spanY)
        val originX = safe.left + (w - spanX * scale) / 2f - left * scale
        val originY = safe.top + (h - spanY * scale) / 2f - top * scale
        return elements.map { e ->
            e.copy(x = (originX + e.x * aspect * scale) / width, y = (originY + e.y * scale) / height,
                width = e.width * aspect * scale / width, height = e.height * scale / height)
        }
    }

    private fun anchor(start: Float, size: Float, reference: Float, actual: Float, scale: Float): Float {
        val centre = start + size / 2f
        val scaled = size * reference * scale
        return when {
            centre < 1f / 3f -> start * reference * scale
            centre > 2f / 3f -> actual - (1f - start - size) * reference * scale - scaled
            else -> centre * actual - scaled / 2f
        }
    }

    private fun optional(e: InputSurfaceElement) = e.id == "legacy:${e.control.id}" && (e.control.isTrackpad || e.control in REAR)

    private fun isGamepad(e: InputSurfaceElement) = e.id.startsWith("legacy:") || e.id == KEYBOARD_ID

    fun generatedSize(context: Context, layout: SavedInputLayout, width: Int, height: Int): Pair<Int, Int>? =
        reference(context, layout, width, height).takeIf { it.second }?.first?.let { it.first.toInt() to it.second.toInt() }

    private fun reference(context: Context, layout: SavedInputLayout, width: Int, height: Int): Pair<Pair<Float, Float>, Boolean> {
        val (display, metrics) = InputLibraries.primaryDisplay(context)
        val long = max(metrics.widthPixels, metrics.heightPixels).coerceAtLeast(1)
        val short = min(metrics.widthPixels, metrics.heightPixels).coerceAtLeast(1)
        val gamepad = layout.elements.filter(::isGamepad)
        if (gamepad.any { it.id.startsWith("legacy:") }) {
            val named = layout.id.removePrefix("migrated.layout.").takeIf { it != layout.id }?.split('x')?.mapNotNull { it.toIntOrNull() }
                ?.takeIf { it.size == 2 && it.all { size -> size > 0 } }?.let { it[0] to it[1] }
            val aspectSize = layout.aspect.takeIf { layout.overlay && it > 0f }
                ?.let { (it * height).roundToInt().coerceAtLeast(1) to height }
            val frame = (layout.frameWidth to layout.frameHeight).takeIf { it.first > 0 && it.second > 0 }
            for ((w, h) in listOfNotNull(named, frame, width to height, aspectSize, long to short, short to long).distinct()) {
                val generator = LegacyGamepadLayout(display, w, h, scale = layout.scale)
                val sizedGenerator = LegacyGamepadLayout(
                    display, w, h, scale = layout.scale,
                    sizeOverride = ControllerPrefs.read(context).size
                )
                if (matches(gamepad, generator.elements()) || matches(gamepad, generator.elements(previousStickGeometry = true)) ||
                    matches(gamepad, sizedGenerator.elements()) || matches(gamepad, sizedGenerator.elements(previousStickGeometry = true))) {
                    return (w.toFloat() to h.toFloat()) to true
                }
            }
        }
        val aspect = layout.aspect.takeIf { it > 0f } ?: (long.toFloat() / short)
        return (aspect to 1f) to false
    }

    private fun matches(stored: List<InputSurfaceElement>, generated: List<InputSurfaceElement>): Boolean {
        val byId = generated.associateBy { it.id }
        return stored.all { e ->
            val g = byId[e.id] ?: return@all false
            abs(e.x - g.x) <= TOLERANCE && abs(e.y - g.y) <= TOLERANCE && abs(e.width - g.width) <= TOLERANCE && abs(e.height - g.height) <= TOLERANCE
        }
    }
}
