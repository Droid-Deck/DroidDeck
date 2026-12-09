package com.droiddeck.launcher.session.xr

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Typed access to the two buffers quest_xr.cpp shares each frame (app/src/main/cpp/questxr/xr_host.h).
 * The offsets here must match that header.
 */
internal object XrHostLayout {
    const val VERSION = 1
    const val LAYERS = 6
    const val STATE_SIZE = 288
    const val CONTROL_SIZE = 552
    const val POSE_SIZE = 32
    const val HAND_SIZE = 96
    const val STATE_HEAD = 32
    const val STATE_HANDS = 64
    const val HAND_GRIP = 0
    const val HAND_AIM = 32
    const val HAND_TRIGGER = 64
    const val HAND_SQUEEZE = 68
    const val HAND_STICK = 72
    const val HAND_BUTTONS = 80
    const val HAND_ACTIVE = 84
    const val CONTROL_HANDS = 8
    const val HAND_CONTROL_SIZE = 40
    const val HAND_CONTROL_MASK = 0
    const val HAND_CONTROL_LASER = 4
    const val HAND_CONTROL_HAPTIC = 8
    const val CONTROL_ORB = 88
    const val CONTROL_LAYERS = 136
    const val LAYER_SIZE = 64

    const val FLAG_SURFACE_SWAPCHAIN = 1
    const val FLAG_FOCUSED = 2
    const val MASK_INPUT = 1
    const val LAYER_ALPHA = 1
    const val LAYER_HEAD_LOCKED = 2

    const val SECONDARY_CLICK = 1 shl 2
}

internal class XrHand(
    val grip: Pose,
    val aim: Pose,
    val trigger: Float,
    val squeeze: Float,
    val stickX: Float,
    val stickY: Float,
    val buttons: Int,
    val active: Boolean,
) {
    val secondary: Boolean get() = buttons and XrHostLayout.SECONDARY_CLICK != 0

    companion object {
        val IDLE = XrHand(Pose(), Pose(), 0f, 0f, 0f, 0f, 0, false)
    }
}

internal class XrFrame(val flags: Int, val frame: Long, val displayTimeNs: Long, val head: Pose, val hands: List<XrHand>) {
    val focused: Boolean get() = flags and XrHostLayout.FLAG_FOCUSED != 0
    val surfaces: Boolean get() = flags and XrHostLayout.FLAG_SURFACE_SWAPCHAIN != 0
}

internal class XrHaptic(val durationMs: Int, val amplitude: Float, val frequency: Float = 0f)

internal class XrLayerOut(
    val id: Int,
    val pose: Pose,
    val width: Float,
    val height: Float,
    val order: Int,
    val alpha: Boolean = true,
)

internal class XrControlOut {
    val masks = BooleanArray(2)
    val lasers = FloatArray(2)
    val haptics = arrayOfNulls<XrHaptic>(2)
    var orb: Orb? = null
    val layers = mutableListOf<XrLayerOut>()

    class Orb(val position: Vec3, val radius: Float, val progress: Float, val burst: Float)
}

internal class XrHost(state: ByteBuffer, control: ByteBuffer) {
    private val state = state.order(ByteOrder.nativeOrder())
    private val control = control.order(ByteOrder.nativeOrder())
    private val hapticIds = LongArray(2)

    init {
        require(state.capacity() >= XrHostLayout.STATE_SIZE && control.capacity() >= XrHostLayout.CONTROL_SIZE) { "XR host buffers too small" }
    }

    fun read(): XrFrame = readFrame(state)

    fun write(out: XrControlOut) = writeControl(control, out, hapticIds)

    companion object {
        fun readPose(b: ByteBuffer, at: Int) = Pose(
            Quat(b.getFloat(at), b.getFloat(at + 4), b.getFloat(at + 8), b.getFloat(at + 12)),
            Vec3(b.getFloat(at + 16), b.getFloat(at + 20), b.getFloat(at + 24)),
        )

        fun writePose(b: ByteBuffer, at: Int, pose: Pose) {
            b.putFloat(at, pose.orientation.x); b.putFloat(at + 4, pose.orientation.y)
            b.putFloat(at + 8, pose.orientation.z); b.putFloat(at + 12, pose.orientation.w)
            b.putFloat(at + 16, pose.position.x); b.putFloat(at + 20, pose.position.y); b.putFloat(at + 24, pose.position.z)
            b.putInt(at + 28, 0)
        }

        fun readFrame(b: ByteBuffer): XrFrame {
            val hands = (0 until 2).map { hand ->
                val at = XrHostLayout.STATE_HANDS + hand * XrHostLayout.HAND_SIZE
                XrHand(
                    readPose(b, at + XrHostLayout.HAND_GRIP), readPose(b, at + XrHostLayout.HAND_AIM),
                    b.getFloat(at + XrHostLayout.HAND_TRIGGER), b.getFloat(at + XrHostLayout.HAND_SQUEEZE),
                    b.getFloat(at + XrHostLayout.HAND_STICK), b.getFloat(at + XrHostLayout.HAND_STICK + 4),
                    b.getInt(at + XrHostLayout.HAND_BUTTONS), b.getInt(at + XrHostLayout.HAND_ACTIVE) != 0,
                )
            }
            return XrFrame(b.getInt(8), b.getLong(16), b.getLong(24), readPose(b, XrHostLayout.STATE_HEAD), hands)
        }

        fun writeControl(b: ByteBuffer, out: XrControlOut, hapticIds: LongArray) {
            for (i in 0 until XrHostLayout.CONTROL_SIZE step 4) b.putInt(i, 0)
            b.putInt(0, XrHostLayout.VERSION)
            for (hand in 0 until 2) {
                val at = XrHostLayout.CONTROL_HANDS + hand * XrHostLayout.HAND_CONTROL_SIZE
                b.putInt(at + XrHostLayout.HAND_CONTROL_MASK, if (out.masks[hand]) XrHostLayout.MASK_INPUT else 0)
                b.putFloat(at + XrHostLayout.HAND_CONTROL_LASER, out.lasers[hand])
                out.haptics[hand]?.let { hapticIds[hand]++ }
                val haptic = at + XrHostLayout.HAND_CONTROL_HAPTIC
                b.putLong(haptic, hapticIds[hand])
                out.haptics[hand]?.let {
                    b.putLong(haptic + 8, it.durationMs * 1_000_000L)
                    b.putFloat(haptic + 16, it.amplitude)
                    b.putFloat(haptic + 20, it.frequency)
                }
            }
            out.orb?.let { orb ->
                val at = XrHostLayout.CONTROL_ORB
                b.putInt(at, 1)
                b.putFloat(at + 4, orb.progress); b.putFloat(at + 8, orb.burst); b.putFloat(at + 12, orb.radius)
                writePose(b, at + 16, Pose(position = orb.position))
            }
            out.layers.take(XrHostLayout.LAYERS).forEachIndexed { index, layer ->
                val at = XrHostLayout.CONTROL_LAYERS + index * XrHostLayout.LAYER_SIZE
                b.putInt(at, layer.id)
                b.putInt(at + 4, 1)
                b.putInt(at + 8, if (layer.alpha) XrHostLayout.LAYER_ALPHA else 0)
                b.putInt(at + 12, layer.order)
                writePose(b, at + 16, layer.pose)
                b.putFloat(at + 48, layer.width); b.putFloat(at + 52, layer.height)
            }
            for (index in out.layers.size until XrHostLayout.LAYERS) b.putInt(XrHostLayout.CONTROL_LAYERS + index * XrHostLayout.LAYER_SIZE, -1)
        }
    }
}
