package svenmeier.coxswain.plans

import android.content.Context
import androidx.preference.PreferenceManager
import org.json.JSONObject
import svenmeier.coxswain.Gym
import svenmeier.coxswain.gym.Difficulty
import svenmeier.coxswain.gym.Snapshot
import svenmeier.coxswain.gym.Workout
import svenmeier.coxswain.gym.WorkoutDefinition
import svenmeier.coxswain.gym.WorkoutStatus
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters
import java.util.UUID
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.ensureActive

internal data class BrianState(
    val enrollment: String,
    val week: Int,
    val attempt: Int,
    val start: LocalDate,
    val pending: Boolean = false,
    val finished: Boolean = false,
    val skipped: Set<Int> = emptySet(),
    val days: List<Int> = (1..7).toList()
) {
    val end get() = start.plusDays(6)
    fun date(slot: Int) = start.plusDays(((days[slot] - start.dayOfWeek.value + 7) % 7).toLong())
}

internal class BrianPlanStore(context: Context, private val gym: Gym) {
    private val prefs = PreferenceManager.getDefaultSharedPreferences(context.applicationContext)
    val catalog = BrianPlanCatalog.load(context)
    var selection: String?
        get() = prefs.getString("training_plan_selection", null)
        set(value) { prefs.edit().putString("training_plan_selection", value).apply() }

    private val startKey = "brian_week_start_day"
    val firstDay: DayOfWeek
        get() = DayOfWeek.of(prefs.getInt(startKey, 1).takeIf { it in 1..7 } ?: 1)

    fun setFirstDay(day: DayOfWeek, today: LocalDate = LocalDate.now()) {
        val state = read()
        val edit = prefs.edit().putInt(startKey, day.value)
        if (state == null || state.finished) {
            edit.apply()
            return
        }
        // Keep this attempt and its row identities when changing the calendar.
        val start = when {
            today < state.start -> today.with(TemporalAdjusters.nextOrSame(day))
            today <= state.end -> today.with(TemporalAdjusters.previousOrSame(day))
            else -> state.start.with(TemporalAdjusters.nextOrSame(day))
        }
        save(state.copy(start = start, pending = state.pending && today > start.plusDays(6)), edit)
    }

    fun enroll(today: LocalDate = LocalDate.now()): BrianState = BrianState(
        BRIAN_ENROLLMENT_PREFIX + UUID.randomUUID(), 1, 1,
        today.with(TemporalAdjusters.nextOrSame(firstDay))
    ).also { save(it, prefs.edit().putInt(startKey, firstDay.value)) }

    fun resume(today: LocalDate = LocalDate.now()) {
        read()?.takeIf { today.isAfter(it.end) && !it.finished }?.let {
            save(it.copy(start = weekStart(today)))
        }
    }

    fun state(today: LocalDate = LocalDate.now(), active: Boolean = true): BrianState? {
        // Rebase legacy Sunday weeks before evaluating rollover, including an open review.
        if (!prefs.contains(startKey)) {
            val legacy = read() ?: return null
            if (!legacy.finished) {
                val start = legacy.start.with(TemporalAdjusters.nextOrSame(DayOfWeek.MONDAY))
                save(legacy.copy(start = start, pending = legacy.pending && today > start.plusDays(6)),
                    prefs.edit().putInt(startKey, 1))
            }
        }
        val value = read() ?: return null
        if (!active || value.pending || value.finished || !today.isAfter(value.end)) return value
        val rows = workouts(value.enrollment).filter { it.planWeek.get() == value.week && it.planAttempt.get() == value.attempt }
        val complete = rows.filter { it.status.get() == WorkoutStatus.COMPLETED }
            .map { it.planSession.get() }.containsAll((0..6).toList())
        val next = when {
            !complete -> value.copy(pending = true)
            value.week == 24 -> value.copy(finished = true)
            else -> nextWeek(value, today)
        }
        save(next)
        return next
    }

    fun decide(repeat: Boolean, today: LocalDate = LocalDate.now()): BrianState? {
        val state = read()?.takeIf { it.pending } ?: return null
        val next = when {
            repeat -> state.copy(attempt = state.attempt + 1, start = weekStart(today), pending = false,
                skipped = emptySet(), days = (1..7).toList())
            state.week == 24 -> state.copy(pending = false, finished = true)
            else -> nextWeek(state, today)
        }
        save(next)
        return next
    }

