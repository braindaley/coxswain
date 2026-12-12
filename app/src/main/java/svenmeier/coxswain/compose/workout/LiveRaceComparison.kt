package svenmeier.coxswain.compose.workout

import svenmeier.coxswain.Gym
import svenmeier.coxswain.gym.Difficulty
import kotlin.math.roundToInt

/** A missing gap means there is no comparable reading, not a tie. */
internal data class LiveRaceComparison(
    val savedState: String,
    val message: String,
    val meters: Int? = null,
    val seconds: Int? = null
)

internal fun liveRaceComparison(gym: Gym): LiveRaceComparison? {
    if (gym.pace == null) return null
    val program = gym.program
    val segments = program?.getSegments().orEmpty()
    val elapsed = gym.getMeasurement().duration
    val finish = gym.paceFinishSeconds
    val intervals = segments.size > 1
    val savedIndex = gym.getPaceIntervalAt(elapsed.toFloat())
    val savedRest = gym.isPaceRestingAt(elapsed)
    val savedState = when {
        finish <= 0 -> "Unavailable"
        elapsed >= finish -> "Finished"
        gym.isPaceReplayEstimated -> "Estimated"
        savedRest -> "Resting"
        intervals && savedIndex in segments.indices -> {
            val number = segments.take(savedIndex + 1).count { it.difficulty.get() != Difficulty.REST }
            "Row $number"
        }
        else -> "Rowing"
    }
    fun unavailable(message: String) = LiveRaceComparison(savedState, message)
    if (gym.isRaceFinished) return unavailable("Row complete")
    if (elapsed <= 0) return unavailable("Ready to row")
    if (finish <= 0) return unavailable("No comparison")
    val progress = gym.progress
    if (gym.isPaused || progress?.segment?.difficulty?.get() == Difficulty.REST)
        return unavailable(savedState)
    if (gym.isPaceReplayEstimated)
        return unavailable(if (elapsed >= finish) "Saved row finished" else "Estimated replay")
    if (elapsed >= finish) {
        val readout = raceFinishReadout(program, elapsed, finish)
        return unavailable(readout ?: "Saved row finished")
    }
    if (savedRest) return unavailable("Saved row resting")
    val liveIndex = segments.indexOfFirst { it === progress?.segment }
    if (intervals && (savedIndex < 0 || liveIndex != savedIndex))
        return unavailable("Saved row · $savedState")

    val meters = gym.planLiveDistance
    val expected = gym.getPaceDistanceAt(elapsed)
    if (meters <= 0 || expected <= 0f ||
        (intervals && progress != null && gym.getMeasurement().distance <= progress.startMeasurement.distance))
        return unavailable("Finding your pace")

    val gap = (meters - expected).roundToInt()
    val message = when {
        gap == 0 -> "Level"
        gap > 0 -> "$gap m ahead"
        else -> "${-gap} m behind"
    }
    // A distance can span a whole rest. Its first crossing is only a usable
    // time comparison inside this same work step. Never extrapolate past the end.
    val crossing = gym.getPaceTimeAtDistance(meters)
    val timeGap = if (meters <= gym.paceScoringDistance && crossing > 0f && crossing < finish &&
        (!intervals || gym.getPaceIntervalAt(crossing) == liveIndex))
        (elapsed - crossing).roundToInt() else null
    return LiveRaceComparison(savedState, message, gap, timeGap)
}
