package local.health.analytics

import org.junit.Assert.*
import org.junit.Test
import java.time.*

class SleepEditTest {
    @Test fun editingKeepsHandlesInViewAtBothBoundariesAndPreservesCloserZoom() {
        val last=Span(win.end.minusSeconds(1800),win.end)
        assertEquals(Span(win.end.minusSeconds(7200),win.end),win.editViewport(last,win))
        val first=Span(win.start,win.start.plusSeconds(60))
        assertEquals(Span(win.start,win.start.plusSeconds(1800)),win.editViewport(first,win))
        assertEquals(Span(win.end.minusSeconds(3600),win.end),win.editViewport(last,Span(hour(4),hour(5))))
        assertEquals(win,win.editViewport(win,Span(hour(4),hour(5))))
        assertEquals(win,win.editViewport(original.span,win))
    }

    @Test fun streamAssignsCutoffOnceAndDoesNotFillAnUnmarkedNight() {
        val windows=(0L..3L).map { nightWindow(LocalDate.of(2026,3,28).plusDays(it),zone) }
        val nights=windows.mapIndexed { i,w ->
            summarize(w,if (i==2) emptyList() else listOf(Segment(w,State.ASLEEP)))
        }
        val pulse=NightPulses(nights)
        pulse.observe(windows.first().start.minusMillis(1),199.0)
        pulse.observe(windows.first().start,60.0)
        pulse.observe(windows.first().end,80.0)
        pulse.observe(windows[1].end.minusMillis(1),70.0)
        pulse.observe(windows[2].start,110.0)
        pulse.observe(windows.last().end,120.0)
        assertEquals(listOf(SleepPulse(1,60.0),SleepPulse(2,75.0),SleepPulse(0,null),SleepPulse(0,null)),pulse.results())
        assertThrows(IllegalArgumentException::class.java) { NightPulses(nights.reversed()) }
    }

    @Test fun streamExcludesUnknownTimeAndEndBoundary() {
        val night = summarize(win,listOf(seg(10,11),seg(12,13)))
        val counter=SleepPulseCounter(night)
        counter.observe(hour(9),90.0)
        counter.observe(hour(10),60.0)
        counter.observe(hour(10),70.0)
        counter.observe(hour(11),140.0)
        counter.observe(hour(12),80.0)
        counter.observe(hour(13),40.0)
        assertEquals(SleepPulse(3,70.0),counter.result())
        assertThrows(IllegalArgumentException::class.java) { counter.observe(hour(12),90.0) }
    }

    @Test fun streamCanHandleDenseDataWithoutCollectingAList() {
        val counter=SleepPulseCounter(current)
        assertNull(counter.result().mean)
        repeat(50_000) { counter.observe(hour(10).plusMillis(it.toLong()),if (it%2==0) 65.0 else 75.0) }
        assertEquals(50_000,counter.result().count)
        assertEquals(70.0,counter.result().mean!!,0.00001)
    }

    @Test fun legacyStateIsReadableButNotAnEditorOption() {
        assertEquals(State.CARE,State.valueOf("CARE"))
        assertEquals(listOf(State.ASLEEP,State.AWAKE,State.READING,State.UNKNOWN),State.editable)
    }

    private val zone = ZoneId.of("Europe/Berlin")
    private val day = LocalDate.of(2026,1,6)
    private val win = nightWindow(day,zone)
    private fun hour(n:Long) = win.start.plusSeconds(n*3600)
    private fun seg(a:Long,b:Long,s:State=State.ASLEEP) = Segment(Span(hour(a),hour(b)),s)
    private val original = seg(10,19)
    private val current = summarize(win,listOf(original))
    private fun apply(draft: SleepDraft) = current.preview(win,draft.patches(win,win.end))

    @Test fun visibleSummaryClipsBothEdgesAndExcludesGaps() {
        val n=summarize(win,listOf(seg(10,12),seg(12,13,State.READING),seg(15,18)))
        assertEquals(mapOf(State.ASLEEP to Duration.ofHours(3),State.READING to Duration.ofHours(1)),
            n.visibleDurations(Span(hour(11),hour(17))))
        assertTrue(n.visibleDurations(Span(hour(13),hour(15))).isEmpty())
        assertEquals(Duration.ofSeconds(60), n.visibleDurations(
            Span(hour(12).minusSeconds(30),hour(15).plusSeconds(30)))[State.ASLEEP])
        assertEquals(Duration.ofHours(5),n.asleep)
    }

