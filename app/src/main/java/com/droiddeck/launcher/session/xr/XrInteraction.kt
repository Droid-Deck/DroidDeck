package com.droiddeck.launcher.session.xr

import kotlin.math.PI
import kotlin.math.abs

/**
 * [barButton]: the grab bar has a button at its left end; the menu has its own close button instead.
 * [tilt]: how far the panel leans back from upright, in radians, as a keyboard lies on a desk.
 */
internal enum class XrPanelKind(
    val key: String, val resizable: Boolean, val chrome: Boolean, val barButton: Boolean = false, val tilt: Float = 0f,
) {
    MENU("menu", resizable = true, chrome = true),
    PET_HEAD("pet_head", resizable = false, chrome = false),
    PET_CHAT("pet_chat", resizable = true, chrome = true, barButton = true),
    KEYBOARD("keyboard_desk", resizable = true, chrome = true, barButton = true, tilt = (PI / 4).toFloat());

    /** Turned towards [head] about the vertical axis, then leant back by [tilt]. */
    fun orient(position: Vec3, head: Vec3): Quat = facing(position, head) * Quat.pitch(-tilt)
}

/** Where a panel is and how big, in metres; [pixelWidth] and [pixelHeight] are its surface's size. */
internal class XrPanelState(val kind: XrPanelKind, var pose: Pose, var width: Float, var height: Float) {
    var pixelWidth = XrUnits.pixels(width)
    var pixelHeight = XrUnits.pixels(height)
    /** 0 while it opens or closes from [animationFrom], 1 when it is in place and takes input. */
    var scale = 1f
    var animationFrom: Vec3? = null

    val shownPose: Pose get() = animationFrom?.let { Pose(pose.orientation, Vec3.lerp(it, pose.position, scale)) } ?: pose
    val interactive: Boolean get() = scale >= 1f

    fun hit(ray: Pose): XrHit? = hitPlane(ray, bounded = true)

    /** Where [ray] meets this panel's plane; [bounded] limits it to the panel itself. */
    fun hitPlane(ray: Pose, bounded: Boolean, plane: Pose = pose, w: Float = width, h: Float = height): XrHit? {
        val normal = plane.orientation.rotate(Vec3(0f, 0f, 1f))
        val direction = ray.forward
        val denominator = direction dot normal
        if (denominator > -1e-4f) return null
        val distance = ((plane.position - ray.position) dot normal) / denominator
        if (distance <= 0f) return null
        val local = plane.toLocal(ray.position + direction * distance)
        if (bounded && (abs(local.x) > w / 2f || abs(local.y) > h / 2f)) return null
        return XrHit(this, local.x, local.y, distance)
    }

    fun u(localX: Float) = (localX / width + 0.5f).coerceIn(0f, 1f)
    fun v(localY: Float) = (0.5f - localY / height).coerceIn(0f, 1f)
    fun pixelX(localX: Float) = u(localX) * pixelWidth
    fun pixelY(localY: Float) = v(localY) * pixelHeight

    /** The grab bar runs along the bottom, as under Quest's own windows, with its button at the left end. */
    fun inBar(hit: XrHit) = kind.chrome && hit.y + 0.5f * height <= XrUnits.BAR_METRES
    fun inBarButtons(hit: XrHit) = kind.barButton && inBar(hit) && hit.x + 0.5f * width <= XrUnits.BAR_BUTTONS_METRES
    fun inResizeGrip(hit: XrHit) = kind.resizable &&
        0.5f * width - hit.x <= XrUnits.GRIP_METRES && hit.y + 0.5f * height <= XrUnits.GRIP_METRES
}

internal class XrHit(val panel: XrPanelState, val x: Float, val y: Float, val distance: Float)

internal object XrUnits {
    const val DP_PER_METRE = 900f
    const val DENSITY = 2f
    const val DPI = 320
    const val BAR_METRES = 52f / DP_PER_METRE
    const val BAR_BUTTONS_DP = 150f
    const val BAR_BUTTONS_METRES = BAR_BUTTONS_DP / DP_PER_METRE
    const val GRIP_METRES = 0.05f
    const val MIN_METRES = 0.3f
    const val MAX_METRES = 1.6f
    const val MIN_DISTANCE = 0.4f
    const val MAX_DISTANCE = 3f
    fun pixels(metres: Float) = (metres * DP_PER_METRE * DENSITY).toInt().coerceAtLeast(16)
}

internal sealed class XrPointerEvent(val panel: XrPanelState) {
    class Down(panel: XrPanelState, val x: Float, val y: Float, val hand: Int = 0) : XrPointerEvent(panel)
    class Move(panel: XrPanelState, val x: Float, val y: Float, val hand: Int = 0) : XrPointerEvent(panel)
    class Up(panel: XrPanelState, val x: Float, val y: Float, val hand: Int = 0) : XrPointerEvent(panel)
    class Cancel(panel: XrPanelState, val hand: Int = 0) : XrPointerEvent(panel)
    class Scroll(panel: XrPanelState, val x: Float, val y: Float, val amount: Float) : XrPointerEvent(panel)
    class Back(panel: XrPanelState) : XrPointerEvent(panel)
    class Click(panel: XrPanelState) : XrPointerEvent(panel)
    class Resized(panel: XrPanelState) : XrPointerEvent(panel)
    class Moved(panel: XrPanelState) : XrPointerEvent(panel)
}

