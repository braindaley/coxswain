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
import svenmeier.coxswain.compose.workout.connectionText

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
        assertEquals(1500, plan[18][3].program().getSegments().sumOf { it.duration.get() })
        assertEquals(0, plan[9][0].program(120).getSegments().sumOf { it.speed.get() })
    }

    private fun legacyProgram(session: BrianSession, split: Int = 0) = session.program(split).apply {
        val work = getSegments().single()
        segments.get().clear()
        val evaluation = session.kind == BrianWorkout.EVALUATION
        addSegment(svenmeier.coxswain.gym.Segment(svenmeier.coxswain.gym.Difficulty.EASY).apply {
            setDuration(if (evaluation) 480 else 180)
        })
        addSegment(work)
        addSegment(svenmeier.coxswain.gym.Segment(svenmeier.coxswain.gym.Difficulty.EASY).apply {
            setDuration(if (evaluation) 300 else 120)
        })
    }

    @Test fun evaluationUsesOnlyTheMiddlePieceAndSurvivesAShortenedCooldown() {
        val state = store.enroll(sunday)
        val session = store.catalog[2][1]
        val program = legacyProgram(session,150)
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
        store.setFirstDay(java.time.DayOfWeek.SUNDAY, sunday)
        val state = store.enroll(sunday)
        assertEquals(sunday, state.date(6))
        assertEquals(sunday.plusDays(6), state.date(5))
        val sundayRow = store.catalog[1][6]
        gym.startPlanSession(sundayRow.program(), state.enrollment, 1, 1, 6, "NONE", 0, 0, null)
        gym.onMeasured(measurement(900, 2400))
        val row = gym.complete()
        assertEquals(6, row.planSession.get())
        assertEquals(WorkoutStatus.COMPLETED, row.status.get())
        assertTrue(store.state(sunday.plusWeeks(1))!!.pending)
        assertEquals(2, store.decide(false, sunday.plusWeeks(1))?.week)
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
            var seconds = 0
            var meters = 0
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

    @Test fun standaloneEvaluationFinishesAtTwoThousandAndSurvivesRestart() {
        val state = store.enroll(sunday)
        val session = store.catalog[2][1]
        gym.startPlanSession(session.program(150),state.enrollment,2,1,1,"SPEED_PHASE",150,0,null)
        assertEquals(10, session.estimate())
        for (t in 1..600) gym.onMeasured(measurement(t,t*10/3).apply { setPulse(135) })
        val row = gym.complete()
        assertEquals(WorkoutStatus.COMPLETED, row.status.get())
        assertEquals(2000,store.pieces(row).single().meters)
        store.recordEffort(row,3)
        store.enroll(sunday.plusWeeks(1))
        val saved = kotlinx.coroutines.runBlocking {
            store.heartHistory(only = BrianWorkout.EVALUATION, latestFormat = "2000 m").single()
        }
        assertEquals(135,saved.pulse)
        assertEquals(3,saved.effort)
        assertEquals(150,saved.target)
        assertTrue(saved.complete)
    }

    @Test fun matchedRowsIsolateTheSteadyWorkAndRespectPaceTolerance() {
        val session = store.catalog[1][1]
        val row = svenmeier.coxswain.gym.Workout(legacyProgram(session))
        row.status.set(WorkoutStatus.COMPLETED)
        row.heartRateZones.set(HeartRateZones.training(200).encode())
        val beats = listOf(Beat(180,500,100,0,0)) + (1..1500).map {
            Beat(180+it,500+it*10/3,130,1,0,it/3)
        } + Beat(1800,5800,90,2,0)
        val result = heartRow(row,session,beats,3)!!
        assertEquals(130,result.pulse)
        assertEquals(150.0,result.split!!,0.001)
        assertEquals(1500,result.zones[1])
        assertEquals(20,result.rate)
        assertEquals(0.0,result.drift!!,0.001)
        assertTrue(result.samePace(result.copy(start=1,split=152.0)))
        assertFalse(result.samePace(result.copy(start=1,split=152.1)))
        assertFalse(result.samePace(result.copy(start=1,format="30 min")))
        assertFalse(result.samePace(result.copy(start=1,pulse=null)))
    }

    @Test fun missingSecondsAndDuplicatesCannotInventHeartCoverage() {
        val samples = (1..80).map { Beat(it,it*3,130,0,0) }
        assertEquals(130,samples.meanPulse(100))
        assertNull((samples.drop(1)+samples.last()+Beat(81,1,0,0,0)).meanPulse(100))
        assertNull(drift(samples,0,100))
    }

    @Test fun driftRequiresStableSpeedAndReliableHalves() {
        val beats = (1..1500).map { Beat(it,it*3,if (it <= 900) 120 else 132,0,0) }
        assertEquals(9.09,drift(beats,0,1500)!!,0.01)
        assertNull(drift(beats.dropLast(250),0,1500))
        assertNull(drift(beats.map { if(it.second > 900) it.copy(meters=it.meters+500) else it },0,1500))
    }

    @Test fun recoveryRejectsPausesAndDoesNotInventTwoMinuteSample() {
        val end = Beat(100,500,155,1,100000)
        val one = Beat(160,600,130,2,160000)
        val two = Beat(220,700,115,2,220000)
        assertEquals(Recovery(155,25,40),recoveryAt(end,listOf(one,two)))
        assertEquals(Recovery(155,25,null),recoveryAt(end,listOf(one)))
        assertNull(recoveryAt(end,listOf(one.copy(wall=190000)))!!.one)
    }

    @Test fun allSevenSlotsCanBeChosenInAnyOrderAndOnlyAdvanceAtWeekEnd() {
        store.setFirstDay(java.time.DayOfWeek.SUNDAY, sunday)
        val state = store.enroll(sunday)
        val saturday = sunday.plusDays(6)
        assertFalse(store.canChoose(state, 0, emptyMap(), sunday.minusDays(1)))
        assertFalse(store.canChoose(state, 0, emptyMap(), sunday.plusWeeks(1)))
        for (slot in 6 downTo 0) {
            val rows = store.rowsFor(state,1,store.workouts(state.enrollment))
            assertTrue(store.canChoose(state,slot,rows,sunday))
            val program = store.catalog[1][slot].program()
            gym.startPlanSession(program, state.enrollment,1,1,slot,"NONE",0,0,null)
            var t = 0
            var m = 0
            program.getSegments().forEach {
                t += if (it.duration.get() > 0) it.duration.get() else 1500
                m += if (it.distance.get() > 0) it.distance.get() else it.duration.get()*3
                gym.onMeasured(measurement(t,m))
            }
            val done = gym.complete()
            assertEquals(WorkoutStatus.COMPLETED,done.status.get())
            assertFalse(store.canChoose(state,slot,mapOf(slot to done),sunday))
        }
        assertEquals(1,store.state(saturday)!!.week)
        val next = store.state(sunday.plusWeeks(1))!!
        assertEquals(2,next.week)
        assertFalse(next.pending)
    }

    @Test fun everyBriefUsesTheActualProgram() {
        for (session in store.catalog.weeks.flatten()) {
            val steps = session.steps()
            val segments = session.program().getSegments()
            assertTrue(session.advice.isNotBlank())
            assertEquals(maxOf(1,2*session.reps-1),segments.size)
            assertEquals(session.estimate(), Math.round(segments.sumOf {
                it.duration.get() + it.distance.get()*0.3
            } / 60.0).toInt())
            if (session.reps == 0) assertEquals(session.title,steps.single().first)
            else {
                assertEquals(session.title.substringBefore(" ·"),steps[0].second)
                assertEquals(if (session.kind == BrianWorkout.SPEED) "90 sec" else "3 min",steps[1].second)
                assertEquals(session.reps-1,segments.count { it.difficulty.get() == svenmeier.coxswain.gym.Difficulty.REST })
            }
        }
    }

    @Test fun missingHeartRateGuidanceDistinguishesRowerFromWatch() {
        assertTrue(connectionText(false,false,Heart.State.UNTRACKED,false).startsWith("Connect rower"))
        assertEquals("Connecting to rower…",connectionText(false,true,Heart.State.UNTRACKED,false))
        assertTrue(connectionText(true,false,Heart.State.CONNECTING,false).contains("heart rate sensor"))
        assertTrue(connectionText(true,false,Heart.State.READY_TO_RETRY,true).contains("Tap to reconnect"))
        assertTrue(connectionText(true,false,Heart.State.RECONNECTING,false).startsWith("Reconnecting"))
    }

    @Test fun mondayIsDefaultAndEveryWeekStartKeepsTheOriginalWorkoutDays() {
        assertEquals(sunday.plusDays(1), store.enroll(sunday).start)
        java.time.DayOfWeek.values().forEach { day ->
            store.setFirstDay(day,sunday)
            val state = store.enroll(sunday)
            assertEquals(day,state.start.dayOfWeek)
            assertEquals(day,BrianPlanStore(context,gym).firstDay)
            assertEquals((0L..6L).map { state.start.plusDays(it) }, (0..6).map { state.date(it) }.sorted())
            for (slot in 0..6) assertEquals(slot+1,state.date(slot).dayOfWeek.value)
            assertTrue(store.state(state.end.plusDays(1))!!.pending)
            val repeat = store.decide(true,state.end.plusDays(1))!!
            assertEquals(state.start.plusWeeks(1),repeat.start)
            assertTrue(store.state(repeat.end.plusDays(1))!!.pending)
            assertEquals(repeat.start.plusWeeks(1),store.decide(false,repeat.end.plusDays(1))!!.start)
        }
    }

    @Test fun legacyWeekOneKeepsSixRowsAndReopensSundayEvenAfterReviewAppeared() {
        store.setFirstDay(java.time.DayOfWeek.SUNDAY,sunday)
        val original = store.enroll(sunday)
        for (slot in 0..5) {
            val program = store.catalog[1][slot].program()
            gym.startPlanSession(program,original.enrollment,1,1,slot,"NONE",0,0,null)
            val segment = program.getSegments().single()
            val seconds = segment.duration.get().takeIf { it > 0 } ?: 1500
            gym.onMeasured(measurement(seconds,segment.distance.get().takeIf { it > 0 } ?: seconds*3))
            gym.complete()
        }
        val today = sunday.plusWeeks(1)
        assertTrue(store.state(today)!!.pending)
        PreferenceManager.getDefaultSharedPreferences(context).edit().remove("brian_week_start_day").commit()
        val updated = BrianPlanStore(context,gym)
        val state = updated.state(today)!!
        assertEquals(original.enrollment,state.enrollment)
        assertEquals(1,state.week)
        assertEquals(1,state.attempt)
        assertEquals(sunday.plusDays(1),state.start)
        assertEquals(today,state.end)
        assertFalse(state.pending)
        val rows = updated.rowsFor(state,1,updated.workouts(state.enrollment))
        assertEquals(6,rows.size)
        assertEquals(listOf(6),(0..6).filter { updated.canChoose(state,it,rows,today) })
        assertEquals(state,updated.state(today))
        gym.startPlanSession(updated.catalog[1][6].program(),state.enrollment,1,1,6,"NONE",0,0,null)
        gym.onMeasured(measurement(900,2400))
        gym.complete()
        val next = updated.state(today.plusDays(1))!!
        assertEquals(2,next.week)
        assertEquals(today.plusDays(1),next.start)
    }

    private fun measurement(seconds: Int, meters: Int) = Measurement().apply {
        setDuration(seconds)
        setDistance(meters)
        setStrokes(seconds / 3)
    }
}
