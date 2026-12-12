package svenmeier.coxswain

import svenmeier.coxswain.gym.Difficulty
import svenmeier.coxswain.gym.Segment
import svenmeier.coxswain.gym.Snapshot
import svenmeier.coxswain.gym.Workout
import svenmeier.coxswain.gym.WorkoutDefinition
import svenmeier.coxswain.gym.WorkoutStatus
import kotlin.math.max
import kotlin.math.roundToInt

internal enum class ResultMeasure {
    SPLIT, POWER, RATE, PULSE;
    fun value(sample: Snapshot): Float? = when (this) {
        SPLIT -> sample.speed.get().takeIf { it > 0 }?.let { 50000f / it }
        POWER -> sample.power.get().toFloat()
        RATE -> sample.strokeRate.get().toFloat()
        PULSE -> sample.pulse.get()?.takeIf { it > 0 }?.toFloat()
    }
    fun target(segment: Segment?): Float? = when (this) {
        SPLIT -> segment?.speed?.get()?.takeIf { it > 0 }?.let { 50000f / it }
        POWER -> segment?.power?.get()?.takeIf { it > 0 }?.toFloat()
        RATE -> segment?.strokeRate?.get()?.takeIf { it > 0 }?.toFloat()
        PULSE -> segment?.pulse?.get()?.takeIf { it > 0 }?.toFloat()
    }
}

internal data class ResultPoint(val elapsed: Float, val clock: Long, val snapshot: Snapshot,
                                val interval: Int, val intervalStart: Float)
internal data class ResultTracePoint(val elapsed: Float, val clock: Long, val value: Float, val interval: Int,
                                    val run: Int)
internal data class ResultPhase(val index: Int, val start: Float, val end: Float,
                                val segment: Segment?, val difficulty: Difficulty,
                                val estimated: Boolean)
internal data class ResultScale(val low: Float, val high: Float) {
    fun fraction(value: Float, fasterUp: Boolean): Float {
        val f = ((value - low) / (high - low)).coerceIn(0f, 1f)
        return if (fasterUp) f else 1f - f
    }
}
/** Light has no lower threshold; its guide is a reference inside that open-ended level. */
internal fun resultLevelGuides(heart: HeartRateZones? = null, output: OutputZones? = null): List<Float> {
    if (heart?.count == 5) return listOf(heart.maximum?.let { kotlin.math.ceil(it*.5).toInt() }
        ?: (heart.moderate-(heart.vigorous-heart.moderate)).coerceAtLeast(0))
        .plus(heart.thresholds).map { it.toFloat() }
    if (heart != null) {
        val light = heart.resting?.takeIf { it < heart.moderate }
            ?: (heart.moderate - (heart.vigorous - heart.moderate)).coerceAtLeast(0)
        return listOf(light, heart.moderate, heart.vigorous, heart.peak).map { it.toFloat() }
    }
    if (output != null) {
        val light = if (output.fasterIsLower) output.moderate + (output.moderate - output.vigorous)
            else (output.moderate - (output.vigorous - output.moderate)).coerceAtLeast(0)
        return listOf(light, output.moderate, output.vigorous, output.peak).map { it.toFloat() }
    }
    return emptyList()
}

