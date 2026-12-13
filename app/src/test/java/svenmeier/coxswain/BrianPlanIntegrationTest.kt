package svenmeier.coxswain

import android.content.Context
import androidx.preference.PreferenceManager
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import propoid.db.Repository
import svenmeier.coxswain.gym.Measurement
import svenmeier.coxswain.gym.WorkoutStatus
import svenmeier.coxswain.plans.*
import java.time.LocalDate

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BrianPlanIntegrationTest {
    private lateinit var context: Context
    private lateinit var gym: Gym
    private lateinit var store: BrianPlanStore
    private val sunday = LocalDate.of(2026, 12, 13)

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("gym")
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        val constructor = Gym::class.java.getDeclaredConstructor(Context::class.java)
        constructor.isAccessible = true
        gym = constructor.newInstance(context)
        gym.initialize()
        store = BrianPlanStore(context, gym)
    }

    @After fun tearDown() {
        val field = Gym::class.java.getDeclaredField("repository")
        field.isAccessible = true
        (field.get(gym) as Repository).close()
        context.deleteDatabase("gym")
    }

    @Test fun scheduleKeepsDistancesAndUsesOneHarderDay() {
        val plan = store.catalog
        assertEquals(24, plan.weeks.size)
        assertEquals(168, plan.weeks.sumOf { it.size })
        assertEquals((2..24 step 2).toList(), plan.weeks.flatten().filter { it.kind == BrianWorkout.EVALUATION }.map { it.week })
        assertEquals(listOf(5000, 5000, 5000, 4000, 5250, 5250, 5250, 4000, 5500, 5500, 5750, 4000,
            6000, 6000, 6250, 4000, 6500, 6500, 6750, 4000, 7000, 7000, 7000, 4000), plan.weeks.map { it[5].meters })
        val speed = plan.weeks.flatten().filter { it.kind == BrianWorkout.SPEED }
        assertEquals(listOf(3, 3, 4, 4, 5, 5), speed.map { it.reps })
        assertEquals(listOf(9, 13), speed.filter { it.easier }.map { it.week })
        assertTrue(plan.weeks.all { week -> week.count { it.kind in listOf(BrianWorkout.SPEED, BrianWorkout.AEROBIC) } <= 1 })
        assertEquals(plan[5][3].reps, plan[6][3].reps)
        assertEquals(2400, plan[18][3].program().getSegments().sumOf { it.duration.get() })
        assertEquals(0, plan[9][0].program(120).getSegments().sumOf { it.speed.get() })
    }

    @Test fun evaluationUsesOnlyTheMiddlePieceAndSurvivesAShortenedCooldown() {
        val state = store.enroll(sunday)
        val session = store.catalog[2][1]
        val program = session.program(150)
        assertEquals(listOf(0, 2000, 0), program.getSegments().map { it.distance.get() })
        assertEquals(listOf(0, 333, 0), program.getSegments().map { it.speed.get() })
        gym.startPlanSession(program, state.enrollment, 2, 1, 1, "SPEED_PHASE", 150, 0, null)
        assertEquals(0, gym.progress?.segment?.speed?.get() ?: 0)
        gym.onMeasured(measurement(480, 1400))
        assertEquals(333, gym.progress.segment.speed.get())
        gym.onMeasured(measurement(1080, 3400))
        assertEquals(0, gym.progress.segment.speed.get())
        gym.onMeasured(measurement(1100, 3450))
        val workout = gym.endEarly()
        assertEquals(WorkoutStatus.ENDED_EARLY, workout.status.get())
        val result = store.pieces(workout).single()
        assertEquals(2000, result.meters)
        assertEquals(600, result.seconds)
        assertEquals(150, store.evalComparison(listOf(workout), state.enrollment).target)
    }

    @Test fun missingWeekCanBeRepeatedAndSundayIsAValidPlanSlot() {
        val state = store.enroll(sunday)
        assertEquals(sunday, state.date(6))
        assertEquals(sunday.plusDays(6), state.date(5))
        val sundayRow = store.catalog[1][6]
        gym.startPlanSession(sundayRow.program(), state.enrollment, 1, 1, 6, "NONE", 0, 0, null)
        gym.onMeasured(measurement(900, 2400))
        val row = gym.complete()
        assertEquals(6, row.planSession.get())
        assertEquals(WorkoutStatus.COMPLETED, row.status.get())
        assertEquals(2, store.state(sunday.plusWeeks(1))?.week)
        val review = store.state(sunday.plusWeeks(4))!!
        assertTrue(review.pending)
        assertEquals(2, review.week)
        val repeated = store.decide(true, sunday.plusWeeks(4))!!
        assertEquals(2, repeated.week)
        assertEquals(2, repeated.attempt)
        assertTrue(store.rowsFor(repeated, 2, store.workouts(state.enrollment)).isEmpty())
    }

    @Test fun easierSpeedSessionDoesNotReplaceBenchmarkAndComfortableRepsUnlockProgression() {
        val state = store.enroll(sunday)
        fun row(week: Int, split: Int): svenmeier.coxswain.gym.Workout {
            val session = store.catalog[week][0]
            gym.startPlanSession(session.program(), state.enrollment, week, 1, 0, "NONE", 0, 0, null)
            var seconds = 480
            var meters = 1500
            gym.onMeasured(measurement(seconds, meters))
            repeat(session.reps) { rep ->
                seconds += split
                meters += 500
                gym.onMeasured(measurement(seconds, meters))
                if (rep < session.reps - 1) {
                    seconds += 90
                    meters += 150
                    gym.onMeasured(measurement(seconds, meters))
                }
            }
            gym.onMeasured(measurement(seconds + 240, meters + 700))
            return gym.complete()
        }
        val regular = row(7, 140)
        val easier = row(9, 155)
        val records = listOf(regular, easier)
        val next = store.catalog[10][0]
        assertEquals(3, store.effective(next, records).reps)
        assertEquals(140, store.intervalReference(next, records))
        store.recordEffort(regular, 3)
        assertEquals(4, store.effective(next, records).reps)
        assertNull(store.speedSuggestion(store.catalog[9][0], records))
    }

    @Test fun switchingToBrianKeepsAnExistingPeteEnrollmentFromRollingOver() {
        val pete = svenmeier.coxswain.pete.PetePlanStore(context, gym)
        val original = pete.enroll(sunday)
        val brian = store.enroll(sunday)
        store.selection = "brian"
        val later = sunday.plusWeeks(2)
        assertEquals(original, pete.state(later))
        pete.resumeCalendar(later)
        store.selection = "pete"
        assertEquals(original.enrollmentId, pete.state(later).enrollmentId)
        assertEquals(later, pete.state(later).weekStart)
        assertEquals(brian, store.state(later, active = false))
    }

    private fun measurement(seconds: Int, meters: Int) = Measurement().apply {
        setDuration(seconds)
        setDistance(meters)
        setStrokes(seconds / 3)
    }
}
