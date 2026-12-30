package local.health.analytics

import java.time.*

/** Night belongs to its morning date. Do not silently normalize a DST gap or fold. */
fun nightWindow(morning: LocalDate, zone: ZoneId, cutoff: LocalTime = LocalTime.NOON) = Span(
    morning.minusDays(1).atTime(cutoff).atZone(zone).toInstant(),
    morning.atTime(cutoff).atZone(zone).toInstant())

fun manualSpan(morning: LocalDate, zone: ZoneId, from: String, to: String, now: Instant,
               cutoff: LocalTime = LocalTime.NOON): Span {
    fun resolve(text: String, end: Boolean): Instant {
        require(text.matches(Regex("[0-9]{2}:[0-9]{2}")))
        val time = LocalTime.parse(text)
        val day = if (time > cutoff || (!end && time == cutoff)) morning.minusDays(1) else morning
        val local = day.atTime(time)
        val offset = requireNotNull(zone.rules.getValidOffsets(local).singleOrNull())
        return local.toInstant(offset)
    }
    val span = Span(resolve(from, false), resolve(to, true))
    require(span.end <= now)
    return span
}
