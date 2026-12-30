package local.health.model

/** Snapshot on demand. A saved spot measurement or an earlier boot cannot prove
 * the current background subscription produced a point. No assumed sampling rate. */
class PassiveHour(private val boot: Int, private val now: Long) {
    init { require(boot >= 0 && now >= 0) }
    private val first = (now - 3_600_000L).coerceAtLeast(0)
    private val reliable = sortedSetOf<Long>()
    var steps = false
        private set
    var contactLost = false
        private set
    var uncertain = false
        private set
    val count get() = reliable.size
    val longestIntervalMs get() = reliable.zipWithNext { a,b -> b-a }.maxOrNull()
    val sinceLastMs get() = reliable.lastOrNull()?.let { now-it }
    override fun toString() = "PassiveHour(redacted)"

    fun accept(row: Sample) {
        if (row.boot!=boot || row.acquisition!=Acquisition.PASSIVE || row.elapsedEnd !in first..now) return
        when (row.metric) {
            Metric.HR -> when {
                row.quality==Quality.VALID && row.value?.let { hrQuality(it,row.accuracy) }==Quality.VALID ->
                    reliable.add(row.elapsedEnd)
                row.quality==Quality.NO_CONTACT -> contactLost=true
                else -> uncertain=true
            }
            Metric.STEPS,Metric.STEPS_DAILY -> if (row.quality==Quality.UNKNOWN &&
                row.value?.let { it in 0.0..9007199254740991.0 && it%1.0==0.0 }==true) steps=true
            else -> Unit
        }
    }
}
