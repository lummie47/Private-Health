package local.health.analytics

import java.time.*
import java.time.temporal.ChronoUnit
import local.health.model.*

data class ChartWindow(val first: LocalDate, val last: LocalDate, val zone: ZoneId) {
    override fun toString() = "ChartWindow(redacted)"
    val days = ChronoUnit.DAYS.between(first,last).toInt()+1
    val from = first.atStartOfDay(zone).toInstant().toEpochMilli()
    val until = last.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
    init { require(days in 1..366 && from < until) }

    fun edges(hourly: Boolean): List<Long> = if (hourly) {
        require(days == 1)
        (from until until step 3_600_000L).toList() + until
    } else (0..days).map { first.plusDays(it.toLong()).atStartOfDay(zone).toInstant().toEpochMilli() }
}

data class Bucket(val start: Long, val end: Long, val count: Long,
                  val low: Double?, val high: Double?, val value: Double?, val measured: Long?) {
    override fun toString() = "Bucket(redacted)"
}
data class Trend(val buckets: List<Bucket>, val count: Long, val min: Double?, val max: Double?, val mean: Double?) {
    override fun toString() = "Trend(redacted)"
}

/** Memory is proportional to the displayed calendar range, independent of sample count. */
class TrendBuilder(private val kind: Series, window: ChartWindow) {
    private val heart = kind == Series.PULSE || kind == Series.SPOT
    private val edges = window.edges(window.days == 1 && kind != Series.SLEEP)
    private class Bin {
        var count = 0L
        var last: Long? = null
        var current = 0.0
        var min = Double.POSITIVE_INFINITY
        var max = Double.NEGATIVE_INFINITY
        var mean = 0.0
        fun add(time: Long, value: Double) {
            count++
            min = minOf(min,value)
            max = maxOf(max,value)
            mean += (value - mean) / count
            if (time >= (last ?: Long.MIN_VALUE)) { last = time; current = value }
        }
    }
    private val bins = Array(edges.size-1) { Bin() }
    private val totals = Bin()

    fun observe(s: Sample) {
        val n = s.value ?: return
        if (heart) {
            if (s.metric != Metric.HR || s.quality != Quality.VALID ||
                (kind == Series.SPOT) != (s.acquisition == Acquisition.SPOT)) return
        } else if (kind.total != s.metric || n < 0 || s.quality==Quality.INVALID) return
        if (s.endMs < edges.first() || s.endMs >= edges.last()) return
        val found = edges.binarySearch(s.endMs)
        val index = if (found >= 0) found else -found-2
        bins[index].add(s.endMs,n)
        if (heart) totals.add(s.endMs,n)
    }

    fun sleep(dayIndex: Int, asleep: Duration?) {
        require(kind == Series.SLEEP && dayIndex in bins.indices)
        if (asleep == null) return
        require(!asleep.isNegative && bins[dayIndex].count == 0L)
        bins[dayIndex].add(edges[dayIndex],asleep.toMinutes().toDouble())
    }

    fun finish(): Trend {
        val stats = if (heart) totals else Bin()
        val buckets = bins.mapIndexed { i,b ->
            if (b.count == 0L) Bucket(edges[i],edges[i+1],0,null,null,null,null)
            else {
                if (!heart) stats.add(edges[i],b.current)
                Bucket(edges[i],edges[i+1],b.count,if (heart) b.min else b.current,
                    if (heart) b.max else b.current,if (heart) b.mean else b.current,
                    if (kind == Series.SLEEP) null else b.last)
            }
        }
        return if (stats.count == 0L) Trend(buckets,0,null,null,null)
        else Trend(buckets,stats.count,stats.min,stats.max,stats.mean)
    }
}