/** Monotone Hermite interpolation. The slope limiter and final clamp prevent invented peaks. */
internal class ResultCurve(val from: Float, val to: Float, before: Float? = null, after: Float? = null,
                          beforeSpan: Float = 1f, span: Float = 1f, afterSpan: Float = 1f) {
    private val delta = to - from
    private var startSlope = delta
    private var endSlope = delta
    init {
        require(span > 0f && beforeSpan > 0f && afterSpan > 0f)
        if (before != null) startSlope = if ((from - before) * delta <= 0f) 0f
            else ((from - before) / beforeSpan * span + delta / span * beforeSpan) / (beforeSpan + span) * span
        if (after != null) endSlope = if ((after - to) * delta <= 0f) 0f
            else (delta / span * afterSpan + (after - to) / afterSpan * span) / (span + afterSpan) * span
        if (delta == 0f) { startSlope = 0f; endSlope = 0f }
        else {
            val magnitude = kotlin.math.sqrt((startSlope / delta) * (startSlope / delta) + (endSlope / delta) * (endSlope / delta))
            if (magnitude > 3f) { startSlope *= 3f / magnitude; endSlope *= 3f / magnitude }
        }
    }
    fun value(fraction: Float): Float {
        val t = fraction.coerceIn(0f, 1f); val t2 = t * t; val t3 = t2 * t
        return ((2*t3-3*t2+1)*from + (t3-2*t2+t)*startSlope + (-2*t3+3*t2)*to + (t3-t2)*endSlope)
            .coerceIn(minOf(from,to), maxOf(from,to))
    }
}

/** Separates axis labels without changing the numeric scale or guide positions. */
internal fun spreadAxisLabels(centers: List<Float>, height: Float, labelHeight: Float, gap: Float): List<Float> {
    if (centers.isEmpty()) return emptyList()
    val order = centers.indices.sortedBy { centers[it] }
    val positions = FloatArray(centers.size)
    order.forEachIndexed { rank, index ->
        positions[index] = maxOf(centers[index], labelHeight/2,
            if (rank == 0) Float.NEGATIVE_INFINITY else positions[order[rank-1]]+labelHeight+gap)
    }
    for (rank in order.indices.reversed()) {
        val index = order[rank]
        positions[index] = minOf(positions[index],height-labelHeight/2,
            if (rank == order.lastIndex) Float.POSITIVE_INFINITY else positions[order[rank+1]]-labelHeight-gap)
    }
    return positions.toList()
}

internal data class IntervalResult(val seconds: Int, val meters: Int, val split: Int?,
                                   val power: Int?, val rate: Int?, val pulse: Int?)

/** Display-only quality handling. Saved totals, race scoring and coaching references stay untouched. */
internal class WorkoutChartData(workout: Workout, val statistics: WorkoutStatistics) {
    val segments: List<Segment> = runCatching {
        WorkoutDefinition.thaw(workout.programDefinition.get())?.getSegments()?.toList() ?: emptyList()
    }.getOrDefault(emptyList())
    val start = workout.start.get().coerceAtLeast(0L)
    private val elapsedMillis = statistics.duration * 1000L
    private val recordedFinish = workout.completed.get() ?: 0L
    private val lastClock = statistics.samples.maxOfOrNull { it.second.recordedAt.get() ?: 0L } ?: 0L
    val end = max(start + elapsedMillis, max(recordedFinish, lastClock))
    val span = (end - start).coerceAtLeast(1L)
    // Never imply precision for imports, malformed clocks, or legacy evenly spaced samples.
    val estimatedClock = statistics.samples.isEmpty() || statistics.samples.any {
        val clock = it.second.recordedAt.get() ?: 0L
        clock < start || clock > end || clock == 0L || (it.second.duration.get() ?: 0) <= 0
    } || statistics.samples.zipWithNext().any { (a, b) ->
        (a.second.recordedAt.get() ?: 0L) > (b.second.recordedAt.get() ?: 0L)
    }
    private var inferred = false
    val points: List<ResultPoint> = buildPoints()
    private val groupedPoints = points.groupBy { it.interval }
    private val phaseStarts = groupedPoints.values.map { it.first().intervalStart }.sorted()
    private val recordedPhases = groupedPoints.values.map { samples ->
        val first = samples.first()
        ResultPhase(first.interval, first.intervalStart, statistics.duration.toFloat(),
            segments.getOrNull(first.interval), segments.getOrNull(first.interval)?.difficulty?.get()
                ?: first.snapshot.difficulty.get(), inferred)
    }.sortedBy { it.start }.mapIndexed { index, phase ->
        phase.copy(end = phaseStarts.getOrNull(index + 1) ?: statistics.duration.toFloat())
    }
    private val recoveredMeters = recoverMissingMeters(workout)
    val phases = recordedPhases.map { phase ->
        if (phase.index in recoveredMeters) phase.copy(estimated = true) else phase
    }
    // Only the initial work step is eligible for startup exclusion.
    val startupEnd = findStartupEnd()
    private val firstValid = ResultMeasure.entries.associateWith { measure ->
        points.firstOrNull { (measure.value(it.snapshot) ?: 0f) > 0f }?.elapsed
    }
    private val phaseByIndex = phases.associateBy { it.index }
    val pauseRanges: List<Pair<Long, Long>> = if (estimatedClock) emptyList() else points.zipWithNext()
        .mapNotNull { (a, b) ->
            val gap = b.clock - a.clock - ((b.elapsed - a.elapsed) * 1000).toLong()
            if (gap > 2000L) (a.clock + 1000L) to (b.clock - 1000L) else null
        }