    private fun nextWeek(value: BrianState, today: LocalDate) =
        BrianState(value.enrollment, value.week + 1, 1, maxOf(value.start.plusWeeks(1), weekStart(today)))

    fun workouts(enrollment: String): List<Workout> = gym.getAllWorkouts().list()
        .filter { it.planEnrollment.get() == enrollment && it.status.get() in setOf(WorkoutStatus.COMPLETED, WorkoutStatus.ENDED_EARLY) }
        .sortedBy { it.start.get() }

    fun rowsFor(state: BrianState, week: Int, records: List<Workout>): Map<Int, Workout> {
        val inWeek = records.filter { it.planWeek.get() == week }
        val attempt = if (week == state.week) state.attempt else inWeek.maxOfOrNull { it.planAttempt.get() ?: 1 } ?: 1
        return inWeek.filter { it.planAttempt.get() == attempt }.groupBy { it.planSession.get() }.mapNotNull { (slot, rows) ->
            slot?.let { it to (rows.firstOrNull { row -> row.status.get() == WorkoutStatus.COMPLETED } ?: rows.last()) }
        }.toMap()
    }

    fun canChoose(state: BrianState, slot: Int, rows: Map<Int, Workout>, today: LocalDate): Boolean =
        slot in 0..6 && !state.pending && !state.finished && today in state.start..state.end &&
            rows[slot]?.status?.get() != WorkoutStatus.COMPLETED

    fun skip(state: BrianState, slot: Int) {
        if (!state.finished && !state.pending) save(state.copy(skipped = state.skipped + slot))
    }

    fun move(state: BrianState, slot: Int, other: Int, existing: Map<Int, Workout>, today: LocalDate): Boolean {
        if (slot == other || state.finished || state.pending || state.date(other).isBefore(today) ||
            existing[slot] != null || existing[other] != null) return false
        val dates = state.days.toMutableList()
        val original = dates[slot]
        dates[slot] = dates[other]
        dates[other] = original
        val moved = state.copy(days = dates, skipped = state.skipped - slot - other)
        val endurance = moved.date(5)
        if (catalog[state.week].any { session ->
                val date = moved.date(session.slot)
                session.kind in setOf(BrianWorkout.SPEED, BrianWorkout.AEROBIC) &&
                    (date.dayOfWeek == DayOfWeek.SUNDAY || abs(date.toEpochDay() - endurance.toEpochDay()) <= 1)
            }) return false
        save(moved)
        return true
    }

    fun effective(session: BrianSession, records: List<Workout>): BrianSession {
        if (session.kind == BrianWorkout.ENDURANCE) {
            val previous = records.lastOrNull {
                val week = it.planWeek.get() ?: 0
                it.status.get() == WorkoutStatus.COMPLETED && it.planSession.get() == session.slot &&
                    week in 1 until session.week && week % 4 != 0
            }
            val completedTarget = previous?.let { workout ->
                WorkoutDefinition.thaw(workout.programDefinition.get())?.getSegments()
                    ?.firstOrNull { it.distance.get() > 0 }?.distance?.get()
            }
            return session.copy(meters = minOf(session.meters, completedTarget?.plus(250) ?: 5000))
        }
        if (session.kind !in setOf(BrianWorkout.SPEED, BrianWorkout.AEROBIC)) return session
        val initial = if (session.kind == BrianWorkout.SPEED) 3 else 2
        if (session.reps <= initial) return session
        val comparable = comparableIntervals(records, session.kind)
        val prior = comparable.lastOrNull { it.second.size < session.reps }
        val qualified = comparable.any { (row, pieces) ->
            pieces.size >= session.reps ||
                (pieces.size == session.reps - 1 && effort(row) in 1..3 && even(pieces))
        }
        if (qualified) return session
        val minutes = if (session.kind == BrianWorkout.AEROBIC) {
            val lastMinutes = prior?.first?.duration?.get()?.let { it / 60 } ?: 30
            minOf(session.minutes, lastMinutes)
        } else session.minutes
        return session.copy(reps = prior?.second?.size ?: initial, minutes = minutes)
    }

    private fun comparableIntervals(records: List<Workout>, kind: BrianWorkout): List<Pair<Workout, List<BrianPiece>>> =
        records.asSequence().filter { it.status.get() == WorkoutStatus.COMPLETED }
            .filter { if (kind == BrianWorkout.SPEED) it.planSession.get() == 0 else it.planSession.get() == 3 }
            .filter { (it.planWeek.get() ?: 0) in 1..24 }
            .filter { val row = catalog[it.planWeek.get()][it.planSession.get()]; row.kind == kind && !row.easier }
            .map { it to pieces(it) }.filter { it.second.isNotEmpty() }.toList()

