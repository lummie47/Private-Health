package local.health.model

enum class Metric(val unit: String) {
    HR("bpm"), STEPS("count"), STEPS_DAILY("count"),
    DISTANCE_DAILY("m"), ELEVATION_GAIN_DAILY("m"), FLOORS_DAILY("floors"), CALORIES_DAILY("kcal");

    val activityTotal get() = this==DISTANCE_DAILY || this==ELEVATION_GAIN_DAILY ||
        this==FLOORS_DAILY || this==CALORIES_DAILY
}
enum class Acquisition(val code: String) { PASSIVE("passive"), SPOT("spot") }
enum class Quality { VALID, LOW, NO_CONTACT, UNRELIABLE, UNKNOWN, INVALID }

data class Sample(
    val id: String, val metric: Metric, val value: Double?, val quality: Quality,
    val startMs: Long, val endMs: Long, val receivedMs: Long,
    val boot: Int, val elapsedStart: Long, val elapsedEnd: Long,
    val accuracy: String, val acquisition: Acquisition = Acquisition.PASSIVE
) {
    override fun toString() = "Sample(redacted)"
    init {
        require(id.matches(Regex("[a-f0-9]{64}")))
        require(accuracy.matches(Regex("[A-Z_]{1,32}")))
        require(elapsedStart in 0..elapsedEnd && startMs > 0 && startMs <= endMs)
        require(endMs <= receivedMs && boot >= 0)
        require(value == null || value.isFinite())
        if (metric.activityTotal) {
            require(value!=null && value>=0 && acquisition==Acquisition.PASSIVE)
            require(quality==Quality.UNKNOWN && accuracy=="UNSPECIFIED")
        }
        if (acquisition == Acquisition.SPOT) {
            require(metric == Metric.HR && quality == Quality.VALID && startMs == endMs && elapsedStart == elapsedEnd)
            require(hrQuality(requireNotNull(value), accuracy) == Quality.VALID)
        }
        if (quality == Quality.VALID) {
            require(value != null)
            if (metric == Metric.HR) require(value > 0)
            else require(value >= 0 && value % 1.0 == 0.0)
        }
    }
}

fun hrQuality(bpm: Double, status: String): Quality = when {
    status == "NO_CONTACT" -> Quality.NO_CONTACT
    !bpm.isFinite() || bpm <= 0 -> Quality.INVALID
    status == "UNRELIABLE" -> Quality.UNRELIABLE
    status == "ACCURACY_LOW" -> Quality.LOW
    status == "ACCURACY_HIGH" || status == "ACCURACY_MEDIUM" -> Quality.VALID
    else -> Quality.UNKNOWN
}