    private fun buildPoints(): List<ResultPoint> {
        var interval = 0
        var baseline = Counter(0f, 0f, 0f, 0f)
        var previous = baseline
        return statistics.samples.map { (elapsed, sample) ->
            val current = Counter(elapsed, sample.distance.get().toFloat(), sample.strokes.get().toFloat(), sample.energy.get().toFloat())
            val recordedIndex = sample.intervalIndex.get() ?: -1
            val recordedStart = sample.intervalStart.get() ?: 0
            var stepStart: Float
            if (recordedIndex in segments.indices && recordedStart in 0..elapsed.toInt()) {
                interval = recordedIndex
                stepStart = recordedStart.toFloat()
            } else {
                if (segments.size > 1) inferred = true
                // For old recordings, reconstruct the prescribed targets, including identical efforts.
                while (interval < segments.lastIndex && reached(segments[interval], current, baseline)) {
                    baseline = boundary(segments[interval], baseline, previous, current)
                    interval++
                }
                stepStart = baseline.time
            }
            previous = current
            val clock = if (estimatedClock) start + (elapsed / statistics.duration.coerceAtLeast(1) * span).toLong()
                else sample.recordedAt.get()
            ResultPoint(elapsed, clock.coerceIn(start, end), sample,
                if (segments.isEmpty()) -1 else interval, stepStart)
        }
    }

    private data class Counter(val time: Float, val distance: Float, val strokes: Float, val energy: Float) {
        fun targetValue(segment: Segment): Float = when {
            segment.distance.get() > 0 -> distance
            segment.strokes.get() > 0 -> strokes
            segment.energy.get() > 0 -> energy
            else -> time
        }
        fun interpolate(other: Counter, f: Float) = Counter(time + (other.time - time) * f,
            distance + (other.distance - distance) * f, strokes + (other.strokes - strokes) * f,
            energy + (other.energy - energy) * f)
    }
    private fun reached(segment: Segment, current: Counter, baseline: Counter): Boolean =
        segment.target > 0 && current.targetValue(segment) - baseline.targetValue(segment) > segment.target

    private fun boundary(segment: Segment, baseline: Counter, previous: Counter, current: Counter): Counter {
        if (segment.duration.get() > 0 && segment.distance.get() == 0 && segment.strokes.get() == 0 && segment.energy.get() == 0) {
            val time = baseline.time + segment.duration.get()
            val f = ((time - previous.time) / (current.time - previous.time).coerceAtLeast(1f)).coerceIn(0f, 1f)
            return previous.interpolate(current, f).copy(time = time)
        }
        val target = baseline.targetValue(segment) + segment.target
        val f = ((target - previous.targetValue(segment)) /
            (current.targetValue(segment) - previous.targetValue(segment)).coerceAtLeast(1f)).coerceIn(0f, 1f)
        return previous.interpolate(current, f)
    }

