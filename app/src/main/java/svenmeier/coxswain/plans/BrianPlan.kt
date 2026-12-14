package svenmeier.coxswain.plans

import android.content.Context
import org.json.JSONObject
import svenmeier.coxswain.gym.Difficulty
import svenmeier.coxswain.gym.Program
import svenmeier.coxswain.gym.Segment
import java.time.DayOfWeek
import kotlin.math.roundToInt

internal const val BRIAN_NAME = "Brian’s Plan"
internal const val BRIAN_ENROLLMENT_PREFIX = "brian:"

internal enum class BrianWorkout { EASY, STEADY, EVALUATION, SPEED, AEROBIC, ENDURANCE }

internal data class BrianSession(
    val week: Int,
    val day: DayOfWeek,
    val kind: BrianWorkout,
    val minutes: Int = 0,
    val meters: Int = 0,
    val reps: Int = 0,
    val easier: Boolean = false
) {
    val slot get() = day.value - 1
    val title get() = when (kind) {
        BrianWorkout.EASY -> "$minutes min easy"
        BrianWorkout.STEADY -> if (meters > 0) "5,000 m steady" else "$minutes min steady"
        BrianWorkout.EVALUATION -> "2,000 m evaluation"
        BrianWorkout.SPEED -> "$reps × 500 m" + if (easier) " · controlled" else ""
        BrianWorkout.AEROBIC -> "$reps × 4 min"
        BrianWorkout.ENDURANCE -> "${"%,d".format(meters)} m steady"
    }
    val advice get() = when (kind) {
        BrianWorkout.EASY -> if (day == DayOfWeek.SUNDAY) "Recovery day. Take light strokes and finish feeling refreshed. No pace target."
            else "Build consistency. Start slowly and keep your breathing comfortable throughout."
        BrianWorkout.STEADY -> "Build endurance at a conversational effort. Keep an even rhythm and ease off if holding the pace gets hard."
        BrianWorkout.ENDURANCE -> "Build distance at a comfortable effort. Let your pace slow if needed. Finishing the distance is the goal."
        BrianWorkout.EVALUATION -> "Check how the same pace feels over time. Settle into an even split and avoid a finishing sprint. Rate the 2K afterward."
        BrianWorkout.SPEED -> if (easier) "Keep these reps easier than your regular 500s. Save your energy for the longer row this week."
            else "Row fast but leave enough for one more rep. Aim to keep your fastest and slowest splits within five seconds."
        BrianWorkout.AEROBIC -> if (easier) "Use a comfortable, controlled effort for every rep. Save energy for this week’s longer row."
            else "Build sustained power. Start at a strong pace you can repeat and hold it through the final four minutes."
    }

    fun steps(): List<Pair<String, String>> {
        val segments = program().getSegments()
        fun clock(seconds: Int) = if (seconds % 60 == 0) "${seconds / 60} min" else "$seconds sec"
        if (segments.size == 1) return listOf(title to "Continuous")
        val recovery = segments.firstOrNull { it.difficulty.get() == Difficulty.REST }
        return buildList {
            add("Warm up gently" to clock(segments.first().duration.get()))
            if (recovery == null) add("Row evenly" to "%,d m".format(segments[1].distance.get()))
            else {
                add("Work" to title.substringBefore(" ·"))
                add("Easy between reps" to clock(recovery.duration.get()))
            }
            add("Cool down" to clock(segments.last().duration.get()))
        }
    }

    fun estimate(split: Int = 150): Int = when (kind) {
        BrianWorkout.EVALUATION -> (13 + split * 4 / 60.0).roundToInt()
        BrianWorkout.SPEED -> (12 + (reps * split + (reps - 1) * 90) / 60.0).roundToInt()
        else -> if (meters > 0) (5 + meters * split / 30_000.0).roundToInt() else minutes
    }

    fun program(split: Int = 0): Program {
        val result = Program("$BRIAN_NAME · W$week · $title")
        result.segments.get().clear()
        fun add(name: String, difficulty: Difficulty, target: Int, distance: Boolean = false, pace: Int = 0) {
            val segment = Segment(difficulty)
            segment.name.set(name)
            if (distance) segment.setDistance(target) else segment.setDuration(target)
            if (pace > 0) segment.setSpeed((50_000.0 / pace).roundToInt())
            result.addSegment(segment)
        }
        fun warmUp(seconds: Int) = add("Warm-up", Difficulty.EASY, seconds)
        fun coolDown(seconds: Int) = add("Cooldown", Difficulty.EASY, seconds)
        when (kind) {
            BrianWorkout.EVALUATION -> {
                warmUp(480)
                add("2,000 m evaluation", Difficulty.MEDIUM, 2000, distance = true, pace = split)
                coolDown(300)
            }
            BrianWorkout.SPEED, BrianWorkout.AEROBIC -> {
                val speed = kind == BrianWorkout.SPEED
                val warmup = if (!speed && minutes == 40) 600 else 480
                val recovery = if (speed) 90 else 180
                warmUp(warmup)
                repeat(reps) { index ->
                    add("Rep ${index + 1}", if (easier) Difficulty.MEDIUM else Difficulty.HARD,
                        if (speed) 500 else 240, distance = speed, pace = if (easier) 0 else split)
                    if (index < reps - 1) add("Easy recovery", Difficulty.REST, recovery)
                }
                coolDown(if (speed) 240 else minutes * 60 - warmup - reps * 240 - (reps - 1) * recovery)
            }
            else -> if (meters > 0) {
                warmUp(180)
                add(title, Difficulty.EASY, meters, distance = true)
                coolDown(120)
            } else add(title, Difficulty.EASY, minutes * 60)
        }
        return result
    }
}