internal class XrInteractionOut {
    val events = mutableListOf<XrPointerEvent>()
    val masks = BooleanArray(2)
    val lasers = FloatArray(2)
    val ticks = BooleanArray(2)
    /** Where each controller points on each panel, in its pixels, left hand first; panels with no entry show none. */
    val cursors = mutableMapOf<XrPanelState, MutableList<Pair<Float, Float>>>()

    fun point(panel: XrPanelState, x: Float, y: Float) {
        cursors.getOrPut(panel) { mutableListOf() } += x to y
    }
}

/**
 * What the two controllers do to the panels each frame. A controller acts on a panel only while it
 * points at one, or while it holds one it picked up, pressed or is resizing; only then is its input
 * taken from the game.
 */
internal class XrInteraction {
    private sealed class Hold {
        object None : Hold()
        class Press(val panel: XrPanelState, var x: Float, var y: Float) : Hold()
        class Move(val panel: XrPanelState, var offset: Vec3, val byGrip: Boolean) : Hold()
        class Resize(val panel: XrPanelState, val plane: Pose, val width: Float, val height: Float, val startX: Float, val startY: Float) : Hold()
        class HeadPress(val panel: XrPanelState, val startX: Float, val startY: Float, val offset: Vec3) : Hold()
    }

    private val holds = arrayOf<Hold>(Hold.None, Hold.None)
    private val trigger = BooleanArray(2)
    private val grip = BooleanArray(2)
    private val secondary = BooleanArray(2)

    fun holding(panel: XrPanelState) = holds.any { held(it) === panel }

    private fun held(hold: Hold): XrPanelState? = when (hold) {
        is Hold.Press -> hold.panel
        is Hold.Move -> hold.panel
        is Hold.Resize -> hold.panel
        is Hold.HeadPress -> hold.panel
        Hold.None -> null
    }

    /** Lets go of everything, as when the immersive view goes. A button still held counts only once let go and pressed again. */
    fun reset() {
        holds.fill(Hold.None)
        trigger.fill(true)
        grip.fill(true)
        secondary.fill(true)
    }

    /** Cancels a press and ends a move or resize where it is, as when the headset loses focus; then [reset]. */
    fun cancel(out: XrInteractionOut) {
        for ((hand, hold) in holds.withIndex()) when (hold) {
            is Hold.Press -> out.events += XrPointerEvent.Cancel(hold.panel, hand)
            is Hold.Move -> out.events += XrPointerEvent.Moved(hold.panel)
            is Hold.Resize -> out.events += XrPointerEvent.Resized(hold.panel)
            else -> Unit
        }
        reset()
    }

    /** Lets go of [panel], as when it closes. */
    fun release(panel: XrPanelState, out: XrInteractionOut) {
        for (hand in 0..1) if (held(holds[hand]) === panel) {
            if (holds[hand] is Hold.Press) out.events += XrPointerEvent.Cancel(panel, hand)
            holds[hand] = Hold.None
        }
    }

    fun update(head: Pose, hands: List<XrHand>, panels: List<XrPanelState>, dtSeconds: Float): XrInteractionOut {
        val out = XrInteractionOut()
        for (hand in 0..1) handFrame(hand, head, hands[hand], panels.filter { it.interactive }, dtSeconds, out)
        return out
    }