    fun clockAt(elapsed: Float): Long {
        if (elapsed <= 0f) return start
        if (elapsed >= statistics.duration) return end
        val next = points.indexOfFirst { it.elapsed >= elapsed }
        val b = points.getOrNull(next) ?: return end
        val a = points.getOrNull(next - 1)
        val beforeElapsed = a?.elapsed ?: 0f
        val beforeClock = a?.clock ?: start
        return beforeClock + ((b.clock - beforeClock) *
            ((elapsed - beforeElapsed) / (b.elapsed - beforeElapsed).coerceAtLeast(.001f))).toLong()
    }
    fun clockFraction(clock: Long): Float = ((clock - start).toDouble() / span).toFloat().coerceIn(0f, 1f)
    fun phase(point: ResultPoint): ResultPhase? = phaseByIndex[point.interval]
    fun isRest(point: ResultPoint) = (phase(point)?.difficulty ?: point.snapshot.difficulty.get()) == Difficulty.REST

    fun value(point: ResultPoint, measure: ResultMeasure): Float? {
        if (measure == ResultMeasure.POWER && point.elapsed !in statistics.power.availableTimes) return null
        val raw = measure.value(point.snapshot) ?: return null
        if (raw < 0f) return null
        // Startup zeros mean the monitor hasn't produced this measure yet. Later true zeros remain.
        if (raw <= 0f && point.elapsed < (firstValid[measure] ?: Float.MAX_VALUE)) return null
        return raw
    }
    private val stoppedSplitPoints: Set<ResultPoint> by lazy {
        val hasPower = points.any { it.snapshot.power.get() > 0 }
        val hasCadence = points.any { it.snapshot.strokeRate.get() > 0 }
        fun idle(index: Int): Boolean {
            val point = points[index]; val previous = points.getOrNull(index-1)
            val stationary = previous != null && point.snapshot.distance.get() == previous.snapshot.distance.get() &&
                point.snapshot.strokes.get() == previous.snapshot.strokes.get()
            return (hasPower && point.snapshot.power.get() <= 0) || (hasCadence && point.snapshot.strokeRate.get() <= 0 && stationary)
        }
        val idleFlags = points.indices.map(::idle)
        val hidden = mutableSetOf<ResultPoint>()
        var lastPause = Float.NEGATIVE_INFINITY
        var pauseInterval = -2
        points.forEachIndexed { index, point ->
            val previous = points.getOrNull(index-1)
            val paused = previous != null && point.clock-previous.clock-
                ((point.elapsed-previous.elapsed)*1000).toLong() > 2000L
            if (idleFlags[index] || paused) {
                lastPause = point.elapsed; pauseInterval = point.interval
            }
            if (idleFlags[index]) hidden.add(point)
            else if (point.interval == pauseInterval && point.elapsed-lastPause <= 10f) {
                val pace = ResultMeasure.SPLIT.value(point.snapshot)
                val nearby = points.indices.filter { candidate ->
                    val other = points[candidate]
                    other.interval == point.interval && kotlin.math.abs(other.elapsed-point.elapsed) <= 12f &&
                        !idleFlags[candidate] && other.snapshot.strokeRate.get() > 0
                }.mapNotNull { ResultMeasure.SPLIT.value(points[it].snapshot) }.sorted()
                if (pace != null && nearby.size >= 4 && pace > nearby[nearby.size/2] * 2f) hidden.add(point)
            }
            // WaterRower can restart its speed calculation while its cumulative distance
            // already advances normally. Confirm that mismatch using several seconds of
            // counter movement, rather than removing genuine slow rowing by pace alone.
            if (point.interval == pauseInterval && point.elapsed-lastPause <= 60f) {
                val before = points.subList(0,index).lastOrNull {
                    it.interval == point.interval && it.elapsed > lastPause && point.elapsed-it.elapsed >= 5f
                }
                val after = if (before == null) points.drop(index+1).firstOrNull {
                    it.interval == point.interval && it.elapsed-point.elapsed >= 5f
                } else null
                val a = before ?: point
                val b = if (before != null) point else after
                if (b != null && b.elapsed-a.elapsed in 5f..8f) {
                    val movingSpeed = (b.snapshot.distance.get()-a.snapshot.distance.get())*100f / (b.elapsed-a.elapsed)
                    if (movingSpeed > 0f && point.snapshot.speed.get() < movingSpeed*.7f) hidden.add(point)
                }
            }
        }
        hidden
    }

