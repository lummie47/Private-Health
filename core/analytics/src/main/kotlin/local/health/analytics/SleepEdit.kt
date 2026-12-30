package local.health.analytics

import java.time.*
import java.time.temporal.ChronoUnit
import kotlin.math.roundToLong

/** A change either paints just the selection, or replaces an entire displayed segment. */
data class SleepDraft(val selection: Segment, val replace: Segment? = null) {
    override fun toString() = "SleepDraft(redacted)"
    fun patches(window: Span, now: Instant): List<Segment> {
        fun validate(s: Span) {
            require(s.start >= window.start && s.end <= window.end && s.end <= now)
            require(s.duration >= Duration.ofMinutes(1))
        }
        validate(selection.span)
        val old = replace ?: return listOf(selection)
        validate(old.span)
        require(old.state != State.UNKNOWN)
        val a = old.span
        val b = selection.span
        return buildList {
            if (a.start < b.start) add(Segment(Span(a.start,minOf(a.end,b.start)),State.UNKNOWN))
            if (b.end < a.end) add(Segment(Span(maxOf(a.start,b.end),a.end),State.UNKNOWN))
            add(selection)
        }
    }

    fun moveEdge(start: Boolean, time: Instant, window: Span, now: Instant): SleepDraft {
        val span = selection.span
        val next = if (start) Span(time.coerceIn(window.start,span.end.minusSeconds(60)),span.end)
            else Span(span.start,time.coerceIn(span.start.plusSeconds(60),minOf(window.end,now.truncatedTo(ChronoUnit.MINUTES))))
        return copy(selection=selection.copy(span=next))
    }
}

/** Map an absolute point in the viewport onto the elapsed-time axis, including DST changes. */
fun Span.minuteAt(fraction: Float): Instant = start.plusSeconds(
    (duration.toMinutes()*fraction.coerceIn(0f,1f).toDouble()).roundToLong()*60)

fun Span.viewport(center: Instant, lengthMinutes: Long): Span {
    val length = lengthMinutes.coerceIn(1,duration.toMinutes())
    val offset = (Duration.between(start,center).toMinutes()-length/2).coerceIn(0,duration.toMinutes()-length)
    return Span(start.plusSeconds(offset*60),start.plusSeconds((offset+length)*60))
}

/** Frame a new selection once, without chasing the user's fingers during a drag. */
fun Span.editViewport(selection: Span, previous: Span): Span {
    val selected=selection.duration.toMinutes()
    val current=previous.duration.toMinutes()
    val length=maxOf(selected+20,minOf(current,maxOf(30,selected*4)))
    return viewport(selection.minuteAt(.5f),length)
}

/** Match the time under the original pinch to the current fingers, clamping only at the day edges. */
fun Span.pinch(initial: Span, anchor: Float, position: Float, minutes: Long): Span {
    require(anchor.isFinite() && position.isFinite())
    require(initial.start>=start && initial.end<=end)
    val length=minutes.coerceIn(1,duration.toMinutes())
    val before=(length*position.coerceIn(0f,1f).toDouble()).roundToLong()
    return viewport(initial.minuteAt(anchor).plusSeconds((length/2-before)*60),length)
}

/** Sum only explicit segments, clipping at both visible edges and adding before rounding. */
fun Night.visibleDurations(view: Span): Map<State,Duration> {
    val totals=linkedMapOf<State,Duration>()
    for ((span,state) in segments) {
        if (state==State.UNKNOWN) continue
        val start=maxOf(span.start,view.start)
        val end=minOf(span.end,view.end)
        if (end>start) totals[state]=(totals[state] ?: Duration.ZERO)+Duration.between(start,end)
    }
    return totals
}

fun emptySelection(gap: Span, at: Instant, now: Instant): SleepDraft? {
    val end = minOf(gap.end,now.truncatedTo(ChronoUnit.MINUTES))
    if (at >= end || end < gap.start.plusSeconds(60)) return null
    val space = Span(gap.start,end)
    return SleepDraft(Segment(space.viewport(at,30),State.ASLEEP))
}

/** Only count a bounded period of known wakefulness between observed sleep episodes. */
fun Night.awakeBetween(): Duration? {
    val first = segments.indexOfFirst { it.state == State.ASLEEP }
    val last = segments.indexOfLast { it.state == State.ASLEEP }
    if (first < 0) return null
    val middle = segments.subList(first,last+1)
    if (middle.any { it.state == State.UNKNOWN }) return null
    return middle.filter { it.state != State.ASLEEP }.fold(Duration.ZERO) { d,s -> d+s.span.duration }
}

fun Night.preview(window: Span, changes: List<Segment>): Night {
    val corrections = changes.mapIndexed { i,s -> Correction(i.toString(),Instant.EPOCH,s) }
    return summarize(window,segments,corrections)
}

data class SleepPulse(val count: Int, val mean: Double?) {
    override fun toString() = "SleepPulse(redacted)"
}

/** Streaming average over ordered readings. Never bridge missing sleep or invent a zero. */
class SleepPulseCounter(private val night: Night) {
    private var count = 0
    private var mean = 0.0
    private var index = 0
    private var previous=Instant.MIN

    fun observe(time: Instant, value: Double) {
        require(time>=previous)
        previous=time
        val segments=night.segments
        while (index < segments.size && time >= segments[index].span.end) index++
        val s = segments.getOrNull(index) ?: return
        if (time in s.span && s.state == State.ASLEEP && value.isFinite() && value>0) {
            count++
            mean += (value-mean)/count
        }
    }

    fun result() = SleepPulse(count,if(count==0) null else mean)
}

fun Night.sleepPulse(ordered: List<Pair<Instant,Double>>): SleepPulse {
    val counter=SleepPulseCounter(this)
    for ((time,value) in ordered) counter.observe(time,value)
    return counter.result()
}

/** One counter per calendar window, including nights without any measurements. */
class NightPulses(private val nights: List<Night>) {
    private val counters=nights.map(::SleepPulseCounter)
    private var index=0
    private var previous=Instant.MIN

    init {
        require(nights.all { it.segments.isNotEmpty() })
        require(nights.zipWithNext().all { (left,right) ->
            left.segments.last().span.end<=right.segments.first().span.start
        })
    }

    fun observe(time: Instant,value: Double) {
        require(time>=previous)
        previous=time
        while (index<nights.size && time>=nights[index].segments.last().span.end) index++
        counters.getOrNull(index)?.observe(time,value)
    }

    fun results()=counters.map { it.result() }
}