    private fun handFrame(index: Int, head: Pose, hand: XrHand, panels: List<XrPanelState>, dt: Float, out: XrInteractionOut) {
        val wasTrigger = trigger[index]
        val wasGrip = grip[index]
        val wasSecondary = secondary[index]
        trigger[index] = if (wasTrigger) hand.trigger > 0.4f else hand.trigger > 0.6f
        grip[index] = if (wasGrip) hand.squeeze > 0.5f else hand.squeeze > 0.7f
        secondary[index] = hand.secondary
        val triggerDown = trigger[index] && !wasTrigger
        val triggerUp = !trigger[index] && wasTrigger
        val gripDown = grip[index] && !wasGrip
        val secondaryDown = secondary[index] && !wasSecondary
        val hold = holds[index]
        if (!hand.active) {
            if (hold is Hold.Press) out.events += XrPointerEvent.Cancel(hold.panel, index)
            if (hold is Hold.Move) out.events += XrPointerEvent.Moved(hold.panel)
            if (hold is Hold.Resize) out.events += XrPointerEvent.Resized(hold.panel)
            holds[index] = Hold.None
            return
        }
        val ray = hand.aim
        when (hold) {
            is Hold.Move -> {
                val panel = hold.panel
                if (abs(hand.stickY) > 0.2f) {
                    val length = hold.offset.length
                    val wanted = (length * (1f + hand.stickY * 1.2f * dt)).coerceIn(XrUnits.MIN_DISTANCE, XrUnits.MAX_DISTANCE)
                    hold.offset = hold.offset.normalized() * wanted
                }
                val position = ray.toWorld(hold.offset)
                panel.pose = Pose(panel.kind.orient(position, head.position), position)
                out.masks[index] = true
                out.lasers[index] = hold.offset.length
                val released = if (hold.byGrip) !grip[index] else !trigger[index]
                if (released) {
                    holds[index] = Hold.None
                    out.events += XrPointerEvent.Moved(panel)
                }
                return
            }
            is Hold.Resize -> {
                val panel = hold.panel
                out.masks[index] = true
                hold.panel.hitPlane(ray, bounded = false, plane = hold.plane, w = hold.width, h = hold.height)?.let { hit ->
                    val left = -hold.width / 2f
                    val top = hold.height / 2f
                    val width = (hold.width + hit.x - hold.startX).coerceIn(XrUnits.MIN_METRES, XrUnits.MAX_METRES)
                    val height = (hold.height + hold.startY - hit.y).coerceIn(XrUnits.MIN_METRES, XrUnits.MAX_METRES)
                    panel.width = width
                    panel.height = height
                    panel.pose = Pose(hold.plane.orientation, hold.plane.toWorld(Vec3(left + width / 2f, top - height / 2f, 0f)))
                    out.lasers[index] = hit.distance
                }
                if (!trigger[index]) {
                    holds[index] = Hold.None
                    out.events += XrPointerEvent.Resized(panel)
                }
                return
            }
            is Hold.Press -> {
                val panel = hold.panel
                out.masks[index] = true
                val hit = panel.hitPlane(ray, bounded = false)
                if (hit != null) {
                    val x = panel.pixelX(hit.x)
                    val y = panel.pixelY(hit.y)
                    if (x != hold.x || y != hold.y) out.events += XrPointerEvent.Move(panel, x, y, index)
                    hold.x = x; hold.y = y
                    out.lasers[index] = hit.distance
                    out.point(panel, x, y)
                }
                if (secondaryDown) out.events += XrPointerEvent.Back(panel)
                if (triggerUp || !trigger[index]) {
                    out.events += if (hit != null) XrPointerEvent.Up(panel, hold.x, hold.y, index) else XrPointerEvent.Cancel(panel, index)
                    holds[index] = Hold.None
                }
                return
            }
            is Hold.HeadPress -> {
                val panel = hold.panel
                out.masks[index] = true
                val hit = panel.hitPlane(ray, bounded = false)
                if (hit != null) {
                    out.lasers[index] = hit.distance
                    val moved = Vec3(hit.x - hold.startX, hit.y - hold.startY, 0f).length
                    if (moved > HEAD_DRAG_METRES) {
                        holds[index] = Hold.Move(panel, hold.offset, byGrip = false)
                        val position = ray.toWorld(hold.offset)
                        panel.pose = Pose(panel.kind.orient(position, head.position), position)
                        return
                    }
                }
                if (!trigger[index]) {
                    holds[index] = Hold.None
                    if (panel.hit(ray) != null) out.events += XrPointerEvent.Click(panel)
                }
                return
            }
            Hold.None -> Unit
        }
        val hit = panels.mapNotNull { it.hit(ray) }.minByOrNull { it.distance } ?: return
        val panel = hit.panel
        out.masks[index] = true
        out.lasers[index] = hit.distance
        val x = panel.pixelX(hit.x)
        val y = panel.pixelY(hit.y)
        out.point(panel, x, y)
        val other = holds[1 - index]
        val heldByOther = held(other) === panel && other !is Hold.Press
        when {
            heldByOther -> Unit
            gripDown -> {
                holds[index] = Hold.Move(panel, ray.toLocal(panel.pose.position), byGrip = true)
                out.ticks[index] = true
            }
            triggerDown && panel.kind == XrPanelKind.PET_HEAD ->
                holds[index] = Hold.HeadPress(panel, hit.x, hit.y, ray.toLocal(panel.pose.position))
            triggerDown && panel.inResizeGrip(hit) -> {
                holds[index] = Hold.Resize(panel, panel.pose, panel.width, panel.height, hit.x, hit.y)
                out.ticks[index] = true
            }
            triggerDown && panel.inBar(hit) && !panel.inBarButtons(hit) -> {
                holds[index] = Hold.Move(panel, ray.toLocal(panel.pose.position), byGrip = false)
                out.ticks[index] = true
            }
            triggerDown -> {
                holds[index] = Hold.Press(panel, x, y)
                out.events += XrPointerEvent.Down(panel, x, y, index)
            }
        }
        if (holds[index] === Hold.None) {
            if (abs(hand.stickY) > 0.25f) out.events += XrPointerEvent.Scroll(panel, x, y, hand.stickY * SCROLL_PER_SECOND * dt)
            if (secondaryDown) out.events += XrPointerEvent.Back(panel)
        }
    }

    companion object {
        const val HEAD_DRAG_METRES = 0.02f
        const val SCROLL_PER_SECOND = 12f
    }
}