    /** Equal bands across this row's central moving output range, never personal HR zones. */
    fun rowOutputZones(measure: ResultMeasure): OutputZones? {
        if (measure == ResultMeasure.PULSE) return null
        val values = displayTrace(measure).map { it.value }.filter { it > 0f }.sorted()
        if (values.size < 4) return null
        val low = values[((values.size-1)*.05f).roundToInt()]
        val high = values[((values.size-1)*.95f).roundToInt()]
        // A nearly flat row cannot meaningfully support four distinct colors.
        if (high-low < maxOf(4f, (high+low)*.015f)) return null
        fun cut(f: Float) = (low+(high-low)*f).roundToInt().coerceAtLeast(1)
        return runCatching {
            if (measure == ResultMeasure.SPLIT) OutputZones(cut(.75f),cut(.5f),cut(.25f),true)
            else OutputZones(cut(.25f),cut(.5f),cut(.75f))
        }.getOrNull()
    }

    fun plottedValue(point: ResultPoint, measure: ResultMeasure): Float? =
        if (measure != ResultMeasure.PULSE && point.elapsed < startupEnd ||
            measure == ResultMeasure.SPLIT && point in stoppedSplitPoints) null else value(point, measure)

    /** Short time-window median for presentation only; never cross steps, zeros or sensor gaps. */
    fun displayValues(measure: ResultMeasure): List<Float?> {
        val values = points.map { plottedValue(it, measure) }
        return values.mapIndexed { index, value ->
            val before = points.getOrNull(index - 1)
            val after = points.getOrNull(index + 1)
            val point = points[index]
            val previous = values.getOrNull(index - 1)
            val next = values.getOrNull(index + 1)
            if (value == null || value <= 0f || previous == null || previous <= 0f || next == null || next <= 0f ||
                before == null || after == null || before.interval != point.interval || after.interval != point.interval ||
                isRest(before) != isRest(point) || isRest(after) != isRest(point) ||
                point.elapsed - before.elapsed !in 0.001f..2.5f || after.elapsed - point.elapsed !in 0.001f..2.5f ||
                point.clock - before.clock !in 1L..3000L || after.clock - point.clock !in 1L..3000L) value
            else {
                val window = mutableListOf(value)
                for (direction in listOf(-1, 1)) {
                    var cursor = index + direction
                    var last = index
                    while (cursor in points.indices) {
                        val candidate = points[cursor]
                        val reading = values[cursor] ?: break
                        if (reading <= 0f || candidate.interval != point.interval || isRest(candidate) != isRest(point) ||
                            kotlin.math.abs(candidate.elapsed - point.elapsed) > 2f ||
                            kotlin.math.abs(candidate.elapsed - points[last].elapsed) > 2.5f ||
                            kotlin.math.abs(candidate.clock - points[last].clock) > 3000L) break
                        window.add(reading)
                        last = cursor
                        cursor += direction
                    }
                }
                val sorted = window.sorted()
                val middle = sorted.size / 2
                if (sorted.size % 2 == 0) (sorted[middle - 1] + sorted[middle]) / 2f else sorted[middle]
            }
        }
    }

