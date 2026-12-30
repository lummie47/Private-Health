package local.health.analytics

import java.time.Instant
import local.health.model.ActivityKind
import local.health.model.ActivitySignal
import org.junit.Assert.*
import org.junit.Test

class SleepSuggestionsTest {
    private val first=ActivitySignal("10000000-0000-4000-8000-000000000001",1,1000,2000,ActivityKind.ASLEEP)
    private val last=first.copy(changed=601000,received=602000,kind=ActivityKind.PASSIVE)
    private val window=Span(Instant.EPOCH,Instant.ofEpochMilli(610000))
    private val empty=summarize(window,emptyList())

    @Test fun pointsFollowTheChangeTimeAndDoNotExposeIdentityOrImplyDuration() {
        val unknown=last.copy(changed=300000,kind=ActivityKind.UNKNOWN)
        val rows=listOf(last,first,unknown,first.copy(received=305000))
        val points=activityPoints(rows,window,window.end)
        assertEquals(listOf(1000L,300000L,601000L),points.map { it.at.toEpochMilli() })
        assertEquals(listOf(ActivityKind.ASLEEP,ActivityKind.UNKNOWN,ActivityKind.PASSIVE),points.map { it.kind })
        assertEquals("ActivityPoint(redacted)",points.first().toString())
        assertTrue(sleepSuggestions(rows,empty,window.end).isEmpty())
        assertNull(empty.asleep)
    }

    @Test fun competingSignalsStayAmbiguousAndPreventSuggestionsInEitherOrder() {
        val conflict=first.copy(kind=ActivityKind.EXERCISE)
        for (extra in listOf(conflict,first.copy(boot=2),first.copy(session=first.session.dropLast(1)+"3"))) {
            for (rows in listOf(listOf(first,extra,last),listOf(last,extra,first))) {
                val points=activityPoints(rows,window,window.end)
                assertEquals(2,points.size)
                assertNull(points.first().kind)
                assertTrue(sleepSuggestions(rows,empty,window.end).isEmpty())
            }
        }
    }

    @Test fun pointAppearsOnceAcrossAdjacentWindowsAndFutureTimeIsExcluded() {
        val at=Instant.ofEpochMilli(last.changed)
        val left=Span(Instant.ofEpochMilli(first.changed),at)
        val right=Span(at,window.end)
        val rows=listOf(first,last)
        assertEquals(ActivityKind.ASLEEP,activityPoints(rows,left,window.end).single().kind)
        assertEquals(ActivityKind.PASSIVE,activityPoints(rows,right,at).single().kind)
        assertTrue(activityPoints(rows,right,at.minusMillis(1)).isEmpty())
        // The boundary point may still close a candidate interval in the preceding window.
        assertEquals(left,sleepSuggestions(rows,summarize(left,emptyList()),at).single().span)
    }

    @Test fun explicitEndpointsOnly() {
        fun intervals(vararg signals: ActivitySignal) = sleepSuggestions(signals.toList(),empty,window.end)
        assertEquals(1,intervals(last,first,first.copy(received=3000)).size)
        assertTrue(intervals(first).isEmpty())
        assertTrue(intervals(first,last.copy(boot=2)).isEmpty())
        assertTrue(intervals(first,last.copy(session=first.session.dropLast(1)+"2")).isEmpty())
        assertTrue(intervals(first,last.copy(changed=15000)).isEmpty())
        assertTrue(intervals(first,last.copy(changed=2000,kind=ActivityKind.UNKNOWN),last).isEmpty())
        assertTrue(intervals(first,last.copy(kind=ActivityKind.UNKNOWN),last).isEmpty())
        assertTrue(sleepSuggestions(listOf(first,last),empty,window.start).isEmpty())
        val edited=summarize(window,listOf(Segment(window,State.READING)))
        assertTrue(sleepSuggestions(listOf(first,last),edited,window.end).isEmpty())
    }
}
