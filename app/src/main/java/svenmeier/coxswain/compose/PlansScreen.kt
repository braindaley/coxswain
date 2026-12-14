package svenmeier.coxswain.compose

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import svenmeier.coxswain.Gym
import svenmeier.coxswain.gym.Workout
import svenmeier.coxswain.gym.WorkoutStatus
import svenmeier.coxswain.plans.*
import java.time.LocalDate
import java.time.format.DateTimeFormatter

@Composable
internal fun PlansHomeCard(onOpen: () -> Unit) {
    PlanCard {
        Text("Plans", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        Text("Choose Pete’s Plan or Brian’s Plan.")
        Button(onClick = onOpen, modifier = Modifier.fillMaxWidth()) { Text("Browse plans") }
    }
}

@Composable
internal fun PlansScreen(active: String?, onBack: () -> Unit, onPete: () -> Unit, onBrian: () -> Unit) {
    TrainingPlanPage("Plans", onBack) {
        PlanCard {
            Text("Pete’s Plan", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Text("24 weeks · Three required rows and two optional rows each week.")
            if (active == "pete") Text("Active plan", color = MaterialTheme.colorScheme.primary)
            Button(onClick = onPete) { Text("View Pete’s Plan") }
        }
        PlanCard {
            Text(BRIAN_NAME, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Text("24 weeks · Daily rowing, gradual Saturday distance increases, and a controlled 2K check-in every other week.")
            if (active == "brian") Text("Active plan", color = MaterialTheme.colorScheme.primary)
            Button(onClick = onBrian) { Text("View Brian’s Plan") }
        }
    }
}

@Composable
internal fun BrianPlanScreen(
    store: BrianPlanStore,
    active: Boolean,
    refreshKey: Int,
    initialSlot: Int?,
    onSlotConsumed: () -> Unit,
    onReturnHome: () -> Unit,
    onBack: () -> Unit,
    onEnroll: (Boolean) -> Unit,
    onStart: (BrianSession, BrianState, Int) -> Unit
) {
    var revision by remember { mutableIntStateOf(0) }
    val state = remember(refreshKey, revision, active) { store.state(active = active) }
    val records = remember(state, refreshKey, revision) { state?.let { store.workouts(it.enrollment) }.orEmpty() }
    var viewedWeek by rememberSaveable { mutableIntStateOf(0) }
    var chartMetric by rememberSaveable { mutableStateOf("meters") }
    var chartWeek by rememberSaveable { mutableIntStateOf(0) }
    var fromHome by rememberSaveable { mutableStateOf(false) }
    var picked by rememberSaveable { mutableIntStateOf(-1) }
    var moving by rememberSaveable { mutableStateOf(false) }
    var problem by rememberSaveable { mutableStateOf("") }
    val displayWeek = viewedWeek.takeIf { it > 0 } ?: state?.week ?: 1
    val rows = state?.let { store.rowsFor(it, displayWeek, records) }.orEmpty()
    val today = LocalDate.now()

    LaunchedEffect(initialSlot) {
        if (initialSlot != null) {
            viewedWeek = state?.week ?: 1
            fromHome = true
            picked = initialSlot
            onSlotConsumed()
        }
    }
    fun back() {
        when {
            picked >= 0 -> { picked = -1; moving = false; problem = "" }
            viewedWeek != 0 -> viewedWeek = 0
            else -> onBack()
        }
    }

    TrainingPlanPage(if (viewedWeek <= 0) BRIAN_NAME else "Week $viewedWeek", ::back) {
        if (viewedWeek < 0) {
            BrianProgress(store, refreshKey)
        } else if (viewedWeek == 0) {
            if (state == null) {
                Text("24 weeks of daily rowing", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                Text("Build Saturday from 5,000 to 7,000 m, alternate faster sessions with easy rows, and check your 2K every other week.", color = PlanMuted)
                Text("The opening week is about ${store.catalog[1].sumOf { it.estimate() }} minutes. Start when that is a comfortable weekly workload.", color = PlanMuted)
                val nextStart = today.with(java.time.temporal.TemporalAdjusters.nextOrSame(java.time.DayOfWeek.SUNDAY))
                Text("Week 1 begins ${nextStart.planDay()}", color = PlanBlue, fontWeight = FontWeight.Bold)
                PlanCard {
                    Text("Week 1 preview", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(8.dp))
                    store.catalog[1].forEach { session ->
                        PlanWorkoutRow(session.slot + 1, session.title, session.day.dayLabel, session.description(), session.estimate(), false, null)
                    }
                }
                PlanPrimaryButton("Start week 1") { onEnroll(false) }
            } else {
                val completed = records.filter { it.status.get() == WorkoutStatus.COMPLETED }
                val completedWeeks = (1..24).count { week ->
                    val allSlots = (0..6).toList()
                    completed.filter { it.planWeek.get() == week }.groupBy { it.planAttempt.get() }.values.any { attempt ->
                        attempt.map { it.planSession.get() }.containsAll(allSlots)
                    }
                }
                val longest = remember(completed) { completed.filter { it.planSession.get() == 5 }.mapNotNull { workout ->
                    svenmeier.coxswain.gym.WorkoutDefinition.thaw(workout.programDefinition.get())?.getSegments()
                        ?.firstOrNull { it.distance.get() > 0 }?.distance?.get()
                }.maxOrNull() }
                Text("$completedWeeks of 24 weeks complete", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                Text("Complete all seven rows to advance automatically on Sunday. Otherwise, choose to repeat or move on.", color = PlanMuted)
                if (!state.finished) Text("Week ${state.week} · ${state.start.planDay()}–${state.end.planDay()}",
                    color = PlanBlue, fontWeight = FontWeight.Bold)
                OutlinedButton(onClick = { viewedWeek = -1 }, modifier = Modifier.fillMaxWidth()) { Text("Heart rate & progress") }
                if (!active || state.finished) {
                    PlanCard { Text(if (state.finished) "24-week plan finished" else "Saved progress", fontWeight = FontWeight.Bold) }
                    if (!state.finished) PlanPrimaryButton("Resume Brian’s Plan") { onEnroll(false) }
                    OutlinedButton(onClick = { onEnroll(true) }) { Text("Start over") }
                } else {
                    PlanPrimaryButton(if (state.pending) "Review current week" else "View current week") {
                        viewedWeek = state.week
                    }
                }
                val totals = remember(records) {
                    val byWeek = records.groupBy { it.planWeek.get() }
                    (1..24).map { week ->
                        val workouts = byWeek[week].orEmpty()
                        workouts.sumOf { it.distance.get() ?: 0 } to workouts.sumOf { it.duration.get() ?: 0 }
                    }
                }
                val selected = chartWeek.takeIf { it > 0 } ?: state.week
                val count = store.rowsFor(state, selected, records).values.count { it.status.get() == WorkoutStatus.COMPLETED }
                PlanProgressChart(totals, "$count/7 rows", chartMetric, selected,
                    onMetric = { chartMetric = it }, onWeek = { chartWeek = it })
                if (longest != null) Text("Longest completed Saturday · ${"%,d".format(longest)} m")
                if (state.finished) {
                    val intervals = completed.filter { it.planSession.get() in listOf(0, 3) }.mapNotNull { workout ->
                        val week = workout.planWeek.get() ?: 0
                        val slot = workout.planSession.get() ?: -1
                        if (week !in 1..24 || slot !in 0..6) return@mapNotNull null
                        val session = store.catalog[week][slot]
                        val reps = store.pieces(workout).size
                        if (reps == 0) null else if (session.kind == BrianWorkout.SPEED) "$reps × 500 m" else "$reps × 4 min"
                    }.distinct()
                    if (intervals.isNotEmpty()) Text("Completed intervals · ${intervals.joinToString()}")
                }
                val evaluation = remember(records) { store.evalComparison(records, state.enrollment) }
                if (evaluation.latest != null) EvaluationSummary(evaluation)
            }
            PlanWeeksGrid(state?.week, 7, onWeek = { viewedWeek = it }) { week ->
                val count = state?.let { store.rowsFor(it, week, records).values.count { row -> row.status.get() == WorkoutStatus.COMPLETED } } ?: 0
                PlanWeekDisplay(count, "Sat · ${store.catalog[week][5].title}")
            }
        } else {
            val weekRows = store.catalog[displayWeek]
            val current = active && state != null && state.week == displayWeek && !state.finished
            Text(if (displayWeek % 4 == 0) "Lighter week" else "Seven days of rowing",
                style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
            if (current) {
                Text("${state.start.planDay()}–${state.end.planDay()}", color = PlanBlue, fontWeight = FontWeight.Bold)
                if (state.pending) PlanCard {
                    WeekDecision(state, rows) { repeat ->
                        viewedWeek = store.decide(repeat)?.week ?: viewedWeek
                        revision++
                    }
                }
            }
            Text("${rows.values.count { it.status.get() == WorkoutStatus.COMPLETED }} of 7 rows complete",
                color = PlanBlue, fontWeight = FontWeight.Bold)
            if (rows.isNotEmpty()) {
                val recorded = records.filter { it.planWeek.get() == displayWeek }
                val meters = recorded.sumOf { it.distance.get() ?: 0 }
                val seconds = recorded.sumOf { it.duration.get() ?: 0 }
                Text("${"%,d".format(meters)} m · ${seconds / 60} min recorded across attempts", color = PlanMuted)
            }
            PlanCard {
                Text("SCHEDULED ROWS", color = PlanMuted, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
                weekRows.sortedBy { session -> state?.takeIf { current }?.date(session.slot)?.dayOfWeek?.value?.rem(7) ?: (session.day.value % 7) }
                    .forEachIndexed { index, session ->
                        val date = state?.takeIf { current }?.date(session.slot)
                        val outcome = rows[session.slot]?.status?.get()
                        val skipped = current && state?.skipped?.contains(session.slot) == true
                        val effective = if (current) remember(session, records) { store.effective(session, records) } else session
                        val day = date?.planDay() ?: session.day.dayLabel
                        val status = when {
                            outcome == WorkoutStatus.COMPLETED -> "Completed"
                            skipped -> "Skipped"
                            outcome == WorkoutStatus.ENDED_EARLY -> "Shortened"
                            else -> null
                        }
                        PlanWorkoutRow(index + 1, effective.title, if (status == null) day else "$day · $status",
                            effective.description(), effective.estimate(), outcome == WorkoutStatus.COMPLETED) { picked = session.slot }
                    }
            }
        }
    }

    if (picked in 0..6) {
        val scheduled = store.catalog[displayWeek][picked]
        val current = state != null && active && !state.finished && !state.pending && state.week == displayWeek
        val session = remember(scheduled, records, current) { if (current) store.effective(scheduled, records) else scheduled }
        val completed = rows[picked]?.status?.get() == WorkoutStatus.COMPLETED
        val canStart = current && store.canChoose(state, picked, rows, today)
        val evaluation = remember(session, records, state) {
            if (session.kind == BrianWorkout.EVALUATION && state != null) store.evalComparison(records, state.enrollment) else null
        }
        val reference = remember(session, records) { store.intervalReference(session, records) }
        val faster = remember(session, records) { store.speedSuggestion(session, records) }
        fun dismiss() {
            picked = -1
            moving = false
            problem = ""
            if (fromHome) onReturnHome()
        }
        fun start(accept: Boolean) {
            if (canStart) {
                if (accept && evaluation?.suggestion != null) store.acceptEval(state.enrollment, evaluation.suggestion)
                val pace = when {
                    session.easier -> 0
                    accept -> evaluation?.suggestion ?: faster ?: evaluation?.target ?: reference ?: 0
                    else -> evaluation?.target ?: reference ?: 0
                }
                dismiss()
                onStart(session, state, pace)
            }
        }
        androidx.compose.ui.window.Dialog(onDismissRequest = ::dismiss,
            properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                Column(Modifier.safeDrawingPadding().padding(20.dp)) {
                    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        Text("Brian’s Plan · Week $displayWeek", Modifier.weight(1f), color = PlanBlue, fontWeight = FontWeight.Bold)
                        TextButton(onClick = ::dismiss) { Text("Close") }
                    }
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(session.title, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                        val target = evaluation?.target ?: reference.takeUnless { session.easier }
                        Text("About ${session.estimate(target ?: 150)} min total · " + when {
                            completed -> "Completed"
                            !canStart -> "Preview"
                            rows[picked] != null -> "Retry shortened row"
                            else -> "Suggested ${state.date(picked).planDay()}"
                        }, color = PlanMuted)
                        PlanCard {
                            Text("How to row", fontWeight = FontWeight.Bold)
                            Text(session.advice)
                            if (target != null) Text("Hold ${splitLabel(target)} during work only", color = PlanBlue, fontWeight = FontWeight.Bold)
                            else if (session.kind == BrianWorkout.EVALUATION) Text("Choose a comfortable pace. This 2K sets your baseline.")
                            else if (session.reps > 0 && !session.easier) Text("Choose a repeatable pace. Your completed reps set a reference.")
                        }
                        PlanCard {
                            Text("Workout steps", fontWeight = FontWeight.Bold)
                            session.steps().forEach { (name, value) ->
                                HorizontalDivider()
                                Row(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                                    Text(name, Modifier.weight(1f))
                                    Text(value, fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                        if (canStart) PreviousHeart(store, session)
                        if (scheduled.reps > session.reps) Text("Repeat this rep count until you have an even session that feels repeatable.")
                        if (scheduled.meters > session.meters) Text("Build from your last completed long row before taking the full scheduled increase.")
                        if (reference != null && session.easier) Text("Previous regular split for context only · ${splitLabel(reference)}")
                        if (evaluation?.latest != null) EvaluationSummary(evaluation)
                        if ((faster != null || evaluation?.suggestion != null) && canStart) {
                            TextButton(onClick = { start(true) }) { Text("Start with a 1 sec faster split") }
                        }
                        if (current && !completed && picked !in state.skipped) {
                            TextButton(onClick = { moving = !moving; problem = "" }) { Text("Move row") }
                            if (moving) {
                                Text("Swap with a scheduled day this week.")
                                state.days.indices.filter { it != picked && rows[it] == null && !state.date(it).isBefore(today) }
                                    .sortedBy { state.date(it) }.forEach { other ->
                                        TextButton(onClick = {
                                            if (store.move(state, picked, other, rows, today)) { revision++; dismiss() }
                                            else problem = "Keep at least one day between intervals and the long row."
                                        }) { Text(state.date(other).planDay()) }
                                    }
                                if (problem.isNotEmpty()) Text(problem, color = MaterialTheme.colorScheme.error)
                            }
                            TextButton(onClick = { store.skip(state, picked); revision++; dismiss() }) { Text("Skip row") }
                        }
                        if (current && today.isBefore(state.start)) Text("Week begins ${state.start.planDay()}.")
                    }
                    if (canStart) Button(onClick = { start(false) }, modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp)) {
                        Text(if (picked in state.skipped) "Start skipped row" else "Start row")
                    }
                }
            }
        }
    }
}

@Composable
private fun EvaluationSummary(comparison: BrianEvaluation) {
    if (comparison.baseline != null) Text("Baseline · ${splitLabel(comparison.baseline.split)}" +
        if (comparison.baselineEffort != 0) " · Effort ${comparison.baselineEffort}/5" else "")
    if (comparison.latest != null) Text("Latest 2K · ${splitLabel(comparison.latest.split)}" +
        (comparison.latest.pulse?.let { " · $it bpm" } ?: "") +
        if (comparison.latestEffort != 0) " · Effort ${comparison.latestEffort}/5" else "")
}

@Composable
internal fun BrianWorkoutProgress(workout: Workout) {
    val context = LocalContext.current
    val store = remember(context) { BrianPlanStore(context, Gym.instance(context)) }
    val pieces = remember(workout) { store.pieces(workout) }
    var effort by remember(workout) { mutableIntStateOf(store.effort(workout)) }
    val enrollment = workout.planEnrollment.get()
    val week = workout.planWeek.get() ?: return
    val slot = workout.planSession.get() ?: return
    if (week !in 1..24 || slot !in 0..6) return
    val session = store.catalog[week][slot]
    val isInterval = session.kind in listOf(BrianWorkout.SPEED, BrianWorkout.AEROBIC)
    PlanCard {
        Text("$BRIAN_NAME · Week $week", fontWeight = FontWeight.Bold)
        Text(if (workout.status.get() == WorkoutStatus.COMPLETED) "Plan row complete" else "Shortened · Saved in History")
        if (pieces.isNotEmpty() && session.kind == BrianWorkout.EVALUATION) {
            val piece = pieces.single()
            Text("2,000 m · ${splitLabel(piece.split)} · ${piece.rate} spm" + (piece.pulse?.let { " · $it bpm" } ?: ""))
        }
        if (pieces.isNotEmpty() && isInterval) {
            Text("Work average · ${splitLabel(average(pieces))}")
            pieces.forEachIndexed { index, piece -> Text("Rep ${index + 1} · ${splitLabel(piece.split)}") }
        }
        HeartResult(store, workout.start.get(), session.kind)
        HorizontalDivider(Modifier.padding(vertical = 10.dp))
        Text("How did it feel?", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        Text(when {
            session.kind == BrianWorkout.EVALUATION && pieces.size == 1 ->
                "Rate the 2K only. Two easier checks at your baseline pace can unlock a faster target."
            isInterval && !session.easier && workout.status.get() == WorkoutStatus.COMPLETED ->
                "Rate the work reps. Even splits and an effort of 1–3 can unlock another rep when scheduled."
            else -> "For your history. This rating won’t change your next workout."
        }, color = PlanMuted)
        val labels = listOf("Very easy", "Easy", "Moderate", "Hard", "Too hard")
        var editing by rememberSaveable(workout.start.get()) { mutableStateOf(false) }
        if (editing) {
            labels.forEachIndexed { index, label ->
                val rating = index + 1
                Surface(onClick = {
                    store.recordEffort(workout, rating)
                    effort = rating
                    editing = false
                }, modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium,
                    color = if (rating == effort) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainer) {
                    Row(Modifier.padding(14.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        Text("$rating", color = PlanBlue, fontWeight = FontWeight.Bold)
                        Text(label + if (rating == 3) " · Could do another" else "")
                    }
                }
            }
            TextButton(onClick = { editing = false }) { Text(if (effort == 0) "Skip rating" else "Cancel") }
        } else TextButton(onClick = { editing = true }) {
            Text(if (effort in 1..5) "Saved · $effort/5 ${labels[effort-1]} · Edit" else "Rate this row · Optional")
        }
    }
}

private fun LocalDate.planDay(): String = format(DateTimeFormatter.ofPattern("EEE, MMM d"))


private fun BrianSession.description(): String = when (kind) {
    BrianWorkout.EASY -> "Easy row"
    BrianWorkout.STEADY -> "Steady row"
    BrianWorkout.EVALUATION -> "Warm-up · 2,000 m evaluation · cooldown"
    BrianWorkout.SPEED -> if (easier) "Controlled reps · 90 sec easy between reps" else "90 sec easy between reps"
    BrianWorkout.AEROBIC -> "3 min easy between reps"
    BrianWorkout.ENDURANCE -> "Saturday distance"
}

@Composable
private fun WeekDecision(state: BrianState, rows: Map<Int, Workout>, decide: (Boolean) -> Unit) {
    val count = rows.values.count { it.status.get() == WorkoutStatus.COMPLETED }
    Text("Week ended with $count of 7 rows complete. Your history is saved either way.")
    Button(onClick = { decide(false) }, modifier = Modifier.fillMaxWidth()) {
        Text(if (state.week == 24) "Finish plan" else "Continue to week ${state.week + 1}")
    }
    OutlinedButton(onClick = { decide(true) }, modifier = Modifier.fillMaxWidth()) {
        Text("Repeat week ${state.week}")
    }
}

@Composable
internal fun BrianHomeCard(store: BrianPlanStore, state: BrianState, refresh: Int,
                           onOpen: () -> Unit, onSession: (Int) -> Unit, onReview: (Boolean) -> Unit) {
    val records = remember(state,refresh) { store.workouts(state.enrollment) }
    val rows = remember(state,records) { store.rowsFor(state,state.week,records) }
    val count = rows.values.count { it.status.get() == WorkoutStatus.COMPLETED }
    PlanCard {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Brian’s Plan · Week ${state.week}", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Text("$count/7 rows", color = PlanBlue, fontWeight = FontWeight.Bold)
        }
        Text("${state.start.planDay()} – ${state.end.planDay()}", color = PlanMuted)
        when {
            state.pending -> WeekDecision(state,rows,onReview)
            LocalDate.now().isBefore(state.start) -> Text("Preview your rows. Start on ${state.start.planDay()}.")
            count == 7 -> Text(if (state.week == 24) "Plan finishes Sunday." else "Next week starts Sunday.")
            else -> Text("Choose any remaining row. Days are suggestions.", color = PlanMuted)
        }
        store.catalog[state.week].sortedBy { state.date(it.slot) }.forEachIndexed { i, scheduled ->
            val slot = scheduled.slot
            val done = rows[slot]?.status?.get() == WorkoutStatus.COMPLETED
            val actual = remember(scheduled,records) { store.effective(scheduled,records) }
            val status = when {
                done -> " · Completed"
                rows[slot] != null -> " · Shortened"
                slot in state.skipped -> " · Skipped"
                else -> ""
            }
            PlanWorkoutRow(i+1,actual.title,state.date(slot).planDay()+status,actual.description(),
                actual.estimate(),done,if (done || state.pending) null else ({ onSession(slot) }))
        }
        TextButton(onClick = onOpen, modifier = Modifier.fillMaxWidth()) { Text("View all 24 weeks") }
    }
}
