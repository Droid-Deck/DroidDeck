package com.droiddeck.launcher.session.xr

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

internal data class Vec3(val x: Float, val y: Float, val z: Float) {
    operator fun plus(o: Vec3) = Vec3(x + o.x, y + o.y, z + o.z)
    operator fun minus(o: Vec3) = Vec3(x - o.x, y - o.y, z - o.z)
    operator fun times(s: Float) = Vec3(x * s, y * s, z * s)
    infix fun dot(o: Vec3) = x * o.x + y * o.y + z * o.z
    infix fun cross(o: Vec3) = Vec3(y * o.z - z * o.y, z * o.x - x * o.z, x * o.y - y * o.x)
    val length: Float get() = sqrt(this dot this)
    fun normalized(): Vec3 = length.let { if (it > 1e-6f) this * (1f / it) else ZERO }

    companion object {
        val ZERO = Vec3(0f, 0f, 0f)
        val FORWARD = Vec3(0f, 0f, -1f)
        val UP = Vec3(0f, 1f, 0f)
        fun lerp(a: Vec3, b: Vec3, t: Float) = a + (b - a) * t
    }
}

internal data class Quat(val x: Float, val y: Float, val z: Float, val w: Float) {
    fun rotate(v: Vec3): Vec3 {
        val u = Vec3(x, y, z)
        return u * (2f * (u dot v)) + v * (w * w - (u dot u)) + (u cross v) * (2f * w)
    }

    fun conjugate() = Quat(-x, -y, -z, w)

    operator fun times(o: Quat) = Quat(
        w * o.x + x * o.w + y * o.z - z * o.y,
        w * o.y - x * o.z + y * o.w + z * o.x,
        w * o.z + x * o.y - y * o.x + z * o.w,
        w * o.w - x * o.x - y * o.y - z * o.z,
    )

    companion object {
        val IDENTITY = Quat(0f, 0f, 0f, 1f)
        fun yaw(radians: Float) = Quat(0f, sin(radians / 2f), 0f, cos(radians / 2f))
        fun pitch(radians: Float) = Quat(sin(radians / 2f), 0f, 0f, cos(radians / 2f))
    }
}

internal data class Pose(val orientation: Quat = Quat.IDENTITY, val position: Vec3 = Vec3.ZERO) {
    val forward: Vec3 get() = orientation.rotate(Vec3.FORWARD)
    fun toLocal(world: Vec3): Vec3 = orientation.conjugate().rotate(world - position)
    fun toWorld(local: Vec3): Vec3 = position + orientation.rotate(local)
}

/** Yaw of a direction in the horizontal plane, 0 along -Z, matching [Quat.yaw] applied to -Z. */
internal fun yawOf(direction: Vec3): Float = atan2(-direction.x, -direction.z)

/** An orientation that turns +Z, the side of a quad that shows, from [position] towards [target] about the vertical axis only. */
internal fun facing(position: Vec3, target: Vec3): Quat {
    val d = target - position
    if (d.x * d.x + d.z * d.z < 1e-8f) return Quat.IDENTITY
    return Quat.yaw(atan2(d.x, d.z))
}