    fun intervalReference(session: BrianSession, records: List<Workout>): Int? {
        if (session.kind !in setOf(BrianWorkout.SPEED, BrianWorkout.AEROBIC)) return null
        return comparableIntervals(records, session.kind).lastOrNull { it.second.size == session.reps }?.second?.let(::average)
            ?: comparableIntervals(records, session.kind).lastOrNull { it.second.size < session.reps }?.second?.let(::average)
    }

    fun speedSuggestion(session: BrianSession, records: List<Workout>): Int? {
        if (session.kind != BrianWorkout.SPEED || session.easier || session.week != 23) return null
        val (workout, pieces) = comparableIntervals(records, BrianWorkout.SPEED).lastOrNull { it.second.size == session.reps } ?: return null
        return if (effort(workout) in 1..3 && even(pieces)) (average(pieces) - 1).coerceAtLeast(45) else null
    }

    fun evalComparison(records: List<Workout>, enrollment: String): BrianEvaluation {
        val reference = prefs.getString("brian_eval_reference_$enrollment", null)?.split(":")
        val since = reference?.getOrNull(0)?.toLongOrNull() ?: 0
        val evaluations = records.filter { it.planSession.get() == 1 && (it.planWeek.get() ?: 1) % 2 == 0 }
            .mapNotNull { workout -> pieces(workout).singleOrNull()?.let { workout to it } }
            .filter { it.first.start.get() > since }
        val target = reference?.getOrNull(1)?.toIntOrNull() ?: evaluations.firstOrNull()?.second?.split
        val comparable = evaluations.filter { (_, piece) -> target != null && abs(piece.split - target) <= 2 }
        val baseline = comparable.firstOrNull()
        val latest = comparable.lastOrNull()
        val baselineEffort = baseline?.first?.let(::effort) ?: 0
        val recent = evaluations.takeLast(2)
        val suggest = if (target != null && baselineEffort > 1 && recent.size == 2 &&
            recent.all { (row, piece) ->
                row.start.get() > (baseline?.first?.start?.get() ?: Long.MAX_VALUE) &&
                    abs(piece.split - target) <= 2 && effort(row) in 1 until baselineEffort
            }) (target - 1).coerceAtLeast(45) else null
        return BrianEvaluation(target, baseline?.second, latest?.second, suggest,
            baseline?.first?.let(::effort) ?: 0, latest?.first?.let(::effort) ?: 0)
    }

    fun acceptEval(enrollment: String, target: Int) {
        val latest = workouts(enrollment).lastOrNull()?.start?.get() ?: 0L
        prefs.edit().putString("brian_eval_reference_$enrollment", "$latest:$target").apply()
    }

    fun effort(workout: Workout): Int = prefs.getInt(effortKey(workout), 0)
    fun recordEffort(workout: Workout, value: Int) {
        prefs.edit().putInt(effortKey(workout), value).apply()
    }

    private fun effortKey(workout: Workout) = "brian_effort_${workout.planEnrollment.get()}_${workout.start.get()}"

    suspend fun heartHistory(since: LocalDate = LocalDate.MIN, until: Long = Long.MAX_VALUE,
                             only: BrianWorkout? = null, latestFormat: String? = null): List<HeartRow> {
        val job = kotlin.coroutines.coroutineContext
        return gym.getAllWorkouts().list().asSequence().filter {
            it.planEnrollment.get()?.startsWith(BRIAN_ENROLLMENT_PREFIX) == true &&
                it.start.get() <= until && !it.rowDate().isBefore(since) &&
                it.status.get() in listOf(WorkoutStatus.COMPLETED, WorkoutStatus.ENDED_EARLY)
        }.sortedByDescending { it.start.get() }.mapNotNull { row ->
            job.ensureActive()
            val session = catalog.weeks.getOrNull((row.planWeek.get() ?: 0)-1)
                ?.getOrNull(row.planSession.get() ?: -1) ?: return@mapNotNull null
            if (only != null && session.kind != only) return@mapNotNull null
            heartRow(row, session, gym.getSnapshots(row).list().map {
                Beat(it.duration.get(), it.distance.get(), it.pulse.get() ?: 0,
                    it.intervalIndex.get(), it.recordedAt.get() ?: 0L, it.strokes.get())
            }, effort(row))
        }.filter { latestFormat == null || (it.complete && it.format == latestFormat && it.pulse != null) }
            .take(if (latestFormat == null) Int.MAX_VALUE else 1).toList().asReversed()
    }

