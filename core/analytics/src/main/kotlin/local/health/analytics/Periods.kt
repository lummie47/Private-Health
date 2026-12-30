package local.health.analytics

import java.time.LocalDate

/** One series per method, unit and source. Values outside the chosen windows are ignored. */
data class Day(val date: LocalDate, val value: Double?, val source: String, val method: String, val unit: String) {
    override fun toString() = "Day(redacted)"
}
data class DateSpan(val first: LocalDate, val last: LocalDate) {
    override fun toString() = "DateSpan(redacted)"
    val size = (last.toEpochDay() - first.toEpochDay() + 1).also { require(it in 1..3660) }.toInt()
    operator fun contains(date: LocalDate) = date in first..last
    fun dates() = List(size) { first.plusDays(it.toLong()) }
}

data class Periods(val event: LocalDate, val before: DateSpan, val after: DateSpan) {
    override fun toString() = "Periods(redacted)"
    init { require(before.last < event && after.first >= event) }
    companion object {
        fun around(event: LocalDate, width: Int, exclude: Boolean = true): Periods {
            val start = if (exclude) event.plusDays(1) else event
            return Periods(event, DateSpan(event.minusDays(width.toLong()),event.minusDays(1)),
                DateSpan(start,start.plusDays(width.toLong()-1)))
        }
    }
}

data class Summary(val valid: Int, val expected: Int, val mean: Double?, val median: Double?,
                   val low: Double?, val high: Double?, val used: Int,
                   val values: List<Double?>, val rolling: List<Double?>) {
    override fun toString() = "Summary(redacted)"
}
data class Change(val before: Summary, val after: Summary, val difference: Double?, val percent: Double?) {
    override fun toString() = "Change(redacted)"
}

fun compare(days: List<Day>, event: LocalDate, width: Int) = compare(days,Periods.around(event,width))

/** For each weekday use the same number of observations nearest the event on both sides.
 * Coverage always refers to raw valid dates. Rolling windows never bridge gaps or the event. */
fun compare(days: List<Day>, periods: Periods, matchWeekdays: Boolean = false, ratio: Boolean = true): Change {
    val relevant = days.filter { it.date in periods.before || it.date in periods.after }
    require(relevant.distinctBy { it.date }.size == relevant.size)
    require(relevant.distinctBy { Triple(it.source, it.method, it.unit) }.size <= 1)
    val raw = relevant.associate { it.date to it.value }
    require(raw.values.filterNotNull().all(Double::isFinite))
    val left = periods.before.dates().filter { raw[it] != null }.reversed()
    val right = periods.after.dates().filter { raw[it] != null }
    fun choose(dates: List<LocalDate>, others: List<LocalDate>): Set<LocalDate> {
        if (!matchWeekdays) return dates.toSet()
        val limit = others.groupingBy { it.dayOfWeek }.eachCount()
        return dates.groupBy { it.dayOfWeek }.flatMap { (day,list) -> list.take(limit[day] ?: 0) }.toSet()
    }
    fun summary(span: DateSpan, dates: List<LocalDate>, others: List<LocalDate>): Summary {
        val selected = choose(dates,others)
        val rows = span.dates().map { if (it in selected) raw[it] else null }
        val x = rows.filterNotNull().sorted()
        val rolling = rows.indices.map { i ->
            if (i<6) null else rows.subList(i-6,i+1).filterNotNull().takeIf { it.size==7 }?.average()
        }
        val median = if (x.isEmpty()) null else x[(x.size-1)/2]/2 + x[x.size/2]/2
        return Summary(dates.size,span.size,x.takeIf { it.isNotEmpty() }?.average(),median,
            x.firstOrNull(),x.lastOrNull(),x.size,rows,rolling)
    }
    val before = summary(periods.before,left,right)
    val after = summary(periods.after,right,left)
    val delta = if (before.mean != null && after.mean != null) after.mean - before.mean else null
    return Change(before, after, delta,
        if (ratio && delta != null && before.mean != null && before.mean > 0) 100 * delta / before.mean else null)
}

/** Absolute displacement on a 24-hour clock, only for adjacent nights. */
fun onsetShift(previous: java.time.LocalTime?, current: java.time.LocalTime?): Double? {
    if (previous == null || current == null) return null
    val seconds = kotlin.math.abs(previous.toSecondOfDay()-current.toSecondOfDay())
    return minOf(seconds,86400-seconds) / 60.0
}
