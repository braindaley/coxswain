package svenmeier.coxswain.plans

import svenmeier.coxswain.HeartRateZones
import svenmeier.coxswain.gym.*
import java.time.LocalDate
import kotlin.math.abs
import kotlin.math.roundToInt

internal data class Beat(val second: Int, val meters: Int, val bpm: Int, val phase: Int, val wall: Long, val strokes: Int = 0)
internal data class Recovery(val end: Int, val one: Int?, val two: Int?)
internal data class HeartRow(
    val start: Long, val date: LocalDate, val kind: BrianWorkout, val format: String,
    val complete: Boolean, val seconds: Int, val meters: Int, val split: Double?,
    val pulse: Int?, val drift: Double?, val recovery: List<Recovery>,
    val zones: List<Int>, val coverage: Int, val effort: Int, val target: Int,
    val rate: Int?
) {
    val drop get() = recovery.mapNotNull { it.one }.takeIf { it.isNotEmpty() }?.average()
    fun matches(other: HeartRow) = complete && other.complete && kind == other.kind &&
        format == other.format && start != other.start
    fun samePace(other: HeartRow) = matches(other) && pulse != null && other.pulse != null &&
        split != null && other.split != null && abs(split - other.split) <= 2 &&
        (kind != BrianWorkout.EVALUATION || target == other.target)
}

internal fun List<Beat>.meanPulse(length: Int): Int? {
    val valid = filter { it.bpm in 1..400 }.distinctBy { it.second }
    return if (length > 0 && valid.size * 5 >= length * 4)
        valid.map { it.bpm }.average().roundToInt() else null
}

// Compare equal time windows after settling. Reject uneven pacing and missing boundaries.
internal fun drift(work: List<Beat>, start: Int, end: Int): Double? {
    if (end - start < 900) return null
    val a = start + 300
    val b = (a + end) / 2
    fun window(from: Int, to: Int): Pair<Double, Int>? {
        val samples = work.filter { it.second in from+1..to }
        val hr = samples.meanPulse(to-from) ?: return null
        val first = work.lastOrNull { it.second in from-2..from } ?: return null
        val last = samples.lastOrNull { it.second >= to-2 } ?: return null
        val speed = (last.meters-first.meters).toDouble() / (last.second-first.second)
        if (speed <= 0) return null
        return speed to hr
    }
    val x = window(a,b) ?: return null
    val y = window(b,end) ?: return null
    if (abs(y.first / x.first - 1) > .03) return null
    return 100 * (1 - (y.first / y.second) / (x.first / x.second))
}

internal fun recoveryAt(end: Beat, rest: List<Beat>): Recovery? {
    if (end.bpm !in 1..400) return null
    fun drop(seconds: Int): Int? {
        val sample = rest.filter { it.bpm in 1..400 && abs(it.second-end.second-seconds) <= 2 }
            .minByOrNull { abs(it.second-end.second-seconds) } ?: return null
        if (end.wall > 0 && sample.wall > 0 && abs(sample.wall-end.wall-seconds*1000L) > 3500) return null
        return end.bpm - sample.bpm
    }
    return Recovery(end.bpm, drop(60), drop(120))
}

internal fun heartRow(row: Workout, session: BrianSession, samples: List<Beat>, effort: Int): HeartRow? {
    val segments = WorkoutDefinition.thaw(row.programDefinition.get())?.getSegments() ?: return null
    if (segments.isEmpty()) return null
    val ordered = samples.sortedBy { it.second }.distinctBy { it.phase to it.second }
    val byPhase = ordered.groupBy { it.phase }
    val intervals = session.kind in listOf(BrianWorkout.SPEED, BrianWorkout.AEROBIC)
    val indices = when {
        segments.size == 1 -> listOf(0)
        intervals -> segments.indices.filter { segments[it].difficulty.get() in listOf(Difficulty.MEDIUM,Difficulty.HARD) }
        segments.size == 3 -> listOf(1)
        else -> return null
    }
    val work = mutableListOf<Beat>()
    val recoveries = mutableListOf<Recovery>()
    var strokes = 0
    var duration = 0
    var distance = 0
    var driftValue: Double? = null
    var valid = indices.isNotEmpty()
    for (i in indices) {
        val prev = byPhase[i-1]?.lastOrNull()
        val phase = byPhase[i].orEmpty()
        val end = phase.lastOrNull()
        if (end == null || (i > 0 && prev == null)) { valid = false; continue }
        val begin = prev?.second ?: 0
        val seconds = end.second - begin
        val meters = end.meters - (prev?.meters ?: 0)
        if (seconds <= 0 || meters <= 0 || seconds < segments[i].duration.get() ||
            meters < segments[i].distance.get()) valid = false
        strokes += end.strokes - (prev?.strokes ?: 0)
        duration += seconds
        distance += meters
        work += phase.filter { it.second > begin }
        if (session.kind in listOf(BrianWorkout.STEADY, BrianWorkout.ENDURANCE))
            driftValue = drift(phase, begin, end.second)
        if (segments.getOrNull(i+1)?.difficulty?.get() == Difficulty.REST)
            recoveryAt(end, byPhase[i+1].orEmpty())?.let { recoveries += it }
    }
    val profile = HeartRateZones.decode(row.heartRateZones.get())
    val times = MutableList(5) { 0 }
    if (profile?.count == 5) ordered.distinctBy { it.second }.forEach {
        if (it.second > 0 && it.bpm in 1..400 && !profile.belowTraining(it.bpm))
            profile.zone(it.bpm.toFloat())?.let { z -> times[z]++ }
    }
    val split = if (valid && distance > 0) duration*500.0/distance else null
    val pulse = if (valid) work.meanPulse(duration) else null
    val format = when {
        intervals -> "${indices.size} × " + (if (session.kind == BrianWorkout.SPEED) "500 m" else "4 min") +
            if (session.easier) " controlled" else ""
        session.meters > 0 || session.kind == BrianWorkout.EVALUATION -> "${segments[indices.first()].distance.get()} m"
        else -> "${session.minutes} min"
    }
    val target = row.planGoalValue.get()?.takeIf { it > 0 } ?: split?.roundToInt() ?: 0
    return HeartRow(row.start.get(),row.rowDate(),session.kind,format,
        valid && (row.status.get() == WorkoutStatus.COMPLETED || session.kind == BrianWorkout.EVALUATION),
        row.duration.get(),row.distance.get(),split,pulse,driftValue.takeIf { pulse != null },recoveries,times,
        if (duration > 0) 100*work.count { it.bpm in 1..400 }/duration else 0,effort,target,
        if (valid && duration > 0) (strokes*60.0/duration).roundToInt() else null)
}
