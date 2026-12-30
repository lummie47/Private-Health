package local.health.phone

import kotlinx.coroutines.*
import local.health.analytics.*
import local.health.analytics.State as Mark
import local.health.model.*
import local.health.storage.*
import java.io.Writer
import java.time.*
import java.time.format.DateTimeFormatter
import java.util.UUID

internal fun ManualInterval.correction() = Correction(id, Instant.ofEpochMilli(created), Segment(
    Span(Instant.ofEpochMilli(start), Instant.ofEpochMilli(end)), Mark.valueOf(state)))

internal fun Vault.boundary(): LocalTime = LocalTime.ofSecondOfDay(cutoffMinutes()*60L)

internal fun Vault.night(morning: LocalDate, zone: ZoneId): Night {
    val window = nightWindow(morning,zone,boundary())
    val edits = sleep(window.start.toEpochMilli(), window.end.toEpochMilli()).map { it.correction() }
    return summarize(window,emptyList(),edits)
}

internal fun Instant.clock(zone: ZoneId, date: Boolean = false): String {
    val t = atZone(zone)
    val mask = if (date) "dd.MM HH:mm" else "HH:mm"
    val suffix = if (zone.rules.getValidOffsets(t.toLocalDateTime()).size > 1) " XXX" else ""
    return t.format(DateTimeFormatter.ofPattern(mask+suffix,russian))
}

internal data class PulseRange(val time: Instant, val low: Double, val high: Double) {
    override fun toString() = "PulseRange(redacted)"
}
internal data class NightData(
    val date: LocalDate, val zone: ZoneId, val cutoff: LocalTime, val window: Span,
    val history: List<ManualInterval>, val current: Night, val before: Night?,
    val marks: List<QuickMark>, val pulses: List<PulseRange>, val rejected: Int,
    val currentPulse: SleepPulse, val beforePulse: SleepPulse?, val suggestions: List<Segment>,
    val events: List<ActivityPoint> = emptyList(),
    val eventsOverflow: Boolean = false
) {
    override fun toString() = "NightData(redacted)"
    val active = history.filter { it.undone == null }
    val from = window.start.toEpochMilli()
    val until = window.end.toEpochMilli()
    val revision = active.map { it.id }

    fun save(vault: NightBook, changes: List<Segment>) {
        val now = System.currentTimeMillis()
        val entries = changes.map { s ->
            ManualInterval(UUID.randomUUID().toString(),s.span.start.toEpochMilli(),
                s.span.end.toEpochMilli(),s.state.name,now,zone.id)
        }
        vault.applySleep(from,until,revision,entries,cutoff.toSecondOfDay()/60)
    }

    fun undo(vault: NightBook) = vault.undoSleepGroup(from,until,revision,active.last().batch,cutoff.toSecondOfDay()/60)

    fun exportComparison(out: Writer): Int {
        out.write("version,night_date,start_utc,end_utc,state,seconds,source\r\n")
        var count = 0
        for ((key,night) in listOf("before" to requireNotNull(before),"after" to current)) {
            for ((span,state) in night.segments) {
                out.write(listOf(key,date,span.start,span.end,state,span.duration.seconds,"manual")
                    .joinToString(",") + "\r\n")
                count++
            }
        }
        return count
    }
}

internal fun NightData.withWatchEvents(book: NightBook, now: Instant): NightData {
    val signals=book.activitySignals(from,until)
        ?: return copy(eventsOverflow=true,events=emptyList(),suggestions=emptyList())
    return copy(eventsOverflow=false,events=activityPoints(signals,window,now),
        suggestions=sleepSuggestions(signals,current,now))
}

internal suspend fun Vault.loadNight(date: LocalDate,zone: ZoneId): NightData {
    val cutoff = boundary()
    val window = nightWindow(date,zone,cutoff)
    val start = window.start.toEpochMilli()
    val end = window.end.toEpochMilli()
    val records = sleep(start,end,includeUndone=true)
    val active = records.filter { it.undone == null }
    val current = summarize(window,emptyList(),active.map { it.correction() })
    val previous = active.lastOrNull()?.let { last ->
        summarize(window,emptyList(),active.filterNot { it.batch == last.batch }.map { it.correction() })
    }
    val context = currentCoroutineContext()
    val bins = sortedMapOf<Long,PulseRange>()
    var rejected = 0
    val pulse=SleepPulseCounter(current)
    val priorPulse=previous?.let(::SleepPulseCounter)
    scanTrend(Series.PULSE,start,end) { s ->
        context.ensureActive()
        val n = s.value
        if (s.quality != Quality.VALID || n == null) rejected++
        else {
            val time=Instant.ofEpochMilli(s.endMs)
            pulse.observe(time,n)
            priorPulse?.observe(time,n)
            val bin = (s.endMs-start)/300_000
            val last = bins[bin]
            bins[bin] = PulseRange(time,
                minOf(n,last?.low ?: n),maxOf(n,last?.high ?: n))
        }
    }
    return NightData(date,zone,cutoff,window,records,current,previous,marks(start,end),bins.values.toList(),rejected,
        pulse.result(),priorPulse?.result(),emptyList()).withWatchEvents(nightBook,Instant.now())
}
