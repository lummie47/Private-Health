package local.health.model

import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class ReceiptTimeTest {
    private val zone=ZoneId.of("Europe/Berlin")
    private fun at(value:String)=Instant.parse(value).toEpochMilli()

    @Test fun noTimestampIsInferredFromAnEmptyQueueOrAnInvalidClock() {
        val now=at("2025-01-02T10:00:00Z")
        for (invalid in listOf(null,-1L,0L,now+1,Long.MAX_VALUE))
            assertNull(ReceiptTime.format(invalid,1,now,zone))
        for (count in listOf(0L,-1L))
            assertNull(ReceiptTime.format(now,count,now,zone))
        assertNull(ReceiptTime.format(Long.MAX_VALUE,1,Long.MAX_VALUE,zone))
        assertEquals("11:00",ReceiptTime.format(now,8,now,zone))
    }

    @Test fun useLocalCalendarAtMidnightAndOnShortDays() {
        val before=at("2025-03-29T22:59:00Z")
        val after=at("2025-03-29T23:00:00Z")
        assertEquals("29.03.2025 23:59",ReceiptTime.format(before,1,after,zone))
        assertEquals("22:59",ReceiptTime.format(before,1,after,ZoneId.of("UTC")))
        val late=at("2025-03-30T21:59:59Z")
        assertEquals("00:00",ReceiptTime.format(after,1,late,zone))
        assertEquals("30.03.2025 00:00",ReceiptTime.format(after,1,late+1000,zone))
    }
}