    /** Display-only ten-second bins; phase edges, zero readings and gaps split each run. */
    fun displayTrace(measure: ResultMeasure): List<ResultTracePoint> {
        val filtered = displayValues(measure)
        val result = mutableListOf<ResultTracePoint>()
        val run = mutableListOf<Int>()
        var runId = 0
        fun flush() {
            if (run.isEmpty()) return
            val first = run.first(); val last = run.last()
            fun append(index: Int, value: Float = filtered[index]!!) {
                val p = points[index]
                result.add(ResultTracePoint(p.elapsed,p.clock,value,p.interval,runId))
            }
            append(first)
            run.drop(1).dropLast(1).groupBy { (points[it].clock-points[first].clock)/10000L }.values.forEach { bin ->
                append(bin[bin.size/2],bin.map { filtered[it]!!.toDouble() }.average().toFloat())
            }
            if (last != first) append(last)
            run.clear(); runId++
        }
        points.forEachIndexed { index, point ->
            val value = filtered[index]
            if (value == null || (measure != ResultMeasure.PULSE && isRest(point))) flush()
            else {
                val previous = run.lastOrNull()
                if (previous != null && (point.interval != points[previous].interval || breaksBefore(index,measure) ||
                        (measure == ResultMeasure.PULSE && point.elapsed-points[previous].elapsed > 5f) || point.clock <= points[previous].clock ||
                        value <= 0f || filtered[previous]!! <= 0f)) flush()
                run.add(index)
                if (value <= 0f) flush()
            }
        }
        flush()
        return result
    }

    private fun findStartupEnd(): Float {
        val first = phases.firstOrNull { it.difficulty != Difficulty.REST } ?: return 0f
        // Bound the exclusion to one minute and at most a quarter of the first step, so short
        // efforts still have a visible trace. Sparse historical samples are not thrown away.
        val limit = first.start + minOf(60f, (first.end - first.start) / 4f)
        val initial = points.filter { it.interval == first.index && it.elapsed < limit }
        if (initial.isEmpty() || initial.none { it.snapshot.speed.get() > 0 }) return 0f
        val hasStrokeCounts = initial.any { it.snapshot.strokes.get() > 0 }
        initial.forEach { point ->
            val window = initial.filter { it.elapsed in (point.elapsed - 10f)..point.elapsed }
            if (window.first().elapsed > point.elapsed - 8f) return@forEach
            if (hasStrokeCounts && point.snapshot.strokes.get() < 6) return@forEach
            if (window.zipWithNext().any { (a, b) -> b.elapsed - a.elapsed > 2f }) return@forEach
            val pace = window.mapNotNull { ResultMeasure.SPLIT.value(it.snapshot) }
            if (pace.size != window.size) return@forEach
            val median = pace.sorted()[pace.size / 2]
            if (pace.maxOrNull()!! - pace.minOrNull()!! <= median * .03f) return point.elapsed
        }
        return limit
    }

