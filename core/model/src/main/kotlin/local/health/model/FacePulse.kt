package local.health.model

/** Never carry a reading through a reboot or extend its age when the wall clock changes. */
const val FACE_TTL_MS = 30 * 60_000L

fun Sample.faceExpiry(now: Long, elapsed: Long, currentBoot: Int): Long? {
    if (metric != Metric.HR || quality != Quality.VALID || value==null ||
        boot != currentBoot || receivedMs>now || elapsedEnd>elapsed) return null
    val age = elapsed-elapsedEnd
    val wallAge = now-endMs
    if (age !in 0 until FACE_TTL_MS || wallAge !in 0 until FACE_TTL_MS ||
        kotlin.math.abs(age-wallAge)>60_000L) return null
    return now + FACE_TTL_MS - maxOf(age,wallAge) - 1
}
