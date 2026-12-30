package local.health.analytics

import java.time.*
import org.junit.Assert.*
import org.junit.Test

class NightTest {
    @Test fun implicitStringsHideSleepIntervalsAndCorrectionText() {
        val interval = span(0,20)
        val segment = Segment(interval, State.ASLEEP)
        val edit = Correction("id", start, segment, "private")
        val night = summarize(span(0,120), emptyList(), listOf(edit))
        assertEquals(Duration.ofMinutes(20), night.asleep)
        assertEquals("[Span(redacted), Segment(redacted), Correction(redacted), Night(redacted)]",
            listOf(interval, segment, edit, night).toString())
    }

    @Test fun nonSleepEntriesCannotTurnAnIncompleteNightIntoZeroSleep() {
        val window=span(0,120)
        for (state in listOf(State.AWAKE,State.READING,State.CARE)) {
            val n=summarize(window,listOf(Segment(span(30,60),state)))
            assertNull(n.asleep)
            assertNull(n.longest)
            assertNull(n.observedAwakenings)
            assertEquals(Duration.ofMinutes(90),n.missing)
            assertEquals(Duration.ZERO,summarize(window,listOf(Segment(window,state))).asleep)
        }
        val initial=summarize(window,listOf(Segment(span(30,60),State.ASLEEP)))
        assertNull(initial.preview(window,listOf(Segment(span(30,60),State.READING))).asleep)
        assertEquals(Duration.ofMinutes(30),initial.asleep)
    }

    private val start = Instant.parse("2024-01-10T21:00:00Z")
    private fun span(a: Long, b: Long) = Span(start.plusSeconds(a*60), start.plusSeconds(b*60))

    @Test fun readingAcrossMidnightAndUndo() {
        val data = checkNotNull(javaClass.getResourceAsStream("/sleep.csv")).bufferedReader().use { it.readLines() }
            .drop(1).map { it.split(',') }
        fun segment(row: List<String>) = Segment(Span(Instant.parse(row[2]), Instant.parse(row[3])), State.valueOf(row[4]))
        val source = listOf(segment(data.first()))
        val edits = data.drop(1).map { Correction(it[1], start, segment(it)) }
        val window = source.single().span
        val night = summarize(window, source, edits)
        assertEquals(Duration.ofMinutes(435), night.asleep)
        assertEquals(Duration.ofMinutes(195), night.longest)
        assertEquals(2, night.observedAwakenings)
        assertEquals(Duration.ofMinutes(555), summarize(window, source, edits, setOf("reading")).asleep)
        assertEquals(Duration.ofHours(10), summarize(window, source).asleep)
        assertEquals(State.ASLEEP, source.single().state)
    }

    @Test fun missingIsNotAwakeAndNapIsNotLost() {
        assertNull(summarize(span(0,60), emptyList()).asleep)
        val nap = summarize(span(0,90), listOf(Segment(span(10,30),State.ASLEEP)))
        assertEquals(Duration.ofMinutes(70), nap.missing)
        assertEquals(Duration.ofMinutes(20), nap.asleep)
    }

    @Test fun springAndAutumnUseElapsedDuration() {
        val zone = ZoneId.of("Europe/Berlin")
        for ((date,hours) in listOf("2024-03-31" to 3L, "2024-10-27" to 5L)) {
            val day = LocalDate.parse(date)
            val window = Span(day.atStartOfDay(zone).toInstant(), day.atTime(4,0).atZone(zone).toInstant())
            assertEquals(Duration.ofHours(hours), summarize(window, listOf(Segment(window,State.ASLEEP))).asleep)
        }
    }

    @Test fun laterCorrectionWinsAndClips() {
        val edits = listOf(Correction("a",start,Segment(span(-10,30),State.ASLEEP)),
            Correction("b",start,Segment(span(20,40),State.READING)))
        val n = summarize(span(0,35), emptyList(), edits)
        assertEquals(Duration.ofMinutes(20), n.asleep)
        assertEquals(Duration.ZERO, n.missing)
        assertEquals(0, n.observedAwakenings)
    }

    @Test fun overlappingSourcesRequireReconciliation() {
        val raw = listOf(Segment(span(0,30),State.ASLEEP), Segment(span(20,40),State.AWAKE))
        assertThrows(IllegalArgumentException::class.java) { summarize(span(0,40),raw) }
    }

    private val day = LocalDate.of(2024, 1, 15)
    private fun entry(n: Long, value: Double?) = Day(day.plusDays(n), value, "synthetic", "v1", "minutes")

    @Test fun excludeEventAndMissingDays() {
        val result = compare(listOf(entry(-2,20.0),entry(-1,40.0),entry(0,999.0),
            entry(1,null),entry(2,45.0)), day, 2)
        assertEquals(30.0, result.before.median)
        assertEquals(1, result.after.valid)
        assertEquals(50.0, result.percent)
        assertNull(compare(listOf(entry(-1,0.0),entry(1,12.0)),day,7).percent)
        assertNull(compare(emptyList(),day,7).difference)
    }

    @Test fun doNotMixMethodsOrSources() {
        val first = entry(-1,10.0)
        val last = entry(1,20.0)
        for (different in listOf(last.copy(source="other"),last.copy(method="v2"),last.copy(unit="hours"),first)) {
            assertThrows(IllegalArgumentException::class.java) { compare(listOf(first,different),day,7) }
        }
    }
}
