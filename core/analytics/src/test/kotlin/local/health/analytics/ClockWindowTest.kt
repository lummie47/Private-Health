package local.health.analytics

import java.time.*
import org.junit.Test
import org.junit.Assert.*

class ClockWindowTest {
    private val zone = ZoneId.of("Europe/Berlin")
    private val now = Instant.parse("2025-01-01T12:00:00Z")

    @Test fun ambiguousAndSkippedTimesAreRejected() {
        for (day in listOf("2024-03-31","2024-10-27")) {
            assertThrows(IllegalArgumentException::class.java) {
                manualSpan(LocalDate.parse(day), zone,"02:00","03:15",now)
            }
        }
    }

    @Test fun exactMiddayAndPastOnly() {
        val day = LocalDate.parse("2024-03-31")
        assertEquals(nightWindow(day, zone), manualSpan(day,zone,"12:00","12:00",now))
        assertEquals(Duration.ofHours(7), manualSpan(day,zone,"23:00","07:00",now).duration)
        assertThrows(IllegalArgumentException::class.java) {
            manualSpan(day,zone,"23:00","07:00",Instant.EPOCH)
        }
    }
}