    @Test fun visibleSummaryUsesActualElapsedTimeAtClockChange() {
        for ((date,hours) in listOf(LocalDate.of(2026,3,29) to 23L, LocalDate.of(2026,10,25) to 25L)) {
            val span=nightWindow(date,zone)
            val n=summarize(span,listOf(Segment(span,State.ASLEEP)))
            assertEquals(Duration.ofHours(hours),n.visibleDurations(span)[State.ASLEEP])
        }
    }

    @Test fun pinchKeepsOriginalFocusEvenWhenTheFingersMove() {
        val view=Span(hour(5),hour(17))
        assertEquals(view,win.pinch(view,.25f,.25f,720))
        val closer=win.pinch(view,.25f,.25f,240)
        assertEquals(Span(hour(7),hour(11)),closer)
        assertEquals(view.minuteAt(.25f),win.pinch(view,.25f,.75f,240).minuteAt(.75f))
        assertEquals(win.start,win.pinch(win,0f,.9f,120).start)
        assertEquals(win.end,win.pinch(win,1f,.1f,120).end)
        assertEquals(win,win.pinch(view,.75f,.2f,5000))
    }

    @Test fun trimBothSidesAndRestore() {
        val changes = SleepDraft(seg(11,18),original).patches(win,win.end)
        assertEquals(3,changes.size)
        val edits = changes.mapIndexed { i,s -> Correction(i.toString(),win.end,s) }
        val after = summarize(win,listOf(original),edits)
        assertEquals(420L,after.asleep!!.toMinutes())
        assertEquals(current,summarize(win,listOf(original),edits,edits.map { it.id }.toSet()))
        assertEquals(after,current.preview(win,changes))
    }
    @Test fun splitWithReadingMergeAgainAndDelete() {
        val split = apply(SleepDraft(seg(11,13,State.READING)))
        assertEquals(420L,split.asleep!!.toMinutes())
        assertEquals(1,split.observedAwakenings)
        assertEquals(120L,split.awakeBetween()!!.toMinutes())
        assertEquals(current,split.preview(win,listOf(original)))
        assertNull(apply(SleepDraft(seg(10,19,State.UNKNOWN))).asleep)
    }
    @Test fun missingGapCannotAssertAwakening() {
        val n = apply(SleepDraft(seg(12,13,State.UNKNOWN)))
        assertNull(n.observedAwakenings)
        assertNull(n.awakeBetween())
    }
    @Test fun disjointMoveLeavesGapAlone() {
        val n = apply(SleepDraft(seg(2,3),original))
        assertEquals(60L,n.asleep!!.toMinutes())
        assertEquals(3,n.segments.size)
    }
    @Test fun handlesClampAndNoFuture() {
        val draft = SleepDraft(original)
        assertEquals(1L,draft.moveEdge(true,hour(22),win,win.end).selection.span.duration.toMinutes())
        assertEquals(hour(20),draft.moveEdge(false,hour(25),win,hour(20)).selection.span.end)
        assertNull(emptySelection(win,hour(12),hour(11)))
        assertThrows(IllegalArgumentException::class.java) { draft.patches(win,hour(18)) }
        assertEquals(hour(12),win.minuteAt(.5f))
        assertEquals(hour(0),win.viewport(hour(0),120).start)
        assertEquals(win.end,win.viewport(win.end,120).end)
    }
    @Test fun readingIsExcludedFromPulseWithoutInventingCoverage() {
        val records = listOf(hour(9) to 140.0, hour(10) to 60.0, hour(11) to 90.0,
            hour(13) to 72.0, hour(14) to Double.NaN, hour(19) to 120.0)
        val edited = apply(SleepDraft(seg(11,13,State.READING)))
        assertEquals(74.0,current.sleepPulse(records).mean)
        assertEquals(SleepPulse(2,66.0),edited.sleepPulse(records))
        assertNull(edited.sleepPulse(emptyList()).mean)
    }

    @Test fun customBoundaryAndOvernight() {
        val cutoff = LocalTime.of(16,30)
        val custom = nightWindow(day,zone,cutoff)
        assertEquals(custom,manualSpan(day,zone,"16:30","16:30",custom.end,cutoff))
        assertEquals(8L,manualSpan(day,zone,"22:30","06:30",custom.end,cutoff).duration.toHours())
        assertEquals(1L,manualSpan(day,zone,"14:00","15:00",custom.end,cutoff).duration.toHours())
    }
}
