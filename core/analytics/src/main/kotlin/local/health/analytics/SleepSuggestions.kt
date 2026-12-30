package local.health.analytics

import java.time.Duration
import java.time.Instant
import local.health.model.ActivityKind
import local.health.model.ActivitySignal

/** A point has no implied duration. A null kind denotes competing records at the same time. */
data class ActivityPoint(val at: Instant, val kind: ActivityKind?) {
    override fun toString()="ActivityPoint(redacted)"
}

private fun byChange(signals: List<ActivitySignal>) =
    signals.groupBy { it.changed }.toSortedMap().mapValues { (_,group) -> group.distinctBy { it.key }.singleOrNull() }

fun activityPoints(signals: List<ActivitySignal>, window: Span, now: Instant): List<ActivityPoint> =
    byChange(signals).mapNotNull { (changed,signal) ->
        val at=Instant.ofEpochMilli(changed)
        if (at in window && at<=now) ActivityPoint(at,signal?.kind) else null
    }

/** Only explicit sleep -> awake state changes form a candidate. Never bridge missing data. */
fun sleepSuggestions(signals: List<ActivitySignal>, night: Night, now: Instant): List<Segment> {
    val ordered=byChange(signals).values
    return ordered.zipWithNext().mapNotNull { (a,b) ->
        if (a==null || b==null || a.session!=b.session || a.boot!=b.boot ||
            a.kind!=ActivityKind.ASLEEP || b.kind !in setOf(ActivityKind.PASSIVE,ActivityKind.EXERCISE))
            return@mapNotNull null
        val span=Span(Instant.ofEpochMilli(a.changed),Instant.ofEpochMilli(b.changed))
        if (span.end>now || span.duration<Duration.ofMinutes(1) ||
            night.segments.none { it.state==State.UNKNOWN && span.start>=it.span.start && span.end<=it.span.end })
            return@mapNotNull null
        Segment(span,State.ASLEEP)
    }
}
