package local.health.model

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Presentation of the local commit/ACK only. Never infer it from a sample or the next slot. */
object ReceiptTime {
    private val clock=DateTimeFormatter.ofPattern("HH:mm",Locale.ROOT)
    private val date=DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm",Locale.ROOT)

    fun format(confirmed: Long?, committed: Long, now: Long, zone: ZoneId): String? {
        if (confirmed==null || committed<=0 || confirmed<=0 || confirmed>now) return null
        val at=Instant.ofEpochMilli(confirmed).atZone(zone)
        if (at.year !in 1970..9999) return null
        return if (at.toLocalDate()==Instant.ofEpochMilli(now).atZone(zone).toLocalDate()) clock.format(at)
            else date.format(at)
    }
}
