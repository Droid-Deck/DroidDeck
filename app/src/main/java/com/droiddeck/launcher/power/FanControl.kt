package com.droiddeck.launcher.power

import kotlin.math.max
import kotlin.math.min

/** [QUIET], [SMART] and [SPORT] are the device's own fan profiles; [STEADY] and [CURVE] are DroidDeck's. */
enum class FanMode(val vendorMode: Int? = null) { STOCK, QUIET(1), SMART(4), SPORT(5), STEADY, CURVE }

/** Temperature to duty points, ascending in temperature and never decreasing in duty. */
class FanCurve(points: List<Pair<Int, Int>>) {
    val points: List<Pair<Int, Int>> = normalize(points)

    fun duty(tempC: Double, shiftC: Int = 0): Int {
        val t = tempC - shiftC
        val first = points.first()
        val last = points.last()
        if (t <= first.first) return first.second
        if (t >= last.first) return last.second
        for (i in 1 until points.size) {
            val (t1, d1) = points[i]
            if (t <= t1) {
                val (t0, d0) = points[i - 1]
                return (d0 + (d1 - d0) * (t - t0) / (t1 - t0)).toInt().coerceIn(0, 100)
            }
        }
        return last.second
    }

    fun with(index: Int, duty: Int): FanCurve {
        val low = if (index > 0) points[index - 1].second else 0
        val high = if (index < points.lastIndex) points[index + 1].second else 100
        return FanCurve(points.mapIndexed { i, p -> if (i == index) p.first to duty.coerceIn(low, high) else p })
    }

    fun encode(): String = points.joinToString(",") { "${it.first}:${it.second}" }

    override fun equals(other: Any?): Boolean = other is FanCurve && other.points == points
    override fun hashCode(): Int = points.hashCode()

    companion object {
        val DEFAULT = FanCurve(listOf(45 to 10, 55 to 18, 65 to 35, 75 to 65, 85 to 100))

        fun decode(text: String?): FanCurve = runCatching {
            FanCurve(text!!.split(",").map { p -> p.split(":").let { it[0].toInt() to it[1].toInt() } })
        }.getOrNull()?.takeIf { it.points.size >= 2 } ?: DEFAULT

        private fun normalize(points: List<Pair<Int, Int>>): List<Pair<Int, Int>> {
            var duty = 0
            return points.sortedBy { it.first }.map { (t, d) -> duty = max(duty, d.coerceIn(0, 100)); t to duty }
        }
    }
}

/** Holds a temperature with the least fan: a PI loop on how far the chip is above the target. */
class FanHold(private val minDuty: Int = 0, private val maxDuty: Int = 100) {
    private var integral = 0.0
    var duty: Int = minDuty
        private set

    fun reset(start: Int = minDuty) {
        integral = 0.0
        duty = start.coerceIn(minDuty, maxDuty)
    }

    fun tick(tempC: Double, targetC: Int): Int {
        val error = tempC - targetC
        integral = (integral + error).coerceIn(-INTEGRAL_LIMIT, INTEGRAL_LIMIT)
        val raw = BASE + KP * error + KI * integral
        duty = min(maxDuty, max(minDuty, raw.toInt()))
        return duty
    }

    private companion object {
        const val BASE = 30.0
        const val KP = 6.0
        const val KI = 0.8
        const val INTEGRAL_LIMIT = 40.0
    }
}
