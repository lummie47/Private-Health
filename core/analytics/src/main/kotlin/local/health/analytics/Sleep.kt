package local.health.analytics

import java.time.Duration
import java.time.Instant

enum class State {
    ASLEEP, AWAKE, READING, CARE, UNKNOWN;

    companion object {
        val editable = listOf(ASLEEP, AWAKE, READING, UNKNOWN)
    }
}
data class Span(val start: Instant, val end: Instant) {
    override fun toString() = "Span(redacted)"
    init { require(start < end) }
    val duration: Duration get() = Duration.between(start, end)
    operator fun contains(time: Instant) = time >= start && time < end
}
data class Segment(val span: Span, val state: State) {
    override fun toString() = "Segment(redacted)"
}
data class Correction(val id: String, val at: Instant, val replacement: Segment, val reason: String? = null) {
    override fun toString() = "Correction(redacted)"
}
data class Night(val segments: List<Segment>, val asleep: Duration?, val longest: Duration?,
                 val missing: Duration, val observedAwakenings: Int?) {
    override fun toString() = "Night(redacted)"
}

/** The order of the append-only edits, not wall-clock order, sets precedence. */
fun summarize(window: Span, source: List<Segment>, edits: List<Correction> = emptyList(),
              undone: Set<String> = emptySet()): Night {
    require(edits.map { it.id }.distinct().size == edits.size)
    val raw = source.sortedBy { it.span.start }
    require(raw.zipWithNext().all { (a,b) -> a.span.end <= b.span.start })
    val manual = edits.filterNot { it.id in undone }.map { it.replacement }
    val cuts = sortedSetOf(window.start, window.end)
    (raw + manual).forEach {
        if (it.span.start in window) cuts.add(it.span.start)
        if (it.span.end in window) cuts.add(it.span.end)
    }
    val segments = mutableListOf<Segment>()
    var index = 0
    cuts.zipWithNext().forEach { (start, end) ->
        while (index < raw.size && raw[index].span.end <= start) index++
        val original = raw.getOrNull(index)?.takeIf { start in it.span }
        val state = manual.lastOrNull { start in it.span }?.state ?: original?.state ?: State.UNKNOWN
        val last = segments.lastOrNull()
        if (last?.state == state) segments[segments.lastIndex] = Segment(Span(last.span.start, end), state)
        else segments += Segment(Span(start, end), state)
    }
    fun duration(state: State) = segments.filter { it.state == state }
        .fold(Duration.ZERO) { sum, s -> sum + s.span.duration }
    val missing = duration(State.UNKNOWN)
    val longest = segments.filter { it.state == State.ASLEEP }.maxOfOrNull { it.span.duration }
    // A non-sleep entry alone says nothing about sleep in the rest of the window.
    val observed = longest!=null || missing.isZero
    val first = segments.indexOfFirst { it.state == State.ASLEEP }
    val last = segments.indexOfLast { it.state == State.ASLEEP }
    val bounded = if (first < 0) emptyList() else segments.subList(first,last+1)
    val awakenings = if (bounded.any { it.state == State.UNKNOWN }) null else
        bounded.zipWithNext().count { (a,b) -> a.state == State.ASLEEP && b.state != State.ASLEEP }
    return Night(segments.toList(), if (observed) duration(State.ASLEEP) else null, longest, missing,
        if (longest != null) awakenings else null)
}
