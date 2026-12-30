package local.health.phone

import kotlinx.coroutines.*
import local.health.model.*
import local.health.analytics.*
import local.health.storage.Vault
import local.health.storage.ObservationHistory
import java.time.*

internal data class Measure(val title: Int, val unit: Int, val method: Int, val field: JournalField? = null,
                            val daily: Series? = null)
internal val measures = JournalField.editable.map {
    if (it.rating) Measure(it.title,R.string.j_points,R.string.j_score_method,it)
    else Measure(it.title,R.string.j_percent,R.string.j_flag_method,it)
} + listOf(
    Measure(R.string.j_sleep,R.string.j_minutes,R.string.j_sleep_method),
    Measure(R.string.j_longest,R.string.j_minutes,R.string.j_sleep_method),
    Measure(R.string.j_regular,R.string.j_minutes,R.string.j_regular_method),
    Measure(R.string.j_awake,R.string.j_count,R.string.j_gaps),
    Measure(R.string.j_wake_time,R.string.j_minutes,R.string.j_gaps),
    Measure(R.string.j_pulse,R.string.j_bpm,R.string.j_pulse_method),
    Measure(R.string.steps,R.string.j_step_unit,R.string.j_steps_method,daily=Series.STEPS),
    Measure(R.string.distance,R.string.metres,R.string.activity_method,daily=Series.DISTANCE),
    Measure(R.string.elevation,R.string.metres,R.string.activity_method,daily=Series.ELEVATION),
    Measure(R.string.floors,R.string.floor_unit,R.string.activity_method,daily=Series.FLOORS),
    Measure(R.string.calories,R.string.kcal,R.string.calories_method,daily=Series.CALORIES)
)

internal suspend fun Vault.comparisonDays(span: DateSpan, metric: Measure, today: LocalDate, zone: ZoneId,
                                          view: ObservationHistory?): List<Day> {
    val context = currentCoroutineContext()
    val days = span.dates().takeWhile { it < today }
    if (days.isEmpty()) return emptyList()
    val field = metric.field
    if (field != null) return notebook.journal(days.first(),days.last()).map {
        Day(it.value.date,it.value.value(field),"journal",field.name,if (field.rating) "1..5" else "%")
    }
    metric.daily?.let { series ->
        val daily=requireNotNull(series.total)
        val totals = mutableMapOf<LocalDate,Double>()
        val start = days.first().atStartOfDay(zone).toInstant().toEpochMilli()
        val end = days.last().plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        requireNotNull(view).scanTrend(series,start,end) { sample ->
            context.ensureActive()
            val n = sample.value
            if (sample.metric==daily && n!=null && n>=0 && (daily.activityTotal || n%1.0==0.0) &&
                (sample.quality==Quality.UNKNOWN || sample.quality==Quality.VALID)) {
                totals[Instant.ofEpochMilli(sample.endMs).atZone(zone).toLocalDate()] = n
            }
        }
        return totals.map { (day,n) -> Day(day,n,"WearHealthServices","last_daily",
            if (series==Series.STEPS) "steps" else daily.unit) }
    }
    val cutoff = boundary()
    val from = nightWindow(days.first(),zone,cutoff).start.toEpochMilli()
    val until = nightWindow(days.last(),zone,cutoff).end.toEpochMilli()
    val edits = sleep(from,until)
    val nights=days.map { day ->
        context.ensureActive()
        val window = nightWindow(day,zone,cutoff)
        val changes = edits.filter { it.start<window.end.toEpochMilli() && it.end>window.start.toEpochMilli() }
        summarize(window,emptyList(),changes.map { it.correction() })
    }
    val pulses=if (metric.title==R.string.j_pulse) {
        val counters=NightPulses(nights)
        if (nights.any { it.longest!=null }) requireNotNull(view).scanTrend(Series.PULSE,from,until) { sample ->
            context.ensureActive()
            val n=sample.value
            if (sample.quality==Quality.VALID && n!=null) {
                counters.observe(Instant.ofEpochMilli(sample.endMs),n)
            }
        }
        counters.results()
    } else emptyList()
    var previous: LocalTime? = null
    return days.mapIndexed { index,day ->
        val night=nights[index]
        val onset = night.segments.firstOrNull { it.state==State.ASLEEP }?.span?.start?.atZone(zone)?.toLocalTime()
        val value = if (onset==null) null else when (metric.title) {
            R.string.j_regular -> onsetShift(previous,onset)
            R.string.j_sleep -> night.asleep?.seconds?.div(60.0)
            R.string.j_longest -> night.longest?.seconds?.div(60.0)
            R.string.j_awake -> night.observedAwakenings?.toDouble()
            R.string.j_wake_time -> night.awakeBetween()?.seconds?.div(60.0)
            R.string.j_pulse -> pulses[index].mean
            else -> error("Unsupported measure")
        }
        previous=onset
        Day(day,value,if (metric.title==R.string.j_pulse) "WearHealthServices+manual" else "manual",
            metric.title.toString(),metric.unit.toString())
    }
}