internal class BrianPlanCatalog private constructor(val weeks: List<List<BrianSession>>) {
    operator fun get(week: Int) = weeks[week - 1]
    companion object {
        fun load(context: Context) = parse(context.assets.open("brians_plan.json").bufferedReader().use { it.readText() })
        fun parse(json: String): BrianPlanCatalog {
            val root = JSONObject(json)
            require(root.getInt("version") == 1)
            val rows = root.getJSONArray("weeks")
            require(rows.length() == 24)
            return BrianPlanCatalog((1..24).map { week ->
                val row = rows.getJSONObject(week - 1)
                require(row.getInt("week") == week)
                val speed = row.getInt("speedReps")
                val aerobic = row.getInt("aerobicReps")
                val thursday = row.getInt("thursdayMinutes")
                val saturday = row.getInt("saturdayMeters")
                val previous = if (week == 1) saturday else rows.getJSONObject(week - 2).getInt("saturdayMeters")
                val previousRegular = if (week > 4 && week % 4 == 1) rows.getJSONObject(week - 3).getInt("saturdayMeters") else previous
                require(speed in listOf(0, 3, 4, 5) && aerobic in listOf(0, 2, 3, 4) && (speed == 0 || aerobic == 0))
                require(thursday in 20..40 && saturday in 4000..7000)
                fun easy(day: DayOfWeek, minutes: Int) = BrianSession(week, day, BrianWorkout.EASY, minutes)
                listOf(
                    if (speed == 0) easy(DayOfWeek.MONDAY, 20) else
                        BrianSession(week, DayOfWeek.MONDAY, BrianWorkout.SPEED, reps = speed, easier = row.getBoolean("easierSpeed")),
                    if (row.getBoolean("evaluation")) BrianSession(week, DayOfWeek.TUESDAY, BrianWorkout.EVALUATION)
                    else BrianSession(week, DayOfWeek.TUESDAY, BrianWorkout.STEADY, meters = 5000),
                    easy(DayOfWeek.WEDNESDAY, if (week % 4 == 0) 20 else 25),
                    if (aerobic > 0) BrianSession(week, DayOfWeek.THURSDAY, BrianWorkout.AEROBIC, thursday,
                        reps = aerobic, easier = saturday > previousRegular)
                    else if (thursday == 30) BrianSession(week, DayOfWeek.THURSDAY, BrianWorkout.STEADY, thursday)
                    else easy(DayOfWeek.THURSDAY, thursday),
                    easy(DayOfWeek.FRIDAY, 20),
                    BrianSession(week, DayOfWeek.SATURDAY, BrianWorkout.ENDURANCE, meters = saturday),
                    easy(DayOfWeek.SUNDAY, 15)
                )
            })
        }
    }
}

internal val DayOfWeek.dayLabel get() = name.lowercase().replaceFirstChar { it.titlecase() }

internal fun splitLabel(seconds: Int) = "%d:%02d /500 m".format(seconds / 60, seconds % 60)
