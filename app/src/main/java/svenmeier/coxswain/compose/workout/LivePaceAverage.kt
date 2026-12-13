package svenmeier.coxswain.compose.workout

import svenmeier.coxswain.gym.Measurement
import kotlin.math.roundToInt

/** A rolling 20-second distance average, published every 5 s independently of stroke events. */
internal class LivePaceAverage {
    private val samples = java.util.TreeMap<Int, Measurement>()
    private var lastUpdate: Int? = null
    private var smoothedSpeed: Double? = null
    private var speed = 0
    private var lastMovement = 0

    fun update(raw: Measurement): Int {
        val previous = samples.lastEntry()?.value
        val reset = previous == null || raw.duration < previous.duration ||
            raw.distance < previous.distance || raw.strokes < previous.strokes ||
            raw.duration - previous.duration > 5
        if (reset || raw.duration - lastMovement >= IDLE_SECONDS) {
            samples.clear()
            lastUpdate = null
            smoothedSpeed = null
            speed = 0
        }
        if (previous == null || reset || raw.distance > previous.distance) lastMovement = raw.duration
        samples[raw.duration] = Measurement(raw)
        val start = raw.duration - 20
        // Keep the observation before the window edge so the starting counter can be interpolated.
        while (samples.size > 1) {
            val nextTime = samples.higherKey(samples.firstKey()) ?: break
            if (nextTime > start) break
            samples.pollFirstEntry()
        }
        val first = samples.getValue(samples.firstKey())
        val fromTime = maxOf(start, first.duration)
        val span = raw.duration - fromTime
        if (span >= WARMUP_SECONDS && (lastUpdate == null || raw.duration - lastUpdate!! >= 5)) {
            val next = samples.higherEntry(first.duration)?.value
            val fromDistance = if (first.duration < fromTime && next != null)
                first.distance + (next.distance - first.distance) *
                    (fromTime - first.duration).toDouble() / (next.duration - first.duration)
            else first.distance.toDouble()
            val measured = (raw.distance - fromDistance).coerceAtLeast(0.0) * 100 / span
            // Ease changes in overlapping windows instead of jumping as a drive or recovery
            // enters/leaves the edge. Sustained changes still move the average toward the new pace.
            smoothedSpeed = if (measured == 0.0) 0.0 else smoothedSpeed?.takeIf { it > 0 }?.let {
                it + 0.20 * (measured - it)
            } ?: measured
            speed = smoothedSpeed!!.roundToInt()
            lastUpdate = raw.duration
        }
        return speed
    }

    companion object {
        const val WARMUP_SECONDS = 8
        const val IDLE_SECONDS = 8
    }
}
