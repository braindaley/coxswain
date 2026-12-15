package svenmeier.coxswain.compose

import android.content.Intent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import svenmeier.coxswain.HeartRateZonesActivity
import svenmeier.coxswain.plans.*
import java.time.LocalDate
import java.time.DayOfWeek
import java.time.temporal.TemporalAdjusters
import kotlin.math.abs
import kotlin.math.roundToInt

private fun Double.pace() = splitLabel(roundToInt())
private fun Double.one() = "%.1f".format(this)
private fun Int.signed() = if (this > 0) "+$this" else toString()

@Composable
private fun choices(labels: List<String>, selected: Int, select: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        labels.forEachIndexed { i, label ->
            FilterChip(selected == i, { select(i) }, { Text(label) })
        }
    }
}

@Composable
internal fun BrianProgress(store: BrianPlanStore, refresh: Int) {
    var range by rememberSaveable { mutableIntStateOf(1) }
    var metric by rememberSaveable { mutableIntStateOf(0) }
    val today = LocalDate.now()
    val since = listOf(4,12,24,0)[range].let { if (it == 0) LocalDate.MIN else today.minusWeeks(it.toLong()).plusDays(1) }
    val history by produceState<List<HeartRow>?>(null, since, refresh, store) {
        value = null
        value = withContext(Dispatchers.IO) { store.heartHistory(since) }
    }
    val context = LocalContext.current
    Text("Heart rate & progress", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
    Text("Brian’s Plan across all starts · Work portions only for pace and heart rate.")
    choices(listOf("4 weeks","12 weeks","24 weeks","All time"),range) { range = it }
    TextButton(onClick = { context.startActivity(Intent(context, HeartRateZonesActivity::class.java)) }) {
        Text("Configure heart rate zones")
    }
    val rows = history
    if (rows == null) { LinearProgressIndicator(); return }
    if (rows.isEmpty()) { Text("No recorded plan rows in this range."); return }
    val weekly = rows.groupBy { it.date.with(TemporalAdjusters.previousOrSame(DayOfWeek.SUNDAY)) }.toSortedMap()
    val complete = rows.filter { it.complete }
    val longest = complete.filter { it.kind == BrianWorkout.ENDURANCE }.maxByOrNull { it.format.substringBefore(" ").toIntOrNull() ?: 0 }
    PlanCard {
        Text("${rows.map { it.date }.distinct().size} days rowed · ${rows.sumOf { it.seconds } / 60} min",fontWeight = FontWeight.Bold)
        longest?.let { Text("Longest Saturday · ${it.format}") }
        Text("Volume includes shortened rows and repeats.")
    }
    choices(listOf("5K efficiency","2K checks","Drift","Recovery","Zones","Volume","Consistency"),metric) { metric = it }
    if (metric >= 4) {
        val title = listOf("Recorded zone minutes","Meters rowed","Days rowed")[metric-4]
        val points = weekly.map { (day, group) ->
            day.toString() to when (metric) {
                4 -> group.sumOf { it.zones.sum() } / 60.0
                5 -> group.sumOf { it.meters }.toDouble()
                else -> group.map { it.date }.distinct().size.toDouble()
            }
        }
        PlanCard {
            Text("$title · weeks beginning Sunday", fontWeight = FontWeight.Bold)
            Text("Weeks with rows only. Boundary weeks may be partial.")
            if (metric == 4) Text("Uses each row’s saved five zones, including recovery. Missing and below-zone readings are excluded.")
            trend(points)
            weekly.entries.reversed().forEach { (day, group) ->
                if (metric == 4) {
                    val totals = (0..4).map { i -> group.sumOf { it.zones[i] } }
                    Text(day.toString(), fontWeight = FontWeight.Bold)
                    if (totals.sum() == 0) Text("No recorded zone time") else {
                        Row(Modifier.fillMaxWidth().height(12.dp)) {
                            totals.forEachIndexed { i, seconds -> if (seconds > 0)
                                LinearProgressIndicator(progress = { 1f }, modifier = Modifier.weight(seconds.toFloat()).fillMaxHeight(),
                                    color = androidx.compose.ui.graphics.Color(listOf(0xff679ab4,0xff33926b,0xffd9a338,0xffdd7635,0xffb33c54)[i])) }
                        }
                        Text(totals.mapIndexed { i, seconds -> "Zone ${i+1} ${(seconds/60.0).one()}m (${100*seconds/totals.sum()}%)" }.joinToString(" · "))
                    }
                }
            }
            if (metric != 4) points.reversed().forEach { Text("${it.first} · ${it.second.toInt()}") }
        }
        return
    }
    val eligible = complete.filter { when (metric) {
        0 -> it.kind == BrianWorkout.STEADY && it.format == "5000 m"
        1 -> it.kind == BrianWorkout.EVALUATION
        2 -> it.kind in listOf(BrianWorkout.ENDURANCE,BrianWorkout.STEADY)
        else -> it.kind in listOf(BrianWorkout.SPEED,BrianWorkout.AEROBIC)
    } }
    if (eligible.isEmpty()) { Text("Complete a matching workout to begin this trend."); return }
    if (metric == 2) Text("Change in speed per heartbeat between halves after 5 minutes. Positive means less distance per beat later. Requires steady speed and reliable readings.")
    if (metric == 3) Text("Average drop in beats per minute after 60 seconds of active recovery. Compare similar efforts and recovery speeds.")
    if (metric <= 1) Text("Compare similar effort. Pace matches allow ±2 seconds per 500 m. A single change can reflect conditions on the day.")
    eligible.groupBy { if (metric == 1) "2K target · ${splitLabel(it.target)}" else it.format }.entries.reversed().forEach { (label, group) ->
        PlanCard {
            Text(label, fontWeight = FontWeight.Bold)
            val ref = group.lastOrNull { it.pulse != null }
            val matched = if (ref == null) emptyList() else group.filter { it === ref || it.samePace(ref) }
            val points = (if (metric <= 1) matched else group).mapNotNull { row ->
                val number = when(metric) { 2 -> row.drift; 3 -> row.drop; else -> row.pulse?.toDouble() }
                number?.let { row.date.toString() to it }
            }
            if (metric <= 1 && ref != null) {
                Text("Heart rate near ${ref.split!!.pace()} · ${matched.size} rows")
                if (matched.size >= 6) {
                    val first = matched.take(3).map { it.pulse!! }.average()
                    val last = matched.takeLast(3).map { it.pulse!! }.average()
                    Text("First 3 vs latest 3 · ${first.one()} → ${last.one()} beats per minute")
                }
                val similar = group.filter { it.pulse != null && abs(it.pulse-ref.pulse!!) <= 2 }
                if (similar.size >= 2) Text("Near ${ref.pulse} beats per minute · ${similar.first().split!!.pace()} → ${ref.split.pace()}")
            }
            trend(points)
            group.asReversed().forEach { row ->
                Text("${row.date} · ${row.split?.pace()} · " + when (metric) {
                    2 -> row.drift?.let { "${it.one()}%" } ?: "No stable comparison"
                    3 -> row.drop?.let { "${it.one()} beats per minute drop" } ?: "No 60 s reading"
                    else -> row.pulse?.let { "$it beats per minute" } ?: "Insufficient heart rate data"
                })
                if (metric <= 1) Text(listOfNotNull(row.rate?.let { "$it strokes per minute" },row.effort.takeIf { it > 0 }?.let { "Effort $it/5" },
                    if (metric == 1) "${(row.split!! * 4).roundToInt()} seconds" else null).joinToString(" · "),color = PlanMuted)
            }
        }
    }
}

@Composable
private fun trend(points: List<Pair<String,Double>>) {
    if (points.size < 2) { Text("Two comparable results needed for a chart."); return }
    val low = points.minOf { it.second }
    val high = points.maxOf { it.second }
    val ink = MaterialTheme.colorScheme.primary
    Text("${points.first().first} → ${points.last().first} · ${points.first().second.one()} → ${points.last().second.one()}")
    Canvas(Modifier.fillMaxWidth().height(80.dp).padding(6.dp)) {
        val coords = points.mapIndexed { i,p -> Offset(size.width*i/points.lastIndex,
            if (low == high) size.height/2 else size.height*((high-p.second)/(high-low)).toFloat()) }
        coords.zipWithNext().forEach { (a,b) -> drawLine(ink,a,b,2.dp.toPx()) }
        coords.forEach { drawCircle(ink,3.dp.toPx(),it) }
    }
    Text("Range ${low.one()} to ${high.one()} · ${points.size} observations",color = PlanMuted)
}

@Composable
internal fun HeartResult(store: BrianPlanStore, start: Long, kind: BrianWorkout) {
    val history by produceState<List<HeartRow>?>(null, start) {
        value = withContext(Dispatchers.IO) { store.heartHistory(until = start, only = kind) }
    }
    val rows = history ?: return
    val current = rows.lastOrNull { it.start == start } ?: return
    Text("Work heart rate",fontWeight = FontWeight.Bold)
    Text(current.pulse?.let { "$it beats per minute · ${current.coverage}% coverage" } ?: "No reliable work average · requires 80% coverage and complete work")
    rows.lastOrNull { current.samePace(it) }?.let {
        Text("${(current.pulse!!-it.pulse!!).signed()} beats per minute vs ${it.date} at similar pace · ${it.split!!.pace()}")
    }
    current.drift?.let { Text("Aerobic drift · ${it.one()}%") }
    current.recovery.forEachIndexed { index,r ->
        Text("Recovery ${index+1} · ${r.end} beats per minute at finish" +
            (r.one?.let { " · ${r.end-it} at 60 s" } ?: "") + (r.two?.let { " · ${r.end-it} at 120 s" } ?: ""))
    }
}

@Composable
internal fun PreviousHeart(store: BrianPlanStore, session: BrianSession) {
    val format = when (session.kind) {
        BrianWorkout.EVALUATION -> "2000 m"
        BrianWorkout.STEADY, BrianWorkout.ENDURANCE -> if (session.meters > 0) "${session.meters} m" else "${session.minutes} min"
        else -> return
    }
    val prior by produceState<HeartRow?>(null, session) {
        value = withContext(Dispatchers.IO) {
            store.heartHistory(only = session.kind, latestFormat = format).firstOrNull()
        }
    }
    prior?.let {
        Text("Previous work · ${it.date} · ${it.split!!.pace()} · ${it.pulse} beats per minute")
        Text("Heart rate is for comparison. Keep the prescribed effort.")
    }
}