    fun pieces(workout: Workout): List<BrianPiece> {
        val program = WorkoutDefinition.thaw(workout.programDefinition.get()) ?: return emptyList()
        val segments = program.getSegments()
        val samples = gym.getSnapshots(workout).list().groupBy { it.intervalIndex.get() }
        return segments.mapIndexedNotNull { index, segment ->
            if (segment.difficulty.get() !in listOf(Difficulty.MEDIUM, Difficulty.HARD)) return@mapIndexedNotNull null
            val previous = if (index == 0) null else boundary(samples[index - 1]) ?: return@mapIndexedNotNull null
            val end = boundary(samples[index]) ?: return@mapIndexedNotNull null
            val seconds = end.duration.get() - (previous?.duration?.get() ?: 0)
            val meters = end.distance.get() - (previous?.distance?.get() ?: 0)
            val strokes = end.strokes.get() - (previous?.strokes?.get() ?: 0)
            if (seconds <= 0 || meters <= 0) return@mapIndexedNotNull null
            if (segment.distance.get() > 0 && meters < segment.distance.get()) return@mapIndexedNotNull null
            if (segment.duration.get() > 0 && seconds < segment.duration.get()) return@mapIndexedNotNull null
            val pulses = samples[index].orEmpty().filter { it.pulse.get() > 0 }.distinctBy { it.duration.get() }
            BrianPiece(seconds, meters, (strokes * 60.0 / seconds).roundToInt(),
                pulses.takeIf { it.size >= seconds * 0.8 }?.map { it.pulse.get() }?.average()?.roundToInt())
        }
    }

    private fun boundary(samples: List<Snapshot>?) =
        samples?.maxWithOrNull(compareBy({ it.duration.get() }, { it.distance.get() }))

    private fun read(): BrianState? = prefs.getString("brian_plan_state_v1", null)?.let {
        runCatching {
            val data = JSONObject(it)
            val days = (0..6).map { slot -> data.optJSONArray("days")?.optInt(slot, slot + 1) ?: slot + 1 }
            BrianState(data.getString("enrollment"), data.getInt("week").coerceIn(1, 24),
                data.getInt("attempt").coerceAtLeast(1), LocalDate.parse(data.getString("start")),
                data.optBoolean("pending"), data.optBoolean("finished"),
                (0..6).filter { slot -> data.optJSONObject("skipped")?.optBoolean(slot.toString()) == true }.toSet(),
                days.takeIf { it.toSet() == (1..7).toSet() } ?: (1..7).toList())
        }.getOrNull()
    }

    private fun save(state: BrianState, edit: android.content.SharedPreferences.Editor = prefs.edit()) {
        val data = JSONObject().apply {
            put("enrollment", state.enrollment); put("week", state.week); put("attempt", state.attempt)
            put("start", state.start.toString()); put("pending", state.pending); put("finished", state.finished)
            put("days", org.json.JSONArray(state.days))
            put("skipped", JSONObject().apply { state.skipped.forEach { put(it.toString(), true) } })
        }
        edit.putString("brian_plan_state_v1", data.toString()).apply()
    }

    private fun weekStart(today: LocalDate) = today.with(TemporalAdjusters.previousOrSame(firstDay))
}
internal data class BrianPiece(val seconds: Int, val meters: Int, val rate: Int, val pulse: Int?) {
    val split get() = (seconds * 500.0 / meters).roundToInt()
}
internal data class BrianEvaluation(val target: Int?, val baseline: BrianPiece?, val latest: BrianPiece?,
    val suggestion: Int?, val baselineEffort: Int, val latestEffort: Int)
internal fun average(pieces: List<BrianPiece>) = (pieces.sumOf { it.seconds } * 500.0 / pieces.sumOf { it.meters }).roundToInt()
private fun even(pieces: List<BrianPiece>) = pieces.maxOf { it.split } - pieces.minOf { it.split } <= 5
internal fun Workout.rowDate(): LocalDate = Instant.ofEpochMilli(start.get()).atZone(ZoneId.systemDefault()).toLocalDate()
