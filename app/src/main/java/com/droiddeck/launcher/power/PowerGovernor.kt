package com.droiddeck.launcher.power

/** How much lateness Auto tolerates, and how fast it gives clocks back. */
enum class Bias(val lateTolerance: Double, val holdSeconds: Int, val settleSeconds: Int, val raiseSteps: Int) {
    COOL(0.08, 5, 6, 1),
    EVEN(0.05, 7, 6, 1),
    MAX(0.02, 10, 4, 2),
}

enum class AutoStatus { WARMING_UP, HOLDING, RAISING, LOWERING, UNREACHABLE, THERMAL }

/**
 * One second of what the game and the chip did. [pressure] is how close each resource ran to its ceiling, 0..1, in the
 * order the governor was built with: the clusters, then the GPU when there is one.
 */
class AutoSample(
    val fps: Double, val lateFraction: Double, val pressure: DoubleArray, val tempC: Double, val batteryC: Double? = null,
)

/**
 * Holds a frame target with the lowest ceilings that manage it. Ceilings are indexes into each resource's steps; a
 * resource never leaves [floors]..[bounds]. The loop lowers one resource at a time after the game has been steady, and
 * undoes the last cut and remembers it when a cut costs frames.
 */
class AutoGovernor(
    private val bounds: IntArray,
    private val floors: IntArray,
    initial: IntArray = bounds.copyOf(),
    private val thermalGuardC: Double = THERMAL_GUARD_C,
) {
    init {
        require(bounds.size == floors.size && initial.size == bounds.size)
    }

    val ceilings: IntArray = IntArray(bounds.size) { initial[it].coerceIn(floors[it], bounds[it]) }
    var status: AutoStatus = AutoStatus.WARMING_UP
        private set

    private val learnedFloor = floors.copyOf()
    private var steady = 0
    private var short = 0
    private var stuck = 0
    private var settle = 0
    private var lastCut = -1
    private var lastCutFrom = 0
    private var hotFor = 0

    fun reset(target: Boolean = false) {
        steady = 0; short = 0; stuck = 0; settle = 0; lastCut = -1; hotFor = 0
        if (target) for (i in ceilings.indices) learnedFloor[i] = floors[i]
        status = AutoStatus.WARMING_UP
    }

    /**
     * True when a ceiling moved. [batteryLimitC] keeps the battery under a temperature: phones that throttle on
     * battery heat do it long before the chip is hot, so above it Auto cuts a step every few seconds and never raises.
     */
    fun tick(sample: AutoSample, targetFps: Int, bias: Bias, batteryLimitC: Int? = null): Boolean {
        if (sample.fps < MIN_FPS) {
            steady = 0
            return false
        }
        if (settle > 0) settle--
        val batteryHot = batteryLimitC != null && sample.batteryC != null && sample.batteryC >= batteryLimitC
        if (sample.tempC >= thermalGuardC || batteryHot) {
            hotFor++
            if (hotFor >= THERMAL_HOLD_S && cutHottest()) {
                hotFor = 0
                status = AutoStatus.THERMAL
                return true
            }
        } else hotFor = 0
        if (batteryHot) {
            status = AutoStatus.THERMAL
            return false
        }

        val behind = sample.fps < targetFps * (1 - FPS_TOLERANCE) || sample.lateFraction > bias.lateTolerance
        return if (behind) onBehind(sample, bias) else onSteady(sample, bias)
    }

    private fun onBehind(sample: AutoSample, bias: Bias): Boolean {
        steady = 0
        short++
        if (lastCut >= 0 && settle > 0) {
            val cut = lastCut
            learnedFloor[cut] = lastCutFrom
            ceilings[cut] = lastCutFrom
            lastCut = -1
            settle = bias.settleSeconds
            status = AutoStatus.RAISING
            return true
        }
        val pick = ceilings.indices.filter { ceilings[it] < bounds[it] }.maxByOrNull { sample.pressure.getOrElse(it) { 0.0 } }
        if (pick == null) {
            stuck++
            if (stuck >= UNREACHABLE_S) status = AutoStatus.UNREACHABLE
            return false
        }
        stuck = 0
        ceilings[pick] = (ceilings[pick] + bias.raiseSteps).coerceAtMost(bounds[pick])
        settle = bias.settleSeconds
        status = AutoStatus.RAISING
        return true
    }

    private fun onSteady(sample: AutoSample, bias: Bias): Boolean {
        short = 0
        stuck = 0
        steady++
        if (status == AutoStatus.UNREACHABLE || status == AutoStatus.WARMING_UP || status == AutoStatus.RAISING) status = AutoStatus.HOLDING
        if (steady < bias.holdSeconds || settle > 0) return false
        val pick = ceilings.indices.filter { ceilings[it] > maxOf(floors[it], learnedFloor[it]) }
            .minByOrNull { sample.pressure.getOrElse(it) { 0.0 } } ?: return false
        val roomy = sample.pressure.getOrElse(pick) { 0.0 } < ROOMY_PRESSURE
        lastCutFrom = ceilings[pick]
        ceilings[pick] = (ceilings[pick] - if (roomy) 2 else 1).coerceAtLeast(maxOf(floors[pick], learnedFloor[pick]))
        lastCut = pick
        steady = 0
        settle = bias.settleSeconds
        status = AutoStatus.LOWERING
        return true
    }

    private fun cutHottest(): Boolean {
        val pick = ceilings.indices.filter { ceilings[it] > floors[it] }.maxByOrNull { ceilings[it].toDouble() / (bounds[it] + 1) } ?: return false
        ceilings[pick] -= 1
        lastCut = -1
        return true
    }

    companion object {
        const val THERMAL_GUARD_C = 88.0
        const val THERMAL_HOLD_S = 3
        const val FPS_TOLERANCE = 0.05
        const val UNREACHABLE_S = 10
        const val ROOMY_PRESSURE = 0.4
        const val MIN_FPS = 1.0
    }
}
