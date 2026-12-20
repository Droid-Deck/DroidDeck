package com.droiddeck.launcher.session.xr

/**
 * The menu gesture: both controllers held together. It arms when the two aim points come within
 * [ARM_METRES], cancels once they part beyond [CANCEL_METRES], and fires after [HOLD_MS] held.
 * It needs both controllers apart again before it can arm a second time.
 */
internal class XrGesture {
    enum class Phase { IDLE, ARMING, FIRED }

    var phase = Phase.IDLE
        private set
    var progress = 0f
        private set
    var midpoint = Vec3.ZERO
        private set
    private var startedMs = 0L
    private var needsRelease = false

    /** Returns true on the frame the gesture completes. */
    fun update(left: XrHand, right: XrHand, nowMs: Long): Boolean {
        if (!left.active || !right.active) {
            reset(release = false)
            return false
        }
        val a = left.aim.position
        val b = right.aim.position
        val distance = (a - b).length
        midpoint = Vec3.lerp(a, b, 0.5f)
        if (needsRelease) {
            if (distance > CANCEL_METRES) needsRelease = false
            phase = Phase.IDLE
            progress = 0f
            return false
        }
        when (phase) {
            Phase.IDLE, Phase.FIRED -> if (distance < ARM_METRES) {
                phase = Phase.ARMING
                startedMs = nowMs
                progress = 0f
            }
            Phase.ARMING -> if (distance > CANCEL_METRES) {
                phase = Phase.IDLE
                progress = 0f
            } else {
                progress = ((nowMs - startedMs).toFloat() / HOLD_MS).coerceIn(0f, 1f)
                if (progress >= 1f) {
                    phase = Phase.FIRED
                    needsRelease = true
                    return true
                }
            }
        }
        return false
    }

    fun reset(release: Boolean) {
        phase = Phase.IDLE
        progress = 0f
        if (release) needsRelease = true
    }

    companion object {
        const val ARM_METRES = 0.09f
        const val CANCEL_METRES = 0.14f
        const val HOLD_MS = 1500L
    }
}
