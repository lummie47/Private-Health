package local.health.phone

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource as label
import androidx.compose.ui.unit.dp
import java.time.*
import java.time.temporal.ChronoUnit
import local.health.analytics.*
import local.health.analytics.State as Mark
import local.health.storage.QuickKind

@Composable
internal fun EditControls(data: NightData, draft: SleepDraft, enabled: Boolean,
                          update: (SleepDraft) -> Unit, invalid: () -> Unit) {
    val context = LocalContext.current
    val current = draft.selection
    val span = current.span
    val zone = data.zone
    val old = draft.replace
    val clock = java.time.format.DateTimeFormatter.ofPattern("HH:mm",java.util.Locale.ROOT).withZone(zone)
    fun choose(start: Boolean) {
        val seed = (if (start) span.start else span.end).atZone(zone)
        context.clockDialog(seed.toLocalTime()) { t ->
            val date = if (t>data.cutoff || (start && t==data.cutoff)) data.date.minusDays(1) else data.date
            val local = date.atTime(t)
            val instant = zone.rules.getValidOffsets(local).singleOrNull()?.let { local.toInstant(it) }
            val now = Instant.now().truncatedTo(ChronoUnit.MINUTES)
            val limit = minOf(now,data.window.end)
            if (instant==null || instant<data.window.start || instant>limit ||
                (start && instant==limit) || (!start && instant==data.window.start)) invalid()
            else {
                val next = if (start) {
                    Span(instant,if (instant<span.end) span.end else minOf(limit,instant.plusSeconds(1800)))
                } else {
                    Span(if (instant>span.start) span.start else maxOf(data.window.start,instant.minusSeconds(1800)),instant)
                }
                update(draft.copy(selection=current.copy(span=next)))
            }
        }.show()
    }
    Note(label(if (old!=null) R.string.replace_hint else R.string.paint_hint))
    @Composable fun field(start: Boolean,mod: Modifier) {
        OutlinedButton(onClick={choose(start)},enabled=enabled,shape=RoundedCornerShape(18.dp),modifier=mod,
            contentPadding=PaddingValues(horizontal=8.dp,vertical=10.dp)) {
            Column(horizontalAlignment=Alignment.CenterHorizontally) {
                val at = if (start) span.start else span.end
                Note(label(if (start) R.string.start else R.string.end))
                Text(clock.format(at),style=MaterialTheme.typography.titleLarge)
                Note(at.atZone(zone).toLocalDate().shortDate())
            }
        }
    }
    if (LocalDensity.current.fontScale>1.3f) {
        field(true,Modifier.fillMaxWidth())
        field(false,Modifier.fillMaxWidth())
    } else Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        field(true,Modifier.weight(1f))
        field(false,Modifier.weight(1f))
    }
    Text(label(R.string.selected_duration,durationLabel(span.duration)),style=MaterialTheme.typography.titleSmall)
    if (current.state !in Mark.editable) Note(label(R.string.choose_new_state))
    FlowRow(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
        Mark.editable.forEach { state ->
            FilterChip(current.state==state,{update(draft.copy(selection=current.copy(state=state)))},
                {Text(label(state.title()))},enabled=enabled)
        }
    }
    if (old!=null) {
        val next = data.current.segments.firstOrNull { it.state == old.state && it.span.start>=old.span.end }
        FlowRow(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
            if (old.span.duration.toMinutes()>=3) OutlinedButton(onClick={
                val minutes = minOf(15L,old.span.duration.toMinutes()/3)
                val part = old.span.viewport(old.span.minuteAt(.5f),minutes)
                update(SleepDraft(Segment(part,if (old.state==Mark.ASLEEP) Mark.AWAKE else Mark.ASLEEP)))
            },enabled=enabled) { Text(label(R.string.split)) }
            if (next!=null && old.state in Mark.editable) OutlinedButton(onClick={
                update(SleepDraft(Segment(Span(old.span.start,next.span.end),old.state)))
            },enabled=enabled) { Text(label(R.string.merge)) }
            TextButton(onClick={update(SleepDraft(old.copy(state=Mark.UNKNOWN)))},enabled=enabled) {
                Text(label(R.string.clear_segment),color=MaterialTheme.colorScheme.error)
            }
        }
    }
    val overlap = data.current.segments.any {
        it.state!=Mark.UNKNOWN && it!=old && it.state!=current.state &&
            it.span.start<span.end && it.span.end>span.start
    }
    if (overlap) Note(label(R.string.cover_warning))
}

@Composable
internal fun NightStats(night: Night, pulse: SleepPulse?) {
    Panel {
        Section(label(R.string.night_details))
        val values = listOf(
            R.string.longest to night.longest,
            R.string.awake_between to night.awakeBetween(),
            R.string.unmarked to night.missing)
        for ((key,duration) in values) {
            Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                Note(label(key),Modifier.weight(1f))
                Text(if (duration==null) "—" else durationLabel(duration))
            }
        }
        Row(verticalAlignment=Alignment.CenterVertically) {
            Note(label(R.string.interruptions),Modifier.weight(1f))
            Text(night.observedAwakenings?.toString() ?: "—")
        }
        pulse?.mean?.let { bpm ->
            HorizontalDivider()
            Text(label(R.string.sleep_pulse,bpm,pulse.count),style=MaterialTheme.typography.titleMedium)
        }
        Note(label(R.string.stats_note))
    }
}

private fun QuickKind.title() = when(this) {
    QuickKind.BEDTIME -> R.string.bedtime
    QuickKind.READING -> R.string.quick_reading
    QuickKind.AWAKE -> R.string.quick_awake
    QuickKind.CARE -> R.string.archived_mark
    QuickKind.UP -> R.string.quick_up
    QuickKind.NAP -> R.string.quick_nap
}

@Composable
internal fun PhoneMarks(data: NightData, enabled: Boolean, select: (LocalDate) -> Unit, add: (QuickKind) -> Unit, remove: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val now = Instant.now()
    Panel {
        TextButton(onClick={open = !open}) { Text(label(R.string.quick_events,data.marks.size)) }
        if (open) {
            Note(label(R.string.quick_hint))
            if (now in data.window) {
                FlowRow(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                    QuickKind.editable.forEach { kind ->
                        OutlinedButton(onClick={add(kind)},enabled=enabled) { Text(label(kind.title())) }
                    }
                }
            } else {
                Note(label(R.string.other_night))
                OutlinedButton(onClick={
                    val local = ZonedDateTime.now(data.zone)
                    val today = local.toLocalDate()
                    select(if (local.toInstant() in nightWindow(today,data.zone,data.cutoff)) today else today.plusDays(1))
                },enabled=enabled) { Text(label(R.string.go_now)) }
            }
            data.marks.forEach { mark ->
                Row(verticalAlignment=Alignment.CenterVertically) {
                    Text(Instant.ofEpochMilli(mark.at).clock(data.zone) + " · " + label(mark.kind.title()),Modifier.weight(1f))
                    TextButton(onClick={remove(mark.id)},enabled=enabled) { Text(label(R.string.cancel)) }
                }
            }
        }
    }
}