    fun scale(measure: ResultMeasure, levelGuides: List<Float> = emptyList()): ResultScale {
        val work = points.filter { measure == ResultMeasure.PULSE || !isRest(it) }
        val average = when (measure) {
            ResultMeasure.SPLIT -> statistics.averageSplit
            ResultMeasure.POWER -> statistics.averagePower
            ResultMeasure.RATE -> statistics.averageRate
            ResultMeasure.PULSE -> statistics.pulse.average
        }?.toFloat()
        val values = work.mapNotNull { plottedValue(it, measure) } + levelGuides +
            if (measure == ResultMeasure.PULSE) listOfNotNull(average) else emptyList()
        val low = values.minOrNull() ?: 0f
        val high = values.maxOrNull() ?: 1f
        val padding = max((high - low) * .2f, if (measure == ResultMeasure.SPLIT) 4f else 3f)
        return ResultScale((low - padding).coerceAtLeast(0f), high + padding)
    }
    fun breaksBefore(index: Int, measure: ResultMeasure = ResultMeasure.SPLIT): Boolean {
        val before = points.getOrNull(index - 1) ?: return true
        val current = points[index]
        return (measure != ResultMeasure.PULSE && before.interval != current.interval) ||
            current.clock - before.clock - ((current.elapsed - before.elapsed) * 1000).toLong() > 2000L
    }
    // Older recordings sometimes missed the final packet of a step. Reconcile
    // only complete distance repeats with recorded boundaries and a saved work total.
    private fun recoverMissingMeters(workout: Workout): Map<Int, Int> {
        if (inferred || workout.status.get() != WorkoutStatus.COMPLETED ||
            segments.size < 3 || segments.size % 2 == 0 ||
            recordedPhases.map { it.index } != segments.indices.toList() ||
            workout.planActiveDistance.get() == null) return emptyMap()
        val work = segments.indices.step(2)
        if (segments.indices.any { i ->
                val step = segments[i]
                if (i % 2 == 0) step.difficulty.get() == Difficulty.REST || step.distance.get() <= 0
                else step.difficulty.get() != Difficulty.REST || step.duration.get() <= 0
            }) return emptyMap()
        if (work.sumOf { (recordedPhases[it].end - recordedPhases[it].start).roundToInt() }
            != statistics.workSeconds) return emptyMap()

        val ends = recordedPhases.map { phase ->
            val last = groupedPoints.getValue(phase.index).last()
            if (last.elapsed != phase.end) return emptyMap()
            last.snapshot.distance.get()
        }.toMutableList()
        fun meters(i: Int) = ends[i] - (ends.getOrNull(i - 1) ?: 0)
        if (work.sumOf { meters(it) } >= statistics.workMeters ||
            ends.last() > workout.distance.get()) return emptyMap()
        ends[ends.lastIndex] = workout.distance.get()
        if (meters(ends.lastIndex) < segments.last().distance.get()) return emptyMap()

        // The target is a lower bound and the first recovery reading is an upper
        // bound. Distribute any ambiguous surplus in proportion to those gaps.
        val capacity = mutableMapOf<Int, Int>()
        for (i in work) {
            if (i == ends.lastIndex || meters(i) >= segments[i].distance.get()) continue
            ends[i] += segments[i].distance.get() - meters(i)
            val limit = groupedPoints.getValue(i + 1).first().snapshot.distance.get()
            if (limit < ends[i] || limit > ends[i + 1]) return emptyMap()
            capacity[i] = limit - ends[i]
        }
        var surplus = statistics.workMeters - work.sumOf { meters(it) }
        var available = capacity.values.sum()
        if (surplus !in 0..available) return emptyMap()
        for ((i, gap) in capacity) {
            if (available == 0) break
            val extra = (surplus.toDouble() * gap / available).roundToInt()
            ends[i] += extra
            surplus -= extra
            available -= gap
        }
        return ends.indices.associateWith { meters(it) }
    }

    fun intervalResult(phase: ResultPhase): IntervalResult {
        // Interpolate cumulative counters at boundaries; do not attribute rests to the work beside them.
        fun counterAt(time: Float, read: (Snapshot) -> Int): Float {
            if (time <= 0f) return 0f
            val next = points.indexOfFirst { it.elapsed >= time }
            val b = points.getOrNull(next) ?: return points.lastOrNull()?.let { read(it.snapshot).toFloat() } ?: 0f
            val a = points.getOrNull(next - 1)
            val fromTime = a?.elapsed ?: 0f
            val from = a?.snapshot?.let(read)?.toFloat() ?: 0f
            return from + (read(b.snapshot) - from) * ((time - fromTime) / (b.elapsed - fromTime).coerceAtLeast(.001f))
        }
        val seconds = (phase.end - phase.start).roundToInt().coerceAtLeast(0)
        val meters = recoveredMeters[phase.index] ?: (counterAt(phase.end) { it.distance.get() } - counterAt(phase.start) { it.distance.get() }).roundToInt().coerceAtLeast(0)
        val strokes = (counterAt(phase.end) { it.strokes.get() } - counterAt(phase.start) { it.strokes.get() }).roundToInt().coerceAtLeast(0)
        return IntervalResult(seconds, meters, if (meters > 0) (seconds * 500f / meters).roundToInt() else null,
            RecordedPowerStatistics(statistics.samples, phase.start, phase.end, workOnly = false).average,
            if (seconds > 0) (strokes * 60f / seconds).roundToInt() else null,
            RecordedPulseStatistics(statistics.samples, phase.start, phase.end).average)
    }
}
