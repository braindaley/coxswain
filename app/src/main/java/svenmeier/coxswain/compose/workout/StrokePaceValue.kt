package svenmeier.coxswain.compose.workout

import svenmeier.coxswain.gym.Measurement

/** Display latch only: keep the time/work average, but publish at most once per stroke. */
internal class StrokePaceValue {
    private var previous: Measurement? = null
    private var publishedAt = 0
    private var lastStrokeAt = 0
    private var value = 0

    fun update(raw: Measurement, average: Int): Int {
        val before = previous
        val reset = before == null || raw.duration < before.duration ||
            raw.distance < before.distance || raw.strokes < before.strokes
        val newStroke = before != null && raw.strokes > before.strokes
        // Some monitors stop counting strokes partway through a row. Require
        // distance progress so clock ticks alone never publish a slower split.
        if (reset || newStroke) lastStrokeAt = raw.duration
        val missingCount = raw.strokes == 0 || raw.duration - lastStrokeAt >= 8
        val timedFallback = missingCount && raw.duration - publishedAt >= 5 &&
            before != null && raw.distance > before.distance
        if (reset || newStroke || timedFallback || (average <= 0 && value > 0)) {
            value = average
            publishedAt = raw.duration
        }
        previous = Measurement(raw)
        return value
    }
}
