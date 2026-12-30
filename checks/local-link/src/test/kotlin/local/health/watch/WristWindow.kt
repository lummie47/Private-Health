package local.health.watch

import local.health.model.*
import java.time.Instant
import java.time.ZoneId

/** Monotonic time within ONE boot. Reject data batched before the start.
 * The display ranges are observed state transitions, never inferred from inactivity. */
internal class WristWindow(
    private val boot: Int, private val start: Long, private val end: Long,
    private val off: List<LongRange>, private val zone: ZoneId
) {
    init {
        require(boot >= 0 && start in 0..end)
        require(off.all { it.first >= start && !it.isEmpty() && it.last < end })
        require(off.zipWithNext().all { (a,b) -> a.last < b.first })
    }

    private val valid = sortedSetOf<Long>()
    private val snapshots = sortedMapOf<Long,Pair<Long,Long>>()
    var noContact = 0
        private set
    var uncertain = 0
        private set
    var stepConflict = false
        private set

    fun accept(s: Sample) {
        val t = s.elapsedEnd
        if (s.acquisition != Acquisition.PASSIVE || boot != s.boot || t < start || t >= end) return
        when (s.metric) {
            Metric.HR -> when (s.quality) {
                Quality.VALID -> valid.add(t)
                Quality.NO_CONTACT -> noContact++
                else -> uncertain++
            }
            Metric.STEPS_DAILY -> {
                val n = s.value ?: return
                if (n !in 0.0..9007199254740991.0 || n%1.0 != 0.0 || s.quality != Quality.UNKNOWN) return
                val day = Instant.ofEpochMilli(s.endMs).atZone(zone).toLocalDate().toEpochDay()
                val value = day to n.toLong()
                if (snapshots.put(t,value)?.let { it != value } == true) stepConflict = true
            }
            else -> Unit
        }
    }

    val count get() = valid.size
    val offCount get() = valid.count { t -> off.any { t in it } }
    val span get() = end - start
    val offDuration get() = off.sumOf { it.last - it.first + 1 }
    val maxGap: Long? get() {
        if (valid.isEmpty()) return null
        var previous = start
        var gap = 0L
        for (t in valid) {
            gap = maxOf(gap, t-previous)
            previous = t
        }
        return maxOf(gap, end-previous)
    }
    val meanInterval get() = if (count < 2) null else (valid.last()-valid.first())/(count-1)
    val steps get() = if (stepConflict) null else snapshots.values.lastOrNull()?.second
    // Two snapshots in the same OFF range are needed. Never sum cumulative daily totals.
    val offIncrease get() = if (stepConflict) null else off.mapNotNull { range ->
        val rows = snapshots.filterKeys { it in range }.values
        if (rows.size < 2 || rows.zipWithNext().any { (a,b) -> a.first != b.first || a.second > b.second })
            null else rows.last().second - rows.first().second
    }.maxOrNull()
}
